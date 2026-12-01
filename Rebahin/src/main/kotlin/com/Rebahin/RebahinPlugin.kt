package com.Rebahin

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.view.ViewGroup
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.actions.VideoClickAction
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.ui.result.LinkLoadingResult
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.txt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONTokener
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal const val REBAHIN_HOME_URL = "https://rebahinxxi3.mom"

internal class RebahinAccessDenied : java.io.IOException("Rebahin sedang membatasi akses dari jaringan ini.")

@CloudstreamPlugin
class RebahinPlugin : Plugin() {
    override fun load(context: Context) {
        val browser = RebahinBrowser(context.applicationContext)
        val catalog = context.getSharedPreferences("rebahin_home_catalog", Context.MODE_PRIVATE)
        val provider = RebahinProvider(browser, catalog)
        registerMainAPI(provider)
        registerVideoClickAction(object : VideoClickAction() {
            override val name = txt("Putar di pemutar situs Rebahin")
            override val sourceTypes = emptySet<ExtractorLinkType>()

            override fun shouldShow(context: Context?, video: ResultEpisode?): Boolean =
                video?.apiName == provider.name

            override suspend fun runAction(
                context: Context?,
                video: ResultEpisode,
                result: LinkLoadingResult,
                index: Int?
            ) {
                val url = provider.sitePlayer(video.data)
                    ?: throw ErrorLoadingException("Pemutar situs Rebahin tidak tersedia.")
                browser.openPlayer(url)
            }
        })
    }
}

internal class RebahinBrowser(private val context: Context) {
    data class Page(val url: String, val html: String)

    private val preferences = context.getSharedPreferences("rebahin_web_session", Context.MODE_PRIVATE)
    private val requests = Mutex()

    companion object {
        private const val SESSION_CONFIRMED = "confirmed_mom"
        private const val PAGE_CONTENT = """
            (function () {
                if (!document.body || document.title.trim().toLowerCase() === 'just a moment...'
                    || document.querySelector('form#challenge-form')) return null;
                return document.documentElement.outerHTML;
            })()
        """
    }

    fun handles(url: String): Boolean {
        val site = url.toHttpUrlOrNull() ?: return false
        return site.scheme == "https" && site.host == "rebahinxxi3.mom" && site.port == 443 &&
            site.username.isEmpty() && site.password.isEmpty()
    }

    fun canRead(url: String): Boolean = handles(url) && preferences.getBoolean(SESSION_CONFIRMED, false)

    private fun newWebView(context: Context): WebView = WebView(context).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
    }

    private open inner class SiteClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            request.isForMainFrame && !handles(request.url.toString())

        @Suppress("DEPRECATION")
        override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = !handles(url)
    }

    private fun activity(): Activity = CommonActivity.activity?.takeUnless { it.isFinishing || it.isDestroyed }
        ?: throw ErrorLoadingException("Buka Rebahin di CloudStream untuk melanjutkan.")

    private fun dialog(activity: Activity, browser: WebView): Dialog =
        Dialog(activity, android.R.style.Theme_Material_NoActionBar).apply {
            setContentView(browser)
        }

    private fun destroy(browser: WebView) {
        (browser.parent as? ViewGroup)?.removeView(browser)
        browser.destroy()
    }

    suspend fun openPlayer(url: String) = withContext(Dispatchers.Main.immediate) {
        if (!handles(url)) throw ErrorLoadingException("Alamat pemutar situs Rebahin tidak valid.")
        val activity = activity()
        val browser = newWebView(activity)
        var shown = false
        try {
            withTimeoutOrNull(18_000L) { readPage(browser, url, url) }
                ?: throw ErrorLoadingException("Waktu memuat pemutar Rebahin habis.")
            if (activity.isFinishing || activity.isDestroyed) return@withContext

            val player = dialog(activity, browser)
            browser.webViewClient = object : SiteClient() {
                override fun onReceivedHttpError(
                    view: WebView,
                    request: WebResourceRequest,
                    response: WebResourceResponse
                ) {
                    if (request.isForMainFrame && response.accessDenied()) player.dismiss()
                }
            }
            player.setOnDismissListener {
                browser.stopLoading()
                destroy(browser)
            }
            player.show()
            shown = true
        } finally {
            if (!shown) {
                browser.stopLoading()
                destroy(browser)
            }
        }
    }

    suspend fun read(url: String, referer: String): Page = requests.withLock {
        if (!canRead(url)) throw RebahinAccessDenied()
        browse(url, referer, cacheOnly = false)
    }

    suspend fun readCachedCatalog(url: String, referer: String): Page = requests.withLock {
        require(handles(url))
        browse(url, referer, cacheOnly = true)
    }

    private suspend fun browse(url: String, referer: String, cacheOnly: Boolean): Page =
        withContext(Dispatchers.Main.immediate) {
            val browser = newWebView(context)
            try {
                if (cacheOnly) {
                    browser.settings.cacheMode = WebSettings.LOAD_CACHE_ONLY
                    browser.settings.blockNetworkLoads = true
                }
                withTimeoutOrNull(if (cacheOnly) 1_500L else 18_000L) { readPage(browser, url, referer) }
                    ?: throw ErrorLoadingException("Waktu memuat halaman Rebahin habis.")
            } finally {
                browser.stopLoading()
                destroy(browser)
            }
        }

    private suspend fun readPage(browser: WebView, url: String, referer: String): Page =
        suspendCancellableCoroutine { continuation ->
            val wrapperOnly = url.toHttpUrlOrNull()?.encodedPath?.trimEnd('/') == "/iembed"
            browser.webViewClient = object : SiteClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    if (wrapperOnly && !request.isForMainFrame && !handles(request.url.toString())) {
                        return WebResourceResponse("text/plain", "UTF-8", null)
                    }
                    return null
                }

                override fun onReceivedHttpError(
                    view: WebView,
                    request: WebResourceRequest,
                    response: WebResourceResponse
                ) {
                    if (!request.isForMainFrame || !continuation.isActive) return
                    val error = if (response.accessDenied()) RebahinAccessDenied() else
                        ErrorLoadingException("Rebahin mengembalikan HTTP ${response.statusCode}.")
                    view.stopLoading()
                    continuation.resumeWithException(error)
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame && continuation.isActive) {
                        continuation.resumeWithException(ErrorLoadingException("Halaman Rebahin tidak dapat dimuat."))
                    }
                }

                override fun onPageFinished(view: WebView, pageUrl: String) {
                    if (!continuation.isActive || !handles(pageUrl) || pageUrl != view.url) return
                    view.evaluateJavascript(PAGE_CONTENT) { result ->
                        if (!continuation.isActive || pageUrl != view.url) return@evaluateJavascript
                        val html = result?.let {
                            runCatching { JSONTokener(it).nextValue() as? String }.getOrNull()
                        }
                        if (!html.isNullOrBlank()) {
                            continuation.resume(Page(pageUrl, html))
                        } else {
                            continuation.resumeWithException(RebahinAccessDenied())
                        }
                    }
                }
            }
            val headers = if (handles(referer) && referer != url) mapOf("Referer" to referer) else emptyMap()
            browser.loadUrl(url, headers)
        }

    private fun WebResourceResponse.accessDenied(): Boolean =
        statusCode == 403 || responseHeaders.orEmpty().any { (name, value) ->
            name.equals("cf-mitigated", true) && value.equals("challenge", true)
        }
}
