package io.github.axtraplugins.ryzumi.spotify

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.Toast
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import io.github.axtraplugins.ryzumi.spotify.spotify.SpotifyAuthManager

/**
 * In-app Spotify sign-in screen that captures the `sp_dc` session cookie automatically
 * once authentication completes on accounts.spotify.com / open.spotify.com.
 */
class LoginActivity : Activity() {
    private lateinit var webView: WebView
    private var completed = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_login)

        webView = findViewById(R.id.login_webview)
        findViewById<Button>(R.id.btn_login_cancel).setOnClickListener {
            setResult(RESULT_CANCELED)
            finish()
        }
        findViewById<Button>(R.id.btn_login_done).setOnClickListener {
            tryExtractAndFinish(webView.url, explicitTap = true)
        }

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(false)
            loadWithOverviewMode = true
            useWideViewPort = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            cacheMode = WebSettings.LOAD_DEFAULT

            // Strip Android WebView markers (; wv, Version/x.x) so accounts.spotify.com
            // treats the session like standard Chrome Mobile.
            val defaultUa = WebSettings.getDefaultUserAgent(this@LoginActivity)
            userAgentString = defaultUa
                .replace("; wv)", ")")
                .replace(Regex("""\bVersion/\d+(?:\.\d+)*\s+"""), "")
        }

        // Suppress the X-Requested-With package header that causes Spotify / reCAPTCHA Enterprise
        // to reject embedded Android WebViews with "Oops! Something went wrong".
        if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
            WebSettingsCompat.setRequestedWithHeaderOriginAllowList(webView.settings, emptySet())
        }

        webView.webChromeClient = WebChromeClient()

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val scheme = request?.url?.scheme?.lowercase() ?: return false
                // Stay inside WebView for http/https; block spotify:// or intent:// hijacks
                return scheme != "http" && scheme != "https"
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                tryExtractAndFinish(url, explicitTap = false)
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                tryExtractAndFinish(url, explicitTap = false)
            }
        }

        // Clear any stale/poisoned login cookies & storage before starting a fresh sign-in
        WebStorage.getInstance().deleteAllData()
        webView.clearCache(true)
        cookieManager.removeAllCookies {
            cookieManager.flush()
            if (!isFinishing && !isDestroyed) {
                webView.loadUrl(LOGIN_URL)
            }
        }
    }

    private fun tryExtractAndFinish(url: String?, explicitTap: Boolean) {
        if (completed) return
        val isPostLoginUrl = url != null && (
            url.startsWith(SPOTIFY_ORIGIN) ||
                url.startsWith("https://accounts.spotify.com/en/status") ||
                url.startsWith("https://accounts.spotify.com/status")
            )
        if (!explicitTap && !isPostLoginUrl) {
            return
        }

        val cookieManager = CookieManager.getInstance()
        cookieManager.flush()
        val combined = listOf(SPOTIFY_ORIGIN, ACCOUNTS_ORIGIN, ROOT_ORIGIN)
            .mapNotNull { origin -> cookieManager.getCookie(origin)?.takeIf { it.isNotBlank() } }
            .joinToString("; ")
        val cleaned = SpotifyAuthManager.sanitizeCookieHeader(combined)

        if (SpotifyAuthManager.extractSpDcCookie(cleaned) != null) {
            completed = true
            setResult(RESULT_OK, Intent().putExtra(EXTRA_COOKIE, cleaned))
            finish()
        } else if (explicitTap) {
            Toast.makeText(this, "Finish signing in to Spotify first.", Toast.LENGTH_SHORT).show()
        }
    }

    @Suppress("DEPRECATION")
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        webView.stopLoading()
        webView.destroy()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_COOKIE = "extra_cookie"
        private const val SPOTIFY_ORIGIN = "https://open.spotify.com"
        private const val ACCOUNTS_ORIGIN = "https://accounts.spotify.com"
        private const val ROOT_ORIGIN = "https://spotify.com"
        private const val LOGIN_URL =
            "https://accounts.spotify.com/en/login?continue=https%3A%2F%2Fopen.spotify.com%2F"
    }
}
