package com.example.privatefacebook

import android.content.Context
import android.net.http.SslError
import android.os.Bundle
import android.view.View
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

class MainActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private val blockPatterns = mutableListOf<Regex>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val mainContainer = findViewById<View>(R.id.main_container)
        ViewCompat.setOnApplyWindowInsetsListener(mainContainer) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        webView = findViewById(R.id.webview)

        val webSettings: WebSettings = webView.settings
        webSettings.javaScriptEnabled = true
        webSettings.domStorageEnabled = true
        webSettings.cacheMode = WebSettings.LOAD_DEFAULT
        webSettings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        webSettings.allowFileAccess = false
        webSettings.allowContentAccess = false
        webSettings.setGeolocationEnabled(false)

        webSettings.userAgentString =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/114.0.0.0 Mobile Safari/537.36"

        if (WebViewFeature.isFeatureSupported(WebViewFeature.START_SAFE_BROWSING)) {
            WebViewCompat.startSafeBrowsing(this) { /* no-op */ }
        }

        // Optional: force dark in-webview to follow system (if supported)
        if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK)) {
            WebSettingsCompat.setForceDark(webView.settings, WebSettingsCompat.FORCE_DARK_ON)
        }

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, false)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })

        loadFilterList()

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val req = request ?: return null
                val urlStr = req.url.toString()
                val lower = urlStr.lowercase()

                if (lower.startsWith("http://")) {
                    // Deny cleartext
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream("".toByteArray()))
                }

                for (pattern in blockPatterns) {
                    if (pattern.containsMatchIn(lower)) {
                        return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream("".toByteArray()))
                    }
                }

                // Only intercept main-frame GET navigations to strip X-Requested-With and inject CSP
                if (req.isForMainFrame && req.method == "GET" && lower.contains("facebook.com")) {
                    return performControlledFetch(req)
                }

                return null
            }

            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                handler?.cancel()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                CookieManager.getInstance().flush()
                injectPrivacyScript()
            }
        }

        webView.loadUrl("https://m.facebook.com")
    }

    private fun loadFilterList() {
        try {
            assets.open("filters.txt").bufferedReader().useLines { lines ->
                lines.map { it.trim() }
                    .filter { it.isNotEmpty() && !it.startsWith("#") }
                    .forEach { rule ->
                        val escaped = rule.replace(".", "\\.").replace("*", ".*")
                        blockPatterns.add(Regex(escaped, RegexOption.IGNORE_CASE))
                    }
            }
        } catch (_: Exception) {}
    }

    private fun performControlledFetch(request: WebResourceRequest): WebResourceResponse? {
        val urlString = request.url.toString()
        val url = try { URL(urlString) } catch (_: Exception) { return null }
        val conn = try { url.openConnection() as HttpURLConnection } catch (_: Exception) { return null }

        try {
            conn.connectTimeout = 10000
            conn.readTimeout = 10000
            conn.instanceFollowRedirects = true
            conn.requestMethod = "GET"

            request.requestHeaders.forEach { (k, v) ->
                if (k.lowercase() != "x-requested-with") {
                    try { conn.setRequestProperty(k, v) } catch (_: Exception) {}
                }
            }

            val cookie = CookieManager.getInstance().getCookie(urlString)
            if (!cookie.isNullOrEmpty()) conn.setRequestProperty("Cookie", cookie)

            conn.connect()
        } catch (_: Exception) {
            return null
        }

        val responseCode = try { conn.responseCode } catch (_: Exception) { return null }
        if (responseCode >= 400) return null

        val inputStream: InputStream? = try { conn.inputStream } catch (_: Exception) { null }

        val contentTypeHeader = conn.contentType
        val mimeType = if (!contentTypeHeader.isNullOrEmpty()) {
            contentTypeHeader.split(";")[0].trim()
        } else {
            "text/html"
        }

        val responseHeaders = mutableMapOf<String, String>()
        conn.headerFields.forEach { (key, values) ->
            if (key != null && values != null) responseHeaders[key] = values.joinToString("; ")
        }

        val csp = "default-src 'self' https://*.facebook.com https://*.fbcdn.net https://*.fbsbx.com; " +
                "script-src 'self' 'unsafe-inline' 'unsafe-eval' https://*.facebook.com https://*.fbcdn.net; " +
                "style-src 'self' 'unsafe-inline' https://*.facebook.com https://*.fbcdn.net; " +
                "img-src * data: blob:; " +
                "connect-src 'self' https://*.facebook.com https://*.fbcdn.net https://*.fbsbx.com; " +
                "frame-src 'self' https://*.facebook.com;"

        responseHeaders["Content-Security-Policy"] = csp
        responseHeaders["Referrer-Policy"] = "no-referrer"
        responseHeaders["X-Content-Type-Options"] = "nosniff"

        return try {
            val res = WebResourceResponse(mimeType, "utf-8", inputStream ?: ByteArrayInputStream("".toByteArray()))
            res.responseHeaders = responseHeaders
            res
        } catch (_: Exception) { null }
    }

    private fun injectPrivacyScript() {
        val js = """
            (function() {
              try {
                try { Object.defineProperty(navigator, 'sendBeacon', { value: function(){ return true; }, configurable: false }); } catch(_){}
                try { Object.defineProperty(navigator, 'hardwareConcurrency', { get: function(){ return 2; }, configurable: false }); } catch(_){}
                try { Object.defineProperty(navigator, 'plugins', { get: function(){ return []; }, configurable: false }); } catch(_){}
                
                try {
                  const toDataURL = HTMLCanvasElement.prototype.toDataURL;
                  HTMLCanvasElement.prototype.toDataURL = function() { return ''; };
                  const getContext = HTMLCanvasElement.prototype.getContext;
                  HTMLCanvasElement.prototype.getContext = function(type) {
                    if (type.includes('webgl')) return null;
                    return getContext.apply(this, arguments);
                  };
                } catch(_){}

                try {
                  window.RTCPeerConnection = null;
                  window.webkitRTCPeerConnection = null;
                } catch(_){}

                function hideSponsored() {
                  document.querySelectorAll('div[role="article"]').forEach(post => {
                    if (post.innerText.includes('Sponsored') || post.innerText.includes('Suggested for you')) {
                      post.remove();
                    }
                  });
                }
                hideSponsored();
                new MutationObserver(hideSponsored).observe(document.body, { childList: true, subtree: true });
              } catch(_){}
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    private fun clearAllWebViewData() {
        try {
            webView.clearCache(true)
            webView.clearHistory()
            WebStorage.getInstance().deleteAllData()
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
        } catch (_: Exception) {}
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
    }
}