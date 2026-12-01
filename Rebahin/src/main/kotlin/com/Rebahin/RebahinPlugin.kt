package com.Rebahin

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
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

@CloudstreamPlugin
class RebahinPlugin : Plugin() {
    override fun load(context: Context) {
        val browser = RebahinBrowser(context.applicationContext)
        val provider = RebahinProvider(browser)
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

    private class VerificationNeeded : Exception()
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
        browser.webViewClient = SiteClient()
        val player = dialog(activity, browser)
        player.setOnDismissListener { destroy(browser) }
        player.show()
        browser.loadUrl(url)
    }

    suspend fun read(url: String, referer: String): Page = requests.withLock {
        require(handles(url))
        if (canRead(url)) {
            try {
                return@withLock browse(url, referer, visible = false)
            } catch (_: VerificationNeeded) {
                preferences.edit().remove(SESSION_CONFIRMED).apply()
            }
        }

        // Let the site handle verification in its own visible browser page.
        val page = browse(url, referer, visible = true)
        CookieManager.getInstance().flush()
        preferences.edit().putBoolean(SESSION_CONFIRMED, true).apply()
        page
    }

    private suspend fun browse(url: String, referer: String, visible: Boolean): Page = withContext(Dispatchers.Main.immediate) {
        val owner = if (visible) activity() else null
        val browser = newWebView(owner ?: context)
        val window = owner?.let { dialog(it, browser) }
        try {
            withTimeoutOrNull(if (visible) 55_000L else 18_000L) { readPage(browser, url, referer, window) }
                ?: throw ErrorLoadingException("Waktu memuat halaman Rebahin habis.")
        } finally {
            window?.dismiss()
            destroy(browser)
        }
    }

    private suspend fun readPage(browser: WebView, url: String, referer: String, window: Dialog?): Page =
        suspendCancellableCoroutine { continuation ->
            val wrapperOnly = window == null && url.toHttpUrlOrNull()?.encodedPath?.trimEnd('/') == "/iembed"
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
                    val challenge = response.responseHeaders.orEmpty()
                        .any { (name, value) -> name.equals("cf-mitigated", true) && value.equals("challenge", true) }
                    if (challenge && window != null) return
                    val error = if (challenge) VerificationNeeded() else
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
                        } else if (window == null) {
                            continuation.resumeWithException(VerificationNeeded())
                        }
                    }
                }
            }
            window?.setOnCancelListener {
                if (continuation.isActive) {
                    continuation.resumeWithException(ErrorLoadingException("Halaman Rebahin ditutup."))
                }
            }
            window?.show()
            val headers = if (handles(referer) && referer != url) mapOf("Referer" to referer) else emptyMap()
            browser.loadUrl(url, headers)
        }
}
