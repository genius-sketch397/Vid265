package com.skullcane.lab

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.net.URL
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/** One piece to download: a whole URL, or a byte range of it ([start, length]). */
class Part(val url: String, val range: LongArray?)

/** One video or audio version listed in a manifest. The pieces are worked out when first asked for. */
class Track(
    val id: String,
    val kind: Int, // 0 video, 1 audio
    val mime: String,
    val codecs: String,
    val bandwidth: Long,
    val width: Int,
    val height: Int,
    val drm: Boolean,
    val layout: String,
    private val loader: () -> Built
) {
    class Built(val init: Part?, val parts: List<Part>, val seconds: Double)

    val built: Built by lazy(loader)

    val isHevc: Boolean
        get() {
            val c = codecs.lowercase(Locale.ROOT)
            return c.contains("hvc1") || c.contains("hev1") || c.contains("dvh")
        }

    val isWebm: Boolean get() = mime.contains("webm")

    fun label(): String {
        val sb = StringBuilder(if (kind == 0) "video" else "audio")
        sb.append(" id=").append(id)
        sb.append(" ").append(codecs.ifEmpty { "?" })
        if (kind == 0 && height > 0) sb.append(" ").append(width).append("x").append(height)
        if (bandwidth > 0) sb.append(" ").append(bandwidth / 1000).append(" kbps")
        sb.append(" ").append(mime.ifEmpty { "?" })
        sb.append(" layout=").append(layout)
        if (drm) sb.append(" PROTECTED")
        return sb.toString()
    }
}

class Manifest(
    val url: String,
    val live: Boolean,
    val seconds: Double,
    val periods: Int,
    val tracks: List<Track>
)

/** Reads a DASH manifest (.mpd) and lists its tracks. */
object Mpd {

    private const val CHUNK = 2L * 1024 * 1024
    private const val MAX_PARTS = 60000

    private class Ctx(val manifestUrl: String, val durationSec: Double, val opts: Opts)

    private class RepCtx(
        val id: String,
        val bandwidth: Long,
        val el: Element,
        val aset: Element,
        val period: Element,
        val base: String
    )

    // ---------------------------------------------------------------- choosing

    /** Highest quality first. When [prefer265] is set, H.265 wins over H.264 at the same height. */
    fun pickVideo(tracks: List<Track>, prefer265: Boolean): Track? {
        val videos = tracks.filter { it.kind == 0 && !it.isWebm }.ifEmpty { tracks.filter { it.kind == 0 } }
        if (videos.isEmpty()) return null
        return videos.maxWithOrNull(
            compareBy<Track>(
                { if (prefer265 && it.isHevc) 1 else 0 },
                { it.height },
                { it.bandwidth }
            )
        )
    }

    fun pickAudio(tracks: List<Track>, video: Track): Track? {
        val audios = tracks.filter { it.kind == 1 }
        if (audios.isEmpty()) return null
        val pool = audios.filter { it.isWebm == video.isWebm }.ifEmpty { audios }
        return pool.maxByOrNull { it.bandwidth }
    }

    // ---------------------------------------------------------------- parsing

    fun parse(text: String, manifestUrl: String, opts: Opts): Manifest {
        val root = try {
            xml(text.removePrefix("\uFEFF").trim())
        } catch (e: Exception) {
            throw LabError("The manifest is not valid XML: " + (e.message ?: e.javaClass.simpleName))
        }
        if (tag(root) != "MPD") throw LabError("This is not a DASH manifest.")
        val live = root.getAttribute("type") == "dynamic"
        val mpdDur = parseDuration(root.getAttribute("mediaPresentationDuration"))
        val baseMpd = withBase(manifestUrl, root)

        val periods = children(root, "Period")
        if (periods.isEmpty()) throw LabError("The manifest has no Period (no video).")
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
        // Several periods are usually ads or chapters: use the longest one.
        val idx = durs.indices.maxByOrNull { durs[it] } ?: 0
        val period = periods[idx]
        val basePeriod = withBase(baseMpd, period)
        val dur = if (durs[idx] > 0) durs[idx] else mpdDur
        val ctx = Ctx(manifestUrl, dur, opts)

        val tracks = ArrayList<Track>()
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
                    isAudioCodec(codecs) -> 1
                    else -> 2
                }
                if (kind == 2) continue
                val rep = RepCtx(
                    id = r.getAttribute("id"),
                    bandwidth = r.getAttribute("bandwidth").toLongOrNull() ?: 0L,
                    el = r,
                    aset = a,
                    period = period,
                    base = withBase(baseA, r)
                )
                val chain = listOf(period, a, r)
                val layout = when {
                    chain.any { child(it, "SegmentTemplate") != null } -> {
                        val hasTimeline = chain.any { c -> child(c, "SegmentTemplate")?.let { child(it, "SegmentTimeline") } != null }
                        if (hasTimeline) "SegmentTemplate+Timeline" else "SegmentTemplate"
                    }
                    chain.any { child(it, "SegmentList") != null } -> "SegmentList"
                    else -> "single file"
                }
                tracks.add(
                    Track(
                        id = rep.id,
                        kind = kind,
                        mime = mime,
                        codecs = codecs,
                        bandwidth = rep.bandwidth,
                        width = attr(r, a, "width").toIntOrNull() ?: 0,
                        height = attr(r, a, "height").toIntOrNull() ?: 0,
                        drm = setProtected || child(r, "ContentProtection") != null,
                        layout = layout,
                        loader = { build(ctx, rep) }
                    )
                )
            }
        }
        return Manifest(manifestUrl, live, dur, periods.size, tracks)
    }

    private fun build(ctx: Ctx, rep: RepCtx): Track.Built {
        val chain = listOf(rep.period, rep.aset, rep.el) // outer to inner
        val templates = chain.mapNotNull { child(it, "SegmentTemplate") }
        if (templates.isNotEmpty()) return fromTemplate(ctx, rep, chain, templates)
        val lists = chain.mapNotNull { child(it, "SegmentList") }
        if (lists.isNotEmpty()) return fromList(ctx, rep, chain, lists)
        return fromWholeFile(ctx, rep)
    }

    private fun attrOf(els: List<Element>, name: String): String =
        els.reversed().map { it.getAttribute(name) }.firstOrNull { it.isNotEmpty() } ?: ""

    private fun fromTemplate(ctx: Ctx, rep: RepCtx, chain: List<Element>, t: List<Element>): Track.Built {
        val media = attrOf(t, "media")
        if (media.isEmpty()) throw LabError("SegmentTemplate without a 'media' address.")
        val initT = attrOf(t, "initialization")
        val timescale = attrOf(t, "timescale").toDoubleOrNull()?.takeIf { it > 0 } ?: 1.0
        val startNumber = attrOf(t, "startNumber").toLongOrNull() ?: 1L
        val endNumber = attrOf(t, "endNumber").toLongOrNull()
        val pto = attrOf(t, "presentationTimeOffset").toLongOrNull() ?: 0L
        val durTicks = attrOf(t, "duration").toDoubleOrNull() ?: 0.0
        val timeline = chain.reversed().firstNotNullOfOrNull { c ->
            child(c, "SegmentTemplate")?.let { child(it, "SegmentTimeline") }
        }
        val periodSec = ctx.durationSec

        val parts = ArrayList<Part>()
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
                    r = if (endTicks == Long.MAX_VALUE) 0L
                    else maxOf(0L, Math.ceil((endTicks - time).toDouble() / d).toLong() - 1)
                }
                var k = 0L
                while (k <= r) {
                    if (parts.size >= MAX_PARTS) throw LabError("Too many parts (over $MAX_PARTS).")
                    val number = startNumber + index
                    parts.add(Part(resolve(rep.base, fill(media, rep, number, time)), null))
                    totalSec += d / timescale
                    time += d
                    index++
                    k++
                }
            }
        } else {
            if (durTicks <= 0) throw LabError("SegmentTemplate has neither a timeline nor a duration.")
            if (periodSec <= 0) throw LabError("Could not work out the length of the video.")
            var count = Math.ceil(periodSec / (durTicks / timescale)).toLong()
            if (endNumber != null) count = minOf(count, endNumber - startNumber + 1)
            if (count > MAX_PARTS) throw LabError("Too many parts (over $MAX_PARTS).")
            var i = 0L
            while (i < count) {
                val time = pto + (i * durTicks).toLong()
                parts.add(Part(resolve(rep.base, fill(media, rep, startNumber + i, time)), null))
                i++
            }
            totalSec = periodSec
        }
        val init = if (initT.isNotEmpty()) Part(resolve(rep.base, fill(initT, rep, 0L, 0L)), null) else null
        return Track.Built(init, parts, totalSec)
    }

    private fun fromList(ctx: Ctx, rep: RepCtx, chain: List<Element>, lists: List<Element>): Track.Built {
        val timescale = attrOf(lists, "timescale").toDoubleOrNull()?.takeIf { it > 0 } ?: 1.0
        val durTicks = attrOf(lists, "duration").toDoubleOrNull() ?: 0.0
        val withUrls = lists.reversed().firstOrNull { children(it, "SegmentURL").isNotEmpty() }
            ?: throw LabError("SegmentList without any SegmentURL.")
        val initEl = lists.reversed().firstNotNullOfOrNull { child(it, "Initialization") }
            ?: chain.reversed().firstNotNullOfOrNull { c -> child(c, "SegmentBase")?.let { child(it, "Initialization") } }
        var init: Part? = null
        if (initEl != null) {
            val src = initEl.getAttribute("sourceURL")
            init = Part(if (src.isNotEmpty()) resolve(rep.base, src) else rep.base, parseRange(initEl.getAttribute("range")))
        }
        val parts = ArrayList<Part>()
        for (u in children(withUrls, "SegmentURL")) {
            if (parts.size >= MAX_PARTS) throw LabError("Too many parts (over $MAX_PARTS).")
            val m = u.getAttribute("media")
            parts.add(Part(if (m.isEmpty()) rep.base else resolve(rep.base, m), parseRange(u.getAttribute("mediaRange"))))
        }
        val total = if (durTicks > 0) parts.size * durTicks / timescale else ctx.durationSec
        return Track.Built(init, parts, total)
    }

    /** One file for the whole track: fetched in ranged chunks when the server allows it. */
    private fun fromWholeFile(ctx: Ctx, rep: RepCtx): Track.Built {
        val url = rep.base
        if (url == ctx.manifestUrl) throw LabError("This track names no downloadable file or parts.")
        val head = Net.readHead(url, ctx.opts, 16)
        val size = head.totalSize
        val parts = ArrayList<Part>()
        if (head.rangeOk && size > 0) {
            var off = 0L
            while (off < size) {
                val len = minOf(CHUNK, size - off)
                parts.add(Part(url, longArrayOf(off, len)))
                off += len
            }
        } else {
            parts.add(Part(url, null))
        }
        return Track.Built(null, parts, ctx.durationSec)
    }

    // ---------------------------------------------------------------- XML helpers

    private fun isVideoCodec(codecs: String): Boolean {
        val c = codecs.lowercase(Locale.ROOT)
        return listOf("avc", "hev", "hvc", "vp09", "vp9", "vp8", "av01", "dvh").any { c.contains(it) }
    }

    private fun isAudioCodec(codecs: String): Boolean {
        val c = codecs.lowercase(Locale.ROOT)
        return listOf("mp4a", "opus", "ac-3", "ec-3", "vorbis", "flac").any { c.contains(it) }
    }

    private fun xml(text: String): Element {
        if (text.contains("<!DOCTYPE", ignoreCase = true) || text.contains("<!ENTITY", ignoreCase = true)) {
            throw LabError("The manifest contains a DOCTYPE, which is not accepted.")
        }
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(org.xml.sax.InputSource(java.io.StringReader(text)))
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
    private fun fill(template: String, rep: RepCtx, number: Long, time: Long): String {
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
