package com.skullcane.lab

import android.os.SystemClock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** What a run needs: where to put files, how to talk to the server, and how to report progress. */
class Env(
    /** Working folder: downloads and the merge happen here (fast internal storage). */
    val dir: File,
    val opts: Opts,
    val prefer265: Boolean,
    val threads: Int,
    val stop: AtomicBoolean,
    /** Where the finished file is delivered. */
    val out: File = dir,
    val progress: (Int, Int, String) -> Unit
)

/**
 * The two jobs of the Lab: [analyze] explains what a link is, [download] fetches it and joins
 * video with sound, logging every step so a failure shows exactly where it happened.
 */
object Pipeline {

    private const val BIG_FILE = 6L * 1024 * 1024
    private const val FILE_CHUNK = 4L * 1024 * 1024

    // ---------------------------------------------------------------- shared steps

    private fun kb(n: Long): String = if (n >= 1024 * 1024) String.format(Locale.US, "%.1f MB", n / 1048576.0) else "${n / 1024} KB"

    private fun span(seconds: Long): String {
        val s = seconds.coerceAtLeast(0)
        return when {
            s >= 3600 -> "${s / 3600} h ${(s % 3600) / 60} min"
            s >= 60 -> "${s / 60} min ${s % 60} s"
            else -> "$s s"
        }
    }

    /**
     * Signed links usually carry the time they were made (t=1797389306) or when they end (expires=...).
     * Shows how old that is by this phone's clock: stale links are a common reason for 429 and 403.
     */
    private fun linkAge(url: String) {
        val query = try { java.net.URI(url).rawQuery } catch (e: Exception) { null } ?: return
        val names = setOf("t", "ts", "time", "timestamp", "expires", "expire", "exp", "e", "validto", "st")
        for (pair in query.split('&')) {
            val key = pair.substringBefore('=').lowercase()
            if (key !in names) continue
            val v = pair.substringAfter('=', "").toLongOrNull() ?: continue
            val ms = when (v) {
                in 1_000_000_000L..4_000_000_000L -> v * 1000
                in 1_000_000_000_000L..4_000_000_000_000L -> v
                else -> continue
            }
            val diff = (System.currentTimeMillis() - ms) / 1000
            LabLog.add("Link time stamp ($key=$v): " + if (diff >= 0) span(diff) + " ago" else "in " + span(-diff))
            if (diff > 300) {
                LabLog.add("  This signed link is older than 5 minutes. Many sites accept such links for a few minutes only, and then answer 429 or 403. Capture a fresh link and use it right away.")
            }
            return
        }
    }

    /** Asks the server for the start of the link and logs everything it says. */
    private fun probe(url: String, env: Env): Head {
        LabLog.add("GET $url")
        linkAge(url)
        val o = env.opts
        LabLog.add(
            "Sending: user agent=" + o.ua.take(70) + (if (o.ua.length > 70) "..." else "") +
                ", Referer=" + (o.referer ?: "none") +
                ", Cookie=" + (o.cookie?.let { "${it.length} characters" } ?: "none") +
                ", Range=" + (if (o.noRange) "never" else "yes") +
                (if (o.extra.isNotEmpty()) ", " + o.extra.size + " copied browser headers (" + o.extra.keys.joinToString(",") + ")" else "")
        )
        val head = Net.readHead(url, env.opts, 256 * 1024, env.stop)
        if (head.finalUrl != url) LabLog.add("Redirected to: ${head.finalUrl}")
        val size = head.totalSize
        LabLog.add(
            "HTTP ${head.code}  type=${head.contentType ?: "?"}  size=${if (size > 0) kb(size) else "unknown"}" +
                "  ranges=${if (head.rangeOk) "yes" else "no"}"
        )
        head.disposition?.let { LabLog.add("Content-Disposition: $it") }
        head.server?.let { LabLog.add("Server: $it") }
        LabLog.add("First bytes: " + Sniffer.hex(head.bytes, 24))
        val kind = Sniffer.classify(head.bytes)
        LabLog.add("This link is really: $kind")
        return head
    }

    private fun explainNotVideo(kind: Sniffer.Kind, head: Head) {
        when (kind) {
            Sniffer.Kind.HTML, Sniffer.Kind.JSON, Sniffer.Kind.TEXT -> {
                LabLog.add("The server answered with text, not video. It says: " + Sniffer.excerpt(head.bytes))
                LabLog.add("Likely causes: the link expired, or it needs the page address (Referer) and cookies from the page that gave it to you. Fill those in above and try again.")
            }
            Sniffer.Kind.HLS -> LabLog.add("This is an HLS playlist (.m3u8). The Lab only tests DASH (.mpd) and direct H.265 files; use Skullcane for HLS.")
            Sniffer.Kind.TS -> LabLog.add("This is an MPEG-TS stream, not DASH.")
            Sniffer.Kind.WEBM -> LabLog.add("This is a WebM file (VP8/VP9/AV1), not H.265.")
            else -> LabLog.add("Cannot tell what this is. The first bytes are above.")
        }
    }

    private fun loadManifest(head: Head, env: Env): Manifest {
        val text = Net.readText(head.finalUrl, env.opts)
        LabLog.add("Manifest: ${text.length} characters")
        val m = Mpd.parse(text, head.finalUrl, env.opts)
        describe(m, env)
        return m
    }

    private fun describe(m: Manifest, env: Env) {
        LabLog.add("Manifest: " + (if (m.live) "LIVE" else "on-demand") + ", " + m.periods + " period(s), " +
            (if (m.seconds > 0) "%.0f s".format(Locale.US, m.seconds) else "length unknown"))
        if (m.tracks.isEmpty()) LabLog.add("The manifest lists no video or audio tracks.")
        for (t in m.tracks) LabLog.add("  " + t.label())
        val hevc = m.tracks.count { it.kind == 0 && it.isHevc }
        val avc = m.tracks.count { it.kind == 0 && !it.isHevc }
        LabLog.add("Video tracks: $hevc H.265, $avc other")
        val v = Mpd.pickVideo(m.tracks, env.prefer265)
        if (v != null) {
            LabLog.add("Would download video: id=${v.id} ${v.codecs} ${v.width}x${v.height}")
            val a = Mpd.pickAudio(m.tracks, v)
            LabLog.add("Would download audio: " + if (a != null) "id=${a.id} ${a.codecs}" else "none listed (the video may carry its own sound)")
            if (env.prefer265 && !v.isHevc) LabLog.add("Note: this manifest has no H.265 track; the best other one is used.")
        }
    }

    private fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    // ---------------------------------------------------------------- access check

    private class Variant(val name: String, val opts: Opts, val range: Boolean)

    private fun originOf(url: String): String? = try {
        val u = java.net.URL(url)
        u.protocol + "://" + u.host
    } catch (e: Exception) {
        null
    }

    private fun uaName(o: Opts, base: Opts): String = when (o.ua) {
        base.ua -> "your user agent"
        Opts.CHROME_DESKTOP -> "desktop Chrome"
        Opts.EXOPLAYER -> "ExoPlayer"
        else -> "custom user agent"
    }

    /**
     * Asks for the link in several different ways and reports which one the server accepts.
     * Waits between tries on purpose: hammering a server that is already saying "slow down" makes it worse.
     * Returns the settings that worked, or null.
     */
    fun checkAccess(url: String, env: Env): Opts? {
        linkAge(url)
        val base = env.opts
        val own = originOf(url)?.let { "$it/" }
        val variants = ArrayList<Variant>()
        variants.add(Variant("exactly as typed", base, true))
        variants.add(Variant("as typed, without a Range header", Opts(base.referer, base.cookie, base.ua, true, base.extra), false))
        if (own != null) variants.add(Variant("Referer = the link's own site", Opts(own, base.cookie, base.ua), true))
        variants.add(Variant("desktop Chrome, no Referer", Opts(null, base.cookie, Opts.CHROME_DESKTOP), true))
        variants.add(Variant("ExoPlayer user agent, no Referer", Opts(null, base.cookie, Opts.EXOPLAYER), true))
        if (own != null) variants.add(Variant("desktop Chrome + own-site Referer, no Range", Opts(own, base.cookie, Opts.CHROME_DESKTOP, true), false))

        LabLog.add("Testing ${variants.size} ways of asking, 3 seconds apart (a quick burst would look like abuse).")
        var rateLimited = 0
        for ((i, v) in variants.withIndex()) {
            if (env.stop.get()) throw LabError("Stopped.")
            if (i > 0) Net.pause(3.0, env.stop)
            val desc = "[${i + 1}/${variants.size}] ${v.name} (referer=${v.opts.referer ?: "none"}, ${uaName(v.opts, base)}, range=${if (v.range) "yes" else "no"})"
            try {
                val c = Net.open(url, v.opts, if (v.range) "bytes=0-1023" else null)
                try {
                    val buf = ByteArray(1024)
                    val n = c.inputStream.use { it.read(buf).coerceAtLeast(0) }
                    val bytes = buf.copyOf(n)
                    val kind = Sniffer.classify(bytes)
                    LabLog.add("  $desc -> HTTP ${c.responseCode}, ${c.contentType ?: "?"}, looks like $kind")
                    val isVideo = kind == Sniffer.Kind.MP4 || kind == Sniffer.Kind.MPD || kind == Sniffer.Kind.WEBM ||
                        kind == Sniffer.Kind.TS || kind == Sniffer.Kind.HLS
                    if (isVideo) {
                        LabLog.add("WORKS. Settings applied above: Referer=${v.opts.referer ?: "none"}, ${uaName(v.opts, base)}" +
                            (if (!v.range) ", no Range (single connection)" else ""))
                        return v.opts
                    }
                } finally {
                    c.disconnect()
                }
            } catch (e: HttpError) {
                if (e.code == 429) rateLimited++
                LabLog.add("  $desc -> HTTP ${e.code}" + (e.retryAfter?.let { " (Retry-After $it s)" } ?: ""))
            }
        }
        if (rateLimited == variants.size) {
            LabLog.add("Every variant got 429 Too Many Requests. So it is not about headers: the server is limiting this phone (IP) or this signed link right now.")
            LabLog.add("Close the video page in Skullcane (it may still be streaming this link), stop any other download of it, wait 5-10 minutes, then press Analyze once.")
        } else {
            LabLog.add("None of the variants returned video. The link may be expired or tied to the page's cookies: fill Referer and Cookie from the page and try again.")
        }
        return null
    }

    // ---------------------------------------------------------------- analyze

    fun analyze(url: String, env: Env) {
        val head = probe(url, env)
        when (val kind = Sniffer.classify(head.bytes)) {
            Sniffer.Kind.MPD -> {
                val m = loadManifest(head, env)
                // Touch the pieces of the chosen tracks, so layout problems show up now.
                val v = Mpd.pickVideo(m.tracks, env.prefer265)
                if (v != null) {
                    val b = v.built
                    LabLog.add("Video parts: ${b.parts.size}" + (if (b.init != null) " + init" else "") + ", first: " + (b.init?.url ?: b.parts.firstOrNull()?.url ?: "none"))
                    val first = b.init ?: b.parts.firstOrNull()
                    if (first != null) {
                        val h = Net.readHead(first.url, env.opts, 64 * 1024, env.stop)
                        LabLog.add("First video part: HTTP ${h.code}, ${Sniffer.classify(h.bytes)}")
                        if (Sniffer.classify(h.bytes) == Sniffer.Kind.MP4) Sniffer.describeMp4(h.bytes).forEach { LabLog.add("  $it") }
                    }
                }
            }
            Sniffer.Kind.MP4 -> {
                Sniffer.describeMp4(head.bytes).forEach { LabLog.add(it) }
                if (head.rangeOk) LabLog.add("The server supports partial downloads: the Lab will use ${env.threads} connections.")
            }
            else -> explainNotVideo(kind, head)
        }
    }

    // ---------------------------------------------------------------- download

    /** Returns the finished file (video with sound where possible), or null when nothing was saved. */
    fun download(url: String, audioUrl: String?, env: Env): File? {
        val head = probe(url, env)
        return when (val kind = Sniffer.classify(head.bytes)) {
            Sniffer.Kind.MPD -> downloadDash(head, audioUrl, env)
            Sniffer.Kind.MP4 -> downloadFile(head, audioUrl, env)
            else -> {
                explainNotVideo(kind, head)
                null
            }
        }
    }

    private fun extOf(t: Track): String =
        if (t.isWebm) (if (t.kind == 0) "webm" else "weba") else (if (t.kind == 0) "mp4" else "m4a")

    private fun downloadTrack(t: Track, file: File, env: Env, label: String): Long {
        val b = t.built
        LabLog.add("$label: ${t.label()}")
        return Fetcher.downloadParts(b.init, b.parts, file, env.opts, env.threads, label, env.stop, env.progress)
    }

    // ---------------------------------------------------------------- video + sound at the same time

    /**
     * Collects the progress of the video and the sound, which now download side by side, into one
     * bar and one line of text: "Downloading: Video 42% - Audio 80%".
     */
    private class Dual(val env: Env, val both: Boolean, val audioShare: Double) {
        private val frac = doubleArrayOf(0.0, 0.0)
        private val known = booleanArrayOf(true, true)
        private val text = arrayOf("Video 0%", "Audio 0%")

        @Synchronized
        fun report(slot: Int, done: Int, total: Int, raw: String) {
            val name = if (slot == 0) "Video" else "Audio"
            if (total > 0) {
                val f = (done.toDouble() / total).coerceIn(0.0, 1.0)
                frac[slot] = f
                known[slot] = true
                text[slot] = name + " " + (f * 100).toInt() + "%"
            } else {
                known[slot] = false
                text[slot] = raw
            }
            val line = "Downloading: " + if (both) text[0] + "  -  " + text[1] else text[0]
            val allKnown = known[0] && (!both || known[1])
            if (!allKnown) {
                env.progress(-1, -1, line)
                return
            }
            val bar = if (both) frac[0] * (1 - audioShare) + frac[1] * audioShare else frac[0]
            env.progress((bar * 1000).toInt(), 1000, line)
        }
    }

    /**
     * Runs the video download and (when there is one) the sound download at the same time.
     * The connections the user chose are shared between the two, so the server still sees the same
     * number of connections as before. If one fails, the other is stopped and the real error is raised.
     * Returns whatever [audio] returned.
     */
    private fun together(env: Env, audioShare: Double, video: (Env) -> Unit, audio: ((Env) -> File?)?): File? {
        val local = AtomicBoolean(false)
        val both = audio != null
        val dual = Dual(env, both, audioShare)
        val audioThreads = if (both) maxOf(1, env.threads / 3) else 0
        val videoThreads = maxOf(1, env.threads - audioThreads)
        fun sub(slot: Int, n: Int) = Env(env.dir, env.opts, env.prefer265, n, local, env.out) { d, t, x -> dual.report(slot, d, t, x) }

        if (both) LabLog.add("Downloading video and sound at the same time ($videoThreads + $audioThreads connections).")
        env.progress(0, 1000, "Downloading: Video 0%" + if (both) "  -  Audio 0%" else "")
        val failure = AtomicReference<Throwable?>(null)
        val audioFile = AtomicReference<File?>(null)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val vFut = pool.submit(Runnable {
                try {
                    video(sub(0, videoThreads))
                } catch (e: Throwable) {
                    failure.compareAndSet(null, e)
                    local.set(true)
                }
            })
            val aFut = audio?.let { job ->
                pool.submit(Runnable {
                    try {
                        audioFile.set(job(sub(1, audioThreads)))
                    } catch (e: Throwable) {
                        failure.compareAndSet(null, e)
                        local.set(true)
                    }
                })
            }
            while (!vFut.isDone || (aFut != null && !aFut.isDone)) {
                if (env.stop.get()) local.set(true)
                Thread.sleep(150)
            }
        } finally {
            local.set(true)
            pool.shutdownNow()
        }
        failure.get()?.let { throw it }
        if (env.stop.get()) throw LabError("Stopped.")
        return audioFile.get()
    }

    private fun trackJob(t: Track, file: File): (Env) -> File? = { e ->
        downloadTrack(t, file, e, "Audio")
        file
    }

    private fun linkJob(url: String, id: String): (Env) -> File? = { e -> downloadAudioLink(url, e, id) }

    /** "Merging 42% - about 12 s left", from how far the copy has come and how long it took so far. */
    private fun mergeProgress(env: Env, label: String, done: Long, total: Long, t0: Long) {
        val pct = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
        val elapsed = SystemClock.elapsedRealtime() - t0
        val left = if (done > 0 && elapsed >= 1000 && pct < 100) elapsed * (total - done) / done / 1000 else -1L
        env.progress(pct, 100, "$label $pct%" + if (left >= 0) " - about " + span(left.coerceAtLeast(1)) + " left" else "")
    }

    private fun downloadDash(head: Head, audioUrl: String?, env: Env): File? {
        val m = loadManifest(head, env)
        if (m.live) throw LabError("This is a live stream; it cannot be saved.")
        val v = Mpd.pickVideo(m.tracks, env.prefer265) ?: throw LabError("The manifest has no video track.")
        if (v.drm) throw LabError("The chosen video track is encrypted (DRM): it cannot be saved or played outside its own player.")
        val a = Mpd.pickAudio(m.tracks, v)
        val id = stamp()

        val vf = File(env.dir, "${id}_video.${extOf(v)}")
        val aTrack = if (a != null && !a.drm) a else null
        if (a != null && a.drm) LabLog.add("The audio track is encrypted (DRM): continuing without it.")
        val linkAudio = a == null && !audioUrl.isNullOrBlank()

        val audioJob: ((Env) -> File?)? = when {
            aTrack != null -> trackJob(aTrack, File(env.dir, "${id}_audio.${extOf(aTrack)}"))
            linkAudio -> linkJob(audioUrl!!, id)
            else -> null
        }
        val share = if (aTrack != null && v.bandwidth > 0 && aTrack.bandwidth > 0)
            aTrack.bandwidth.toDouble() / (v.bandwidth + aTrack.bandwidth) else 0.15

        val got = together(env, share, { e -> downloadTrack(v, vf, e, "Video") }, audioJob)

        val (hasV, hasA) = MediaTools.inspect(vf, "Video file")
        if (!hasV) LabLog.add("Android finds no video in the downloaded video file. See the notes above.")

        var af: File? = null
        if (got != null) {
            MediaTools.inspect(got, "Audio file")
            if (linkAudio && hasA) {
                LabLog.add("The video already carries its own sound, so the separate audio link is not used.")
                got.delete()
            } else {
                af = got
            }
        } else if (!hasA && aTrack == null && !linkAudio) {
            LabLog.add("No separate audio in the manifest and none in the video: the result will have no sound.")
        }
        return finish(vf, af, env, id)
    }

    private fun downloadFile(head: Head, audioUrl: String?, env: Env): File? {
        val id = stamp()
        val vf = File(env.dir, "${id}_video.mp4")
        val total = head.totalSize
        val audioJob: ((Env) -> File?)? = if (!audioUrl.isNullOrBlank()) linkJob(audioUrl, id) else null

        val got = together(env, 0.15, { e ->
            if (head.rangeOk && total > BIG_FILE) {
                val parts = ArrayList<Part>()
                var off = 0L
                while (off < total) {
                    val len = minOf(FILE_CHUNK, total - off)
                    parts.add(Part(head.finalUrl, longArrayOf(off, len)))
                    off += len
                }
                Fetcher.downloadParts(null, parts, vf, e.opts, e.threads, "Video", e.stop, e.progress)
            } else {
                Fetcher.streamTo(head.finalUrl, vf, e.opts, "Video", e.stop, e.progress)
            }
            Unit
        }, audioJob)

        val (hasV, hasA) = MediaTools.inspect(vf, "Video file")
        if (!hasV) LabLog.add("Android finds no video in this file.")

        var af: File? = null
        if (got != null) {
            MediaTools.inspect(got, "Audio file")
            if (hasA) {
                LabLog.add("This file already has sound, so the separate audio link is not used.")
                got.delete()
            } else {
                af = got
            }
        } else if (!hasA && audioUrl.isNullOrBlank()) {
            LabLog.add("This file has NO sound. Paste the audio link in 'Audio link' and run Download again.")
        }
        return finish(vf, af, env, id)
    }

    private fun downloadAudioLink(audioUrl: String, env: Env, id: String): File? {
        LabLog.add("--- audio link ---")
        val h = probe(audioUrl, env)
        val kind = Sniffer.classify(h.bytes)
        if (kind != Sniffer.Kind.MP4 && kind != Sniffer.Kind.WEBM) {
            explainNotVideo(kind, h)
            return null
        }
        val af = File(env.dir, "${id}_audio.m4a")
        val total = h.totalSize
        if (h.rangeOk && total > BIG_FILE) {
            val parts = ArrayList<Part>()
            var off = 0L
            while (off < total) {
                val len = minOf(FILE_CHUNK, total - off)
                parts.add(Part(h.finalUrl, longArrayOf(off, len)))
                off += len
            }
            Fetcher.downloadParts(null, parts, af, env.opts, env.threads, "Audio", env.stop, env.progress)
        } else {
            Fetcher.streamTo(h.finalUrl, af, env.opts, "Audio", env.stop, env.progress)
        }
        MediaTools.inspect(af, "Audio file")
        return af
    }

    /**
     * Moves the result from the fast working folder to the folder the user can reach, with progress.
     * [keepAll] also moves the separate video and sound files (used when something went wrong, so nothing is lost).
     */
    private fun deliver(env: Env, id: String, result: File, keepAll: Boolean): File {
        if (env.dir.absolutePath == env.out.absolutePath) return result
        val work = env.dir.listFiles { f -> f.name.startsWith(id) }?.toList() ?: emptyList()
        val toCopy = if (keepAll) work else listOf(result)
        val total = toCopy.sumOf { it.length() }.coerceAtLeast(1L)
        val t0 = SystemClock.elapsedRealtime()
        var done = 0L
        var delivered: File = result
        try {
            env.out.mkdirs()
            for (f in toCopy) {
                val dest = File(env.out, f.name)
                f.inputStream().use { input ->
                    dest.outputStream().use { output ->
                        val buf = ByteArray(1024 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            done += n
                            mergeProgress(env, "Saving", done, total, t0)
                        }
                    }
                }
                if (f.absolutePath == result.absolutePath) delivered = dest
            }
        } catch (e: Exception) {
            LabLog.add("Could not copy the result to ${env.out.absolutePath} (${e.javaClass.simpleName}: ${e.message}). It stays in ${result.absolutePath}")
            return result
        }
        work.forEach { it.delete() }
        return delivered
    }

    /** Joins video and sound into one mp4 when there are two files; otherwise keeps the video file. */
    private fun finish(vf: File, af: File?, env: Env, id: String): File? {
        env.progress(0, 100, "Merging 0%")
        if (af == null) {
            LabLog.add("Result: ${vf.name}")
            return deliver(env, id, vf, true)
        }
        LabLog.add("--- merging ---")
        val out = File(env.dir, "${id}_final.mp4")
        val t0 = SystemClock.elapsedRealtime()
        val r = MediaTools.merge(vf, af, out) { done, total -> mergeProgress(env, "Merging", done, total, t0) }
        if (r.ok && out.length() > 0) {
            val (_, hasAudio) = MediaTools.inspect(out, "Final file")
            if (hasAudio) {
                LabLog.add("Result: ${out.name} (video + sound)")
                return deliver(env, id, out, false)
            }
            LabLog.add("The merged file still has no sound track. See the merge notes above.")
            LabLog.add("Result: ${out.name} (video only)")
            return deliver(env, id, out, true)
        }
        LabLog.add("Merge FAILED: ${r.reason}")
        // Keep a clean, playable video-only mp4 and the untouched sound file next to it.
        val clean = File(env.dir, "${id}_video_only.mp4")
        val t1 = SystemClock.elapsedRealtime()
        val r2 = MediaTools.merge(vf, null, clean) { done, total -> mergeProgress(env, "Saving video only", done, total, t1) }
        if (r2.ok && clean.length() > 0) {
            LabLog.add("Saved a playable video-only mp4: ${clean.name}. The sound is still in ${af.name} (${af.length() / 1024} KB).")
            return deliver(env, id, clean, true)
        }
        LabLog.add("Kept the separate files: ${vf.name} and ${af.name}")
        return deliver(env, id, vf, true)
    }
}
