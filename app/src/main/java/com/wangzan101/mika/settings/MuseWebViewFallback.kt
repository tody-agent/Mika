// DOM selectors and page interaction helpers adapted from www222fff/muse2api (MIT License, Copyright (c) 2026 www222fff).
package com.wangzan101.mika.settings

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.wangzan101.mika.core.model.muse.MuseAccountEntry
import com.wangzan101.mika.core.model.muse.MuseAuthException
import com.wangzan101.mika.core.model.muse.MuseFallbackTransport
import com.wangzan101.mika.core.model.muse.MuseGeneratedMedia
import com.wangzan101.mika.core.model.muse.MuseInlineMedia
import com.wangzan101.mika.core.model.muse.MuseProtocolException
import com.wangzan101.mika.core.model.muse.MuseQuotaException
import com.wangzan101.mika.core.model.muse.MuseSessionHttp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Base64
import kotlin.coroutines.resume

/**
 * Offscreen Android WebView fallback used only when Meta assigns a Confidential VM (cvm)
 * to an account and pure Noise XX lacks browser SNP attestation.
 */
class MuseWebViewFallback(private val context: Context) : MuseFallbackTransport {
    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun streamChat(
        account: MuseAccountEntry,
        prompt: String,
        attachments: List<MuseInlineMedia>,
        timeoutMs: Long,
        onDelta: (String) -> Unit,
    ): String = mutex.withLock {
        runOnWebView(account, prompt, expectKind = null, timeoutMs = timeoutMs, onDelta = onDelta) { _, _ ->
            null
        }.first
    }

    override suspend fun generateMedia(
        account: MuseAccountEntry,
        prompt: String,
        expectKind: String,
        references: List<MuseInlineMedia>,
        timeoutMs: Long,
        onProgress: suspend (Int) -> Unit,
    ): MuseGeneratedMedia = mutex.withLock {
        onProgress(15)
        val (_, media) = runOnWebView(
            account = account,
            prompt = prompt,
            expectKind = expectKind,
            timeoutMs = timeoutMs,
            onDelta = {},
            onMediaReady = { wv, url -> fetchMediaBytes(wv, url, expectKind) },
        )
        onProgress(100)
        media ?: throw MuseProtocolException("Muse WebView fallback finished without producing $expectKind")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun runOnWebView(
        account: MuseAccountEntry,
        prompt: String,
        expectKind: String?,
        timeoutMs: Long,
        onDelta: (String) -> Unit,
        onMediaReady: suspend (WebView, String) -> MuseGeneratedMedia?,
    ): Pair<String, MuseGeneratedMedia?> {
        var webView: WebView? = null
        try {
            webView = withContext(Dispatchers.Main) {
                applyCookies(account.cookies)
                WebView(context.applicationContext).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.databaseEnabled = true
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    settings.userAgentString = MuseSessionHttp.MUSE_USER_AGENT
                    webViewClient = WebViewClient()
                    loadUrl("https://muse.ai/thread/new")
                }
            }
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val state = evalJson(webView, PAGE_STATE_JS)
                val head = state.str("head").lowercase()
                if (LOGIN_HINTS.any { it in head } && !state.bool("hasInput")) {
                    throw MuseAuthException("Muse WebView redirected to login")
                }
                if (state.bool("ready")) break
                delay(500L)
            }

            val baseline = evalJson(webView, CHAT_STATE_JS)
            val startCount = baseline.int("agentCount")
            val startAtts = baseline.attachmentUrls()

            val filled = evalJson(webView, fillInputJs(prompt))
            if (!filled.bool("ok")) {
                throw MuseProtocolException("Muse WebView input box not found")
            }
            delay(150L)
            val clickResult = evalRaw(webView, CLICK_SEND_JS)
            if (clickResult != "clicked") {
                throw MuseProtocolException("Muse WebView send button unavailable ($clickResult)")
            }

            var lastText = ""
            var stableSinceMs = 0L
            while (System.currentTimeMillis() < deadline) {
                delay(600L)
                val snap = evalJson(webView, CHAT_STATE_JS)
                if (snap.bool("approval")) {
                    evalRaw(webView, DENY_APPROVALS_JS)
                }
                val tail = snap.str("tail").lowercase()
                if (QUOTA_HINTS.any { it in tail }) {
                    throw MuseQuotaException("Muse quota limit reached", isVideoBudget = expectKind == "video")
                }

                val count = snap.int("agentCount")
                val text = snap.str("lastText")
                val generating = snap.bool("generating")
                if (count > startCount && text.isNotEmpty() && text != lastText) {
                    val delta = if (text.startsWith(lastText)) text.substring(lastText.length) else text
                    lastText = text
                    stableSinceMs = System.currentTimeMillis()
                    if (expectKind == null && delta.isNotEmpty()) onDelta(delta)
                }

                if (expectKind != null) {
                    val mediaUrl = snap.newMediaUrl(expectKind, startAtts)
                    if (mediaUrl != null && !generating) {
                        val downloaded = onMediaReady(webView, mediaUrl)
                        if (downloaded != null) return lastText to downloaded
                    }
                }

                if (count > startCount && !generating && lastText.isNotEmpty()) {
                    if (stableSinceMs == 0L) stableSinceMs = System.currentTimeMillis()
                    if (System.currentTimeMillis() - stableSinceMs >= 1_500L) {
                        if (expectKind == null) return lastText to null
                        val mediaUrl = snap.newMediaUrl(expectKind, startAtts)
                        if (mediaUrl != null) {
                            val downloaded = onMediaReady(webView, mediaUrl)
                            if (downloaded != null) return lastText to downloaded
                        }
                        throw MuseProtocolException("Muse WebView finished without $expectKind output")
                    }
                }
            }
            throw MuseProtocolException("Muse WebView fallback timed out")
        } catch (e: CancellationException) {
            throw e
        } finally {
            webView?.let { wv ->
                withContext(Dispatchers.Main) {
                    runCatching {
                        wv.stopLoading()
                        wv.destroy()
                    }
                }
            }
        }
    }

    private suspend fun fetchMediaBytes(webView: WebView, url: String, expectKind: String): MuseGeneratedMedia? {
        val script = """
            (() => {
              window.__mikaMuseMedia = null;
              fetch(${JsonPrimitive(url)}, {credentials: 'include'})
                .then(r => r.blob())
                .then(b => new Promise(res => {
                  const fr = new FileReader();
                  fr.onloadend = () => res({mime: b.type || '', dataUrl: String(fr.result || '')});
                  fr.readAsDataURL(b);
                }))
                .then(obj => { window.__mikaMuseMedia = JSON.stringify(obj); })
                .catch(err => { window.__mikaMuseMedia = JSON.stringify({error: String(err)}); });
              return 'started';
            })()
        """.trimIndent()
        evalRaw(webView, script)
        repeat(40) {
            delay(500L)
            val raw = evalRaw(webView, "window.__mikaMuseMedia || ''")
            if (raw.isNotEmpty()) {
                val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
                val dataUrl = obj.str("dataUrl")
                val comma = dataUrl.indexOf(',')
                if (comma <= 0) return null
                val bytes = runCatching { Base64.getDecoder().decode(dataUrl.substring(comma + 1)) }.getOrNull() ?: return null
                val mime = obj.str("mime").ifBlank { if (expectKind == "video") "video/mp4" else "image/png" }
                return MuseGeneratedMedia(bytes, mime, url)
            }
        }
        return null
    }

    private fun applyCookies(cookies: Map<String, String>) {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        for ((k, v) in cookies) {
            if (k.isBlank() || v.isBlank()) continue
            cm.setCookie("https://muse.ai", "$k=$v; Domain=.muse.ai; Path=/; Secure")
        }
        cm.flush()
    }

    private suspend fun evalRaw(webView: WebView, script: String): String = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            webView.evaluateJavascript(script) { value ->
                if (!cont.isActive) return@evaluateJavascript
                val decoded = if (value == null || value == "null") {
                    ""
                } else {
                    runCatching { json.parseToJsonElement(value).jsonPrimitive.contentOrNull.orEmpty() }.getOrDefault(value)
                }
                cont.resume(decoded)
            }
        }
    }

    private suspend fun evalJson(webView: WebView, script: String): JsonObject {
        val raw = evalRaw(webView, script)
        return runCatching { json.parseToJsonElement(raw).jsonObject }.getOrDefault(JsonObject(emptyMap()))
    }

    private fun JsonObject.str(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun JsonObject.int(key: String): Int = (this[key] as? JsonPrimitive)?.intOrNull ?: 0
    private fun JsonObject.bool(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull ?: false

    private fun JsonObject.attachmentUrls(): Set<String> =
        (this["attachments"] as? JsonArray).orEmpty().mapNotNull { el ->
            (el as? JsonObject)?.str("src")?.takeIf { it.isNotBlank() }
        }.toSet()

    private fun JsonObject.newMediaUrl(expectKind: String, existing: Set<String>): String? =
        (this["attachments"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.lastOrNull { obj ->
            val src = obj.str("src")
            src.isNotBlank() && src !in existing && obj.str("kind") == expectKind
        }?.str("src")

    companion object {
        private val LOGIN_HINTS = listOf("log in", "sign in", "create an account", "use another account")
        private val QUOTA_HINTS = listOf("out of credits", "usage limit", "limit reached", "token limit")

        private val PAGE_STATE_JS = """
            JSON.stringify((() => {
              const body = document.body ? document.body.innerText : '';
              const hydration = document.querySelector('[data-hatch-shell-hydration-state]');
              return {
                ready: document.readyState === 'complete' && !!document.querySelector('textarea')
                       && (!hydration || hydration.getAttribute('data-hatch-shell-hydration-state') === 'hydrated')
                       && !body.includes('Connecting...'),
                hasInput: !!document.querySelector('textarea'),
                head: body.slice(0, 800),
              };
            })())
        """.trimIndent()

        private val CHAT_STATE_JS = """
            JSON.stringify((() => {
              const bubbles = [...document.querySelectorAll('div[class*="hatch-agent-bubble-bg"]')]
                .filter(e => !e.closest('.ms-auto') && !e.closest('form'));
              const last = bubbles.length ? (bubbles[bubbles.length - 1].innerText || '').trim() : '';
              const atts = [...document.querySelectorAll('[data-testid^="hatch-chat-attachment-presentation-"]')].map(a => {
                const v = a.querySelector('video'), i = a.querySelector('img');
                const m = v || i;
                return { kind: v ? 'video' : (i ? 'image' : 'unknown'), src: m ? (m.currentSrc || m.src || '') : '' };
              });
              const tail = document.body ? document.body.innerText.slice(-600) : '';
              return {
                agentCount: bubbles.length,
                lastText: last,
                generating: !!document.querySelector('button[aria-label*="Stop" i]'),
                approval: !!document.querySelector('[data-testid="hatch-inline-approval-card"]'),
                attachments: atts,
                tail,
              };
            })())
        """.trimIndent()

        private val DENY_APPROVALS_JS = """
            (() => {
              for (const card of document.querySelectorAll('[data-testid="hatch-inline-approval-card"]')) {
                const btn = [...card.querySelectorAll('button,[role=button]')]
                  .find(b => /^(deny|decline|reject|don.t allow)$/i.test((b.innerText || '').trim()));
                if (btn && !btn.disabled) btn.click();
              }
              return 'ok';
            })()
        """.trimIndent()

        private val CLICK_SEND_JS = """
            (() => {
              const btn = [...document.querySelectorAll('button,[role=button]')]
                .filter(b => b.offsetParent !== null)
                .find(b => /send|submit/i.test((b.getAttribute('aria-label') || '') + ' ' + (b.getAttribute('data-testid') || '')));
              if (!btn) return 'missing';
              if (btn.disabled) return 'disabled';
              btn.click();
              return 'clicked';
            })()
        """.trimIndent()

        private fun fillInputJs(text: String): String {
            val quoted = JsonPrimitive(text).toString()
            return """
                JSON.stringify((() => {
                  const ta = document.querySelector('textarea');
                  if (!ta) return { ok: false };
                  ta.focus();
                  const setter = Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value').set;
                  setter.call(ta, $quoted);
                  ta.dispatchEvent(new Event('input', { bubbles: true }));
                  return { ok: true };
                })())
            """.trimIndent()
        }
    }
}
