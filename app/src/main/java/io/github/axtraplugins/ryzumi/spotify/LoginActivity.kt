package io.github.axtraplugins.ryzumi.spotify

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.Toast
import io.github.axtraplugins.ryzumi.spotify.spotify.SpotifyAuthManager

/**
 * In-app Spotify sign-in screen that captures the `sp_dc` session cookie automatically
 * once authentication redirects back to open.spotify.com.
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
            databaseEnabled = true
            javaScriptCanOpenWindowsAutomatically = true
            // Strip Android WebView markers (; wv, Version/4.0) so accounts.spotify.com
            // treats the session like standard Chrome Mobile instead of rejecting it.
            val defaultUa = WebSettings.getDefaultUserAgent(this@LoginActivity)
            userAgentString = defaultUa
                .replace("; wv)", ")")
                .replace(Regex("""\bVersion/\d+(?:\.\d+)*\s+"""), "")
        }

        webView.webChromeClient = WebChromeClient()

        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                tryExtractAndFinish(url, explicitTap = false)
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                tryExtractAndFinish(url, explicitTap = false)
            }
        }

        webView.loadUrl(LOGIN_URL)
    }

    private fun tryExtractAndFinish(url: String?, explicitTap: Boolean) {
        if (completed) return
        if (!explicitTap && (url == null || !url.startsWith(SPOTIFY_ORIGIN))) {
            return
        }

        val cookieManager = CookieManager.getInstance()
        cookieManager.flush()
        val raw = cookieManager.getCookie(SPOTIFY_ORIGIN).orEmpty()
        val cleaned = SpotifyAuthManager.sanitizeCookieHeader(raw)

        if (SpotifyAuthManager.extractSpDcCookie(cleaned) != null) {
            completed = true
            setResult(RESULT_OK, Intent().putExtra(EXTRA_COOKIE, cleaned))
            finish()
        } else if (explicitTap) {
            Toast.makeText(this, "Finish signing in to Spotify first.", Toast.LENGTH_SHORT).show()
        }
    }

    @Suppress("DEPRECATION")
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
        private const val LOGIN_URL =
            "https://accounts.spotify.com/login?continue=https%3A%2F%2Fopen.spotify.com%2F"
    }
}
