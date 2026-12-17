package com.skullcane.lab

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import androidx.activity.result.contract.ActivityResultContracts
import android.view.View
import android.webkit.WebSettings
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A test bench for H.265 / DASH links. Paste a link, press Analyze to see what it really is,
 * Download to fetch it, and read the log to see exactly which step works or fails.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var scroll: ScrollView
    private lateinit var urlBox: EditText
    private lateinit var audioBox: EditText
    private lateinit var refererBox: EditText
    private lateinit var cookieBox: EditText
    private lateinit var uaBox: EditText
    private lateinit var connBox: EditText
    private lateinit var noRange: CheckBox
    private lateinit var btnCheck: Button
    private lateinit var btnCapture: Button

    /** Headers copied from a real browser request (set by 'Capture link from a page'). */
    private var extra: Map<String, String> = emptyMap()
    private var settingFromCapture = false

    private val captureLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val d = res.data
        if (res.resultCode == RESULT_OK && d != null) applyCapture(d)
    }
    private lateinit var prefer265: CheckBox
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private lateinit var logView: TextView
    private lateinit var btnAnalyze: Button
    private lateinit var btnDownload: Button
    private lateinit var btnStop: Button
    private lateinit var btnPlay: Button
    private lateinit var btnPlayLink: Button
    private lateinit var btnOpen: Button
    private lateinit var btnPaste: Button

    private val stop = AtomicBoolean(false)

    @Volatile
    private var busy = false

    @Volatile
    private var result: File? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        scroll = findViewById(R.id.scroll)
        urlBox = findViewById(R.id.urlBox)
        audioBox = findViewById(R.id.audioBox)
        refererBox = findViewById(R.id.refererBox)
        cookieBox = findViewById(R.id.cookieBox)
        uaBox = findViewById(R.id.uaBox)
        connBox = findViewById(R.id.connBox)
        noRange = findViewById(R.id.noRange)
        btnCheck = findViewById(R.id.btnCheck)
        btnCapture = findViewById(R.id.btnCapture)
        prefer265 = findViewById(R.id.prefer265)
        progress = findViewById(R.id.progress)
        status = findViewById(R.id.status)
        logView = findViewById(R.id.logView)
        btnAnalyze = findViewById(R.id.btnAnalyze)
        btnDownload = findViewById(R.id.btnDownload)
        btnStop = findViewById(R.id.btnStop)
        btnPlay = findViewById(R.id.btnPlay)
        btnPlayLink = findViewById(R.id.btnPlayLink)
        btnOpen = findViewById(R.id.btnOpen)
        btnPaste = findViewById(R.id.btnPaste)

        findViewById<TextView>(R.id.deviceInfo).text = Device.summary()
        if (LabLog.text().isEmpty()) Device.report().forEach { LabLog.add(it) }

        btnPaste.setOnClickListener { pasteLink() }
        btnAnalyze.setOnClickListener { startAnalyze() }
        btnDownload.setOnClickListener { startDownload() }
        btnCheck.setOnClickListener { startCheck() }
        btnCapture.setOnClickListener {
            val page = urlBox.text.toString().trim().takeIf { it.startsWith("http") }
            captureLauncher.launch(Intent(this, BrowserActivity::class.java).putExtra("page", page))
        }
        urlBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                // A link typed or pasted by hand has nothing to do with the headers of an earlier capture.
                if (!settingFromCapture) extra = emptyMap()
            }
        })
        btnStop.setOnClickListener {
            stop.set(true)
            LabLog.add("Stop requested...")
        }
        btnPlay.setOnClickListener { result?.let { PlayerActivity.startFile(this, it.absolutePath) } }
        btnPlayLink.setOnClickListener {
            val u = urlBox.text.toString().trim()
            if (u.isEmpty()) toast("Paste a link first.") else PlayerActivity.startUrl(
                this, u, refererBox.text.toString().trim().ifEmpty { null },
                cookieBox.text.toString().trim().ifEmpty { null }, opts().ua
            )
        }
        btnOpen.setOnClickListener { openWith() }
        findViewById<View>(R.id.btnShare).setOnClickListener { shareLog() }
        findViewById<View>(R.id.btnCopy).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Lab log", LabLog.text()))
            toast("Log copied.")
        }
        findViewById<View>(R.id.btnClear).setOnClickListener {
            LabLog.clear()
            logView.text = ""
        }

        handleIntent(intent)
        refreshButtons()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        logView.text = LabLog.text()
        LabLog.sink = { line ->
            runOnUiThread {
                logView.append(line)
                scrollDown()
            }
        }
        scrollDown()
    }

    override fun onStop() {
        LabLog.sink = null
        super.onStop()
    }

    private fun scrollDown() {
        scroll.post { scroll.scrollTo(0, scroll.getChildAt(0).height) }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // ---------------------------------------------------------------- input

    private fun handleIntent(i: Intent?) {
        if (i?.action == Intent.ACTION_SEND) {
            val text = i.getStringExtra(Intent.EXTRA_TEXT) ?: return
            extractUrl(text)?.let {
                urlBox.setText(it)
                toast("Link received.")
            }
        }
    }

    private fun extractUrl(text: String): String? = Regex("https?://\\S+").find(text)?.value?.trimEnd(')', ',', '.', '"')

    private fun pasteLink() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        val url = extractUrl(text)
        if (url == null) toast("No link on the clipboard.") else urlBox.setText(url)
    }

    /** The user agent of this phone's own WebView: what the page used when it handed out the link. */
    private val webUa: String by lazy {
        try {
            WebSettings.getDefaultUserAgent(this)
        } catch (e: Exception) {
            Opts.DEFAULT_UA
        }
    }

    private fun opts() = Opts(
        refererBox.text.toString().trim().ifEmpty { null },
        cookieBox.text.toString().trim().ifEmpty { null },
        uaBox.text.toString().trim().ifEmpty { webUa },
        noRange.isChecked,
        extra
    )

    /** Few connections by default: signed download links often refuse many at once. */
    private fun threads(): Int = connBox.text.toString().trim().toIntOrNull()?.coerceIn(1, 8) ?: 4

    private fun applyCapture(d: Intent) {
        val url = d.getStringExtra("url") ?: return
        val b = d.getBundleExtra("headers")
        val map = HashMap<String, String>()
        b?.keySet()?.forEach { k -> b.getString(k)?.let { map[k] = it } }
        settingFromCapture = true
        urlBox.setText(url)
        settingFromCapture = false
        extra = map
        val ref = map.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
            ?: d.getStringExtra("page") ?: ""
        refererBox.setText(ref)
        uaBox.setText(d.getStringExtra("ua") ?: "")
        cookieBox.setText(d.getStringExtra("cookie") ?: "")
        noRange.isChecked = false
        LabLog.add("Captured from the page: $url")
        LabLog.add("  Referer=" + ref.ifEmpty { "none" } + ", cookies=" + (d.getStringExtra("cookie")?.length ?: 0) + " characters, " +
            map.size + " browser headers: " + map.keys.joinToString(", "))
        toast("Link captured with its headers. Press Download now: the link is fresh.")
    }

    private fun applyOpts(o: Opts) {
        refererBox.setText(o.referer ?: "")
        uaBox.setText(if (o.ua == webUa) "" else o.ua)
        noRange.isChecked = o.noRange
    }

    private fun env(): Env {
        val out = File(getExternalFilesDir(null) ?: filesDir, "lab").apply { mkdirs() }
        val work = File(cacheDir, "lab_work").apply { mkdirs() }
        return Env(work, opts(), prefer265.isChecked, threads(), stop, out) { done, total, text ->
            runOnUiThread { showProgress(done, total, text) }
        }
    }

    // ---------------------------------------------------------------- actions

    private fun startAnalyze() {
        val url = urlBox.text.toString().trim()
        if (url.isEmpty()) return toast("Paste a link first.")
        val e = env()
        run("Analyze") { Pipeline.analyze(url, e) }
    }

    private fun startCheck() {
        val url = urlBox.text.toString().trim()
        if (url.isEmpty()) return toast("Paste a link first.")
        val e = env()
        run("Check access") {
            val found = Pipeline.checkAccess(url, e)
            if (found != null) runOnUiThread { applyOpts(found) }
        }
    }

    private fun startDownload() {
        val url = urlBox.text.toString().trim()
        if (url.isEmpty()) return toast("Paste a link first.")
        val audio = audioBox.text.toString().trim().ifEmpty { null }
        val e = env()
        result = null
        run("Download") {
            val file = Pipeline.download(url, audio, e)
            if (file != null) {
                result = file
                LabLog.add("Saved in: " + file.absolutePath + " (" + file.length() / 1024 + " KB)")
                LabLog.add("Press 'Play result' to test it in the app's player.")
            } else {
                LabLog.add("Nothing was saved.")
            }
        }
    }

    private fun run(name: String, work: () -> Unit) {
        if (busy) return
        busy = true
        stop.set(false)
        refreshButtons()
        Thread {
            LabLog.add("=== $name ===")
            try {
                work()
            } catch (e: LabError) {
                LabLog.add("STOPPED: " + e.message)
            } catch (e: HttpError) {
                LabLog.add("HTTP ERROR " + e.code + " for " + e.url)
                if (e.body.isNotEmpty()) LabLog.add("  the server said: " + e.body)
                e.headers.take(25).forEach { LabLog.add("  header: $it") }
                LabLog.add(hint(e.code))
            } catch (e: Throwable) {
                LabLog.add("FAILED: " + e.javaClass.simpleName + ": " + e.message)
                e.stackTrace.take(4).forEach { LabLog.add("    at $it") }
            } finally {
                busy = false
                runOnUiThread {
                    showProgress(0, 0, "")
                    refreshButtons()
                }
            }
        }.start()
    }

    private fun hint(code: Int): String = when (code) {
        401, 403 -> "The server refused. It may need a custom header that only the page's own player sends (for example x-mb-token), the page address (Referer), or cookies; or the link expired. Use 'Capture link from a page' and pick the real GET request of the manifest."
        404, 410 -> "The file is gone or the link expired. Get a fresh link."
        429 -> "429 can be real rate limiting, but some sites also send it for a link that has expired. Check the link age above; if it is old, capture a fresh link and try again right away."
        else -> "The server answered with an error."
    }

    private fun showProgress(done: Int, total: Int, text: String) {
        if (text.isEmpty()) {
            progress.visibility = View.GONE
            status.visibility = View.GONE
            return
        }
        progress.visibility = View.VISIBLE
        status.visibility = View.VISIBLE
        status.text = text
        if (total > 0) {
            progress.isIndeterminate = false
            progress.max = total
            progress.progress = done.coerceIn(0, total)
        } else {
            progress.isIndeterminate = true
        }
    }

    private fun refreshButtons() {
        val idle = !busy
        btnAnalyze.isEnabled = idle
        btnDownload.isEnabled = idle
        btnPaste.isEnabled = idle
        btnStop.isEnabled = busy
        btnPlay.isEnabled = idle && result != null
        btnOpen.isEnabled = idle && result != null
        btnPlayLink.isEnabled = idle
        btnCheck.isEnabled = idle
    }

    // ---------------------------------------------------------------- results

    private fun openWith() {
        val f = result ?: return
        try {
            val uri = FileProvider.getUriForFile(this, packageName + ".files", f)
            val i = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, if (f.extension == "webm") "video/webm" else "video/mp4")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(i, "Open with"))
        } catch (e: Exception) {
            toast("No app can open it.")
        }
    }

    private fun shareLog() {
        val text = LabLog.text()
        val send = if (text.length > 60000) text.substring(text.length - 60000) else text
        val i = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, send)
        startActivity(Intent.createChooser(i, "Share log"))
    }
}
