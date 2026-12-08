package com.centerline.slitscan

import android.content.Context
import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import com.centerline.slitscan.core.PlaneView
import com.centerline.slitscan.core.YuvMatrix
import java.util.Locale

enum class DecodeStatus { COMPLETE, STOPPED, CANCELLED, FAILED_PARTIAL, FAILED }

/** What the first kept frame looks like. */
class FrameGeometry(
    val visibleW: Int,
    val visibleH: Int,
    val cropLeft: Int,
    val cropTop: Int,
    /** 0 for 8-bit layouts, 1 for 16-bit words (reads the top 8 bits). */
    val sampleByteOffset: Int,
    val colorStandard: Int?,
    val colorRange: Int?,
    val colorTransfer: Int?,
    val is16Bit: Boolean,
)

interface FrameListener {
    /** Called before every decoder attempt: forget anything produced by an earlier attempt. */
    fun onAttemptStart()

    /** Once per attempt, with the first kept frame. Throw [StopRetryException] for errors another decoder cannot fix. */
    fun onGeometry(g: FrameGeometry)

    /** One kept frame. The image is only valid during the call. Return false to stop decoding. */
    fun onFrame(image: Image, keptIndex: Int, ptsUs: Long): Boolean

    fun onProgress(decoded: Int, kept: Int, expected: Int)
}

/** A failure that trying another decoder will not fix (storage, bad settings...). */
class StopRetryException(message: String) : IllegalStateException(message)

data class DecodeOutcome(
    val status: DecodeStatus,
    val decoded: Int,
    val kept: Int,
    /** Things that mean the output may not contain one entry per source frame. */
    val problems: List<String>,
    val notes: List<String>,
    val error: String?,
    val decoderName: String?,
)

/**
 * Frame-accurate decoding shared by every mode:
 * MediaExtractor -> MediaCodec (ByteBuffer output) -> listener.onFrame per kept frame.
 *
 * Frames are taken in decoder output order, which is presentation order. Output timestamps
 * are checked against the container's own sample timestamps, so a missing, duplicated or
 * out-of-order frame is reported rather than hidden. Every decoded frame is counted; the
 * sampling interval then keeps frames 0, k, 2k, ...
 */
class FrameDecoder(
    private val context: Context,
    private val info: VideoInfo,
    interval: Int,
) {
    private val interval = interval.coerceAtLeast(1)

    @Volatile
    var cancelled = false

    /**
     * Hardware decoders on some phones output vendor-specific (e.g. tiled) layouts that
     * cannot be read as a plain image. If nothing could be read at all, the next decoder
     * for the same format (software decoders last) is tried automatically.
     * [onlyDecoder] pins a decoder (used by later passes of a multi-pass job).
     */
    fun run(listener: FrameListener, onlyDecoder: String? = null): DecodeOutcome {
        val candidates: List<String?> =
            if (onlyDecoder != null) listOf(onlyDecoder) else decoderCandidates().ifEmpty { listOf(null) }
        val tried = ArrayList<String>()
        var last: DecodeOutcome? = null
        for (name in candidates) {
            if (cancelled) break
            listener.onAttemptStart()
            val (res, retry) = attempt(listener, name)
            if (name != null) tried.add(name)
            last = res
            if (!retry) break
        }
        val r = last ?: DecodeOutcome(DecodeStatus.CANCELLED, 0, 0, emptyList(), emptyList(), null, null)
        return if (tried.size > 1) r.copy(notes = r.notes + "Decoders tried: ${tried.joinToString(", ")}") else r
    }

    private fun decoderCandidates(): List<String> = try {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { !it.isEncoder && it.supportedTypes.any { t -> t.equals(info.mime, ignoreCase = true) } }
            .sortedBy { if (it.isSoftwareOnly) 1 else 0 }
            .map { it.name }
    } catch (_: Throwable) {
        emptyList()
    }

    private class UnreadableOutputException(message: String) : IllegalStateException(message)

    private fun attempt(listener: FrameListener, codecName: String?): Pair<DecodeOutcome, Boolean> {
        val problems = ArrayList<String>()
        val notes = ArrayList<String>()

        var pfd: ParcelFileDescriptor? = null
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null

        var decoded = 0
        var kept = 0
        var status = DecodeStatus.COMPLETE
        var error: String? = null
        var lastPtsUs = Long.MIN_VALUE
        var lastGoodPtsUs = -1L
        var usedName: String? = codecName
        var retryable = true

        val expectedFrames = info.sampleCount

        // Timestamp bookkeeping: each container sample may be produced exactly once.
        val sortedPts = info.sortedPtsUs
        val produced = BooleanArray(sortedPts.size)
        var unexpectedPts = 0
        var orderViolations = 0
        var duplicateOutputs = 0
        var firstViolation: String? = null

        try {
            pfd = context.contentResolver.openFileDescriptor(info.uri, "r")
                ?: throw StopRetryException("Cannot open the selected file.")
            extractor = MediaExtractor().also { it.setDataSource(pfd.fileDescriptor) }
            extractor.selectTrack(info.trackIndex)
            val format = extractor.getTrackFormat(info.trackIndex)
            format.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
            )

            val c = if (codecName != null) MediaCodec.createByCodecName(codecName) else MediaCodec.createDecoderByType(info.mime)
            codec = c
            usedName = c.name
            c.configure(format, null, null, 0)
            c.start()
            notes.add("Decoder: ${c.name}")

            val bufInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var samplesQueued = 0
            var idleAfterInput = 0
            var outFormat: MediaFormat? = null
            var geometryDone = false
            var cropLeft = 0
            var cropTop = 0
            var visibleW = 0
            var visibleH = 0
            var lastProgressMs = 0L

            loop@ while (!outputDone) {
                if (cancelled) { status = DecodeStatus.CANCELLED; break }

                // ---- feed the decoder ----
                if (!inputDone) {
                    val inIdx = c.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = c.getInputBuffer(inIdx)!!
                        val size = extractor.sampleSize
                        if (size > buf.capacity()) {
                            throw IllegalStateException(
                                "Sample $samplesQueued is $size bytes, larger than the decoder input buffer (${buf.capacity()}).",
                            )
                        }
                        val n = if (size < 0) -1 else extractor.readSampleData(buf, 0)
                        if (n < 0) {
                            c.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            c.queueInputBuffer(inIdx, 0, n, extractor.sampleTime, 0)
                            samplesQueued++
                            extractor.advance()
                        }
                    }
                }

                // ---- drain the decoder ----
                val outIdx = c.dequeueOutputBuffer(bufInfo, 10_000)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (inputDone) {
                            idleAfterInput++
                            if (idleAfterInput > 500) {
                                throw IllegalStateException(
                                    "Decoder stopped producing frames after $decoded frames (no output for 5 s after end of input).",
                                )
                            }
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        outFormat = c.outputFormat
                    }
                    outIdx >= 0 -> {
                        idleAfterInput = 0
                        val isEos = (bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val isConfig = (bufInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        var stopNow = false

                        if (bufInfo.size > 0 && !isConfig) {
                            // This is one decoded frame.
                            val pts = bufInfo.presentationTimeUs

                            if (pts <= lastPtsUs) {
                                orderViolations++
                                if (firstViolation == null) {
                                    firstViolation = "frame #$decoded at $pts µs follows $lastPtsUs µs"
                                }
                            }
                            lastPtsUs = pts
                            val idx = lowerBound(sortedPts, pts)
                            var j = idx
                            while (j < sortedPts.size && sortedPts[j] == pts && produced[j]) j++
                            if (j < sortedPts.size && sortedPts[j] == pts) {
                                produced[j] = true
                            } else if (idx < sortedPts.size && sortedPts[idx] == pts) {
                                duplicateOutputs++
                            } else {
                                unexpectedPts++
                            }

                            val frameIndex = decoded
                            decoded++

                            if (frameIndex % interval == 0) {
                                val image: Image = c.getOutputImage(outIdx)
                                    ?: throw UnreadableOutputException(
                                        "This decoder does not expose decoded frames as readable images (frame $frameIndex).",
                                    )
                                try {
                                    val crop = image.cropRect
                                    if (!geometryDone) {
                                        val fmt = image.format
                                        val offset = when (fmt) {
                                            ImageFormat.YUV_420_888 -> 0
                                            IMAGE_FORMAT_P010 -> 1
                                            else -> throw UnreadableOutputException(
                                                "Unsupported decoder pixel layout (Image format $fmt).",
                                            )
                                        }
                                        if (offset == 1) {
                                            notes.add("10-bit source: reading the top 8 bits of each sample, no tone mapping.")
                                        }
                                        visibleW = if (crop.width() >= info.codedWidth) info.codedWidth else crop.width()
                                        visibleH = if (crop.height() >= info.codedHeight) info.codedHeight else crop.height()
                                        if (crop.width() != info.codedWidth || crop.height() != info.codedHeight) {
                                            problems.add(
                                                "Decoder crop ${crop.width()}×${crop.height()} differs from the container size " +
                                                    "${info.codedWidth}×${info.codedHeight}; using ${visibleW}×${visibleH}.",
                                            )
                                        }
                                        cropLeft = crop.left
                                        cropTop = crop.top
                                        val of = outFormat ?: try { c.outputFormat } catch (_: Throwable) { null }
                                        fun tag(key: String): Int? = when {
                                            of != null && of.containsKey(key) -> of.getInteger(key)
                                            format.containsKey(key) -> format.getInteger(key)
                                            else -> null
                                        }
                                        listener.onGeometry(
                                            FrameGeometry(
                                                visibleW, visibleH, cropLeft, cropTop, offset,
                                                tag(MediaFormat.KEY_COLOR_STANDARD),
                                                tag(MediaFormat.KEY_COLOR_RANGE),
                                                tag(MediaFormat.KEY_COLOR_TRANSFER),
                                                offset == 1,
                                            ),
                                        )
                                        geometryDone = true
                                    } else if (crop.left != cropLeft || crop.top != cropTop ||
                                        crop.width() < visibleW || crop.height() < visibleH
                                    ) {
                                        throw StopRetryException(
                                            "Frame geometry changed mid-stream at frame $frameIndex; this is not supported.",
                                        )
                                    }
                                    if (!listener.onFrame(image, kept, pts)) {
                                        stopNow = true
                                    }
                                } finally {
                                    image.close()
                                }
                                kept++
                                lastGoodPtsUs = pts
                                if (stopNow) status = DecodeStatus.STOPPED
                            }

                            val now = SystemClock.uptimeMillis()
                            if (now - lastProgressMs >= 100) {
                                lastProgressMs = now
                                listener.onProgress(decoded, kept, expectedFrames)
                            }
                        }

                        c.releaseOutputBuffer(outIdx, false)
                        if (stopNow) break@loop
                        if (isEos) outputDone = true
                    }
                }
            }
            listener.onProgress(decoded, kept, expectedFrames)
        } catch (t: StopRetryException) {
            retryable = false
            error = t.message
            status = if (kept > 0) DecodeStatus.FAILED_PARTIAL else DecodeStatus.FAILED
        } catch (t: Throwable) {
            val where = if (decoded > 0) " (after $decoded decoded frames, last good frame at $lastGoodPtsUs µs)" else ""
            error = (if (t is OutOfMemoryError) "Out of memory" else t.javaClass.simpleName + ": " + (t.message ?: "")) + where
            status = if (kept > 0) DecodeStatus.FAILED_PARTIAL else DecodeStatus.FAILED
        } finally {
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            try { extractor?.release() } catch (_: Throwable) {}
            try { pfd?.close() } catch (_: Throwable) {}
        }

        // ---- frame accounting (only meaningful when the whole stream was read) ----
        if (status == DecodeStatus.COMPLETE) {
            if (decoded != expectedFrames) {
                problems.add(
                    "Decoder produced $decoded frames but the file contains $expectedFrames. " +
                        "The output has one entry per decoded frame, so it does not match the file's frame count.",
                )
            }
            val missing = produced.count { !it }
            if (missing > 0) {
                val first = sortedPts.indices.filter { !produced[it] }.take(5)
                    .joinToString(", ") { String.format(Locale.US, "%.3f s", sortedPts[it] / 1_000_000.0) }
                problems.add("$missing frame(s) in the file never came out of the decoder (first at: $first).")
            }
            if (unexpectedPts > 0) problems.add("$unexpectedPts decoded frame(s) had timestamps that are not in the file.")
            if (duplicateOutputs > 0) problems.add("$duplicateOutputs frame(s) were output more than once.")
        }
        if (orderViolations > 0) {
            problems.add("$orderViolations frame(s) arrived out of presentation order, first: $firstViolation.")
        }
        if (error != null && status != DecodeStatus.CANCELLED) {
            problems.add("Processing failed: $error")
        }

        val retry = retryable && kept == 0 && error != null && status != DecodeStatus.CANCELLED
        return Pair(
            DecodeOutcome(status, decoded, kept, problems, notes, error, usedName),
            retry,
        )
    }

    private fun lowerBound(a: LongArray, key: Long): Int {
        var lo = 0
        var hi = a.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (a[mid] < key) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private companion object {
        /** ImageFormat.YCBCR_P010 (API 33); the literal avoids a version check. */
        const val IMAGE_FORMAT_P010 = 0x36
    }
}

class ColorChoice(val matrix: YuvMatrix, val fullRange: Boolean, val origin: String)

/** Picks the YUV matrix and range from the stream's own tags, falling back to resolution-based defaults. */
fun chooseColor(standard: Int?, range: Int?, height: Int): ColorChoice {
    var origin = "from stream"
    val matrix = when (standard) {
        MediaFormat.COLOR_STANDARD_BT709 -> YuvMatrix.BT709
        MediaFormat.COLOR_STANDARD_BT601_PAL, MediaFormat.COLOR_STANDARD_BT601_NTSC -> YuvMatrix.BT601
        MediaFormat.COLOR_STANDARD_BT2020 -> YuvMatrix.BT2020
        else -> {
            origin = "matrix not tagged, assumed by resolution"
            if (height >= 720) YuvMatrix.BT709 else YuvMatrix.BT601
        }
    }
    val full = range == MediaFormat.COLOR_RANGE_FULL
    if (range == null) origin += "; range not tagged, assumed limited"
    return ColorChoice(matrix, full, origin)
}

fun planeViews(image: Image): Triple<PlaneView, PlaneView, PlaneView> {
    val p = image.planes
    return Triple(
        PlaneView(p[0].buffer, p[0].rowStride, p[0].pixelStride),
        PlaneView(p[1].buffer, p[1].rowStride, p[1].pixelStride),
        PlaneView(p[2].buffer, p[2].rowStride, p[2].pixelStride),
    )
}
