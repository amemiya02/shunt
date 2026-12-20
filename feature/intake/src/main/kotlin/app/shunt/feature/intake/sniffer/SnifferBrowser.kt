package app.shunt.feature.intake.sniffer

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.shunt.model.Links
import java.net.URISyntaxException

/** Callbacks from the WebView, always delivered on the main thread. */
internal interface SnifferEvents {
    /** The page started a real download (attachment response the WebView will not render). */
    fun onDownload(resource: SniffedResource)

    fun onMagnet(uri: String)

    /** The page assembled a file in memory (blob:/data:) which cannot be fetched again from outside. */
    fun onUnreachableDownload()
}

/** Observable browser chrome state plus the live WebView, owned by [SnifferScreen]. */
@Stable
internal class SnifferBrowserState {
    var webView: WebView? = null
        private set
    var progress by mutableIntStateOf(0)
        private set
    var loading by mutableStateOf(false)
        private set
    var canGoBack by mutableStateOf(false)
        private set
    var canGoForward by mutableStateOf(false)
        private set
    var url by mutableStateOf("")
        private set
    var rendererGone by mutableStateOf(false)
        private set

    /** Bumped to throw away a WebView whose renderer died and build a fresh one. */
    var generation by mutableIntStateOf(0)
        private set

    var events: SnifferEvents? = null

    // Read from WebView network threads inside shouldInterceptRequest, where WebView getters are off-limits.
    @Volatile
    internal var pageUrl: String? = null

    @Volatile
    internal var userAgent: String? = null

    fun load(target: String) {
        webView?.loadUrl(target)
    }

    fun back() {
        webView?.takeIf { it.canGoBack() }?.goBack()
    }

    fun forward() {
        webView?.takeIf { it.canGoForward() }?.goForward()
    }

    fun reloadOrStop() {
        val view = webView ?: return
        if (loading) view.stopLoading() else view.reload()
    }

    fun recover() {
        rendererGone = false
        generation++
    }

    internal fun attach(view: WebView) {
        webView = view
        userAgent = view.settings.userAgentString
    }

    internal fun detach(view: WebView) {
        if (webView === view) webView = null
    }

    internal fun onNavigation(view: WebView, newUrl: String?) {
        if (!newUrl.isNullOrBlank() && newUrl != "about:blank") {
            url = newUrl
            pageUrl = newUrl
        }
        canGoBack = view.canGoBack()
        canGoForward = view.canGoForward()
    }

    internal fun onProgress(value: Int) {
        progress = value
        loading = value in 0..99
    }

    internal fun onRendererGone() {
        rendererGone = true
        loading = false
    }
}

@SuppressLint("SetJavaScriptEnabled")
internal fun createSnifferWebView(context: Context, state: SnifferBrowserState, store: CaptureStore): WebView =
    WebView(context).apply {
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            safeBrowsingEnabled = true
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
        }
        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(this, true)
        state.attach(this)
        webViewClient = SnifferClient(state, store)
        webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) = state.onProgress(newProgress)
        }
        setDownloadListener { url, userAgent, contentDisposition, mimeType, contentLength ->
            if (!SnifferClassifier.isHttp(url)) {
                state.events?.onUnreachableDownload()
                return@setDownloadListener
            }
            val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
            val request = SnifferRequests.build(
                url = url,
                requestHeaders = emptyMap(),
                cookie = CookieManager.getInstance().getCookie(url),
                pageUrl = state.pageUrl,
                userAgent = userAgent?.takeIf { it.isNotBlank() } ?: state.userAgent,
            )
            val resource = SniffedResource(
                id = 0,
                request = request,
                pageUrl = state.pageUrl,
                kind = SnifferClassifier.classifyDownload(url, mimeType, fileName),
                fileName = fileName,
                host = SnifferClassifier.hostOf(url),
                mimeType = mimeType?.takeIf { it.isNotBlank() },
                contentLength = contentLength,
                fromDownload = true,
            )
            val stored = store.add(resource) ?: store.items.value.firstOrNull { CaptureStore.keyOf(it.request.url) == CaptureStore.keyOf(url) }
            state.events?.onDownload(stored ?: resource)
        }
    }

/** Tears a WebView down completely so it cannot leak its renderer or keep playing media. */
internal fun WebView.dispose(state: SnifferBrowserState) {
    state.detach(this)
    if (tag === DISPOSED) return
    tag = DISPOSED
    stopLoading()
    setDownloadListener(null)
    webChromeClient = null
    (parent as? ViewGroup)?.removeView(this)
    destroy()
}

private val DISPOSED = Any()

private class SnifferClient(private val state: SnifferBrowserState, private val store: CaptureStore) : WebViewClient() {

    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) = state.onNavigation(view, url)

    override fun onPageFinished(view: WebView, url: String?) = state.onNavigation(view, url)

    override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) = state.onNavigation(view, url)

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val url = request.url.toString()
        return when {
            SnifferClassifier.isHttp(url) -> false
            Links.isMagnet(url) -> {
                state.events?.onMagnet(url)
                true
            }
            url.startsWith("intent:", ignoreCase = true) -> {
                // Pages use intent:// to hand off to apps; stay in the sniffer and follow the web fallback if there is one.
                val fallback = try {
                    Intent.parseUri(url, Intent.URI_INTENT_SCHEME).getStringExtra("browser_fallback_url")
                } catch (_: URISyntaxException) {
                    null
                }
                if (fallback != null && SnifferClassifier.isHttp(fallback)) view.loadUrl(fallback)
                true
            }
            else -> true
        }
    }

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        val url = request.url.toString()
        val headers = request.requestHeaders.orEmpty()
        val kind = SnifferClassifier.classify(url, headers) ?: return null
        val pageUrl = state.pageUrl
        store.add(
            SniffedResource(
                id = 0,
                request = SnifferRequests.build(url, headers, CookieManager.getInstance().getCookie(url), pageUrl, state.userAgent),
                pageUrl = pageUrl,
                kind = kind,
                fileName = SnifferClassifier.fileNameFromUrl(url),
                host = SnifferClassifier.hostOf(url),
            ),
        )
        return null
    }

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        state.onRendererGone()
        view.dispose(state)
        return true
    }
}
