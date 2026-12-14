package com.skullcane.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.appcompat.app.AppCompatActivity
import androidx.webkit.WebViewAssetLoader

/**
 * Hosts the Skullcane HTML app (assets/www/index.html).
 * Any link that leaves the app opens in BrowserActivity, the in-app browser.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private lateinit var fullscreen: FrameLayout
    private lateinit var content: View
    private lateinit var chrome: FullscreenChromeClient

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        web = findViewById(R.id.web)
        fullscreen = findViewById(R.id.fullscreen)
        content = findViewById(R.id.content)

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            setSupportZoom(false)
            builtInZoomControls = false
            userAgentString = userAgentString.replace("; wv", "")
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.addJavascriptInterface(AppBridge(), "MhApp")

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val r = request ?: return null
                val local = loader.shouldInterceptRequest(r.url)
                if (local != null) return local
                // Ads inside embedded provider pages (iframes) are dropped here.
                if (!r.isForMainFrame && AdBlocker.isBlocked(r.url.host)) {
                    return AdBlocker.emptyResponse()
                }
                return null
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val r = request ?: return false
                val uri = r.url
                if (uri.host == APP_HOST) return false
                if (!r.isForMainFrame) return false
                val scheme = uri.scheme?.lowercase()
                if (scheme == "http" || scheme == "https") {
                    BrowserActivity.start(this@MainActivity, uri.toString())
                }
                return true
            }
        }

        chrome = FullscreenChromeClient(this, fullscreen, content)
        web.webChromeClient = chrome

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    chrome.isFullscreen() -> chrome.exit()
                    web.canGoBack() -> web.goBack()
                    else -> finish()
                }
            }
        })

        if (savedInstanceState == null) {
            web.loadUrl("https://$APP_HOST/assets/www/index.html")
        } else {
            web.restoreState(savedInstanceState)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onPause() {
        super.onPause()
        web.onPause()
    }

    override fun onResume() {
        super.onResume()
        web.onResume()
    }

    override fun onDestroy() {
        (web.parent as? android.view.ViewGroup)?.removeView(web)
        web.destroy()
        super.onDestroy()
    }

    /** Lets the HTML menu open the native download list. */
    inner class AppBridge {
        @JavascriptInterface
        fun openDownloads() {
            runOnUiThread { startActivity(Intent(this@MainActivity, DownloadsActivity::class.java)) }
        }
    }

    companion object {
        const val APP_HOST = "appassets.androidplatform.net"
    }
}
