package com.Rebahin

import android.app.AlertDialog
import android.content.Context
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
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
        openSettings = browser::openVerification
        registerMainAPI(RebahinProvider(browser))
    }
}

internal class RebahinBrowser(private val context: Context) {
    data class Page(val url: String, val html: String)

    private val preferences = context.getSharedPreferences("rebahin_web_session", Context.MODE_PRIVATE)
    private val requests = Mutex()

    companion object {
        private const val SESSION_CONFIRMED = "confirmed_mom"

        private const val HOME_LOADED = """
            Boolean(document.querySelector('form#searchform input[name="s"]')
                && document.querySelector('.ml-item a.ml-mask'))
        """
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

    fun verificationRequired() = ErrorLoadingException(
        "Buka Pengaturan → Ekstensi → Rebahin (ikon roda gigi), lalu selesaikan verifikasi situs."
    )

    private fun verificationExpired(): ErrorLoadingException {
        preferences.edit().remove(SESSION_CONFIRMED).apply()
        return verificationRequired()
    }

    private fun newWebView(context: Context): WebView = WebView(context).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
    }

    // All top-level navigation stays on the official HTTPS site.
    private open inner class SiteClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            request.isForMainFrame && !handles(request.url.toString())

        @Suppress("DEPRECATION")
        override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = !handles(url)
    }

    fun openVerification(activityContext: Context) {
        val browser = newWebView(activityContext)
        browser.webViewClient = SiteClient()
        val dialog = AlertDialog.Builder(activityContext)
            .setTitle("Verifikasi akses Rebahin")
            .setMessage("Jika situs meminta verifikasi, selesaikan di bawah. Pilih Gunakan sesi saat katalog sudah tampil.")
            .setView(browser)
            .setNegativeButton("Tutup", null)
            .setPositiveButton("Gunakan sesi", null)
            .create()

        dialog.setOnShowListener {
            browser.layoutParams = browser.layoutParams.apply {
                height = (activityContext.resources.displayMetrics.heightPixels * 0.55f).toInt()
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (!handles(browser.url.orEmpty())) return@setOnClickListener
                val currentPage = browser.url
                browser.evaluateJavascript(HOME_LOADED) { loaded ->
                    if (!dialog.isShowing || browser.url != currentPage) return@evaluateJavascript
                    if (loaded == "true") {
                        CookieManager.getInstance().flush()
                        preferences.edit().putBoolean(SESSION_CONFIRMED, true).apply()
                        dialog.dismiss()
                        Toast.makeText(activityContext, "Sesi Rebahin siap. Muat ulang halaman utama.", Toast.LENGTH_LONG)
                            .show()
                    } else {
                        Toast.makeText(activityContext, "Tunggu sampai katalog Rebahin tampil.", Toast.LENGTH_SHORT)
                            .show()
                    }
                }
            }
            browser.loadUrl("$REBAHIN_HOME_URL/")
        }
        dialog.setOnDismissListener {
            (browser.parent as? ViewGroup)?.removeView(browser)
            browser.destroy()
        }
        dialog.show()
    }

    suspend fun read(url: String): Page = requests.withLock {
        if (!canRead(url)) throw verificationRequired()
        withContext(Dispatchers.Main.immediate) {
            val browser = newWebView(context)
            try {
                withTimeoutOrNull(20_000L) { readPage(browser, url) }
                    ?: throw ErrorLoadingException("Waktu memuat halaman Rebahin habis.")
            } finally {
                browser.destroy()
            }
        }
    }

    private suspend fun readPage(browser: WebView, url: String): Page = suspendCancellableCoroutine { continuation ->
        browser.webViewClient = object : SiteClient() {
            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                response: WebResourceResponse
            ) {
                if (!request.isForMainFrame || !continuation.isActive) return
                val error = if (response.statusCode == 403) verificationExpired() else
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
                    if (html.isNullOrBlank()) {
                        continuation.resumeWithException(verificationExpired())
                    } else {
                        continuation.resume(Page(pageUrl, html))
                    }
                }
            }
        }
        browser.loadUrl(url)
    }
}
