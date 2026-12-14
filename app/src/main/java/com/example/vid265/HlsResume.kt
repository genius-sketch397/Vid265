package com.example.vid265

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Remembers how far a stream download got, so it can continue after a network drop, a failure or
 * the app being closed. The downloaded bytes stay in the ".part" files; this file records how many
 * segments of each track are safely written and how many bytes they take up.
 */
object HlsResume {

    class State(
        val id: String,
        val playlistUrl: String,
        val referer: String?,
        val ua: String?,
        val name: String,
        val maxHeight: Int
    ) {
        var firstName: String = ""
        var fmp4: Boolean = false
        var total: Int = 0
        var videoDone: Int = 0
        var videoBytes: Long = 0L
        var audioDone: Int = 0
        var audioBytes: Long = 0L
        var updated: Long = System.currentTimeMillis()

        val done: Int get() = videoDone + audioDone
    }

    private const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

    private fun folder(ctx: Context): File = File(ctx.filesDir, "hls_resume").also { it.mkdirs() }

    private fun file(ctx: Context, id: String) = File(folder(ctx), "$id.json")

    @Synchronized
    fun save(ctx: Context, s: State) {
        s.updated = System.currentTimeMillis()
        val o = JSONObject()
            .put("id", s.id)
            .put("url", s.playlistUrl)
            .put("referer", s.referer ?: JSONObject.NULL)
            .put("ua", s.ua ?: JSONObject.NULL)
            .put("name", s.name)
            .put("maxHeight", s.maxHeight)
            .put("firstName", s.firstName)
            .put("fmp4", s.fmp4)
            .put("total", s.total)
            .put("videoDone", s.videoDone)
            .put("videoBytes", s.videoBytes)
            .put("audioDone", s.audioDone)
            .put("audioBytes", s.audioBytes)
            .put("updated", s.updated)
        // Write to a temp file first so a crash cannot leave a half-written record.
        val target = file(ctx, s.id)
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(o.toString())
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
        }
    }

    @Synchronized
    fun load(ctx: Context, id: String): State? = read(file(ctx, id))

    private fun read(f: File): State? {
        return try {
            if (!f.exists()) return null
            val o = JSONObject(f.readText())
            State(
                id = o.getString("id"),
                playlistUrl = o.getString("url"),
                referer = if (o.isNull("referer")) null else o.getString("referer"),
                ua = if (o.isNull("ua")) null else o.getString("ua"),
                name = o.getString("name"),
                maxHeight = o.optInt("maxHeight", Int.MAX_VALUE)
            ).also {
                it.firstName = o.optString("firstName", "")
                it.fmp4 = o.optBoolean("fmp4", false)
                it.total = o.optInt("total", 0)
                it.videoDone = o.optInt("videoDone", 0)
                it.videoBytes = o.optLong("videoBytes", 0L)
                it.audioDone = o.optInt("audioDone", 0)
                it.audioBytes = o.optLong("audioBytes", 0L)
                it.updated = o.optLong("updated", 0L)
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Downloads that can still be continued, newest first. Records whose files are gone are cleaned up. */
    @Synchronized
    fun list(ctx: Context): List<State> {
        val dir = Downloads.dir(ctx)
        val out = ArrayList<State>()
        val files = folder(ctx).listFiles() ?: return out
        for (f in files) {
            if (!f.name.endsWith(".json")) {
                if (f.name.endsWith(".tmp")) f.delete()
                continue
            }
            val s = read(f)
            val stale = s == null ||
                s.firstName.isEmpty() ||
                !File(dir, s.firstName + ".part").exists() ||
                System.currentTimeMillis() - s.updated > MAX_AGE_MS
            if (stale) {
                if (s != null) removeParts(ctx, s)
                f.delete()
            } else {
                out.add(s!!)
            }
        }
        return out.sortedByDescending { it.updated }
    }

    @Synchronized
    fun delete(ctx: Context, id: String) {
        file(ctx, id).delete()
    }

    /** Forgets the download and removes its partial files. */
    @Synchronized
    fun discard(ctx: Context, s: State) {
        removeParts(ctx, s)
        file(ctx, s.id).delete()
    }

    private fun removeParts(ctx: Context, s: State) {
        if (s.firstName.isEmpty()) return
        val dir = Downloads.dir(ctx)
        File(dir, s.firstName + ".part").delete()
        File(dir, s.firstName + ".audio.part").delete()
    }
}
