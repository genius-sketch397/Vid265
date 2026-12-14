package com.example.vid265

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.UUID

class MainActivity : Activity() {
    private lateinit var url: EditText
    private lateinit var referer: EditText
    private lateinit var userAgent: EditText
    private lateinit var filename: EditText
    private lateinit var status: TextView
    private lateinit var inspectButton: Button
    private lateinit var downloadButton: Button
    private lateinit var cancelButton: Button
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Vid265 — DASH / H.265"
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(22, 24, 22, 24)
        }
        val scroll = ScrollView(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(content)
        root.addView(scroll, ViewGroup.LayoutParams(-1, 0).also { it.height = 0 })
        setContentView(root)

        content.addView(TextView(this).apply {
            text = "Vid265"
            textSize = 28f
        })
        content.addView(TextView(this).apply {
            text = "A focused downloader for supported DASH streams with H.265 / HEVC video."
            textSize = 14f
            setPadding(0, 4, 0, 18)
        })
        url = field(content, "DASH manifest URL (.mpd)")
        referer = field(content, "Referer (optional)")
        userAgent = field(content, "User-Agent (optional)")
        filename = field(content, "Save as", "video.mp4")
        inspectButton = button(content, "Check DASH / H.265") { inspect() }
        downloadButton = button(content, "Download H.265 video") { startDownload() }
        cancelButton = button(content, "Cancel download") {
            HlsState.cancel = true
            status.text = "Cancelling…"
        }
        cancelButton.isEnabled = false
        status = TextView(this).apply {
            text = "Paste a direct .mpd manifest URL to begin."
            textSize = 14f
            setPadding(0, 18, 0, 12)
        }
        content.addView(status)
    }

    private fun field(parent: LinearLayout, hintText: String, value: String = ""): EditText {
        val edit = EditText(this).apply {
            hint = hintText
            setSingleLine(true)
            setText(value)
        }
        parent.addView(edit, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
        return edit
    }

    private fun button(parent: LinearLayout, label: String, action: () -> Unit): Button {
        val b = Button(this).apply { text = label; setOnClickListener { action() } }
        parent.addView(b, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
        return b
    }

    private fun values() = Triple(
        url.text.toString().trim(),
        referer.text.toString().trim().ifBlank { null },
        userAgent.text.toString().trim().ifBlank { null }
    )

    private fun inspect() {
        val (manifest, ref, ua) = values()
        if (manifest.isBlank()) {
            status.text = "Enter a DASH manifest URL first."
            return
        }
        setBusy(true)
        status.text = "Checking the manifest for an H.265/HEVC track…"
        Thread {
            val result = Dash.probe(manifest, ref, ua)
            runOnUiThread {
                setBusy(false)
                if (result == null) {
                    status.text = "Could not read this manifest. Check the URL, network access, and required request headers."
                } else {
                    val heights = result.heights.joinToString { "${it}p" }.ifBlank { "Unspecified resolution" }
                    status.text = when {
                        result.unsupported != null -> result.unsupported
                        result.live -> "H.265/HEVC detected ($heights), but this is a live stream. Vid265 currently supports VOD only."
                        else -> "H.265/HEVC DASH detected. Available heights: $heights. Ready to download."
                    }
                }
            }
        }.start()
    }

    private fun startDownload() {
        val (manifest, ref, ua) = values()
        if (manifest.isBlank()) {
            status.text = "Enter a DASH manifest URL first."
            return
        }
        val safeName = Downloads.sanitize(filename.text.toString().ifBlank { "video.mp4" })
        setBusy(true)
        HlsState.begin(safeName)
        HlsState.phase = "Reading DASH manifest"
        status.text = "Starting H.265 download…"
        pollProgress()
        Thread {
            var saved: File? = null
            var failure: String? = null
            try {
                val text = Hls.clean(Hls.fetchText(manifest, ua, ref))
                if (!Dash.isManifest(text)) throw IllegalArgumentException("The URL did not return a DASH MPD manifest.")
                val info = Dash.probe(manifest, ref, ua)
                    ?: throw IllegalArgumentException("Could not inspect the DASH manifest.")
                if (info.unsupported != null) throw IllegalArgumentException(info.unsupported)
                if (info.live) throw IllegalArgumentException("Live DASH streams are not supported yet.")
                saved = Dash.download(
                    applicationContext, manifest, text, ref, ua, safeName,
                    Int.MAX_VALUE, null, Hls.Session(ua, ref)
                )
                if (HlsState.cancel) throw InterruptedException("Download cancelled.")
            } catch (e: Throwable) {
                failure = e.message ?: e.javaClass.simpleName
            }
            val completedFile = saved
            val error = failure
            runOnUiThread {
                setBusy(false)
                HlsState.finish(error ?: "Download complete")
                if (completedFile != null) {
                    val exported = Downloads.exportCopy(this, completedFile)
                    status.text = "Saved: ${completedFile.name}\n" +
                        if (exported) "Copied to Downloads/Vid265." else "File is in the app's Downloads folder."
                    Toast.makeText(this, "H.265 download finished", Toast.LENGTH_LONG).show()
                } else {
                    status.text = error ?: "Download failed."
                }
            }
        }.start()
    }

    private fun pollProgress() {
        handler.postDelayed(object : Runnable {
            override fun run() {
                if (!busy) return
                val total = HlsState.total
                val done = HlsState.done
                status.text = if (total > 0) {
                    "${HlsState.phase}: $done / $total segments"
                } else {
                    HlsState.phase.ifBlank { "Downloading…" }
                }
                handler.postDelayed(this, 800)
            }
        }, 800)
    }

    private fun setBusy(value: Boolean) {
        busy = value
        inspectButton.isEnabled = !value
        downloadButton.isEnabled = !value
        cancelButton.isEnabled = value
    }
}
