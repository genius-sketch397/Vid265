package com.skullcane.lab

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Opens the page the video comes from and records every video request together with the exact
 * headers the browser sent. Picking one hands the Lab the link, the Referer, the user agent,
 * the cookies and those headers, so a download can ask for the file exactly the way the page did.
 */
class BrowserActivity : AppCompatActivity() {

    private class Hit(val url: String, val page: String?, val headers: Map<String, String>, val time: Long)

    private lateinit var web: WebView
    private lateinit var addr: EditText
    private lateinit var capBtn: Button
    private val hits = ArrayList<Hit>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Volatile
    private var currentPage: String? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF07080D.toInt())
        }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        addr = EditText(this).apply {
            hint = "Page address (the page that plays the video)"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setTextColor(0xFFE8EAF0.toInt())
            setHintTextColor(0xFF8A8FA3.toInt())
            textSize = 13f
        }
        val go = Button(this).apply { text = "Go" }
        bar.addView(addr, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(go, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        web = WebView(this)
        capBtn = Button(this).apply {
            text = "Captured links (0)"
            isEnabled = false
        }
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(capBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(root)

        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                if (request != null) record(request)
                return null
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                currentPage = url
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                currentPage = url
                if (url != null) addr.setText(url)
            }
        }

        fun load() {
            var u = addr.text.toString().trim()
            if (u.isEmpty()) return
            if (!u.startsWith("http://") && !u.startsWith("https://")) u = "https://$u"
            web.loadUrl(u)
        }
        go.setOnClickListener { load() }
        addr.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_GO) {
                load()
                true
            } else {
                false
            }
        }
        capBtn.setOnClickListener { showCaptured() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else finish()
            }
        })

        intent.getStringExtra("page")?.takeIf { it.startsWith("http") }?.let {
            addr.setText(it)
            load()
        }
    }

    private fun record(r: WebResourceRequest) {
        val path = (r.url.path ?: "").lowercase(Locale.ROOT)
        val headers = r.requestHeaders ?: emptyMap()
        val isMedia = MEDIA_EXT.any { path.endsWith(it) }
        val ranged = headers.keys.any { it.equals("Range", ignoreCase = true) } && ASSET_EXT.none { path.endsWith(it) }
        if (!isMedia && !ranged) return
        val url = r.url.toString()
        var count = 0
        synchronized(hits) {
            if (hits.any { it.url == url }) return
            hits.add(Hit(url, currentPage, HashMap(headers), System.currentTimeMillis()))
            count = hits.size
        }
        LabLog.add("Captured: $url")
        LabLog.add("  page: " + (currentPage ?: "?"))
        LabLog.add("  headers the browser sent: " + headers.entries.joinToString("; ") { it.key + "=" + it.value.take(90) })
        runOnUiThread {
            capBtn.text = "Captured links ($count)"
            capBtn.isEnabled = true
        }
    }

    private fun shorten(url: String): String {
        val u = try { java.net.URL(url) } catch (e: Exception) { return url.take(70) }
        val tail = u.path.takeLast(40)
        return u.host + "/…" + tail
    }

    private fun showCaptured() {
        val list = synchronized(hits) { hits.reversed() }
        if (list.isEmpty()) return
        val labels = list.map { fmt.format(Date(it.time)) + "  " + shorten(it.url) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Pick the video link (newest first)")
            .setItems(labels) { _, i -> pick(list[i]) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pick(h: Hit) {
        val data = Intent()
            .putExtra("url", h.url)
            .putExtra("page", h.page ?: addr.text.toString())
            .putExtra("ua", web.settings.userAgentString)
            .putExtra("cookie", CookieManager.getInstance().getCookie(h.url))
        val b = Bundle()
        h.headers.forEach { (k, v) -> b.putString(k, v) }
        data.putExtra("headers", b)
        setResult(RESULT_OK, data)
        finish()
    }

    override fun onDestroy() {
        // Leaving the page must stop the video: a second connection to the same link can be refused.
        web.stopLoading()
        web.loadUrl("about:blank")
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
        super.onDestroy()
    }

    companion object {
        private val MEDIA_EXT = listOf(".mp4", ".m4v", ".webm", ".mkv", ".mov", ".mpd", ".m3u8", ".hevc", ".h265")
        private val ASSET_EXT = listOf(".js", ".css", ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico", ".woff", ".woff2", ".json", ".html")
    }
}
