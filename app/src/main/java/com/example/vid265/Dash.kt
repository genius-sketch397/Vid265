package com.example.vid265

import android.content.Context
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Saves DASH (.mpd) streams. Reads the manifest, picks one video quality and one audio track,
 * downloads their parts with the same engine the HLS saver uses (parallel, resumable), then
 * merges the two into one .mp4 where the phone can.
 *
 * Handles the three common layouts: SegmentTemplate (with or without a SegmentTimeline),
 * SegmentList, and a single file named by BaseURL / SegmentBase (fetched in ranged chunks).
 * Live manifests and DRM-protected streams are refused.
 */
object Dash {

    private const val CHUNK = 2L * 1024 * 1024
    private const val MAX_SEGMENTS = 60000
    private const val MAX_WHOLE_NO_RANGE = 150L * 1024 * 1024
    private const val THREADS = 6

    private const val DRM_MESSAGE = "This stream is protected (DRM) and cannot be saved."

    fun isManifest(text: String): Boolean = text.take(3000).contains("<MPD")

    // ---------------------------------------------------------------- model

    private class Rep(
        val id: String,
        val bandwidth: Long,
        val height: Int,
        val mime: String,
        val codecs: String,
        val kind: Int, // 0 video, 1 audio
        val el: Element,
        val aset: Element,
        val period: Element,
        val base: String,
        val drm: Boolean
    )

    private class Parsed(
        val manifestUrl: String,
        val live: Boolean,
        val durationSec: Double,
        val periods: Int,
        val reps: List<Rep>
    )

    // ---------------------------------------------------------------- probing

    /** Reads a manifest for the browser's list. Returns null if it cannot be read or is not DASH. */
    fun probe(url: String, referer: String?, ua: String?): Hls.StreamInfo? {
        return try {
            val text = Hls.clean(Hls.fetchText(url, ua, referer))
            if (!isManifest(text)) return null
            val p = parse(text, url)
            val videos = p.reps.filter { it.kind == 0 }
            val hevc = videos.filter { isHevc(it.codecs) }
            val heights = hevc.map { it.height }.filter { it > 0 }.distinct().sortedDescending()
            val unsupported = when {
                videos.isEmpty() -> "No video track found in this DASH manifest."
                videos.all { it.drm } -> DRM_MESSAGE
                hevc.isEmpty() -> "This DASH stream has no detected H.265/HEVC video track."
                hevc.all { it.drm } -> DRM_MESSAGE
                else -> null
            }
            Hls.StreamInfo(false, heights, p.live, unsupported, p.durationSec.coerceAtLeast(0.0), emptyList())
        } catch (e: Exception) {
            null
        }
    }

    // ---------------------------------------------------------------- download

    internal fun download(
        ctx: Context,
        manifestUrl: String,
        text: String,
        referer: String?,
        ua: String?,
        baseName: String,
        maxHeight: Int,
        resumeId: String?,
        session: Hls.Session
    ): File {
        HlsState.phase = "Reading manifest"
        HlsState.beat()
        val p = parse(text, manifestUrl)
        if (p.live) throw Hls.Unsupported("This is a live stream, which cannot be saved.", false)
        val video = pickVideo(p.reps, maxHeight) ?: throw Hls.Unsupported("No video found in this stream.")
        if (video.drm) throw Hls.Unsupported(DRM_MESSAGE, false)
        val audioRep = if (hasAudioCodec(video.codecs)) null else pickAudio(p.reps, video)
        if (audioRep != null && audioRep.drm) throw Hls.Unsupported(DRM_MESSAGE, false)

        val vMedia = buildMedia(p, video, session)
        if (vMedia.segs.isEmpty()) throw Hls.Unsupported("No video parts found in this stream.")
        var aMedia: Hls.Media? = null
        var aRep: Rep? = null
        if (audioRep != null) {
            try {
                val m = buildMedia(p, audioRep, session)
                if (m.segs.isNotEmpty()) {
                    aMedia = m
                    aRep = audioRep
                }
            } catch (e: Hls.Unsupported) {
                throw e
            } catch (e: java.io.IOException) {
                aMedia = null // the video still downloads without its separate audio
            }
        }

        val dir = Downloads.dir(ctx)
        val safeBase = Downloads.sanitize(baseName)
        val vExt = if (containerOf(video.mime) == "webm") ".webm" else ".mp4"
        val aExt = if (aRep != null && containerOf(aRep.mime) == "webm") ".webm" else ".m4a"
        val totalSegs = vMedia.segs.size + (aMedia?.segs?.size ?: 0)

        // Continue an earlier attempt when its files are still there and the manifest gives the same parts.
        val loaded: HlsResume.State? = resumeId?.let { HlsResume.load(ctx, it) }
        var startVideo = 0
        var startAudio = 0
        var firstName = ""
        if (loaded != null) {
            val vp = File(dir, loaded.firstName + ".part")
            val ap = File(dir, loaded.firstName + ".audio.part")
            val usable = loaded.firstName.isNotEmpty() &&
                loaded.total == totalSegs &&
                loaded.videoDone in 0..vMedia.segs.size &&
                loaded.audioDone in 0..(aMedia?.segs?.size ?: 0) &&
                vp.exists() && vp.length() >= loaded.videoBytes &&
                (loaded.audioDone == 0 || (ap.exists() && ap.length() >= loaded.audioBytes))
            if (usable) {
                firstName = loaded.firstName
                startVideo = loaded.videoDone
                startAudio = loaded.audioDone
            } else {
                vp.delete()
                ap.delete()
                loaded.videoDone = 0
                loaded.videoBytes = 0L
                loaded.audioDone = 0
                loaded.audioBytes = 0L
            }
        }
        if (firstName.isEmpty()) {
            if (dir.usableSpace < 100L * 1024 * 1024) throw Hls.Unsupported("Not enough free storage on the phone.")
            firstName = Hls.freshName(dir, "$safeBase.video$vExt")
        }
        val state: HlsResume.State? = if (resumeId != null) {
            (loaded ?: HlsResume.State(resumeId, manifestUrl, referer, ua, baseName, maxHeight)).also {
                it.firstName = firstName
                it.fmp4 = true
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
        if (p.periods > 1) {
            HlsState.note = HlsState.note + " This stream has " + p.periods + " periods; only the longest one was saved."
        }
        HlsState.beat()

        val pool = Executors.newFixedThreadPool(THREADS)
        try {
            Hls.downloadTrack(
                pool, session, vMedia, videoPart, { _, _ -> },
                startVideo, state?.videoBytes ?: 0L
            ) { n, bytes ->
                state?.let {
                    it.videoDone = n
                    it.videoBytes = bytes
                    HlsResume.save(ctx, it)
                }
            }
            if (aMedia != null) {
                HlsState.done = vMedia.segs.size + startAudio
                Hls.downloadTrack(
                    pool, session, aMedia, audioPart, { _, _ -> },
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
            // can never be saved.
            val hopeless = HlsState.cancel || (e is Hls.Unsupported && !e.canRetryElsewhere)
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
        val expected = p.durationSec.coerceAtLeast(0.0)

        if (aMedia != null) {
            val mp4 = File(dir, Downloads.uniqueName(dir, "$safeBase.mp4"))
            if (Hls.mux(listOf(joined, audioPart), mp4, requireAudioFromLast = true, expectedSec = expected) &&
                Hls.looksComplete(mp4, joined)
            ) {
                joined.delete()
                audioPart.delete()
                return mp4
            }
            mp4.delete()
            // Could not merge (often a codec Android's mp4 writer does not support): keep both files.
            val keepVideo = File(dir, Downloads.uniqueName(dir, "$safeBase (video)$vExt"))
            val keepAudio = File(dir, Downloads.uniqueName(dir, "$safeBase (audio)$aExt"))
            joined.renameTo(keepVideo)
            audioPart.renameTo(keepAudio)
            HlsState.note = HlsState.note + " The sound is in a separate file (" + keepAudio.name +
                ") because it could not be merged. 1DM+ can usually merge these."
            return keepVideo
        }

        // One file only. For mp4, rewrite it as a normal mp4 (fragmented files seek badly in some players).
        if (vExt == ".mp4") {
            HlsState.phase = "Converting to mp4"
            HlsState.beat()
            val mp4 = File(dir, Downloads.uniqueName(dir, "$safeBase.mp4"))
            val srcAudio = Hls.hasAudio(joined)
            if (Hls.mux(listOf(joined), mp4, expectedSec = expected) &&
                Hls.looksComplete(mp4, joined) &&
                (!srcAudio || Hls.hasAudio(mp4))
            ) {
                joined.delete()
                return mp4
            }
            mp4.delete()
        }
        val finalFile = File(dir, Downloads.uniqueName(dir, safeBase + vExt))
        val result = if (joined.renameTo(finalFile)) finalFile else joined
        if (!Hls.hasAudio(result)) Hls.noAudioNote()
        return result
    }

    // ---------------------------------------------------------------- choosing tracks

    private fun containerOf(mime: String): String = if (mime.contains("webm")) "webm" else "mp4"

    private fun hasAudioCodec(codecs: String): Boolean {
        val c = codecs.lowercase(Locale.ROOT)
        return listOf("mp4a", "opus", "ac-3", "ec-3", "vorbis", "flac").any { c.contains(it) }
    }

    private fun isHevc(codecs: String): Boolean {
        val c = codecs.lowercase(Locale.ROOT)
        return c.contains("hev1") || c.contains("hev") || c.contains("hvc1") || c.contains("hvc")
    }

    private fun codecRank(codecs: String): Int {
        val c = codecs.lowercase(Locale.ROOT)
        return when {
            c.contains("avc") -> 2
            c.contains("hev") || c.contains("hvc") -> 1
            else -> 0
        }
    }

    private fun pickVideo(reps: List<Rep>, maxHeight: Int): Rep? {
        // Vid265 deliberately selects H.265/HEVC only; it must never silently fall back to H.264.
        val hevcTracks = reps.filter { it.kind == 0 && isHevc(it.codecs) }
        val videos = hevcTracks.filter { !it.drm }
        if (videos.isEmpty()) return null
        val allowed = videos.filter { maxHeight == Int.MAX_VALUE || it.height == 0 || it.height <= maxHeight }
        val candidates = allowed.ifEmpty { listOf(videos.minByOrNull { it.height }!!) }
        return candidates.maxWithOrNull(
            compareBy<Rep>({ it.height }, { codecRank(it.codecs) }, { it.bandwidth })
        )
    }

    /** Best track of the first audio group, preferring the same container as the video so they can be merged. */
    private fun pickAudio(reps: List<Rep>, video: Rep): Rep? {
        val audios = reps.filter { it.kind == 1 }
        if (audios.isEmpty()) return null
        val pool = audios.filter { containerOf(it.mime) == containerOf(video.mime) }.ifEmpty { audios }
        val firstSet = pool.first().aset
        return pool.filter { it.aset === firstSet }.maxByOrNull { it.bandwidth }
    }

    // ---------------------------------------------------------------- parts of one track

    private fun buildMedia(p: Parsed, rep: Rep, session: Hls.Session): Hls.Media {
        val chain = listOf(rep.period, rep.aset, rep.el) // outer to inner
        val templates = chain.mapNotNull { child(it, "SegmentTemplate") }
        if (templates.isNotEmpty()) return fromTemplate(p, rep, chain, templates)
        val lists = chain.mapNotNull { child(it, "SegmentList") }
        if (lists.isNotEmpty()) return fromList(p, rep, chain, lists)
        return fromWholeFile(p, rep, session)
    }

    private fun attrOf(els: List<Element>, name: String): String =
        els.reversed().map { it.getAttribute(name) }.firstOrNull { it.isNotEmpty() } ?: ""

    private fun fromTemplate(p: Parsed, rep: Rep, chain: List<Element>, t: List<Element>): Hls.Media {
        val media = attrOf(t, "media")
        if (media.isEmpty()) throw Hls.Unsupported("This stream's layout is not supported.")
        val initT = attrOf(t, "initialization")
        val timescale = attrOf(t, "timescale").toDoubleOrNull()?.takeIf { it > 0 } ?: 1.0
        val startNumber = attrOf(t, "startNumber").toLongOrNull() ?: 1L
        val endNumber = attrOf(t, "endNumber").toLongOrNull()
        val pto = attrOf(t, "presentationTimeOffset").toLongOrNull() ?: 0L
        val durTicks = attrOf(t, "duration").toDoubleOrNull() ?: 0.0
        val timeline = chain.reversed().firstNotNullOfOrNull { c ->
            child(c, "SegmentTemplate")?.let { child(it, "SegmentTimeline") }
        }
        val periodSec = p.durationSec

        val segs = ArrayList<Hls.Seg>()
        var totalSec = 0.0
        if (timeline != null) {
            var time = 0L
            var index = 0L
            val endTicks = if (periodSec > 0) pto + (periodSec * timescale).toLong() else Long.MAX_VALUE
            for (s in children(timeline, "S")) {
                s.getAttribute("t").toLongOrNull()?.let { time = it }
                val d = s.getAttribute("d").toLongOrNull() ?: continue
                if (d <= 0) continue
                var r = s.getAttribute("r").toLongOrNull() ?: 0L
                if (r < 0) {
                    // "repeat until the end of the period"
                    r = if (endTicks == Long.MAX_VALUE) 0L
                    else maxOf(0L, Math.ceil((endTicks - time).toDouble() / d).toLong() - 1)
                }
                var k = 0L
                while (k <= r) {
                    if (segs.size >= MAX_SEGMENTS) throw Hls.Unsupported("This stream has too many parts to save here.")
                    val number = startNumber + index
                    segs.add(Hls.Seg(resolve(rep.base, fill(media, rep, number, time)), null, null, index))
                    totalSec += d / timescale
                    time += d
                    index++
                    k++
                }
            }
        } else {
            if (durTicks <= 0) throw Hls.Unsupported("This stream's layout is not supported.")
            if (periodSec <= 0) throw Hls.Unsupported("Could not work out the length of this stream.")
            var count = Math.ceil(periodSec / (durTicks / timescale)).toLong()
            if (endNumber != null) count = minOf(count, endNumber - startNumber + 1)
            if (count > MAX_SEGMENTS) throw Hls.Unsupported("This stream has too many parts to save here.")
            var i = 0L
            while (i < count) {
                val time = pto + (i * durTicks).toLong()
                segs.add(Hls.Seg(resolve(rep.base, fill(media, rep, startNumber + i, time)), null, null, i))
                i++
            }
            totalSec = periodSec
        }
        val initUrl = if (initT.isNotEmpty()) resolve(rep.base, fill(initT, rep, 0L, 0L)) else null
        return Hls.Media(segs, initUrl, null, true, totalSec, true)
    }

    private fun fromList(p: Parsed, rep: Rep, chain: List<Element>, lists: List<Element>): Hls.Media {
        val timescale = attrOf(lists, "timescale").toDoubleOrNull()?.takeIf { it > 0 } ?: 1.0
        val durTicks = attrOf(lists, "duration").toDoubleOrNull() ?: 0.0
        val withUrls = lists.reversed().firstOrNull { children(it, "SegmentURL").isNotEmpty() }
            ?: throw Hls.Unsupported("This stream's layout is not supported.")
        val init = lists.reversed().firstNotNullOfOrNull { child(it, "Initialization") }
            ?: chain.reversed().firstNotNullOfOrNull { c -> child(c, "SegmentBase")?.let { child(it, "Initialization") } }
        var initUrl: String? = null
        var initRange: LongArray? = null
        if (init != null) {
            val src = init.getAttribute("sourceURL")
            initUrl = if (src.isNotEmpty()) resolve(rep.base, src) else rep.base
            initRange = parseRange(init.getAttribute("range"))
        }
        val segs = ArrayList<Hls.Seg>()
        for ((i, u) in children(withUrls, "SegmentURL").withIndex()) {
            if (segs.size >= MAX_SEGMENTS) throw Hls.Unsupported("This stream has too many parts to save here.")
            val m = u.getAttribute("media")
            val url = if (m.isEmpty()) rep.base else resolve(rep.base, m)
            segs.add(Hls.Seg(url, parseRange(u.getAttribute("mediaRange")), null, i.toLong()))
        }
        val total = if (durTicks > 0) segs.size * durTicks / timescale else p.durationSec
        return Hls.Media(segs, initUrl, initRange, true, total, true)
    }

    /** One file for the whole track: fetched in ranged chunks so progress shows and a drop can resume. */
    private fun fromWholeFile(p: Parsed, rep: Rep, session: Hls.Session): Hls.Media {
        val url = rep.base
        if (url == p.manifestUrl) throw Hls.Unsupported("No downloadable parts found in this stream.")
        var size = -1L
        var ranged = false
        val c = Hls.open(url, session.ua, session.referer, "bytes=0-0")
        try {
            if (c.responseCode == 206) {
                ranged = true
                size = c.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: -1L
            } else {
                size = c.contentLengthLong
            }
        } finally {
            c.disconnect()
        }
        val segs = ArrayList<Hls.Seg>()
        if (ranged && size > 0) {
            var off = 0L
            var i = 0L
            while (off < size) {
                val len = minOf(CHUNK, size - off)
                segs.add(Hls.Seg(url, longArrayOf(off, len), null, i++))
                off += len
            }
        } else {
            if (size > MAX_WHOLE_NO_RANGE) {
                throw Hls.Unsupported("This server cannot send the video in parts, so it is too big to save here.")
            }
            segs.add(Hls.Seg(url, null, null, 0L))
        }
        return Hls.Media(segs, null, null, true, p.durationSec, true)
    }

    // ---------------------------------------------------------------- manifest parsing

    private fun parse(text: String, manifestUrl: String): Parsed {
        val root = try {
            xml(Hls.clean(text))
        } catch (e: Exception) {
            throw Hls.Unsupported("This is not a valid manifest.")
        }
        if (tag(root) != "MPD") throw Hls.Unsupported("This is not a valid manifest.")
        val live = root.getAttribute("type") == "dynamic"
        val mpdDur = parseDuration(root.getAttribute("mediaPresentationDuration"))
        val baseMpd = withBase(manifestUrl, root)

        val periods = children(root, "Period")
        if (periods.isEmpty()) throw Hls.Unsupported("No video found in this stream.")
        val starts = periods.map { maxOf(0.0, parseDuration(it.getAttribute("start"))) }
        val durs = periods.mapIndexed { i, el ->
            val d = parseDuration(el.getAttribute("duration"))
            when {
                d > 0 -> d
                i + 1 < periods.size && starts[i + 1] > starts[i] -> starts[i + 1] - starts[i]
                mpdDur > 0 -> maxOf(0.0, mpdDur - starts[i])
                else -> -1.0
            }
        }
        val idx = durs.indices.maxByOrNull { durs[it] } ?: 0
        val period = periods[idx]
        val basePeriod = withBase(baseMpd, period)

        val reps = ArrayList<Rep>()
        for (a in children(period, "AdaptationSet")) {
            val baseA = withBase(basePeriod, a)
            val setProtected = child(a, "ContentProtection") != null
            for (r in children(a, "Representation")) {
                val mime = attr(r, a, "mimeType")
                val codecs = attr(r, a, "codecs")
                val ctype = a.getAttribute("contentType")
                val kind = when {
                    ctype == "video" || mime.startsWith("video/") -> 0
                    ctype == "audio" || mime.startsWith("audio/") -> 1
                    isVideoCodec(codecs) -> 0
                    hasAudioCodec(codecs) -> 1
                    else -> 2
                }
                if (kind == 2) continue
                reps.add(
                    Rep(
                        id = r.getAttribute("id"),
                        bandwidth = r.getAttribute("bandwidth").toLongOrNull() ?: 0L,
                        height = attr(r, a, "height").toIntOrNull() ?: 0,
                        mime = mime,
                        codecs = codecs,
                        kind = kind,
                        el = r,
                        aset = a,
                        period = period,
                        base = withBase(baseA, r),
                        drm = setProtected || child(r, "ContentProtection") != null
                    )
                )
            }
        }
        val dur = if (durs[idx] > 0) durs[idx] else mpdDur
        return Parsed(manifestUrl, live, dur, periods.size, reps)
    }

    private fun isVideoCodec(codecs: String): Boolean {
        val c = codecs.lowercase(Locale.ROOT)
        return listOf("avc", "hev", "hvc", "vp09", "vp9", "vp8", "av01", "dvh").any { c.contains(it) }
    }

    private fun xml(text: String): Element {
        val f = DocumentBuilderFactory.newInstance()
        try {
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        } catch (e: Exception) {
            // not every parser knows this switch
        }
        val doc = f.newDocumentBuilder().parse(org.xml.sax.InputSource(java.io.StringReader(text)))
        return doc.documentElement
    }

    private fun tag(e: Element): String = e.tagName.substringAfter(':')

    private fun children(e: Element, name: String): List<Element> {
        val out = ArrayList<Element>()
        var n: Node? = e.firstChild
        while (n != null) {
            if (n.nodeType == Node.ELEMENT_NODE && tag(n as Element) == name) out.add(n)
            n = n.nextSibling
        }
        return out
    }

    private fun child(e: Element, name: String): Element? {
        var n: Node? = e.firstChild
        while (n != null) {
            if (n.nodeType == Node.ELEMENT_NODE && tag(n as Element) == name) return n
            n = n.nextSibling
        }
        return null
    }

    /** The value on the Representation, or else the one on its AdaptationSet. */
    private fun attr(r: Element, a: Element, name: String): String =
        r.getAttribute(name).ifEmpty { a.getAttribute(name) }

    private fun withBase(base: String, e: Element): String {
        val b = child(e, "BaseURL")?.textContent?.trim()
        if (b.isNullOrEmpty()) return base
        return resolve(base, b)
    }

    private fun resolve(base: String, ref: String): String =
        try {
            URL(URL(base), ref).toString()
        } catch (e: Exception) {
            ref
        }

    private val ISO_DURATION = Regex(
        "^P(?:([\\d.]+)Y)?(?:([\\d.]+)M)?(?:([\\d.]+)W)?(?:([\\d.]+)D)?" +
            "(?:T(?:([\\d.]+)H)?(?:([\\d.]+)M)?(?:([\\d.]+)S)?)?$"
    )

    /** "PT1H2M3.5S" to seconds. Returns -1 when blank or unreadable. */
    private fun parseDuration(s: String): Double {
        val t = s.trim()
        if (t.isEmpty()) return -1.0
        val m = ISO_DURATION.matchEntire(t) ?: return -1.0
        fun g(i: Int) = m.groupValues[i].toDoubleOrNull() ?: 0.0
        return g(1) * 31536000 + g(2) * 2592000 + g(3) * 604800 + g(4) * 86400 + g(5) * 3600 + g(6) * 60 + g(7)
    }

    /** "start-end" (inclusive) as [start, length]. */
    private fun parseRange(s: String): LongArray? {
        if (s.isBlank()) return null
        val a = s.substringBefore('-').trim().toLongOrNull() ?: return null
        val b = s.substringAfter('-', "").trim().toLongOrNull() ?: return null
        return if (b >= a) longArrayOf(a, b - a + 1) else null
    }

    /** Fills $RepresentationID$, $Number$, $Bandwidth$ and $Time$ (with optional %05d style widths). */
    private fun fill(template: String, rep: Rep, number: Long, time: Long): String {
        val sb = StringBuilder()
        var i = 0
        while (i < template.length) {
            val c = template[i]
            if (c != '$') {
                sb.append(c)
                i++
                continue
            }
            val j = template.indexOf('$', i + 1)
            if (j < 0) {
                sb.append(template.substring(i))
                break
            }
            val tok = template.substring(i + 1, j)
            if (tok.isEmpty()) {
                sb.append('$')
            } else {
                val name = tok.substringBefore('%')
                val fmt = if (tok.contains('%')) tok.substring(tok.indexOf('%')) else null
                val value: String? = when (name) {
                    "RepresentationID" -> rep.id
                    "Bandwidth" -> num(rep.bandwidth, fmt)
                    "Number" -> num(number, fmt)
                    "Time" -> num(time, fmt)
                    else -> null
                }
                sb.append(value ?: ("$" + tok + "$"))
            }
            i = j + 1
        }
        return sb.toString()
    }

    private fun num(v: Long, fmt: String?): String =
        if (fmt == null) v.toString() else try {
            String.format(Locale.ROOT, fmt, v)
        } catch (e: Exception) {
            v.toString()
        }
}
