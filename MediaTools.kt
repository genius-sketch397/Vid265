package com.skullcane.lab

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer

class MergeResult(val ok: Boolean, val audioIncluded: Boolean, val reason: String?)

/** Looks inside downloaded files the way Android itself sees them, and joins video with sound. */
object MediaTools {

    private fun intOf(f: MediaFormat, key: String): Int? =
        if (f.containsKey(key)) try { f.getInteger(key) } catch (e: Exception) { null } else null

    private fun frameRate(f: MediaFormat): String? {
        if (!f.containsKey(MediaFormat.KEY_FRAME_RATE)) return null
        return try {
            f.getInteger(MediaFormat.KEY_FRAME_RATE).toString()
        } catch (e: Exception) {
            try { f.getFloat(MediaFormat.KEY_FRAME_RATE).toString() } catch (x: Exception) { null }
        }
    }

    private fun csdText(f: MediaFormat): String {
        val parts = ArrayList<String>()
        for (k in listOf("csd-0", "csd-1", "csd-2")) {
            if (f.containsKey(k)) parts.add(k + "=" + (f.getByteBuffer(k)?.remaining() ?: 0) + "B")
        }
        return if (parts.isEmpty()) "none" else parts.joinToString(" ")
    }

    /** Logs every track Android finds. Returns (has video, has audio). */
    fun inspect(file: File, label: String): Pair<Boolean, Boolean> {
        val ex = MediaExtractor()
        try {
            try {
                ex.setDataSource(file.absolutePath)
            } catch (e: Exception) {
                LabLog.add("$label: Android cannot open this file (${e.javaClass.simpleName}: ${e.message})")
                val head = file.inputStream().use {
                    val buf = ByteArray(32)
                    val n = it.read(buf)
                    buf.copyOf(maxOf(n, 0))
                }
                LabLog.add("$label: first bytes " + Sniffer.hex(head, 32))
                return Pair(false, false)
            }
            LabLog.add("$label: ${file.length() / 1024} KB, ${ex.trackCount} track(s) seen by Android")
            var hasVideo = false
            var hasAudio = false
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: "?"
                val sb = StringBuilder("  track $i: $mime")
                if (mime.startsWith("video/")) {
                    hasVideo = true
                    sb.append(" ").append(intOf(f, MediaFormat.KEY_WIDTH) ?: 0).append("x").append(intOf(f, MediaFormat.KEY_HEIGHT) ?: 0)
                    frameRate(f)?.let { sb.append(" ").append(it).append("fps") }
                    intOf(f, MediaFormat.KEY_PROFILE)?.let { sb.append(" profile=").append(it) }
                    intOf(f, MediaFormat.KEY_LEVEL)?.let { sb.append(" level=").append(it) }
                    sb.append(" setup-data: ").append(csdText(f))
                    intOf(f, MediaFormat.KEY_COLOR_TRANSFER)?.let {
                        sb.append(" transfer=").append(it)
                        if (it == 6) sb.append(" (HDR10/PQ)")
                        if (it == 7) sb.append(" (HLG)")
                    }
                    intOf(f, "rotation-degrees")?.let { if (it != 0) sb.append(" rotation=").append(it) }
                } else if (mime.startsWith("audio/")) {
                    hasAudio = true
                    intOf(f, MediaFormat.KEY_CHANNEL_COUNT)?.let { sb.append(" ").append(it).append("ch") }
                    intOf(f, MediaFormat.KEY_SAMPLE_RATE)?.let { sb.append(" ").append(it).append("Hz") }
                }
                if (f.containsKey(MediaFormat.KEY_DURATION)) {
                    sb.append(" ").append(f.getLong(MediaFormat.KEY_DURATION) / 1_000_000L).append("s")
                }
                LabLog.add(sb.toString())
            }
            LabLog.add("$label: " + (if (hasVideo) "has VIDEO" else "NO video") + ", " + if (hasAudio) "has AUDIO" else "NO audio")
            return Pair(hasVideo, hasAudio)
        } finally {
            ex.release()
        }
    }

    private class Src(val ex: MediaExtractor, val out: Int)

    private fun firstTrack(ex: MediaExtractor, prefix: String): Int {
        for (i in 0 until ex.trackCount) {
            if (ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true) return i
        }
        return -1
    }

    /**
     * Writes video (and audio, from [audioFile] or from the video file itself) into one mp4.
     * Audio that the phone's mp4 writer cannot take is left out and reported.
     */
    fun merge(videoFile: File, audioFile: File?, out: File): MergeResult {
        var muxer: MediaMuxer? = null
        var started = false
        val extractors = ArrayList<MediaExtractor>()
        try {
            out.delete()
            val vx = MediaExtractor().also { extractors.add(it) }
            vx.setDataSource(videoFile.absolutePath)
            val vIdx = firstTrack(vx, "video/")
            if (vIdx < 0) return MergeResult(false, false, "no video track in " + videoFile.name)
            val vFormat = vx.getTrackFormat(vIdx)
            val m = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m

            val sources = ArrayList<Src>()
            val outV = try {
                m.addTrack(vFormat)
            } catch (e: Exception) {
                return MergeResult(
                    false, false,
                    "the phone's mp4 writer rejected the video track (" + e.javaClass.simpleName + ": " + e.message +
                        "). Video format: " + vFormat
                )
            }
            vx.selectTrack(vIdx)
            sources.add(Src(vx, outV))
            intOf(vFormat, "rotation-degrees")?.let { m.setOrientationHint(it) }

            // Where does the sound come from?
            val ax = MediaExtractor().also { extractors.add(it) }
            var aIdx = -1
            if (audioFile != null) {
                ax.setDataSource(audioFile.absolutePath)
                aIdx = firstTrack(ax, "audio/")
                if (aIdx < 0) LabLog.add("Merge: no audio track inside " + audioFile.name)
            } else {
                ax.setDataSource(videoFile.absolutePath)
                aIdx = firstTrack(ax, "audio/")
            }
            var audioIncluded = false
            if (aIdx >= 0) {
                try {
                    val outA = m.addTrack(ax.getTrackFormat(aIdx))
                    ax.selectTrack(aIdx)
                    sources.add(Src(ax, outA))
                    audioIncluded = true
                } catch (e: Exception) {
                    LabLog.add(
                        "Merge: the mp4 writer cannot take this audio (" + e.javaClass.simpleName + ": " + e.message +
                            "). Audio format: " + ax.getTrackFormat(aIdx)
                    )
                }
            }

            m.start()
            started = true

            val info = MediaCodec.BufferInfo()
            val buf = ByteBuffer.allocate(16 * 1024 * 1024)
            val active = BooleanArray(sources.size) { true }
            var samples = 0L
            while (true) {
                var pick = -1
                var best = Long.MAX_VALUE
                for (i in sources.indices) {
                    if (!active[i]) continue
                    val t = sources[i].ex.sampleTime
                    if (t < 0) {
                        active[i] = false
                        continue
                    }
                    if (t < best) {
                        best = t
                        pick = i
                    }
                }
                if (pick < 0) break
                val s = sources[pick]
                buf.clear()
                val size = s.ex.readSampleData(buf, 0)
                if (size < 0) {
                    active[pick] = false
                    continue
                }
                val flags = if ((s.ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_SYNC_FRAME else 0
                info.set(0, size, s.ex.sampleTime, flags)
                m.writeSampleData(s.out, buf, info)
                s.ex.advance()
                samples++
            }
            m.stop()
            started = false
            LabLog.add("Merge: wrote $samples samples, ${out.length() / 1024} KB, audio " + if (audioIncluded) "included" else "NOT included")
            return MergeResult(true, audioIncluded, null)
        } catch (e: Exception) {
            out.delete()
            return MergeResult(false, false, e.javaClass.simpleName + ": " + e.message)
        } finally {
            try {
                if (started) muxer?.stop()
            } catch (e: Exception) {
                // nothing more to do
            }
            try {
                muxer?.release()
            } catch (e: Exception) {
                // nothing more to do
            }
            extractors.forEach { try { it.release() } catch (e: Exception) { } }
        }
    }
}
