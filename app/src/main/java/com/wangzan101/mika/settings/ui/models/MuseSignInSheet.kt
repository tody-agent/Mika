package com.wangzan101.mika.settings.ui.models

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.http.SslError
import android.os.Message
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.ui.components.BarIconButton
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.ButtonSize
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.MikaSheet
import com.wangzan101.mika.ui.components.MikaTextField
import com.wangzan101.mika.ui.components.PageBackground
import com.wangzan101.mika.ui.components.TopBar
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import kotlinx.coroutines.delay
import java.net.URI

enum class MuseSignInMode { Intro, Paste }

/**
 * On-device Meta Muse account capture bottom sheet for Intro and manual Paste modes.
 * WebView sign-in runs in the full-screen [MuseWebViewLoginPage] inside the main Activity window
 * (avoiding Compose ModalBottomSheet dialog WebView black-screen / surface compositing issues).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MuseSignInSheet(
    initialMode: MuseSignInMode = MuseSignInMode.Intro,
    busy: Boolean,
    error: String?,
    onOpenWebView: () -> Unit,
    onImportRaw: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val c = MikaTheme.colors
    var mode by remember(initialMode) { mutableStateOf(initialMode) }
    var pasteText by remember { mutableStateOf("") }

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
                        onOpenWebView,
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
                        onOpenWebView,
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

/**
 * Full-screen on-device Meta Muse login page hosted in the main Activity window:
 * - Clears prior muse.ai cookies synchronously BEFORE loading https://muse.ai/
 * - Uses a clean Android Chrome mobile User-Agent (without `; wv`) so OAuth providers render properly
 * - Handles OAuth popups (`onCreateWindow`) in-place and blocks external app hijacks (`intent:`, `fb:`)
 * - Automatically captures HttpOnly cookies (`hatch_sess`, `hatch_native_auth_device`) via CookieManager
 */
@Composable
internal fun MuseWebViewLoginPage(
    busy: Boolean,
    error: String?,
    onImportRaw: (String) -> Unit,
    onSwitchToPaste: () -> Unit,
    onBack: () -> Unit,
) {
    val c = MikaTheme.colors
    var captured by remember { mutableStateOf(false) }
    var progress by remember { mutableIntStateOf(0) }
    var currentHost by remember { mutableStateOf("muse.ai") }
    var pageError by remember { mutableStateOf<String?>(null) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    // Allow retrying automatically if server-side verification returned an error
    LaunchedEffect(error) {
        if (error != null) captured = false
    }

    LaunchedEffect(busy, captured) {
        if (busy || captured) return@LaunchedEffect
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

    val handleBack = {
        val wv = webViewRef
        if (wv != null && wv.canGoBack()) wv.goBack() else onBack()
    }
    BackHandler(onBack = handleBack)

    PageBackground {
        Column(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.navigationBars)
                .windowInsetsPadding(WindowInsets.ime)
                .testTag("muse-webview-page"),
        ) {
            TopBar(
                title = tr(R.string.signin_muse_title),
                left = MikaIcons.Back,
                onLeft = handleBack,
                leftLabel = tr(R.string.back),
                subtitle = currentHost,
                right = {
                    BarIconButton(MikaIcons.Refresh, tr(R.string.refresh), onClick = {
                        pageError = null
                        val wv = webViewRef ?: return@BarIconButton
                        if (wv.url.isNullOrBlank()) wv.loadUrl(MuseCatalog.BASE_URL) else wv.reload()
                    })
                },
            )
            if (busy || progress in 1..99) {
                LinearProgressIndicator(
                    progress = { if (busy) 1f else progress / 100f },
                    modifier = Modifier.fillMaxWidth().height(2.dp),
                    color = c.accent,
                    trackColor = c.hair,
                )
            }
            val banner = error ?: pageError
            Text(
                text = when {
                    busy -> tr(R.string.signin_muse_verifying)
                    banner != null -> banner
                    else -> tr(R.string.signin_muse_webview_steps)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .testTag(if (banner != null) "muse-signin-error" else "muse-webview-hint"),
                style = if (busy || banner != null) MikaType.Caption else MikaType.Hint,
                color = if (banner != null) c.bad else c.ink2,
            )
            Box(Modifier.weight(1f).fillMaxWidth()) {
                MuseLoginWebView(
                    modifier = Modifier.fillMaxSize().testTag("muse-webview"),
                    onCreated = { webViewRef = it },
                    onProgress = { progress = it },
                    onUrlChanged = { url ->
                        hostOf(url)?.let { currentHost = it }
                    },
                    onError = { msg -> pageError = msg },
                    onCookiesReady = { header ->
                        if (!captured && !busy) {
                            captured = true
                            onImportRaw(header)
                        }
                    },
                )
            }
            MikaButton(
                tr(R.string.signin_muse_paste_button),
                onSwitchToPaste,
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp).testTag("muse-switch-paste"),
                kind = ButtonKind.Tonal,
                size = ButtonSize.Medium,
                enabled = !busy,
            )
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun MuseLoginWebView(
    modifier: Modifier,
    onCreated: (WebView?) -> Unit,
    onProgress: (Int) -> Unit,
    onUrlChanged: (String?) -> Unit,
    onError: (String?) -> Unit,
    onCookiesReady: (String) -> Unit,
) {
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            // Clear stale muse.ai cookies BEFORE creating/loading the page so initial OAuth state cookies aren't wiped.
            clearMuseWebViewCookies()
            WebView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                setBackgroundColor(Color.WHITE)
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    builtInZoomControls = true
                    displayZoomControls = false
                    setSupportMultipleWindows(true)
                    javaScriptCanOpenWindowsAutomatically = true
                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    userAgentString = cleanMobileChromeUserAgent(ctx)
                }
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                cm.setAcceptThirdPartyCookies(this, true)
                webChromeClient = object : WebChromeClient() {
                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                        onProgress(newProgress)
                    }

                    override fun onCreateWindow(
                        view: WebView,
                        isDialog: Boolean,
                        isUserGesture: Boolean,
                        resultMsg: Message?,
                    ): Boolean {
                        val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                        // Redirect OAuth popups (Meta / Facebook / Google) into the main login WebView
                        val popup = WebView(view.context).apply {
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    popupView: WebView,
                                    request: WebResourceRequest,
                                ): Boolean {
                                    val target = request.url?.toString().orEmpty()
                                    if (target.startsWith("https://") || target.startsWith("http://")) {
                                        view.loadUrl(target)
                                    }
                                    runCatching { popupView.destroy() }
                                    return true
                                }

                                override fun onPageStarted(popupView: WebView, url: String?, favicon: Bitmap?) {
                                    val target = url.orEmpty()
                                    if (target.startsWith("https://") || target.startsWith("http://")) {
                                        view.loadUrl(target)
                                        runCatching { popupView.destroy() }
                                    }
                                }
                            }
                        }
                        transport.webView = popup
                        resultMsg.sendToTarget()
                        return true
                    }
                }
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                        val scheme = request.url?.scheme?.lowercase().orEmpty()
                        // Keep http(s) navigation inside WebView; block external app hijacks (intent:, fb:, etc.)
                        return scheme != "https" && scheme != "http"
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        onError(null)
                        onUrlChanged(url)
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        onUrlChanged(url)
                        checkCookies(onCookiesReady)
                    }

                    override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                        onUrlChanged(url)
                        checkCookies(onCookiesReady)
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?,
                    ) {
                        if (request?.isForMainFrame == true) {
                            val desc = error?.description?.toString()?.takeIf { it.isNotBlank() }
                                ?: "Network error (${error?.errorCode})"
                            onError(desc)
                        }
                    }

                    override fun onReceivedHttpError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?,
                    ) {
                        if (request?.isForMainFrame == true && (errorResponse?.statusCode ?: 0) >= 400) {
                            onError("HTTP ${errorResponse?.statusCode}")
                        }
                    }

                    override fun onReceivedSslError(
                        view: WebView?,
                        handler: SslErrorHandler?,
                        error: SslError?,
                    ) {
                        handler?.cancel()
                        onError("SSL error (${error?.primaryError})")
                    }

                    override fun onRenderProcessGone(
                        view: WebView?,
                        detail: RenderProcessGoneDetail?,
                    ): Boolean {
                        onError("WebView renderer stopped; tap Refresh or use Paste cookies.")
                        return true
                    }
                }
                onCreated(this)
                loadUrl(MuseCatalog.BASE_URL)
            }
        },
        onRelease = { wv ->
            onCreated(null)
            runCatching {
                wv.stopLoading()
                wv.destroy()
            }
        },
    )
}

private fun cleanMobileChromeUserAgent(context: Context): String {
    val base = runCatching { WebSettings.getDefaultUserAgent(context) }.getOrDefault("")
    if (base.isBlank()) {
        return "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Mobile Safari/537.36"
    }
    return base
        .replace("; wv", "")
        .replace(Regex("\\s+Version/\\S+"), "")
        .trim()
}

private fun hostOf(url: String?): String? =
    runCatching { url?.let(::URI)?.host?.takeIf { it.isNotBlank() } }.getOrNull()

private fun checkCookies(onCookiesReady: (String) -> Unit) {
    runCatching { CookieManager.getInstance().flush() }
    val header = readMuseCookies()
    if (hasHatchSession(header)) onCookiesReady(header)
}

private fun readMuseCookies(): String = runCatching {
    val cm = CookieManager.getInstance()
    val primary = cm.getCookie(MuseCatalog.BASE_URL).orEmpty()
    if (hasHatchSession(primary)) return@runCatching primary
    val alt = cm.getCookie("https://agent.meta.ai").orEmpty()
    if (hasHatchSession(alt)) alt else primary
}.getOrDefault("")

private fun hasHatchSession(cookieHeader: String): Boolean =
    MuseCookieParser.parseAccounts(cookieHeader).isNotEmpty()

internal fun clearMuseWebViewCookies() {
    runCatching {
        val cm = CookieManager.getInstance()
        val origins = listOf(MuseCatalog.BASE_URL to ".muse.ai", "https://agent.meta.ai" to ".meta.ai")
        for ((origin, domain) in origins) {
            val existing = cm.getCookie(origin).orEmpty()
            for (part in existing.split(';')) {
                val name = part.substringBefore('=').trim()
                if (name.isEmpty()) continue
                cm.setCookie(origin, "$name=; Max-Age=0; Path=/")
                cm.setCookie(origin, "$name=; Max-Age=0; Domain=$domain; Path=/")
            }
        }
        cm.flush()
    }
}
