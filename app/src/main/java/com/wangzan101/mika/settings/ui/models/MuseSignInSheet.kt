package com.wangzan101.mika.settings.ui.models

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.wangzan101.mika.R
import com.wangzan101.mika.core.model.muse.MuseCatalog
import com.wangzan101.mika.core.model.muse.MuseCookieParser
import com.wangzan101.mika.core.model.muse.MuseSessionHttp
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.ButtonSize
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.MikaSheet
import com.wangzan101.mika.ui.components.MikaTextField
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import kotlinx.coroutines.delay

enum class MuseSignInMode { Intro, WebView, Paste }

/**
 * On-device Meta Muse account capture sheet:
 * - WebView mode clears muse.ai cookies before opening https://muse.ai/ and automatically captures
 *   HttpOnly cookies (`hatch_sess`, `hatch_native_auth_device`) straight from Chromium's CookieManager.
 * - Paste mode accepts one or more raw Cookie headers, JSON objects, or EditThisCookie arrays.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MuseSignInSheet(
    initialMode: MuseSignInMode = MuseSignInMode.Intro,
    busy: Boolean,
    error: String?,
    onImportRaw: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val c = MikaTheme.colors
    var mode by remember(initialMode) { mutableStateOf(initialMode) }
    var pasteText by remember { mutableStateOf("") }
    var captured by remember { mutableStateOf(false) }

    LaunchedEffect(mode, busy, captured) {
        if (mode != MuseSignInMode.WebView || busy || captured) return@LaunchedEffect
        while (!captured) {
            val cookieHeader = readMuseCookies()
            if (hasHatchSession(cookieHeader)) {
                captured = true
                onImportRaw(cookieHeader)
                break
            }
            delay(1_200L)
        }
    }

    MikaSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 20.dp)
                .testTag("signin-sheet-muse"),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                tr(R.string.signin_muse_title),
                Modifier.fillMaxWidth(),
                style = MikaType.Title,
                color = c.ink,
                textAlign = TextAlign.Center,
            )
            when (mode) {
                MuseSignInMode.Intro -> {
                    Text(tr(R.string.signin_muse_body), style = MikaType.Caption, color = c.ink2)
                    Text(tr(R.string.signin_muse_note), style = MikaType.Hint, color = c.ink3)
                    MikaButton(
                        tr(R.string.signin_muse_start_webview),
                        {
                            captured = false
                            clearMuseWebViewCookies()
                            mode = MuseSignInMode.WebView
                        },
                        Modifier.fillMaxWidth().testTag("muse-open-webview"),
                        enabled = !busy,
                    )
                    MikaButton(
                        tr(R.string.signin_muse_paste_button),
                        { mode = MuseSignInMode.Paste },
                        Modifier.fillMaxWidth().testTag("muse-open-paste"),
                        kind = ButtonKind.Tonal,
                        enabled = !busy,
                    )
                }
                MuseSignInMode.WebView -> {
                    Text(
                        if (busy) tr(R.string.signin_muse_verifying) else tr(R.string.signin_muse_webview_steps),
                        style = if (busy) MikaType.Caption else MikaType.Hint,
                        color = c.ink2,
                    )
                    MuseLoginWebView(
                        modifier = Modifier.fillMaxWidth().height(480.dp).testTag("muse-webview"),
                        onCookiesReady = { header ->
                            if (!captured && !busy) {
                                captured = true
                                onImportRaw(header)
                            }
                        },
                    )
                    MikaButton(
                        tr(R.string.signin_muse_paste_button),
                        { mode = MuseSignInMode.Paste },
                        Modifier.fillMaxWidth(),
                        kind = ButtonKind.Text,
                        size = ButtonSize.Medium,
                        enabled = !busy,
                    )
                }
                MuseSignInMode.Paste -> {
                    Text(tr(R.string.signin_muse_paste_steps), style = MikaType.Hint, color = c.ink2)
                    MikaTextField(
                        value = pasteText,
                        onValueChange = { pasteText = it },
                        modifier = Modifier.fillMaxWidth().testTag("muse-cookie-input"),
                        singleLine = false,
                        maxLines = 6,
                        enabled = !busy,
                        placeholder = { Text(tr(R.string.signin_muse_paste_hint)) },
                    )
                    MikaButton(
                        if (busy) tr(R.string.signin_muse_verifying) else tr(R.string.signin_muse_import_action),
                        { onImportRaw(pasteText) },
                        Modifier.fillMaxWidth().testTag("muse-cookie-import"),
                        enabled = !busy && pasteText.isNotBlank(),
                    )
                    MikaButton(
                        tr(R.string.signin_muse_start_webview),
                        {
                            captured = false
                            clearMuseWebViewCookies()
                            mode = MuseSignInMode.WebView
                        },
                        Modifier.fillMaxWidth(),
                        kind = ButtonKind.Text,
                        size = ButtonSize.Medium,
                        enabled = !busy,
                    )
                }
            }
            error?.let {
                Text(it, Modifier.testTag("muse-signin-error"), style = MikaType.Caption, color = c.bad)
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun MuseLoginWebView(
    modifier: Modifier,
    onCookiesReady: (String) -> Unit,
) {
    LaunchedEffect(Unit) {
        clearMuseWebViewCookies()
    }
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            WebView(ctx).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.databaseEnabled = true
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                settings.userAgentString = MuseSessionHttp.MUSE_USER_AGENT
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                cm.setAcceptThirdPartyCookies(this, true)
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        checkCookies(onCookiesReady)
                    }

                    override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                        checkCookies(onCookiesReady)
                    }
                }
                loadUrl(MuseCatalog.BASE_URL)
            }
        },
        onRelease = { wv ->
            runCatching {
                wv.stopLoading()
                wv.destroy()
            }
        },
    )
}

private fun checkCookies(onCookiesReady: (String) -> Unit) {
    val header = readMuseCookies()
    if (hasHatchSession(header)) onCookiesReady(header)
}

private fun readMuseCookies(): String = runCatching {
    CookieManager.getInstance().getCookie(MuseCatalog.BASE_URL).orEmpty()
}.getOrDefault("")

private fun hasHatchSession(cookieHeader: String): Boolean =
    MuseCookieParser.parseAccounts(cookieHeader).isNotEmpty()

internal fun clearMuseWebViewCookies() {
    runCatching {
        val cm = CookieManager.getInstance()
        val existing = cm.getCookie(MuseCatalog.BASE_URL).orEmpty()
        for (part in existing.split(';')) {
            val name = part.substringBefore('=').trim()
            if (name.isEmpty()) continue
            cm.setCookie(MuseCatalog.BASE_URL, "$name=; Max-Age=0; Path=/")
            cm.setCookie(MuseCatalog.BASE_URL, "$name=; Max-Age=0; Domain=.muse.ai; Path=/")
        }
        cm.flush()
    }
}
