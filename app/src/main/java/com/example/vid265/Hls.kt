package com.example.vid265

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.webkit.CookieManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Progress of the current stream download, readable from any screen. */
object HlsState {
    @Volatile var active = false
    @Volatile var name = ""
    @Volatile var phase = ""
    @Volatile var done = 0
    @Volatile var bytes = 0L
    @Volatile var total = 0
    @Volatile var cancel = false
    @Volatile var lastBeat = 0L
    @Volatile var lastMessage = ""
    @Volatile var note = ""
    @Volatile var failedUrl: String? = null
    @Volatile var failedReferer: String? = null
    @Volatile var failedUa: String? = null

    fun begin(n: String) {
        name = n
        phase = "Starting"
        done = 0
        bytes = 0L
        total = 0
        cancel = false
        lastMessage = ""
        note = ""
        failedUrl = null
        lastBeat = System.currentTimeMillis()
        active = true
    }

    fun beat() {
        lastBeat = System.currentTimeMillis()
    }

    fun finish(message: String) {
        lastMessage = message
        active = false
    }
}

/**
 * Saves HLS (.m3u8) streams: picks a quality, downloads the segments in parallel, decrypts AES-128
 * streams, merges separate audio tracks and rewraps the result as a single .mp4 where possible.
 * Live streams and DRM-protected streams (SAMPLE-AES, FairPlay, Widevine) are refused.
 */
object Hls {

    class Unsupported(message: String, val canRetryElsewhere: Boolean = true) : Exception(message)

    class HttpException(val code: Int) : IOException("HTTP $code")

    /** What a quick look at a playlist tells us; shown in the list of detected videos. */
    class StreamInfo(
        val master: Boolean,
        val heights: List<Int>,
        val live: Boolean,
        val unsupported: String?,
        val durationSec: Double,
        val children: List<String>
    )

    private class Variant(
        val url: String,
        val bandwidth: Long,
        val height: Int,
        val audioGroup: String?,
        val hasAudioCodec: Boolean?
    )
    private class Rendition(val url: String, val isDefault: Boolean)
    private class Master(val variants: List<Variant>, val audio: Map<String, List<Rendition>>, val children: List<String>)
    internal class KeyInfo(val uri: String, val iv: ByteArray?)
    internal class Seg(val url: String, val range: LongArray?, val key: KeyInfo?, val seq: Long)
    internal class Media(
        val segs: List<Seg>,
        val initUrl: String?,
        val initRange: LongArray?,
        val ended: Boolean,
        val duration: Double,
        val raw: Boolean = false
    )

    internal class Session(val ua: String?, val referer: String?) {
        val keys = ConcurrentHashMap<String, ByteArray>()
    }

    private const val MAX_PLAYLIST = 8 * 1024 * 1024
    private const val THREADS = 6
    private const val WINDOW = 12
    private const val CHECKPOINT_EVERY = 10

    /** A file name nobody is using, counting unfinished ".part" files of earlier downloads too. */
    internal fun freshName(dir: File, desired: String): String {
        var name = Downloads.uniqueName(dir, desired)
        val dot = desired.lastIndexOf('.')
        val base = if (dot > 0) desired.substring(0, dot) else desired
        val ext = if (dot > 0) desired.substring(dot) else ""
        var i = 1
        while (File(dir, "$name.part").exists()) {
            name = Downloads.uniqueName(dir, "$base (${i++})$ext")
        }
        return name
    }

    // ---------------------------------------------------------------- probing

    /** Reads a playlist and reports what it is. Returns null if it cannot be read or is not HLS. */
    fun probe(playlistUrl: String, referer: String?, ua: String?): StreamInfo? {
        return try {
            val text = clean(fetchText(playlistUrl, ua, referer))
            if (!text.startsWith("#EXTM3U")) return null
            if (text.contains("#EXT-X-STREAM-INF")) {
                val m = parseMaster(text, playlistUrl)
                val heights = m.variants.map { it.height }.filter { it > 0 }.distinct().sortedDescending()
                StreamInfo(true, heights, false, null, 0.0, m.children)
            } else {
                var unsupported: String? = null
                try {
                    parseMedia(text, playlistUrl)
                } catch (e: Unsupported) {
                    unsupported = e.message
                }
                val live = !text.contains("#EXT-X-ENDLIST") && !text.contains("#EXT-X-PLAYLIST-TYPE:VOD")
                var dur = 0.0
                for (l in text.lines()) {
                    if (l.startsWith("#EXTINF:")) {
                        dur += l.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                    }
                }
                StreamInfo(false, emptyList(), live, unsupported, dur, emptyList())
            }
        } catch (e: Exception) {
            null
        }
    }

    // ---------------------------------------------------------------- download

    fun download(
        ctx: Context,
        playlistUrl: String,
        referer: String?,
        ua: String?,
        baseName: String,
        maxHeight: Int = Int.MAX_VALUE,
        resumeId: String? = null,
        onProgress: (Int, Int) -> Unit
    ): File {
        try {
            val result = downloadInner(ctx, playlistUrl, referer, ua, baseName, maxHeight, resumeId, onProgress)
            if (resumeId != null) HlsResume.delete(ctx, resumeId)
            return result
        } catch (e: HttpException) {
            if (e.code == 401 || e.code == 403 || e.code == 410) {
                throw Unsupported(
                    "The site refused access (HTTP ${e.code}). The link may have expired: " +
                        "reload the page, play the video and try again."
                )
            }
            throw e
        }
    }

    private fun downloadInner(
        ctx: Context,
        playlistUrl: String,
        referer: String?,
        ua: String?,
        baseName: String,
        maxHeight: Int,
        resumeId: String?,
        onProgress: (Int, Int) -> Unit
    ): File {
        val session = Session(ua, referer)
        var url = playlistUrl
        HlsState.phase = "Reading playlist"
        HlsState.beat()
        var text = clean(fetchText(url, ua, referer))
        if (!text.startsWith("#EXTM3U")) {
            if (Dash.isManifest(text)) {
                return Dash.download(ctx, url, text, referer, ua, baseName, maxHeight, resumeId, session)
            }
            throw Unsupported("This is not a valid playlist.")
        }

        var audioUrl: String? = null
        if (text.contains("#EXT-X-STREAM-INF")) {
            val master = parseMaster(text, url)
            if (master.variants.isEmpty()) throw Unsupported("No video found in this playlist.")
            val allowed = master.variants.filter { maxHeight == Int.MAX_VALUE || it.height == 0 || it.height <= maxHeight }
            val candidates = if (allowed.isEmpty()) listOf(master.variants.minByOrNull { it.height }!!) else allowed
            val best = candidates.maxWithOrNull(compareBy<Variant>({ it.height }, { it.bandwidth }))!!
            url = best.url
            var renditions = best.audioGroup?.let { master.audio[it] }
            if (renditions.isNullOrEmpty() && best.hasAudioCodec != true) {
                // The video has no audio of its own and names no usable group: use any audio the master offers.
                renditions = master.audio.values.firstOrNull { it.isNotEmpty() }
            }
            audioUrl = (renditions?.firstOrNull { it.isDefault } ?: renditions?.firstOrNull())?.url
            text = clean(fetchText(url, ua, referer))
            if (!text.startsWith("#EXTM3U")) throw Unsupported("This is not a valid playlist.")
        }

        val video = parseMedia(text, url)
        if (!video.ended) throw Unsupported("This is a live stream, which cannot be saved.", false)
        if (video.segs.isEmpty()) throw Unsupported("No video segments found.")

        var audio: Media? = null
        if (audioUrl != null && audioUrl != url) {
            try {
                val a = parseMedia(clean(fetchText(audioUrl, ua, referer)), audioUrl)
                if (a.ended && a.segs.isNotEmpty()) audio = a
            } catch (e: Unsupported) {
                throw e
            } catch (e: IOException) {
                audio = null // the video still downloads without its separate audio
            }
        }

        val dir = Downloads.dir(ctx)
        val fmp4 = video.initUrl != null
        val safeBase = Downloads.sanitize(baseName)
        val totalSegs = video.segs.size + (audio?.segs?.size ?: 0)

        // Continue an earlier attempt when its files are still there and the playlist is unchanged.
        val loaded: HlsResume.State? = resumeId?.let { HlsResume.load(ctx, it) }
        var startVideo = 0
        var startAudio = 0
        var firstName = ""
        if (loaded != null) {
            val vp = File(dir, loaded.firstName + ".part")
            val ap = File(dir, loaded.firstName + ".audio.part")
            val usable = loaded.firstName.isNotEmpty() &&
                loaded.total == totalSegs && loaded.fmp4 == fmp4 &&
                loaded.videoDone in 0..video.segs.size &&
                loaded.audioDone in 0..(audio?.segs?.size ?: 0) &&
                vp.exists() && vp.length() >= loaded.videoBytes &&
                (loaded.audioDone == 0 || (ap.exists() && ap.length() >= loaded.audioBytes))
            if (usable) {
                firstName = loaded.firstName
                startVideo = loaded.videoDone
                startAudio = loaded.audioDone
            } else {
                // The stream changed or the files are gone: start again from the beginning.
                vp.delete()
                ap.delete()
                loaded.videoDone = 0
                loaded.videoBytes = 0L
                loaded.audioDone = 0
                loaded.audioBytes = 0L
            }
        }
        if (firstName.isEmpty()) {
            if (dir.usableSpace < 100L * 1024 * 1024) throw Unsupported("Not enough free storage on the phone.")
            firstName = freshName(dir, safeBase + (if (fmp4) ".mp4" else ".ts"))
        }
        val state: HlsResume.State? = if (resumeId != null) {
            (loaded ?: HlsResume.State(resumeId, playlistUrl, referer, ua, baseName, maxHeight)).also {
                it.firstName = firstName
                it.fmp4 = fmp4
                it.total = totalSegs
                HlsResume.save(ctx, it)
            }
        } else {
            null
        }
        val videoPart = File(dir, "$firstName.part")
        val audioPart = File(dir, "$firstName.audio.part")

        HlsState.total = totalSegs
        HlsState.done = startVideo
        HlsState.phase = if (startVideo + startAudio > 0) "Resuming" else "Downloading"
        if (startVideo + startAudio > 0) {
            HlsState.note = " Resumed after " + (startVideo + startAudio) + " of " + totalSegs + " parts."
        }
        HlsState.beat()

        val pool = Executors.newFixedThreadPool(THREADS)
        try {
            downloadTrack(
                pool, session, video, videoPart, onProgress,
                startVideo, state?.videoBytes ?: 0L
            ) { n, bytes ->
                state?.let {
                    it.videoDone = n
                    it.videoBytes = bytes
                    HlsResume.save(ctx, it)
                }
            }
            if (audio != null) {
                HlsState.done = video.segs.size + startAudio
                downloadTrack(
                    pool, session, audio, audioPart, onProgress,
                    startAudio, state?.audioBytes ?: 0L
                ) { n, bytes ->
                    state?.let {
                        it.audioDone = n
                        it.audioBytes = bytes
                        HlsResume.save(ctx, it)
                    }
                }
            }
        } catch (e: Throwable) {
            // Keep the partial files for a later "Resume" unless the person cancelled or the stream
            // can never be saved (live, protected).
            val hopeless = HlsState.cancel || (e is Unsupported && !e.canRetryElsewhere)
            if (state == null || hopeless) {
                videoPart.delete()
                audioPart.delete()
                if (resumeId != null) HlsResume.delete(ctx, resumeId)
            }
            throw e
        } finally {
            pool.shutdownNow()
        }

        HlsState.phase = "Finishing"
        HlsState.beat()
        val joined = File(dir, firstName)
        videoPart.renameTo(joined)

        if (audio != null) {
            val mp4 = File(dir, Downloads.uniqueName(dir, "$safeBase.mp4"))
            if (mux(listOf(joined, audioPart), mp4, requireAudioFromLast = true, expectedSec = video.duration) &&
                looksComplete(mp4, joined)
            ) {
                joined.delete()
                audioPart.delete()
                return mp4
            }
            mp4.delete()
            // Could not merge (often an audio codec Android's mp4 writer does not support): keep both.
            val keepAudio = File(dir, Downloads.uniqueName(dir, "$safeBase (audio).ts"))
            audioPart.renameTo(keepAudio)
            HlsState.note = " The sound is in a separate file (" + keepAudio.name +
                ") because it could not be merged. 1DM+ can usually merge these."
            return joined
        }
        var srcAudio = false
        if (!fmp4) {
            HlsState.phase = "Converting to mp4"
            HlsState.beat()
            srcAudio = tsHasAudio(joined)
            val mp4 = File(dir, Downloads.uniqueName(dir, "$safeBase.mp4"))
            // Only accept the mp4 if it kept the sound the .ts really contains.
            if (mux(listOf(joined), mp4, expectedSec = video.duration) &&
                looksComplete(mp4, joined) &&
                (!srcAudio || hasAudio(mp4))
            ) {
                joined.delete()
                return mp4
            }
            mp4.delete()
            HlsState.note = " Kept as .ts: converting to mp4 did not finish correctly on this phone, " +
                "so the original download was not touched."

        }
        if (!srcAudio && !hasAudio(joined)) noAudioNote()
        return joined
    }

    /**
     * Some phones hand back TS audio as raw ADTS data with many AAC frames glued into one sample.
     * That is not valid inside an mp4: strict players (Samsung, most app players) stay silent while
     * VLC copes. Split it into single frames without the ADTS headers, each with its own timestamp.
     * Returns false when the sample is already plain AAC, so the caller writes it unchanged.
     */
    private fun writeAdtsFrames(
        muxer: MediaMuxer,
        track: Int,
        buf: ByteBuffer,
        size: Int,
        info: MediaCodec.BufferInfo,
        rate: Int
    ): Boolean {
        if (size < 8 || !buf.hasArray()) return false
        val d = buf.array()
        val base = buf.arrayOffset()
        fun u(i: Int) = d[base + i].toInt() and 0xff
        if (u(0) != 0xff || (u(1) and 0xf0) != 0xf0) return false
        val startUs = info.presentationTimeUs
        var p = 0
        var k = 0
        while (p + 7 <= size) {
            if (u(p) != 0xff || (u(p + 1) and 0xf0) != 0xf0) break
            val header = if ((u(p + 1) and 1) == 1) 7 else 9
            val len = ((u(p + 3) and 3) shl 11) or (u(p + 4) shl 3) or (u(p + 5) shr 5)
            if (len <= header || p + len > size) break
            info.offset = p + header
            info.size = len - header
            info.presentationTimeUs = startUs + k * 1024L * 1000000L / rate
            info.flags = MediaCodec.BUFFER_FLAG_KEY_FRAME
            muxer.writeSampleData(track, buf, info)
            p += len
            k++
        }
        return k > 0
    }

    /** Some TS audio tracks arrive without codec config; mp4 players need it, so build an AAC-LC one. */
    private fun ensureAacConfig(f: MediaFormat) {
        if (f.containsKey("csd-0")) return
        val rates = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
        val rate = if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) f.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
        val ch = if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
        val idx = rates.indexOf(rate)
        if (idx < 0) return
        val b0 = (2 shl 3) or (idx shr 1)
        val b1 = ((idx and 1) shl 7) or (ch shl 3)
        f.setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(b0.toByte(), b1.toByte())))
    }

    /** Reads the transport stream's own program table to see whether it carries an audio stream. */
    private fun tsHasAudio(file: File): Boolean {
        val buf = ByteArray(188 * 6000)
        var n = 0
        try {
            file.inputStream().use { s ->
                while (n < buf.size) {
                    val r = s.read(buf, n, buf.size - n)
                    if (r < 0) break
                    n += r
                }
            }
        } catch (e: IOException) {
            return false
        }
        fun u(i: Int) = buf[i].toInt() and 0xff
        var start = 0
        while (start < 188 && start + 376 < n && !(u(start) == 0x47 && u(start + 188) == 0x47)) start++
        val audioTypes = setOf(0x03, 0x04, 0x0F, 0x11, 0x81, 0x87)
        var pmtPid = -1
        var p = start
        while (p + 188 <= n) {
            if (u(p) == 0x47 && (u(p + 1) and 0x40) != 0) {
                val pid = ((u(p + 1) and 0x1f) shl 8) or u(p + 2)
                val afc = (u(p + 3) shr 4) and 3
                var off = p + 4
                if ((afc and 2) != 0) off += 1 + u(off)
                if ((afc and 1) != 0 && off + 12 < p + 188) {
                    off += 1 + u(off) // pointer field
                    if (off + 12 < p + 188) {
                        val secLen = ((u(off + 1) and 0x0f) shl 8) or u(off + 2)
                        val end = minOf(off + 3 + secLen - 4, p + 188)
                        if (pid == 0 && pmtPid < 0) {
                            var q = off + 8
                            while (q + 4 <= end) {
                                val prog = (u(q) shl 8) or u(q + 1)
                                if (prog != 0) {
                                    pmtPid = ((u(q + 2) and 0x1f) shl 8) or u(q + 3)
                                    break
                                }
                                q += 4
                            }
                        } else if (pmtPid >= 0 && pid == pmtPid) {
                            val infoLen = ((u(off + 10) and 0x0f) shl 8) or u(off + 11)
                            var q = off + 12 + infoLen
                            while (q + 5 <= end) {
                                if (u(q) in audioTypes) return true
                                q += 5 + (((u(q + 3) and 0x0f) shl 8) or u(q + 4))
                            }
                            return false
                        }
                    }
                }
            }
            p += 188
        }
        return false
    }

    /** The mp4 must be a believable size next to what it was made from, or the original is kept. */
    internal fun looksComplete(mp4: File, source: File): Boolean = mp4.length() >= source.length() * 6 / 10

    internal fun noAudioNote() {
        HlsState.note = " No sound was found in this stream. The sound may be in a separate playlist " +
            "that was not detected: reload the page, and pick the stream shown with a quality tag, " +
            "or long-press it to send it to 1DM+."
    }

    internal fun hasAudio(file: File): Boolean {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(file.absolutePath)
            (0 until ex.trackCount).any { (ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/") }
        } catch (e: Exception) {
            true // cannot tell: do not raise a false alarm
        } finally {
            ex.release()
        }
    }

    /**
     * Downloads one playlist's segments in parallel but writes them in order.
     * [startSeg] / [startBytes] continue an earlier attempt: the file is cut back to the last point
     * that was recorded, and the segments before it are skipped. [checkpoint] is told (segments done,
     * file size) every few segments, after the data has been flushed to disk.
     */
    internal fun downloadTrack(
        pool: java.util.concurrent.ExecutorService,
        session: Session,
        media: Media,
        dest: File,
        onProgress: (Int, Int) -> Unit,
        startSeg: Int = 0,
        startBytes: Long = 0L,
        checkpoint: ((Int, Long) -> Unit)? = null
    ) {
        val resuming = startSeg > 0
        if (resuming) {
            java.io.RandomAccessFile(dest, "rw").use { it.setLength(startBytes) }
        }
        java.io.FileOutputStream(dest, resuming).buffered(256 * 1024).use { out ->
            if (!resuming && media.initUrl != null) {
                val b = fetchRange(media.initUrl, media.initRange, session.ua, session.referer)
                out.write(b)
                HlsState.bytes += b.size
            }
            val fmp4 = media.initUrl != null || media.raw
            val window = ArrayDeque<Future<ByteArray>>()
            var written = startSeg
            fun drain() {
                val f = window.removeFirst()
                val bytes = try {
                    f.get()
                } catch (e: ExecutionException) {
                    throw (e.cause ?: e)
                }
                out.write(bytes)
                written++
                HlsState.bytes += bytes.size
                HlsState.done = HlsState.done + 1
                HlsState.phase = "Downloading (" + (HlsState.bytes / (1024 * 1024)) + " MB)"
                HlsState.beat()
                onProgress(HlsState.done, HlsState.total)
                if (checkpoint != null && written % CHECKPOINT_EVERY == 0) {
                    out.flush()
                    checkpoint(written, dest.length())
                }
            }
            for ((i, seg) in media.segs.withIndex()) {
                if (i < startSeg) continue
                if (HlsState.cancel) throw Unsupported("Cancelled.", false)
                window.addLast(pool.submit(Callable { fetchSegment(session, seg, fmp4) }))
                if (window.size >= WINDOW) drain()
            }
            while (window.isNotEmpty()) {
                if (HlsState.cancel) throw Unsupported("Cancelled.", false)
                drain()
            }
            out.flush()
            checkpoint?.invoke(written, dest.length())
        }
    }

    private fun fetchSegment(session: Session, seg: Seg, fmp4: Boolean): ByteArray {
        var data = fetchWithRetry(seg.url, seg.range, session.ua, session.referer)
        val key = seg.key
        if (key != null) {
            val keyBytes = session.keys.getOrPut(key.uri) {
                fetchWithRetry(key.uri, null, session.ua, session.referer)
            }
            if (keyBytes.size != 16) throw Unsupported("This stream uses an unsupported kind of protection.", false)
            val iv = key.iv ?: ByteArray(16).also {
                var s = seg.seq
                for (i in 15 downTo 8) {
                    it[i] = (s and 0xff).toByte()
                    s = s shr 8
                }
            }
            data = decrypt(data, keyBytes, iv)
        }
        return if (fmp4) data else stripFakeHeader(data)
    }

    private fun decrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val spec = SecretKeySpec(key, "AES")
        val ivSpec = IvParameterSpec(iv)
        return try {
            val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
            c.init(Cipher.DECRYPT_MODE, spec, ivSpec)
            c.doFinal(data)
        } catch (e: GeneralSecurityException) {
            // Some servers pad badly: decrypt the whole blocks and keep what comes out.
            val c = Cipher.getInstance("AES/CBC/NoPadding")
            c.init(Cipher.DECRYPT_MODE, spec, ivSpec)
            c.doFinal(data, 0, data.size - data.size % 16)
        }
    }

    /**
     * Some sites put a fake image header in front of every .ts segment. A real transport stream
     * has a 0x47 byte every 188 bytes, so skip to the first spot where that holds.
     */
    private fun stripFakeHeader(b: ByteArray): ByteArray {
        if (b.size < 400 || b[0] == 0x47.toByte()) return b
        val limit = b.size - 377
        var i = 1
        while (i < limit) {
            if (b[i] == 0x47.toByte() && b[i + 188] == 0x47.toByte() && b[i + 376] == 0x47.toByte()) {
                return b.copyOfRange(i, b.size)
            }
            i++
        }
        return b
    }

    // ---------------------------------------------------------------- parsing

    internal fun clean(text: String): String = text.removePrefix("\uFEFF").trim()

    private fun attrs(line: String): Map<String, String> {
        val map = HashMap<String, String>()
        val rest = line.substringAfter(':', "")
        for (m in Regex("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)").findAll(rest)) {
            map[m.groupValues[1]] = m.groupValues[2].trim().removeSurrounding("\"")
        }
        return map
    }

    private fun parseMaster(text: String, base: String): Master {
        val lines = text.lines().map { it.trim() }
        val variants = ArrayList<Variant>()
        val audio = HashMap<String, ArrayList<Rendition>>()
        val children = ArrayList<String>()
        for (i in lines.indices) {
            val l = lines[i]
            if (l.startsWith("#EXT-X-STREAM-INF:")) {
                val a = attrs(l)
                var j = i + 1
                while (j < lines.size && (lines[j].isEmpty() || lines[j].startsWith("#"))) j++
                if (j >= lines.size) continue
                val height = a["RESOLUTION"]?.substringAfter('x', "")?.toIntOrNull() ?: 0
                val bw = a["AVERAGE-BANDWIDTH"]?.toLongOrNull() ?: a["BANDWIDTH"]?.toLongOrNull() ?: 0L
                val url = resolve(base, lines[j])
                val codecs = a["CODECS"]?.lowercase()
                val audioCodec = codecs?.let { c ->
                    listOf("mp4a", "ac-3", "ec-3", "opus", "mp3", "flac").any { c.contains(it) }
                }
                variants.add(Variant(url, bw, height, a["AUDIO"], audioCodec))
                children.add(url)
            } else if (l.startsWith("#EXT-X-MEDIA:")) {
                val a = attrs(l)
                val uri = a["URI"] ?: continue
                val url = resolve(base, uri)
                children.add(url)
                if (a["TYPE"] == "AUDIO") {
                    val group = a["GROUP-ID"] ?: continue
                    audio.getOrPut(group) { ArrayList() }.add(Rendition(url, a["DEFAULT"] == "YES"))
                }
            }
        }
        return Master(variants, audio, children)
    }

    private fun parseMedia(text: String, base: String): Media {
        var seq = 0L
        var key: KeyInfo? = null
        var initUrl: String? = null
        var initRange: LongArray? = null
        var pendingLen = -1L
        var pendingOff = -1L
        var ended = false
        var vod = false
        var duration = 0.0
        val lastEnd = HashMap<String, Long>()
        val segs = ArrayList<Seg>()

        for (raw in text.lines()) {
            val l = raw.trim()
            if (l.isEmpty()) continue
            if (l.startsWith("#")) {
                when {
                    l.startsWith("#EXT-X-MEDIA-SEQUENCE:") ->
                        seq = l.substringAfter(':').trim().toLongOrNull() ?: 0L
                    l.startsWith("#EXT-X-PLAYLIST-TYPE:") -> vod = l.endsWith("VOD")
                    l.startsWith("#EXT-X-ENDLIST") -> ended = true
                    l.startsWith("#EXTINF:") ->
                        duration += l.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                    l.startsWith("#EXT-X-KEY:") -> key = parseKey(l, base)
                    l.startsWith("#EXT-X-MAP:") -> {
                        val a = attrs(l)
                        val uri = a["URI"]
                        if (uri != null && initUrl == null) {
                            initUrl = resolve(base, uri)
                            val br = a["BYTERANGE"]
                            if (br != null) {
                                val len = br.substringBefore('@').toLongOrNull()
                                val off = br.substringAfter('@', "0").toLongOrNull()
                                if (len != null && off != null) initRange = longArrayOf(off, len)
                            }
                        }
                    }
                    l.startsWith("#EXT-X-BYTERANGE:") -> {
                        val v = l.substringAfter(':').trim()
                        pendingLen = v.substringBefore('@').toLongOrNull() ?: -1L
                        pendingOff = if (v.contains('@')) v.substringAfter('@').toLongOrNull() ?: -1L else -1L
                    }
                }
            } else {
                val url = resolve(base, l)
                var range: LongArray? = null
                if (pendingLen >= 0) {
                    val start = if (pendingOff >= 0) pendingOff else (lastEnd[url] ?: 0L)
                    range = longArrayOf(start, pendingLen)
                    lastEnd[url] = start + pendingLen
                }
                pendingLen = -1L
                pendingOff = -1L
                segs.add(Seg(url, range, key, seq + segs.size))
            }
        }
        return Media(segs, initUrl, initRange, ended || vod, duration)
    }

    private fun parseKey(line: String, base: String): KeyInfo? {
        val a = attrs(line)
        val method = a["METHOD"] ?: "NONE"
        if (method == "NONE") return null
        val format = a["KEYFORMAT"] ?: "identity"
        if (method != "AES-128" || format != "identity") {
            throw Unsupported("This stream uses DRM protection, so it cannot be saved.", false)
        }
        val uri = a["URI"] ?: throw Unsupported("This stream's key is missing.")
        var iv: ByteArray? = null
        val ivText = a["IV"]
        if (ivText != null) {
            val hex = ivText.removePrefix("0x").removePrefix("0X").padStart(32, '0')
            if (hex.length == 32 && hex.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
                iv = ByteArray(16) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            }
        }
        return KeyInfo(resolve(base, uri), iv)
    }

    // ---------------------------------------------------------------- network

    internal fun open(startUrl: String, ua: String?, referer: String?, range: String?): HttpURLConnection {
        var current = startUrl
        var redirects = 0
        val origin = originOf(referer)
        while (true) {
            val c = URL(current).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 20000
            c.readTimeout = 30000
            c.setRequestProperty("User-Agent", ua ?: "Mozilla/5.0")
            c.setRequestProperty("Accept", "*/*")
            c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            if (!referer.isNullOrBlank()) c.setRequestProperty("Referer", referer)
            if (origin != null) c.setRequestProperty("Origin", origin)
            if (range != null) c.setRequestProperty("Range", range)
            CookieManager.getInstance().getCookie(current)?.let { c.setRequestProperty("Cookie", it) }
            val code = c.responseCode
            if (code in 300..399 && redirects < 8) {
                val loc = c.getHeaderField("Location")
                c.disconnect()
                if (loc.isNullOrBlank()) throw IOException("redirect without a location")
                current = URL(URL(current), loc).toString()
                redirects++
                continue
            }
            if (code !in 200..299) {
                c.disconnect()
                throw HttpException(code)
            }
            return c
        }
    }

    private fun originOf(referer: String?): String? {
        if (referer.isNullOrBlank()) return null
        return try {
            val u = URL(referer)
            val port = if (u.port > 0 && u.port != u.defaultPort) ":" + u.port else ""
            u.protocol + "://" + u.host + port
        } catch (e: Exception) {
            null
        }
    }

    private fun fetchBytes(url: String, ua: String?, referer: String?): ByteArray {
        val c = open(url, ua, referer, null)
        try {
            val out = ByteArrayOutputStream()
            c.inputStream.use { it.copyTo(out, 65536) }
            return out.toByteArray()
        } finally {
            c.disconnect()
        }
    }

    /** range = [start, length]. Works whether or not the server honours the Range header. */
    private fun fetchRange(url: String, range: LongArray?, ua: String?, referer: String?): ByteArray {
        if (range == null) return fetchBytes(url, ua, referer)
        val start = range[0]
        val len = range[1]
        val c = open(url, ua, referer, "bytes=" + start + "-" + (start + len - 1))
        try {
            val partial = c.responseCode == 206
            val out = ByteArrayOutputStream()
            c.inputStream.use { it.copyTo(out, 65536) }
            val all = out.toByteArray()
            if (partial) return all
            val from = start.toInt().coerceAtMost(all.size)
            val to = (start + len).toInt().coerceAtMost(all.size)
            return all.copyOfRange(from, to)
        } finally {
            c.disconnect()
        }
    }

    private fun fetchWithRetry(url: String, range: LongArray?, ua: String?, referer: String?): ByteArray {
        var lastError: IOException? = null
        for (attempt in 1..4) {
            if (HlsState.cancel) throw Unsupported("Cancelled.", false)
            try {
                return fetchRange(url, range, ua, referer)
            } catch (e: HttpException) {
                // 4xx answers will not change by asking again (except "slow down" ones).
                if (e.code in 400..499 && e.code != 408 && e.code != 429) throw e
                lastError = e
            } catch (e: IOException) {
                lastError = e
            }
            Thread.sleep(600L * attempt)
        }
        throw lastError ?: IOException("download failed")
    }

    internal fun fetchText(url: String, ua: String?, referer: String?): String {
        val bytes = fetchBytes(url, ua, referer)
        if (bytes.size > MAX_PLAYLIST) throw IOException("playlist too large")
        return String(bytes, Charsets.UTF_8)
    }

    private fun resolve(base: String, ref: String): String = URL(URL(base), ref).toString()

    // ---------------------------------------------------------------- muxing

    /**
     * Rewraps the downloaded file(s) as .mp4 without re-encoding. The first file supplies video
     * (and its own audio); any further files supply audio only. Returns false if it cannot.
     */
    internal fun mux(
        inputs: List<File>,
        output: File,
        requireAudioFromLast: Boolean = false,
        expectedSec: Double = 0.0
    ): Boolean {
        val extractors = ArrayList<MediaExtractor>()
        val maps = ArrayList<HashMap<Int, Int>>()
        val aacRates = HashMap<Int, Int>() // muxer track id -> sample rate, for AAC tracks
        var mux: MediaMuxer? = null
        var started = false
        return try {
            val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            mux = muxer
            for ((n, file) in inputs.withIndex()) {
                val ex = MediaExtractor()
                extractors.add(ex)
                ex.setDataSource(file.absolutePath)
                val map = HashMap<Int, Int>()
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime == "audio/mp4a-latm") ensureAacConfig(f)
                    val wanted = if (n == 0) {
                        mime.startsWith("video/") || mime.startsWith("audio/")
                    } else {
                        mime.startsWith("audio/")
                    }
                    if (wanted) {
                        val id = muxer.addTrack(f)
                        map[i] = id
                        if (mime == "audio/mp4a-latm") {
                            aacRates[id] = if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            } else {
                                44100
                            }
                        }
                        ex.selectTrack(i)
                    }
                }
                maps.add(map)
            }
            if (requireAudioFromLast && (maps.size < 2 || maps.last().isEmpty())) {
                false
            } else if (maps.all { it.isEmpty() }) {
                false
            } else {
                muxer.start()
                started = true
                // Transport streams start their clock at an arbitrary time (often ~10 s). Start every
                // track at zero, otherwise strict players can delay or mute the audio.
                var base = Long.MAX_VALUE
                for (i in extractors.indices) {
                    if (maps[i].isEmpty()) continue
                    val t = extractors[i].sampleTime
                    if (t in 0 until base) base = t
                }
                if (base == Long.MAX_VALUE) base = 0L
                var maxPts = 0L
                val buf = ByteBuffer.allocate(8 * 1024 * 1024)
                val info = MediaCodec.BufferInfo()
                while (true) {
                    // Write whichever input has the earliest sample, so audio and video interleave.
                    var pick = -1
                    var bestTime = Long.MAX_VALUE
                    for (i in extractors.indices) {
                        if (maps[i].isEmpty()) continue
                        val t = extractors[i].sampleTime
                        if (t >= 0 && t < bestTime) {
                            bestTime = t
                            pick = i
                        }
                    }
                    if (pick < 0) break
                    val ex = extractors[pick]
                    buf.clear()
                    val n = ex.readSampleData(buf, 0)
                    if (n < 0) {
                        ex.advance()
                        continue
                    }
                    info.offset = 0
                    info.size = n
                    info.presentationTimeUs = (ex.sampleTime - base).coerceAtLeast(0L)
                    if (info.presentationTimeUs > maxPts) maxPts = info.presentationTimeUs
                    info.flags = if ((ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else {
                        0
                    }
                    val track = maps[pick][ex.sampleTrackIndex]
                    if (track != null) {
                        val rate = aacRates[track]
                        if (rate == null || !writeAdtsFrames(muxer, track, buf, n, info, rate)) {
                            muxer.writeSampleData(track, buf, info)
                        }
                    }
                    ex.advance()
                }
                // If the reader gave up halfway, the file is only the start of the video: say so.
                expectedSec <= 0.0 || maxPts >= expectedSec * 1_000_000.0 * 0.85
            }
        } catch (e: Exception) {
            false
        } finally {
            try {
                if (started) mux?.stop()
            } catch (e: Exception) {
            }
            try {
                mux?.release()
            } catch (e: Exception) {
            }
            for (ex in extractors) {
                try {
                    ex.release()
                } catch (e: Exception) {
                }
            }
        }
    }
}
