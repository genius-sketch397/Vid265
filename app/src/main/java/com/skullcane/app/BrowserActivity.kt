package com.skullcane.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.os.SystemClock
import android.view.View
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView
import android.webkit.JavascriptInterface
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.util.concurrent.atomic.AtomicInteger

/**
 * The in-app browser: shows sites inside the app, blocks ads, and asks before
 * the page you are on opens another site or another app.
 */
class BrowserActivity : AppCompatActivity() {

    private lateinit var web: WebView
    private lateinit var urlText: TextView
    private lateinit var progress: ProgressBar
    private lateinit var btnShield: ImageButton
    private lateinit var fullscreen: FrameLayout
    private lateinit var content: View
    private lateinit var chrome: FullscreenChromeClient
    private lateinit var shield: ShieldStore
    private lateinit var bridge: DownloadBridge
    private lateinit var startUrl: String

    @Volatile
    private var pageSite = ""
    private val blocked = AtomicInteger(0)
    private var promptOpen = false
    private var allowedOnce: String? = null
    private val declined = HashSet<String>()
    private val blockedLinks = ArrayList<String>()
    private var lastToastAt = 0L
    private var dialogCount = 0

    @Volatile
    private var lastUserNavAt = 0L

    private class Detected(
        val key: String,
        val url: String,
        val referer: String?,
        val stream: Boolean,
        val dash: Boolean = false
    ) {
        @Volatile var info: Hls.StreamInfo? = null
        @Volatile var probed = false
        @Volatile var size = -1L
        @Volatile var durationMs = -1L
        @Volatile var mime: String? = null
    }

    private val probePool = java.util.concurrent.Executors.newFixedThreadPool(2)

    private val detected = ArrayList<Detected>()
    private lateinit var btnVideos: TextView

    @Volatile
    private var pageUrl: String = ""

    private var sniffInjectedAtStart = false

    @Volatile
    private var userAgent: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startUrl = intent.getStringExtra(EXTRA_URL) ?: run {
            finish()
            return
        }
        setContentView(R.layout.activity_browser)

        web = findViewById(R.id.web)
        urlText = findViewById(R.id.urlText)
        progress = findViewById(R.id.progress)
        btnShield = findViewById(R.id.btnShield)
        btnVideos = findViewById(R.id.btnVideos)
        fullscreen = findViewById(R.id.fullscreen)
        content = findViewById(R.id.content)
        shield = ShieldStore(this)
        bridge = DownloadBridge(applicationContext)

        val host = Uri.parse(startUrl).host
        pageSite = siteKey(host)
        urlText.text = host ?: startUrl
        updateShieldIcon()

        findViewById<ImageButton>(R.id.btnClose).setOnClickListener { finish() }
        btnShield.setOnClickListener { toggleShield() }
        findViewById<ImageButton>(R.id.btnMore).setOnClickListener { showMenu(it) }
        btnVideos.setOnClickListener { showVideoList() }

        AdBlocker.updateIfStale(applicationContext)
        setupWebView()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    chrome.isFullscreen() -> chrome.exit()
                    web.canGoBack() -> web.goBack()
                    else -> finish()
                }
            }
        })

        if (savedInstanceState == null) web.loadUrl(startUrl) else web.restoreState(savedInstanceState)
    }

    private fun setupWebView() {
        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            setSupportMultipleWindows(true)
            // Scripts can only open a window right after a real tap.
            javaScriptCanOpenWindowsAutomatically = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            allowFileAccess = false
            userAgentString = userAgentString.replace("; wv", "")
        }
        userAgent = web.settings.userAgentString
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.addJavascriptInterface(bridge, "MhBridge")
        web.addJavascriptInterface(Sniffer(), "MhSniff")
        web.addJavascriptInterface(ShieldBridge(), "MhShield")
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            // Runs in every frame before the page's own scripts, so embedded players are covered too.
            WebViewCompat.addDocumentStartJavaScript(web, SNIFFER_JS, setOf("*"))
            sniffInjectedAtStart = true
        }

        web.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            if (url.startsWith("blob:")) {
                Downloads.fetchBlob(
                    web, bridge, url, mimetype,
                    URLUtil.guessFileName(url, contentDisposition, mimetype)
                )
            } else {
                Downloads.enqueue(this, url, userAgent, contentDisposition, mimetype, web.url)
            }
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                if (view == null || request == null) return false
                return handleNavigation(view, request)
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val r = request ?: return null
                if (r.method == "GET" && looksLikeVideo(r.url) &&
                    !(shield.isOn(pageSite) && AdBlocker.isBlocked(r.url.host))
                ) {
                    val dash = looksLikeDash(r.url)
                    noteVideo(r.url, r.requestHeaders["Referer"] ?: pageUrl, looksLikePlaylist(r.url) || dash, dash)
                }
                if (r.isForMainFrame) return null
                if (!shield.isOn(pageSite)) return null
                val host = r.url.host ?: return null
                if (siteKey(host) != pageSite && (AdBlocker.isBlocked(host) || AdBlocker.isAdUrl(r.url))) {
                    blocked.incrementAndGet()
                    return AdBlocker.emptyResponse()
                }
                return null
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                pageUrl = url ?: ""
                synchronized(detected) { detected.clear() }
                if (!sniffInjectedAtStart) view?.evaluateJavascript(SNIFFER_JS, null)
                updateVideoButton()
                val host = Uri.parse(url ?: "").host
                if (host != null) {
                    pageSite = siteKey(host)
                    urlText.text = host
                }
                blocked.set(0)
                dialogCount = 0
                updateShieldIcon()
                if (shield.isOn(pageSite)) view?.evaluateJavascript(AdBlocker.COSMETIC_JS, null)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (!sniffInjectedAtStart) view?.evaluateJavascript(SNIFFER_JS, null)
                if (shield.isOn(pageSite)) {
                    view?.evaluateJavascript(AdBlocker.COSMETIC_JS, null)
                }
            }
        }

        chrome = object : FullscreenChromeClient(this, fullscreen, content) {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progress.progress = newProgress
                progress.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                val msg = resultMsg ?: return false
                val transport = msg.obj as? WebView.WebViewTransport ?: return false
                val temp = WebView(this@BrowserActivity)
                val gesture = isUserGesture
                var handled = false
                fun handle(url: String?) {
                    if (handled || url.isNullOrBlank() || url == "about:blank") return
                    handled = true
                    temp.stopLoading()
                    onPopupRequested(url, gesture)
                    temp.post { temp.destroy() }
                }
                temp.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        v: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        handle(request?.url?.toString())
                        return true
                    }

                    override fun onPageStarted(v: WebView?, url: String?, favicon: Bitmap?) {
                        handle(url)
                    }
                }
                transport.webView = temp
                msg.sendToTarget()
                return true
            }

            // Scam pages fire alert/confirm boxes in a loop: allow two, then drop the rest.
            private fun tooMany(): Boolean = shield.isOn(pageSite) && ++dialogCount > 2

            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                if (tooMany()) {
                    result?.cancel()
                    return true
                }
                return super.onJsAlert(view, url, message, result)
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                if (tooMany()) {
                    result?.cancel()
                    return true
                }
                return super.onJsConfirm(view, url, message, result)
            }

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult?
            ): Boolean {
                if (tooMany()) {
                    result?.cancel()
                    return true
                }
                return super.onJsPrompt(view, url, message, defaultValue, result)
            }

            // "Are you sure you want to leave?" traps: always let the person leave.
            override fun onJsBeforeUnload(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                if (shield.isOn(pageSite)) {
                    result?.confirm()
                    return true
                }
                return super.onJsBeforeUnload(view, url, message, result)
            }
        }
        web.webChromeClient = chrome
    }

    /** Decides whether a navigation is allowed or silently blocked (and logged under "Blocked links"). */
    private fun handleNavigation(view: WebView, request: WebResourceRequest): Boolean {
        val uri = request.url
        val scheme = uri.scheme?.lowercase() ?: return false
        val now = SystemClock.elapsedRealtime()

        if (scheme == "http" || scheme == "https") {
            if (!request.isForMainFrame) return false
            val url = uri.toString()
            if (allowedOnce == url) {
                allowedOnce = null
                lastUserNavAt = now
                return false
            }
            if (!shield.isOn(pageSite)) return false

            val current = view.url
            if (current.isNullOrBlank() || current.startsWith("about:")) return false
            val sameSite = siteKey(Uri.parse(current).host) == siteKey(uri.host)
            if (sameSite) {
                if (request.hasGesture()) lastUserNavAt = now
                return false
            }
            // Known ad / redirect domains never get through, tap or not.
            if (AdBlocker.isBlocked(uri.host) || AdBlocker.isAdUrl(uri)) {
                noteBlocked(url, false)
                return true
            }
            if (request.method != "GET") return false
            // A tap on a real link is fine. A tap on a blank area that jumps to another site is the
            // classic invisible-overlay redirect, so only anchors count.
            if (request.hasGesture() && !request.isRedirect && tappedLink(view)) {
                lastUserNavAt = now
                return false
            }
            // Server redirects that follow a real tap a moment ago (logins, mirror sites) are fine.
            if (request.isRedirect && now - lastUserNavAt < 8000) return false
            noteBlocked(url, false)
            return true
        }

        if (scheme == "about" || scheme == "blob" || scheme == "data" || scheme == "javascript") {
            return false
        }
        if (scheme == "file" || scheme == "content") return true

        // intent:, market:, tel:, mailto: and other app links
        if (!shield.isOn(pageSite)) {
            openOtherApp(uri.toString())
        } else if (request.hasGesture() && (scheme == "tel" || scheme == "mailto" || scheme == "sms")) {
            openOtherApp(uri.toString())
        } else if (request.hasGesture() && tappedLink(view)) {
            askToOpenApp(uri.toString())
        } else {
            blocked.incrementAndGet() // app-opening pages the person did not ask for
        }
        return true
    }

    private fun tappedLink(view: WebView): Boolean {
        val type = view.hitTestResult.type
        return type == WebView.HitTestResult.SRC_ANCHOR_TYPE ||
            type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE
    }

    private fun onPopupRequested(url: String, gesture: Boolean) {
        val host = Uri.parse(url).host
        if (!shield.isOn(pageSite) || siteKey(host) == pageSite) {
            allowedOnce = url
            web.loadUrl(url)
        } else {
            // Pop-ups to other sites are blocked whether or not a tap started them: the tap is
            // usually an invisible ad layer. Anything wanted can be opened from "Blocked links".
            noteBlocked(url, true)
        }
    }

    /** Remembers what was blocked and tells the person once in a while, without a dialog. */
    private fun noteBlocked(url: String, popup: Boolean) {
        blocked.incrementAndGet()
        synchronized(blockedLinks) {
            blockedLinks.remove(url)
            blockedLinks.add(0, url)
            while (blockedLinks.size > 15) blockedLinks.removeAt(blockedLinks.size - 1)
        }
        runOnUiThread {
            val now = SystemClock.elapsedRealtime()
            if (now - lastToastAt > 2500) {
                lastToastAt = now
                val host = Uri.parse(url).host ?: url
                Toast.makeText(
                    this,
                    getString(if (popup) R.string.popup_blocked_toast else R.string.redirect_blocked_toast, host),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun showBlockedLinks() {
        val list = synchronized(blockedLinks) { ArrayList(blockedLinks) }
        if (list.isEmpty()) {
            Toast.makeText(this, R.string.blocked_none, Toast.LENGTH_SHORT).show()
            return
        }
        val labels = list.map { Uri.parse(it).host ?: it }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.blocked_title)
            .setItems(labels) { _, i ->
                allowedOnce = list[i]
                web.loadUrl(list[i])
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun updateBlockList() {
        Toast.makeText(this, R.string.list_updating, Toast.LENGTH_SHORT).show()
        val app = applicationContext
        Thread {
            val n = AdBlocker.update(app)
            runOnUiThread {
                Toast.makeText(
                    this,
                    if (n > 0) getString(R.string.list_updated, n) else getString(R.string.list_update_failed),
                    Toast.LENGTH_LONG
                ).show()
            }
        }.start()
    }

    /** Lets the in-page shield script report what it removed. */
    private inner class ShieldBridge {
        @JavascriptInterface
        fun hit() {
            blocked.incrementAndGet()
        }
    }

    private fun askToOpen(url: String, label: String, titleRes: Int, msgRes: Int) {
        if (promptOpen) return
        promptOpen = true
        AlertDialog.Builder(this)
            .setTitle(titleRes)
            .setMessage(getString(msgRes, label) + "\n\n" + url.take(200))
            .setPositiveButton(R.string.allow) { _, _ ->
                allowedOnce = url
                web.loadUrl(url)
            }
            .setNegativeButton(R.string.cancel) { _, _ -> declined.add(url) }
            .setOnDismissListener { promptOpen = false }
            .show()
    }

    private fun askToOpenApp(url: String) {
        if (promptOpen) return
        promptOpen = true
        AlertDialog.Builder(this)
            .setTitle(R.string.app_title)
            .setMessage(getString(R.string.app_msg) + "\n\n" + url.take(200))
            .setPositiveButton(R.string.allow) { _, _ -> openOtherApp(url) }
            .setNegativeButton(R.string.cancel, null)
            .setOnDismissListener { promptOpen = false }
            .show()
    }

    private fun openOtherApp(url: String) {
        try {
            val intent = if (url.startsWith("intent:")) {
                Intent.parseUri(url, Intent.URI_INTENT_SCHEME).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    component = null
                    selector = null
                }
            } else {
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
            }
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show()
        }
    }

    private fun looksLikeVideo(uri: Uri): Boolean {
        val path = (uri.path ?: "").lowercase()
        return VIDEO_EXTENSIONS.any { path.endsWith(it) } || looksLikePlaylist(uri) || looksLikeDash(uri)
    }

    /** Same video, different tracking tokens: ignore the query, unless the path has no file name to tell videos apart. */
    private fun keyOf(uri: Uri): String {
        val path = uri.path ?: ""
        val base = (uri.host ?: "") + path
        val lower = path.lowercase()
        val hasExt = Regex("\\.[a-z0-9]{2,5}$").containsMatchIn(lower)
        val q = uri.query
        return if (!hasExt && !q.isNullOrEmpty()) "$base?$q" else base
    }

    /** HLS playlists are not always called .m3u8: also catch ".m3u8" inside the query or path. */
    private fun looksLikePlaylist(uri: Uri): Boolean {
        val path = (uri.path ?: "").lowercase()
        if (path.endsWith(".m3u8") || path.endsWith(".m3u") || path.contains(".m3u8/")) return true
        val q = (uri.query ?: "").lowercase()
        return q.contains(".m3u8") || q.contains("m3u8")
    }

    /** DASH manifests: .mpd in the path, or ".mpd" inside the query. */
    private fun looksLikeDash(uri: Uri): Boolean {
        val path = (uri.path ?: "").lowercase()
        if (path.endsWith(".mpd") || path.contains(".mpd/")) return true
        return (uri.query ?: "").lowercase().contains(".mpd")
    }

    /** Page scripts call this (on a background thread) when they load something that is an HLS playlist. */
    private inner class Sniffer {
        @JavascriptInterface
        fun found(url: String?, frame: String?, kind: String?) {
            if (url.isNullOrBlank() || url.length > 4000) return
            val uri = Uri.parse(url)
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") return
            if (shield.isOn(pageSite) && AdBlocker.isBlocked(uri.host)) return
            noteVideo(uri, frame?.takeIf { it.startsWith("http") } ?: pageUrl, kind != "file", kind == "dash")
        }
    }

    /** Called on a background thread for every video file the page requests. */
    private fun noteVideo(uri: Uri, referer: String?, stream: Boolean, dash: Boolean = false) {
        val key = keyOf(uri)
        val item: Detected = synchronized(detected) {
            if (detected.size >= 40 || detected.any { it.key == key }) return
            Detected(key, uri.toString(), referer, stream, dash).also { detected.add(it) }
        }
        runOnUiThread { updateVideoButton() }
        if (!stream) {
            val ua = userAgent
            probePool.execute {
                probeFile(item, referer ?: pageUrl, ua)
                item.probed = true
                runOnUiThread { updateVideoButton() }
            }
        }
        if (stream) {
            val ua = userAgent
            probePool.execute {
                try {
                    item.info = if (dash) {
                        Dash.probe(item.url, referer ?: pageUrl, ua)
                    } else {
                        Hls.probe(item.url, referer ?: pageUrl, ua)
                    }
                } catch (e: Exception) {
                    // leave it unprobed
                }
                item.probed = true
                runOnUiThread { updateVideoButton() }
            }
        }
    }

    /** Finds the size and length of a plain video file so the list can tell videos apart. */
    private fun probeFile(item: Detected, referer: String?, ua: String?) {
        val headers = HashMap<String, String>()
        if (!referer.isNullOrBlank()) headers["Referer"] = referer
        if (!ua.isNullOrBlank()) headers["User-Agent"] = ua
        CookieManager.getInstance().getCookie(item.url)?.let { headers["Cookie"] = it }
        try {
            val c = java.net.URL(item.url).openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 10000
            c.readTimeout = 10000
            c.requestMethod = "GET"
            for ((k, v) in headers) c.setRequestProperty(k, v)
            c.setRequestProperty("Range", "bytes=0-0")
            val range = c.getHeaderField("Content-Range")
            val total = range?.substringAfterLast('/')?.toLongOrNull()
            item.size = total ?: c.contentLengthLong
            item.mime = c.contentType?.substringBefore(';')?.trim()?.lowercase()
            c.disconnect()
        } catch (e: Exception) {
            // size stays unknown
        }
        try {
            val r = android.media.MediaMetadataRetriever()
            r.setDataSource(item.url, headers)
            item.durationMs = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: -1L
            r.release()
        } catch (e: Exception) {
            // duration stays unknown
        }
    }

    /** Playlists listed inside a master playlist are hidden: the master already covers them. */
    private fun visibleDetected(): List<Detected> {
        val all = synchronized(detected) { ArrayList(detected) }
        val hidden = HashSet<String>()
        for (d in all) {
            val info = d.info ?: continue
            if (info.master) {
                for (c in info.children) {
                    hidden.add(keyOf(Uri.parse(c)))
                }
            }
        }
        // Chunk files that sit next to a DASH manifest are its parts, not separate videos.
        val dashDirs = all.filter { it.dash }.map { it.url.substringBefore('?').substringBeforeLast('/') + "/" }
        return all.filter { d ->
            d.key !in hidden && (d.stream || dashDirs.none { d.url.startsWith(it) })
        }
    }

    private fun updateVideoButton() {
        val count = visibleDetected().size
        btnVideos.visibility = if (count > 0) View.VISIBLE else View.GONE
        btnVideos.text = getString(R.string.videos_found, count)
    }

    private fun describe(d: Detected, number: Int): String {
        val name = URLUtil.guessFileName(d.url, null, null)
        val host = Uri.parse(d.url).host ?: ""
        val tags = ArrayList<String>()
        if (!d.stream) {
            if (d.size > 0) tags.add(android.text.format.Formatter.formatShortFileSize(this, d.size))
            if (d.durationMs > 0) tags.add(formatDuration(d.durationMs / 1000.0))
            if (tags.isEmpty() && !d.probed) tags.add("...")
            val head = if (tags.isEmpty()) "" else tags.joinToString(" \u2022 ") + "\n"
            return "$number. " + head + name + "\n" + host
        }
        val info = d.info
        tags.add(getString(if (d.dash) R.string.dash_label else R.string.stream_label))
        if (info != null) {
            if ((info.master || d.dash) && info.heights.isNotEmpty()) tags.add(info.heights.first().toString() + "p")
            if (info.durationSec >= 1) tags.add(formatDuration(info.durationSec))
            if (info.live) tags.add(getString(R.string.stream_live))
            if (info.unsupported != null) tags.add(getString(R.string.stream_protected))
        } else if (!d.probed) {
            tags.add("...")
        }
        return "$number. " + tags.joinToString(" \u2022 ") + "\n" + name + " \u2022 " + host
    }

    private fun formatDuration(sec: Double): String {
        val t = sec.toLong()
        val h = t / 3600
        val m = (t % 3600) / 60
        val s = t % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s) else String.format("%d:%02d", m, s)
    }

    private fun showVideoList() {
        val list = visibleDetected()
        if (list.isEmpty()) return
        val labels = list.mapIndexed { i, d -> describe(d, i + 1) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.videos_title)
            .setItems(labels) { _, i -> showVideoActions(list[i], i + 1) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showVideoActions(d: Detected, number: Int) {
        val items = arrayOf(
            getString(R.string.video_download),
            getString(R.string.video_preview),
            getString(R.string.send_to_1dm)
        )
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.video_number, number))
            .setItems(items) { _, which ->
                when (which) {
                    0 -> askNameThenDownload(d, number)
                    1 -> PlayerActivity.startUrl(this, d.url, d.referer ?: web.url, userAgent, d.stream && !d.dash, d.dash)
                    2 -> ExternalDownloader.send(this, d.url, d.referer ?: web.url, userAgent)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Lets the person name the file (for example "Episode 1") before it is saved. */
    private fun askNameThenDownload(d: Detected, number: Int) {
        val title = (web.title ?: "").trim().ifEmpty { "video" }
        val multiple = visibleDetected().size > 1
        val suggestion = Downloads.sanitize(if (multiple) "$title ($number)" else title).take(80)
        val input = android.widget.EditText(this).apply {
            setText(suggestion)
            setSelectAllOnFocus(true)
            setSingleLine(true)
            setTextColor(resources.getColor(R.color.text, theme))
        }
        val box = android.widget.FrameLayout(this)
        val pad = (20 * resources.displayMetrics.density).toInt()
        box.setPadding(pad, pad / 2, pad, 0)
        box.addView(input)
        AlertDialog.Builder(this)
            .setTitle(R.string.name_title)
            .setView(box)
            .setPositiveButton(R.string.video_download) { _, _ ->
                val name = Downloads.sanitize(input.text.toString().trim().ifEmpty { suggestion })
                startDownload(d, name)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun startDownload(d: Detected, chosenName: String) {
        val ua = web.settings.userAgentString
        if (!d.stream) {
            val m = d.mime?.takeIf { it.startsWith("video/") || it == "application/octet-stream" }
            Downloads.enqueue(this, d.url, ua, null, m, d.referer ?: web.url, chosenName)
            return
        }
        val info = d.info
        if (info != null && info.live) {
            Toast.makeText(this, R.string.stream_live_cannot, Toast.LENGTH_LONG).show()
            return
        }
        if (info?.unsupported != null) {
            Toast.makeText(this, info.unsupported, Toast.LENGTH_LONG).show()
            return
        }
        val name = chosenName.take(80)
        val referer = d.referer ?: web.url
        val heights = info?.heights ?: emptyList()
        if (heights.size < 2) {
            HlsService.start(this, d.url, referer, ua, name)
            return
        }
        val labels = ArrayList<String>()
        labels.add(getString(R.string.quality_best, heights.first()))
        for (h in heights) labels.add(h.toString() + "p")
        AlertDialog.Builder(this)
            .setTitle(R.string.quality_title)
            .setItems(labels.toTypedArray()) { _, i ->
                val max = if (i == 0) Int.MAX_VALUE else heights[i - 1]
                HlsService.start(this, d.url, referer, ua, name, max)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun toggleShield() {
        if (pageSite.isEmpty()) return
        val nowOn = shield.toggle(pageSite)
        updateShieldIcon()
        val msg = if (nowOn) {
            getString(R.string.shield_on_toast, pageSite, blocked.get())
        } else {
            getString(R.string.shield_off_toast, pageSite)
        }
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        web.reload()
    }

    private fun updateShieldIcon() {
        val on = shield.isOn(pageSite)
        btnShield.setImageResource(if (on) R.drawable.ic_shield_on else R.drawable.ic_shield_off)
        btnShield.contentDescription = getString(if (on) R.string.shield_is_on else R.string.shield_is_off)
    }

    private fun showMenu(anchor: View) {
        val menu = PopupMenu(this, anchor)
        menu.menuInflater.inflate(R.menu.browser_menu, menu.menu)
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_reload -> {
                    web.reload()
                    true
                }
                R.id.action_forward -> {
                    if (web.canGoForward()) web.goForward()
                    true
                }
                R.id.action_external -> {
                    openExternal()
                    true
                }
                R.id.action_downloads -> {
                    startActivity(Intent(this, DownloadsActivity::class.java))
                    true
                }
                R.id.action_copy -> {
                    copyLink()
                    true
                }
                R.id.action_blocked -> {
                    showBlockedLinks()
                    true
                }
                R.id.action_update_list -> {
                    updateBlockList()
                    true
                }
                else -> false
            }
        }
        menu.show()
    }

    private fun openExternal() {
        openExternalUrl(web.url ?: startUrl)
    }

    private fun showDownloadFailed(msg: String, page: String?, url: String, referer: String?, ua: String?) {
        AlertDialog.Builder(this)
            .setTitle(R.string.dl_failed_title)
            .setMessage(msg + "\n\n" + getString(R.string.dl_failed_hint_1dm))
            .setPositiveButton(R.string.send_to_1dm) { _, _ -> ExternalDownloader.send(this, url, referer, ua) }
            .setNeutralButton(R.string.menu_external) { _, _ ->
                openExternalUrl(page ?: web.url ?: startUrl)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun openExternalUrl(url: String) {
        try {
            startActivity(
                Intent.createChooser(
                    Intent(Intent.ACTION_VIEW, Uri.parse(url)),
                    getString(R.string.open_with)
                )
            )
        } catch (e: Exception) {
            Toast.makeText(this, R.string.no_app, Toast.LENGTH_SHORT).show()
        }
    }

    private fun copyLink() {
        val url = web.url ?: startUrl
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("link", url))
        Toast.makeText(this, R.string.link_copied, Toast.LENGTH_SHORT).show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onPause() {
        super.onPause()
        Downloads.failureListener = null
        HlsService.failureListener = null
        web.onPause()
    }

    override fun onResume() {
        super.onResume()
        Downloads.failureListener = { msg, page, url, ua -> showDownloadFailed(msg, page, url, page, ua) }
        HlsService.failureListener = { msg, url, ref, ua -> showDownloadFailed(msg, ref, url, ref, ua) }
        web.onResume()
    }

    override fun onDestroy() {
        probePool.shutdownNow()
        (web.parent as? android.view.ViewGroup)?.removeView(web)
        web.destroy()
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_URL = "url"

        /** Containers HEVC (H.265) video usually arrives in, plus the other common ones. */
        private val VIDEO_EXTENSIONS = listOf(
            ".mp4", ".webm", ".m4v", ".mov", ".mkv", ".hevc", ".h265", ".265",
            ".avi", ".flv", ".3gp", ".wmv", ".ogv", ".mts", ".m2ts"
        )

        private const val SNIFFER_JS = """
(function(){
  if (window.__mhSniffed) return;
  window.__mhSniffed = true;
  var B = window.MhSniff;
  if (!B) return;
  var seen = {};
  function abs(u){ try { return new URL(u, location.href).href; } catch(e){ return null; } }
  function report(u, kind){
    u = abs(u);
    if (!u || !/^https?:/i.test(u) || seen[u]) return;
    seen[u] = 1;
    try { B.found(u, location.href, kind || 'hls'); } catch(e){}
  }
  function reportMedia(u){
    if (!u || typeof u !== 'string' || /^(blob|data):/i.test(u)) return;
    if (urlLooksHls(u)) report(u, 'hls'); else if (urlLooksDash(u)) report(u, 'dash'); else report(u, 'file');
  }
  function urlLooksHls(u){ return typeof u === 'string' && /\.m3u8?(\?|#|$|\/)|m3u8/i.test(u); }
  function urlLooksDash(u){ return typeof u === 'string' && /\.mpd(\?|#|$|\/)/i.test(u); }
  function typeLooksHls(t){ return /mpegurl/i.test(t || ''); }
  function typeLooksDash(t){ return /dash\+xml/i.test(t || ''); }
  function textLooksDash(t){ return typeof t === 'string' && /<MPD[\s>]/.test(t.substr(0, 1500)); }
  function skipType(t){ return /^(video|audio|image|font)\//i.test(t || '') || /(javascript|css|html)/i.test(t || ''); }

  var of = window.fetch;
  if (of) {
    window.fetch = function(input, init){
      var u = (typeof input === 'string') ? input : (input && input.url);
      if (urlLooksHls(u)) report(u); else if (urlLooksDash(u)) report(u, 'dash');
      var p = of.apply(this, arguments);
      try {
        p.then(function(r){
          try {
            var ct = r.headers.get('content-type') || '';
            if (typeLooksHls(ct)) { report(r.url || u); return; }
            if (typeLooksDash(ct)) { report(r.url || u, 'dash'); return; }
            if (skipType(ct) || !r.body || urlLooksHls(u) || urlLooksDash(u)) return;
            var rd = r.clone().body.getReader();
            rd.read().then(function(x){
              try { rd.cancel(); } catch(e){}
              if (x && x.value && x.value.length > 6) {
                var head = String.fromCharCode.apply(null, x.value.subarray(0, Math.min(x.value.length, 1500)));
                if (head.substr(0, 7) === '#EXTM3U') report(r.url || u);
                else if (textLooksDash(head)) report(r.url || u, 'dash');
              }
            }).catch(function(){});
          } catch(e){}
        }).catch(function(){});
      } catch(e){}
      return p;
    };
  }

  var xo = XMLHttpRequest.prototype.open;
  XMLHttpRequest.prototype.open = function(method, url){
    try {
      var self = this, u = url;
      if (urlLooksHls(String(u))) report(String(u)); else if (urlLooksDash(String(u))) report(String(u), 'dash');
      this.addEventListener('readystatechange', function(){
        try {
          if (self.readyState === 2) {
            var ct = self.getResponseHeader('content-type') || '';
            if (typeLooksHls(ct)) report(self.responseURL || String(u));
            else if (typeLooksDash(ct)) report(self.responseURL || String(u), 'dash');
          } else if (self.readyState === 4 && (self.responseType === '' || self.responseType === 'text')) {
            var t = self.responseText;
            if (t && t.length < 4000000) {
              if (t.substr(0, 7) === '#EXTM3U') report(self.responseURL || String(u));
              else if (textLooksDash(t)) report(self.responseURL || String(u), 'dash');
            }
          }
        } catch(e){}
      });
    } catch(e){}
    return xo.apply(this, arguments);
  };

  function scan(){
    try {
      var els = document.querySelectorAll('video, video source');
      for (var i = 0; i < els.length; i++) {
        var s = els[i].currentSrc || els[i].src || els[i].getAttribute('src');
        reportMedia(s);
      }
    } catch(e){}
  }
  try {
    var d = Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype, 'src');
    if (d && d.set) {
      Object.defineProperty(HTMLMediaElement.prototype, 'src', {
        configurable: true, enumerable: d.enumerable, get: d.get,
        set: function(v){ try { if (this.tagName === 'VIDEO') reportMedia(String(v)); } catch(e){} return d.set.call(this, v); }
      });
    }
  } catch(e){}
  document.addEventListener('DOMContentLoaded', scan);
  window.addEventListener('load', scan);
  setInterval(scan, 3000);
})();
"""

        fun start(ctx: Context, url: String) {
            ctx.startActivity(Intent(ctx, BrowserActivity::class.java).putExtra(EXTRA_URL, url))
        }
    }
}
