package com.centerline.slitscan

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File

/**
 * Encodes finished I420 frames into an MP4 (H.264 preferred, HEVC as fallback),
 * frame by frame, with MediaCodec + MediaMuxer. Nothing but the current frame is held in memory.
 */
class VideoWriter(
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitrate: Long,
    private val colorStandard: Int?,
    private val colorRange: Int?,
    private val colorTransfer: Int?,
    private val outFile: File,
) {
    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var track = -1
    private var muxerStarted = false
    private val info = MediaCodec.BufferInfo()
    private var framesWritten = 0

    var codecName: String = ""
        private set
    var mime: String = ""
        private set
    var actualBitrate: Long = 0
        private set

    companion object {
        private val MIMES = arrayOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC)

        class Candidate(val info: MediaCodecInfo, val mime: String)

        fun candidates(width: Int, height: Int): List<Candidate> {
            val out = ArrayList<Candidate>()
            val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder }
            for (m in MIMES) {
                val list = infos
                    .filter { ci -> ci.supportedTypes.any { it.equals(m, ignoreCase = true) } }
                    .filter { ci ->
                        try {
                            ci.getCapabilitiesForType(m).videoCapabilities?.isSizeSupported(width, height) == true
                        } catch (_: Throwable) { false }
                    }
                    .sortedBy { if (it.isSoftwareOnly) 1 else 0 }
                for (ci in list) out.add(Candidate(ci, m))
            }
            return out
        }

        /** Widest picture any encoder on this phone accepts at the given height (Int.MAX_VALUE if unknown). */
        fun maxSupportedWidth(height: Int): Int {
            var best = 0
            try {
                val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder }
                for (m in MIMES) {
                    for (ci in infos.filter { c -> c.supportedTypes.any { it.equals(m, ignoreCase = true) } }) {
                        val vc = ci.getCapabilitiesForType(m).videoCapabilities ?: continue
                        val up = try { vc.getSupportedWidthsFor(height).upper } catch (_: Throwable) { continue }
                        if (up > best) best = up
                    }
                }
            } catch (_: Throwable) {}
            return if (best == 0) Int.MAX_VALUE else best
        }

        /** Describes why no encoder can take this canvas, for the error message. */
        fun describeLimits(width: Int, height: Int): String {
            val sb = StringBuilder("No video encoder on this phone accepts ${width}×${height}.")
            try {
                val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { it.isEncoder }
                for (m in MIMES) {
                    for (ci in infos.filter { c -> c.supportedTypes.any { it.equals(m, ignoreCase = true) } }) {
                        val vc = ci.getCapabilitiesForType(m).videoCapabilities ?: continue
                        sb.append("\n• ${ci.name}: width ${vc.supportedWidths}, height ${vc.supportedHeights}")
                    }
                }
            } catch (_: Throwable) {}
            sb.append("\nUse a larger frame interval so the photos get narrower.")
            return sb.toString()
        }
    }

    fun start() {
        val cands = candidates(width, height)
        if (cands.isEmpty()) throw StopRetryException(describeLimits(width, height))
        var lastError: Throwable? = null
        for (cand in cands) {
            var c: MediaCodec? = null
            try {
                val caps = cand.info.getCapabilitiesForType(cand.mime)
                val br = caps.videoCapabilities?.bitrateRange
                val rate = if (br != null) bitrate.coerceIn(br.lower.toLong(), br.upper.toLong()) else bitrate
                val withProfile = cand.mime == MediaFormat.MIMETYPE_VIDEO_AVC
                for (profileTry in if (withProfile) listOf(true, false) else listOf(false)) {
                    try {
                        val fmt = MediaFormat.createVideoFormat(cand.mime, width, height)
                        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                        fmt.setInteger(MediaFormat.KEY_BIT_RATE, rate.toInt())
                        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                        if (caps.encoderCapabilities?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR) == true) {
                            fmt.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                        }
                        if (profileTry) {
                            fmt.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                        }
                        // Tag the output like the source so players show the same colours.
                        colorStandard?.let { fmt.setInteger(MediaFormat.KEY_COLOR_STANDARD, it) }
                        colorRange?.let { fmt.setInteger(MediaFormat.KEY_COLOR_RANGE, it) }
                        colorTransfer?.let { fmt.setInteger(MediaFormat.KEY_COLOR_TRANSFER, it) }

                        c = MediaCodec.createByCodecName(cand.info.name)
                        c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        c.start()
                        codec = c
                        codecName = cand.info.name
                        mime = cand.mime
                        actualBitrate = rate
                        break
                    } catch (t: Throwable) {
                        try { c?.release() } catch (_: Throwable) {}
                        c = null
                        lastError = t
                    }
                }
                if (codec != null) break
            } catch (t: Throwable) {
                lastError = t
            }
        }
        if (codec == null) {
            throw StopRetryException(
                "Could not start a video encoder for ${width}×$height: ${lastError?.message ?: lastError?.javaClass?.simpleName}",
            )
        }
        outFile.parentFile?.mkdirs()
        outFile.delete()
        muxer = MediaMuxer(outFile.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    }

    /** frame: planar I420, width*height luma then (width/2)*(height/2) U then V. */
    fun writeFrame(frame: ByteArray, ptsUs: Long) {
        val c = codec ?: throw IllegalStateException("start() first")
        var waited = 0
        while (true) {
            val idx = c.dequeueInputBuffer(10_000)
            if (idx >= 0) {
                val img: Image = c.getInputImage(idx)
                    ?: throw StopRetryException("The video encoder does not accept raw frame images.")
                fill(img, frame)
                c.queueInputBuffer(idx, 0, width * height * 3 / 2, ptsUs, 0)
                break
            }
            drain()
            if (++waited > 1000) throw IllegalStateException("The video encoder stopped accepting frames.")
        }
        framesWritten++
        drain()
    }

    private fun fill(img: Image, f: ByteArray) {
        val planes = img.planes
        val cw = width / 2
        val ch = height / 2
        putPlane(planes[0], f, 0, width, height)
        putPlane(planes[1], f, width * height, cw, ch)
        putPlane(planes[2], f, width * height + cw * ch, cw, ch)
    }

    private fun putPlane(p: Image.Plane, src: ByteArray, srcOff: Int, w: Int, h: Int) {
        val buf = p.buffer
        val rs = p.rowStride
        val ps = p.pixelStride
        if (ps == 1) {
            for (r in 0 until h) {
                buf.position(r * rs)
                buf.put(src, srcOff + r * w, w)
            }
        } else {
            for (r in 0 until h) {
                var o = r * rs
                var s = srcOff + r * w
                for (cx in 0 until w) {
                    buf.put(o, src[s++])
                    o += ps
                }
            }
        }
    }

    private fun drain() {
        val c = codec ?: return
        while (true) {
            val i = c.dequeueOutputBuffer(info, 0)
            when {
                i == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    check(!muxerStarted) { "Encoder format changed twice" }
                    track = muxer!!.addTrack(c.outputFormat)
                    muxer!!.start()
                    muxerStarted = true
                }
                i >= 0 -> {
                    val data = c.getOutputBuffer(i)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0
                    if (info.size > 0 && data != null && muxerStarted) {
                        data.position(info.offset)
                        data.limit(info.offset + info.size)
                        muxer!!.writeSampleData(track, data, info)
                    }
                    c.releaseOutputBuffer(i, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                }
            }
        }
    }

    /** Flushes the encoder and closes the file. Returns the number of frames written. */
    fun finish(): Int {
        val c = codec ?: return framesWritten
        var sent = false
        var tries = 0
        while (!sent) {
            val idx = c.dequeueInputBuffer(10_000)
            if (idx >= 0) {
                c.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                sent = true
            } else {
                drain()
                if (++tries > 1000) throw IllegalStateException("The video encoder did not accept the end-of-stream marker.")
            }
        }
        var eos = false
        var idle = 0
        while (!eos) {
            val i = c.dequeueOutputBuffer(info, 10_000)
            when {
                i == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (++idle > 1000) throw IllegalStateException("The video encoder did not finish.")
                }
                i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    track = muxer!!.addTrack(c.outputFormat)
                    muxer!!.start()
                    muxerStarted = true
                }
                i >= 0 -> {
                    idle = 0
                    val data = c.getOutputBuffer(i)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0
                    if (info.size > 0 && data != null && muxerStarted) {
                        data.position(info.offset)
                        data.limit(info.offset + info.size)
                        muxer!!.writeSampleData(track, data, info)
                    }
                    c.releaseOutputBuffer(i, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) eos = true
                }
            }
        }
        release(true)
        return framesWritten
    }

    /** Stops everything without producing a usable file (used on failure/cancel). */
    fun abort() {
        release(false)
        outFile.delete()
    }

    private fun release(clean: Boolean) {
        try { codec?.stop() } catch (_: Throwable) {}
        try { codec?.release() } catch (_: Throwable) {}
        codec = null
        try {
            if (muxerStarted) muxer?.stop()
        } catch (t: Throwable) {
            if (clean) throw t
        }
        try { muxer?.release() } catch (_: Throwable) {}
        muxer = null
        muxerStarted = false
    }
}
