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
import com.centerline.slitscan.core.ColumnMapper
import com.centerline.slitscan.core.ColumnPlan
import com.centerline.slitscan.core.ColumnSpool
import com.centerline.slitscan.core.PlaneView
import com.centerline.slitscan.core.PreviewBuilder
import com.centerline.slitscan.core.YuvMatrix
import com.centerline.slitscan.core.YuvToRgb
import java.io.File
import java.util.Locale

class ScanConfig(
    /** Scan position in permille of the displayed width, 0..1000. */
    val positionPermille: Int,
    /** 1 = every frame, 2 = every 2nd, ... */
    val interval: Int,
    /** 0 = unlimited. Processing stops once this many columns exist. */
    val maxWidth: Int,
)

enum class ScanStatus { COMPLETE, STOPPED_AT_MAX_WIDTH, CANCELLED, FAILED_PARTIAL, FAILED }

class ScanResult(
    val status: ScanStatus,
    val spool: ColumnSpool?,
    val columns: Int,
    val height: Int,
    val columnX: Int,
    val displayWidth: Int,
    val framesDecoded: Int,
    val framesInContainer: Int,
    /** Things that mean the output may not contain one column per source frame. */
    val problems: List<String>,
    /** Informational lines (color matrix used, etc.). */
    val notes: List<String>,
    val error: String?,
    val preview: PreviewBuilder?,
)

class Progress(val framesDecoded: Int, val columns: Int, val expectedFrames: Int)

/**
 * Streaming slit-scan: MediaExtractor -> MediaCodec (ByteBuffer output) ->
 * read ONE column of each decoded frame -> append to the disk spool -> release.
 *
 * Frames are taken in decoder output order, which is presentation order. The
 * output timestamps are checked against the container's samples so a missing,
 * duplicated or out-of-order frame is reported rather than hidden.
 */
class SlitScanProcessor(
    private val context: Context,
    private val info: VideoInfo,
    private val cfg: ScanConfig,
) {
    @Volatile
    var cancelled = false

    /** Display-only preview, readable from the UI thread while processing runs. */
    @Volatile
    var currentPreview: PreviewBuilder? = null
        private set

    /**
     * Hardware decoders on some phones output vendor-specific (e.g. tiled) layouts that
     * cannot be read as a plain image. If nothing could be read at all, the next decoder
     * for the same format (software decoders last) is tried automatically.
     */
    fun run(spoolDir: File, onProgress: (Progress) -> Unit): ScanResult {
        val candidates: List<String?> = decoderCandidates().ifEmpty { listOf(null) }
        val tried = ArrayList<String>()
        var last: ScanResult? = null
        for (name in candidates) {
            if (cancelled) break
            spoolDir.listFiles()?.forEach { it.delete() }
            val (res, retry) = attempt(spoolDir, onProgress, name)
            if (name != null) tried.add(name)
            last = res
            if (!retry) break
        }
        val r = last ?: return ScanResult(
            ScanStatus.CANCELLED, null, 0, 0, 0, info.displayWidth, 0, info.sampleCount,
            emptyList(), emptyList(), null, null,
        )
        return if (tried.size > 1) {
            ScanResult(
                r.status, r.spool, r.columns, r.height, r.columnX, r.displayWidth, r.framesDecoded,
                r.framesInContainer, r.problems, r.notes + "Decoders tried: ${tried.joinToString(", ")}", r.error, r.preview,
            )
        } else r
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

    private fun attempt(spoolDir: File, onProgress: (Progress) -> Unit, codecName: String?): Pair<ScanResult, Boolean> {
        val problems = ArrayList<String>()
        val notes = ArrayList<String>()

        var pfd: ParcelFileDescriptor? = null
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        var spool: ColumnSpool? = null
        var preview: PreviewBuilder? = null

        var decoded = 0
        var columns = 0
        var height = 0
        var columnX = 0
        var displayW = info.displayWidth
        var status = ScanStatus.COMPLETE
        var error: String? = null
        var lastPtsUs = Long.MIN_VALUE
        var lastGoodPtsUs = -1L

        val expectedFrames = info.sampleCount
        val interval = cfg.interval.coerceAtLeast(1)
        val expectedColumns = run {
            val byFrames = (expectedFrames + interval - 1) / interval
            if (cfg.maxWidth > 0) minOf(byFrames, cfg.maxWidth) else byFrames
        }

        // Timestamp bookkeeping: each container sample may be produced exactly once.
        val sortedPts = info.sortedPtsUs
        val produced = BooleanArray(sortedPts.size)
        var unexpectedPts = 0
        var orderViolations = 0
        var duplicateOutputs = 0
        var firstViolation: String? = null

        try {
            pfd = context.contentResolver.openFileDescriptor(info.uri, "r")
                ?: throw IllegalStateException("Cannot open the selected file.")
            extractor = MediaExtractor().also { it.setDataSource(pfd.fileDescriptor) }
            extractor.selectTrack(info.trackIndex)
            val format = extractor.getTrackFormat(info.trackIndex)
            format.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
            )

            val c = if (codecName != null) MediaCodec.createByCodecName(codecName) else MediaCodec.createDecoderByType(info.mime)
            codec = c
            c.configure(format, null, null, 0)
            c.start()
            notes.add("Decoder: ${c.name}")

            val bufInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var samplesQueued = 0
            var idleAfterInput = 0
            var outFormat: MediaFormat? = null

            var plan: ColumnPlan? = null
            var reader: YuvToRgb? = null
            var rgb = ByteArray(0)
            var cropLeft = 0
            var cropTop = 0
            var sampleByteOffset = 0
            var visibleW = 0
            var visibleH = 0
            var lastProgressMs = 0L

            loop@ while (!outputDone) {
                if (cancelled) { status = ScanStatus.CANCELLED; break }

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
                                    firstViolation = "frame #$decoded at ${pts} µs follows ${lastPtsUs} µs"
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
                                    if (plan == null) {
                                        // ---- first frame: learn geometry and color ----
                                        val fmt = image.format
                                        sampleByteOffset = when (fmt) {
                                            ImageFormat.YUV_420_888 -> 0
                                            IMAGE_FORMAT_P010 -> 1
                                            else -> throw UnreadableOutputException(
                                                "Unsupported decoder pixel layout (Image format $fmt).",
                                            )
                                        }
                                        if (fmt == IMAGE_FORMAT_P010) {
                                            notes.add("10-bit source: reading the top 8 bits of each sample, no tone mapping.")
                                        }
                                        val crop = image.cropRect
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

                                        displayW = ColumnMapper.displayWidth(visibleW, visibleH, info.rotation)
                                        height = ColumnMapper.displayHeight(visibleW, visibleH, info.rotation)
                                        columnX = ColumnMapper.columnX(displayW, cfg.positionPermille)
                                        plan = ColumnMapper.plan(visibleW, visibleH, info.rotation, columnX)

                                        val needBytes = expectedColumns.toLong() * height * 3
                                        val free = spoolDir.apply { mkdirs() }.usableSpace
                                        if (needBytes + (64L shl 20) > free) {
                                            throw IllegalStateException(
                                                "Not enough free storage for the working data: need about " +
                                                    "${needBytes shr 20} MB, ${free shr 20} MB free.",
                                            )
                                        }
                                        spool = ColumnSpool(spoolDir, height)
                                        preview = PreviewBuilder(height, expectedColumns)
                                        currentPreview = preview
                                        rgb = ByteArray(height * 3)

                                        val (matrix, full, origin) = chooseColor(outFormat, format, visibleH)
                                        reader = YuvToRgb(matrix, full)
                                        notes.add(
                                            "Color: ${matrix.name}, ${if (full) "full" else "limited"} range ($origin)",
                                        )
                                        notes.add("Scan column: x = $columnX of $displayW (display orientation)")
                                    } else {
                                        val crop = image.cropRect
                                        if (crop.left != cropLeft || crop.top != cropTop ||
                                            crop.width() < visibleW || crop.height() < visibleH
                                        ) {
                                            throw IllegalStateException(
                                                "Frame geometry changed mid-stream at frame $frameIndex; this is not supported.",
                                            )
                                        }
                                    }

                                    val p = image.planes
                                    reader!!.readColumn(
                                        PlaneView(p[0].buffer, p[0].rowStride, p[0].pixelStride),
                                        PlaneView(p[1].buffer, p[1].rowStride, p[1].pixelStride),
                                        PlaneView(p[2].buffer, p[2].rowStride, p[2].pixelStride),
                                        cropLeft, cropTop, sampleByteOffset, plan!!, rgb,
                                    )
                                } finally {
                                    image.close()
                                }
                                spool!!.append(rgb)
                                preview!!.addColumn(columns, rgb)
                                columns++
                                lastGoodPtsUs = pts

                                if (cfg.maxWidth > 0 && columns >= cfg.maxWidth) {
                                    status = ScanStatus.STOPPED_AT_MAX_WIDTH
                                    stopNow = true
                                }
                            }

                            val now = SystemClock.uptimeMillis()
                            if (now - lastProgressMs >= 100) {
                                lastProgressMs = now
                                onProgress(Progress(decoded, columns, expectedFrames))
                            }
                        }

                        c.releaseOutputBuffer(outIdx, false)
                        if (stopNow) break@loop
                        if (isEos) outputDone = true
                    }
                }
            }
            onProgress(Progress(decoded, columns, expectedFrames))
        } catch (t: Throwable) {
            val where = if (decoded > 0) " (after $decoded decoded frames, last good frame at ${lastGoodPtsUs} µs)" else ""
            error = (if (t is OutOfMemoryError) "Out of memory" else t.javaClass.simpleName + ": " + (t.message ?: "")) + where
            status = if (columns > 0) ScanStatus.FAILED_PARTIAL else ScanStatus.FAILED
        } finally {
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            try { extractor?.release() } catch (_: Throwable) {}
            try { pfd?.close() } catch (_: Throwable) {}
            try { spool?.close() } catch (t: Throwable) {
                problems.add("Could not finish writing working data: ${t.message}")
                if (status == ScanStatus.COMPLETE || status == ScanStatus.STOPPED_AT_MAX_WIDTH) status = ScanStatus.FAILED
            }
        }

        // ---- frame accounting (only meaningful when the whole stream was read) ----
        if (status == ScanStatus.COMPLETE) {
            if (decoded != expectedFrames) {
                problems.add(
                    "Decoder produced $decoded frames but the file contains $expectedFrames. " +
                        "The output has one column per decoded frame, so it does not match the file's frame count.",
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
        if (error != null && status != ScanStatus.CANCELLED) {
            problems.add("Processing failed: $error")
        }

        val retryNextDecoder = columns == 0 && error != null && status != ScanStatus.CANCELLED
        val result = ScanResult(
            status = status,
            spool = if (columns > 0) spool else null,
            columns = columns,
            height = height,
            columnX = columnX,
            displayWidth = displayW,
            framesDecoded = decoded,
            framesInContainer = expectedFrames,
            problems = problems,
            notes = notes,
            error = error,
            preview = preview,
        )
        return Pair(result, retryNextDecoder)
    }

    private data class ColorChoice(val matrix: YuvMatrix, val fullRange: Boolean, val origin: String)

    private fun chooseColor(out: MediaFormat?, track: MediaFormat, height: Int): ColorChoice {
        fun intOf(key: String): Int? =
            when {
                out != null && out.containsKey(key) -> out.getInteger(key)
                track.containsKey(key) -> track.getInteger(key)
                else -> null
            }

        val std = intOf(MediaFormat.KEY_COLOR_STANDARD)
        val range = intOf(MediaFormat.KEY_COLOR_RANGE)

        val matrix: YuvMatrix
        var origin = "from stream"
        when (std) {
            MediaFormat.COLOR_STANDARD_BT709 -> matrix = YuvMatrix.BT709
            MediaFormat.COLOR_STANDARD_BT601_PAL, MediaFormat.COLOR_STANDARD_BT601_NTSC -> matrix = YuvMatrix.BT601
            MediaFormat.COLOR_STANDARD_BT2020 -> matrix = YuvMatrix.BT2020
            else -> {
                matrix = if (height >= 720) YuvMatrix.BT709 else YuvMatrix.BT601
                origin = "matrix not tagged, assumed by resolution"
            }
        }
        val full = range == MediaFormat.COLOR_RANGE_FULL
        if (range == null) origin += "; range not tagged, assumed limited"
        return ColorChoice(matrix, full, origin)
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
