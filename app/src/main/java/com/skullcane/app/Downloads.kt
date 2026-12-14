package com.skullcane.app

import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.webkit.MimeTypeMap
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.WebView
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

object Downloads {
    private const val FOLDER = "Skullcane"

    private class Pending(
        val url: String,
        val userAgent: String?,
        val mime: String?,
        val referer: String?,
        val name: String
    )

    private val pending = ConcurrentHashMap<Long, Pending>()

    // ---- One download at a time: later ones wait in a queue and start by themselves. ----
    private class Job(val label: String, val begin: () -> Unit)

    private val lock = Any()
    private val waiting = java.util.ArrayDeque<Job>()
    private var current: Job? = null

    /** Name of the file the Download Manager is writing right now (hidden from the list). */
    @Volatile var activeFileName: String? = null
    @Volatile private var activeDmId = -1L
    @Volatile private var httpMode = false
    @Volatile private var httpDone = 0L
    @Volatile private var httpTotal = 0L
    @Volatile private var cancelled = false

    class Progress(val name: String, val done: Long, val total: Long, val waitingNetwork: Boolean)

    /** Starts the job now if nothing is running, otherwise puts it at the back of the queue. */
    fun submit(ctx: Context, label: String, begin: () -> Unit) {
        val job = Job(label, begin)
        var ahead = -1
        synchronized(lock) {
            if (current == null) current = job else {
                waiting.addLast(job)
                ahead = waiting.size
            }
        }
        if (ahead < 0) run(job) else toast(ctx, ctx.getString(R.string.dl_queued, label, ahead))
    }

    private fun run(job: Job) {
        cancelled = false
        try {
            job.begin()
        } catch (e: Exception) {
            jobFinished()
        }
    }

    /** Must be called exactly once when the running job ends (done, failed or cancelled). */
    fun jobFinished() {
        activeFileName = null
        activeDmId = -1L
        httpMode = false
        val next = synchronized(lock) {
            current = waiting.pollFirst()
            current
        }
        if (next != null) run(next)
    }

    fun waitingLabels(): List<String> = synchronized(lock) { waiting.map { it.label } }

    fun clearQueue() {
        synchronized(lock) { waiting.clear() }
    }

    /** Progress of the file download that is running now (null when it is a stream or nothing runs). */
    fun progress(ctx: Context): Progress? {
        val name = activeFileName ?: return null
        if (httpMode) return Progress(name, httpDone, httpTotal, false)
        val id = activeDmId
        if (id < 0) return null
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        dm.query(DownloadManager.Query().setFilterById(id))?.use { c ->
            if (c.moveToFirst()) {
                val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                val waitingNet = status == DownloadManager.STATUS_PENDING || status == DownloadManager.STATUS_PAUSED
                return Progress(name, done, total, waitingNet && done == 0L)
            }
        }
        return Progress(name, 0L, -1L, true)
    }

    /** Stops the running file download (streams are cancelled through HlsState). */
    fun cancelCurrent(ctx: Context) {
        if (HlsState.active) {
            HlsState.cancel = true
            return
        }
        if (httpMode) {
            cancelled = true
            return
        }
        val id = activeDmId
        if (id >= 0) {
            pending.remove(id)
            val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.remove(id)
            activeFileName?.let { File(dir(ctx), it).delete() }
            jobFinished()
        }
    }

    /** Set by the in-app browser while it is on screen, so a failure can offer "open in browser". */
    @Volatile
    var failureListener: ((String, String?, String, String?) -> Unit)? = null

    private fun toast(ctx: Context, msg: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun describe(reason: Int): String = when {
        reason in 100..599 -> "HTTP $reason"
        reason == 1001 -> "file error"
        reason == 1002 -> "unhandled response"
        reason == 1004 -> "bad data from server"
        reason == 1005 -> "too many redirects"
        reason == 1006 -> "not enough space"
        reason == 1008 -> "cannot resume"
        else -> "error $reason"
    }

    /** Called when Android's Download Manager finishes. If it failed, try once inside the app. */
    fun onDownloadComplete(ctx: Context, id: Long) {
        val p = pending.remove(id) ?: return
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        var status = -1
        var reason = 0
        dm.query(DownloadManager.Query().setFilterById(id))?.use { c ->
            if (c.moveToFirst()) {
                status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                reason = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
            }
        }
        if (status == DownloadManager.STATUS_SUCCESSFUL) {
            toast(ctx, "Download finished: " + p.name)
            jobFinished()
            return
        }
        toast(ctx, "Download Manager failed (" + describe(reason) + "). Trying again inside the app...")
        dm.remove(id)
        File(dir(ctx), p.name).delete()
        httpMode = true
        httpDone = 0L
        httpTotal = 0L
        activeDmId = -1L
        Thread {
            try {
                httpDownload(ctx, p)
            } finally {
                jobFinished()
            }
        }.start()
    }

    /** Second attempt: the app downloads the file itself with the page's cookies and referer. */
    private fun httpDownload(ctx: Context, p: Pending) {
        var part: File? = null
        var conn: HttpURLConnection? = null
        try {
            var currentUrl = p.url
            var redirects = 0
            while (true) {
                val c = URL(currentUrl).openConnection() as HttpURLConnection
                conn = c
                c.instanceFollowRedirects = false
                c.connectTimeout = 20000
                c.readTimeout = 30000
                c.setRequestProperty("User-Agent", p.userAgent ?: "Mozilla/5.0")
                c.setRequestProperty("Accept", "*/*")
                c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                if (!p.referer.isNullOrBlank()) c.setRequestProperty("Referer", p.referer)
                CookieManager.getInstance().getCookie(currentUrl)?.let { c.setRequestProperty("Cookie", it) }
                val code = c.responseCode
                if (code in 300..399 && redirects < 8) {
                    val loc = c.getHeaderField("Location")
                    c.disconnect()
                    if (loc.isNullOrBlank()) throw IOException("redirect without a location")
                    currentUrl = URL(URL(currentUrl), loc).toString()
                    redirects++
                    continue
                }
                if (code !in 200..299) throw IOException("HTTP $code")
                val dir = dir(ctx)
                val finalName = uniqueName(dir, p.name)
                val tmp = File(dir, "$finalName.part")
                part = tmp
                httpTotal = c.contentLengthLong
                val buf = ByteArray(65536)
                c.inputStream.use { input ->
                    tmp.outputStream().use { out ->
                        while (true) {
                            if (cancelled) throw IOException("cancelled")
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            httpDone += n
                        }
                    }
                }
                tmp.renameTo(File(dir, finalName))
                toast(ctx, "Download finished: $finalName")
                return
            }
        } catch (e: Exception) {
            part?.delete()
            if (cancelled) return
            val msg = "The site refused the download (" + (e.message ?: "unknown error") + ")."
            val listener = failureListener
            if (listener != null) {
                Handler(Looper.getMainLooper()).post { listener(msg, p.referer, p.url, p.userAgent) }
            } else {
                toast(ctx, msg)
            }
        } finally {
            conn?.disconnect()
        }
    }

    /** Downloads live inside the app's own storage (no permission needed). */
    fun dir(ctx: Context): File {
        val d = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(ctx.filesDir, "downloads")
        d.mkdirs()
        return d
    }

    fun uniqueName(dir: File, name: String): String {
        if (!File(dir, name).exists()) return name
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (File(dir, base + " (" + i + ")" + ext).exists()) i++
        return base + " (" + i + ")" + ext
    }

    /** Keeps the original extension when the user typed a new name without one. */
    fun withExtension(name: String, original: String): String {
        val ext = original.substringAfterLast('.', "")
        if (ext.isEmpty() || ext.length > 5) return name
        return if (name.lowercase().endsWith("." + ext.lowercase())) name else "$name.$ext"
    }

    /** Renames a downloaded file. Returns the new file, or null if it failed. */
    fun rename(file: File, newName: String): File? {
        val clean = sanitize(newName)
        val target = File(file.parentFile, withExtension(clean, file.name))
        if (target.name == file.name) return file
        if (target.exists()) return null
        return if (file.renameTo(target)) target else null
    }

    fun mimeOf(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
    }

    fun sanitize(name: String): String {
        val cleaned = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().trimStart('.')
        return if (cleaned.isEmpty()) "video.mp4" else cleaned
    }

    /** Normal http/https download handled by Android's DownloadManager (shows a notification). */
    fun enqueue(
        ctx: Context,
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mime: String?,
        referer: String?,
        customName: String? = null
    ) {
        try {
            val guessed = sanitize(URLUtil.guessFileName(url, contentDisposition, mime))
            val base = if (customName.isNullOrBlank()) guessed else withExtension(sanitize(customName), guessed)
            val app = ctx.applicationContext
            submit(app, base) { startDm(app, url, userAgent, mime, referer, base) }
        } catch (e: Exception) {
            Toast.makeText(ctx, "Download failed: " + (e.message ?: "unknown error"), Toast.LENGTH_LONG).show()
        }
    }

    private fun startDm(ctx: Context, url: String, userAgent: String?, mime: String?, referer: String?, base: String) {
        try {
            val name = uniqueName(dir(ctx), base)
            val req = DownloadManager.Request(Uri.parse(url))
            if (!mime.isNullOrBlank()) req.setMimeType(mime)
            CookieManager.getInstance().getCookie(url)?.let { req.addRequestHeader("Cookie", it) }
            if (!userAgent.isNullOrBlank()) req.addRequestHeader("User-Agent", userAgent)
            if (!referer.isNullOrBlank()) req.addRequestHeader("Referer", referer)
            req.setTitle(name)
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            req.setDestinationInExternalFilesDir(ctx, Environment.DIRECTORY_DOWNLOADS, name)
            val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            activeFileName = name
            httpMode = false
            val id = dm.enqueue(req)
            pending[id] = Pending(url, userAgent, mime, referer, name)
            activeDmId = id
            toast(ctx, "Downloading $name (see Downloads in the menu)")
        } catch (e: Exception) {
            toast(ctx, "Download failed: " + (e.message ?: "unknown error"))
            jobFinished()
        }
    }

    /** blob: links cannot be fetched by DownloadManager, so the page reads the blob and hands it over. */
    fun fetchBlob(web: WebView, bridge: DownloadBridge, blobUrl: String, mime: String?, name: String) {
        val token = bridge.newToken()
        val js = "(function(){var x=new XMLHttpRequest();x.open('GET'," + JSONObject.quote(blobUrl) +
            ",true);x.responseType='blob';x.onload=function(){var r=new FileReader();" +
            "r.onloadend=function(){MhBridge.saveBase64(" + JSONObject.quote(token) + "," +
            JSONObject.quote(name) + "," + JSONObject.quote(mime ?: "application/octet-stream") +
            ",String(r.result).split(',')[1]);};r.readAsDataURL(x.response);};x.send();})();"
        web.evaluateJavascript(js, null)
        Toast.makeText(web.context, "Preparing download...", Toast.LENGTH_SHORT).show()
    }

    fun saveBytes(ctx: Context, name: String, mime: String, bytes: ByteArray): Boolean {
        return try {
            val d = dir(ctx)
            File(d, uniqueName(d, sanitize(name))).writeBytes(bytes)
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Copies a file into the phone's public Downloads folder (Android 10 and newer). */
    fun exportCopy(ctx: Context, file: File): Boolean {
        if (Build.VERSION.SDK_INT < 29) return false
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, file.name)
                put(MediaStore.Downloads.MIME_TYPE, mimeOf(file.name))
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri == null) {
                false
            } else {
                ctx.contentResolver.openOutputStream(uri)?.use { out ->
                    file.inputStream().use { it.copyTo(out) }
                }
                true
            }
        } catch (e: Exception) {
            false
        }
    }
}

/**
 * Exposed to web pages as "MhBridge". Every call must carry a one-time token created
 * by the app, so a random website cannot use it to write files.
 */
class DownloadBridge(private val ctx: Context) {
    @Volatile
    private var token: String? = null

    fun newToken(): String {
        val t = UUID.randomUUID().toString()
        token = t
        return t
    }

    @JavascriptInterface
    fun saveBase64(t: String, name: String, mime: String, data: String) {
        if (t != token) return
        token = null
        val bytes = try {
            Base64.decode(data, Base64.DEFAULT)
        } catch (e: Exception) {
            null
        }
        val ok = bytes != null && Downloads.saveBytes(ctx, name, mime, bytes)
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(
                ctx,
                if (ok) "Saved. Open Downloads in the menu." else "Could not save the file",
                Toast.LENGTH_LONG
            ).show()
        }
    }
}
