package com.centerline.slitscan

import android.content.Context
import android.media.Image
import com.centerline.slitscan.core.CanonicalFrame
import com.centerline.slitscan.core.CubeLayout
import com.centerline.slitscan.core.CubeSpool
import com.centerline.slitscan.core.FramePreview
import com.centerline.slitscan.core.PhotoAssembler
import com.centerline.slitscan.core.ScanVideoPlan
import java.io.File

class ScanVideoConfig(
    /** 1 = every frame, 2 = every 2nd, ... */
    val interval: Int,
    /** 1 = a photo for every column, 2 = every 2nd column, ... */
    val colStep: Int,
    val fps: Int,
    /** Bits per pixel per frame used to choose the bit rate. */
    val bitsPerPixel: Double,
    /** 0 = as many as storage allows. A positive value forces several decode passes (used by tests). */
    val maxPhotosPerPass: Int = 0,
)

enum class VideoStatus { COMPLETE, CANCELLED, FAILED }

class ScanVideoResult(
    val status: VideoStatus,
    val outFile: File?,
    val videoW: Int,
    val videoH: Int,
    val photos: Int,
    val keptFrames: Int,
    val framesDecoded: Int,
    val framesInContainer: Int,
    val passes: Int,
    val problems: List<String>,
    val notes: List<String>,
    val error: String?,
)

class VideoProgress(val label: String, val fraction: Float)

class Preflight(
    val plan: ScanVideoPlan,
    /** Interval actually used: the requested one, raised if the photos would be wider than the encoder allows. */
    val interval: Int,
    val requestedInterval: Int,
    val maxWidth: Int,
    val bitrate: Long,
    val photosPerPass: Int,
    val passes: Int,
    val videoBytes: Long,
)

/**
 * "A photo for every scan line, then a video of the photos."
 *
 * Photo k is the slit-scan of the whole clip at column k. Instead of scanning the clip once per
 * column, the clip is decoded once; every frame's columns are spooled to disk grouped by column
 * (a transposition of the video cube), and each group is then turned into photos that go straight
 * into the video encoder. If storage is short the photos are split into several decode passes.
 */
class ScanVideoProcessor(
    private val context: Context,
    private val info: VideoInfo,
    private val cfg: ScanVideoConfig,
) {
    @Volatile
    private var cancelFlag = false

    @Volatile
    private var decoderRef: FrameDecoder? = null

    var cancelled: Boolean
        get() = cancelFlag
        set(v) { cancelFlag = v; decoderRef?.cancelled = v }

    companion object {
        private const val MAX_PASS_BUFFER = 64L shl 20

        fun evenUp(n: Int) = (n + 1) and 1.inv()
        fun alignUp(n: Int, a: Int) = (n + a - 1) / a * a

        fun bitrateFor(w: Int, h: Int, fps: Int, bpp: Double): Long =
            (bpp * w * h * fps).toLong().coerceIn(1_000_000L, 200_000_000L)

        fun preflight(info: VideoInfo, cfg: ScanVideoConfig, freeBytes: Long): Preflight {
            // A video frame (= one photo) is as wide as the number of kept frames, and encoders have a maximum width.
            val maxW = VideoWriter.maxSupportedWidth(evenUp(info.displayHeight))
            val needed = if (maxW in 1 until Int.MAX_VALUE) (info.sampleCount + maxW - 1) / maxW else 1
            val interval = maxOf(cfg.interval, needed)
            val plan = ScanVideoPlan(info.displayWidth, info.displayHeight, info.sampleCount, interval, cfg.colStep, cfg.fps)
            val bitrate = bitrateFor(evenUp(plan.keptFrames), evenUp(plan.displayH), cfg.fps, cfg.bitsPerPixel)
            val videoBytes = plan.videoBytes(bitrate)
            var per = plan.photosPerPass(freeBytes, 2 * videoBytes + (256L shl 20))
            if (per > 0) per = minOf(per.toLong(), maxOf(1L, MAX_PASS_BUFFER / plan.layout.recLen)).toInt()
            if (per > 0 && cfg.maxPhotosPerPass > 0) per = minOf(per, cfg.maxPhotosPerPass)
            return Preflight(plan, interval, cfg.interval, maxW, bitrate, per, plan.passes(per), videoBytes)
        }
    }

    fun run(
        workDir: File,
        outFile: File,
        onProgress: (VideoProgress) -> Unit,
        onPreview: (FramePreview.Result) -> Unit,
    ): ScanVideoResult {
        val notes = ArrayList<String>()
        var problems: List<String> = emptyList()
        var writer: VideoWriter? = null
        var spool: CubeSpool? = null
        var finished = false
        val report = onProgress

        var framesDecoded = 0
        var keptFrames = 0
        var passes = 0
        var vw = 0
        var vh = 0
        var photos = 0

        fun cancelNow(): ScanVideoResult {
            try { writer?.abort() } catch (_: Throwable) {}
            writer = null
            return cancelledResult(outFile, vw, vh, photos, keptFrames, framesDecoded, passes, notes)
        }

        try {
            workDir.mkdirs()
            workDir.listFiles()?.forEach { it.delete() }
            outFile.parentFile?.mkdirs()

            val pre = preflight(info, cfg, workDir.usableSpace)
            val decoder = FrameDecoder(context, info, pre.interval)
            decoder.cancelled = cancelFlag
            decoderRef = decoder
            if (pre.interval != pre.requestedInterval) {
                notes.add(
                    "Frame interval raised from ${pre.requestedInterval} to ${pre.interval}: this phone's video encoder " +
                        "allows photos at most ${pre.maxWidth} px wide, and every frame would make them ${info.sampleCount} px wide.",
                )
            }
            photos = pre.plan.photos
            passes = pre.passes
            if (pre.photosPerPass <= 0) {
                throw StopRetryException(
                    "Not enough free storage: even one pass of one photo does not fit. " +
                        "Free ${ScanVideoPlan.humanBytes(workDir.usableSpace)}. Use a larger frame interval.",
                )
            }
            val planEnd = { pass: Int -> minOf(photos, (pass + 1) * pre.photosPerPass) }

            // Encoder sanity check with the estimated size, before spending minutes decoding.
            val estW = evenUp(pre.plan.keptFrames)
            val estH = evenUp(pre.plan.displayH)
            if (VideoWriter.candidates(estW, estH).isEmpty() &&
                VideoWriter.candidates(alignUp(estW, 16), alignUp(estH, 16)).isEmpty() &&
                VideoWriter.candidates(maxOf(alignUp(estW, 16), 64), alignUp(estH, 16)).isEmpty()
            ) {
                throw StopRetryException(VideoWriter.describeLimits(estW, estH))
            }

            var layout: CubeLayout? = null
            var assembler: PhotoAssembler? = null
            var frameBuf = ByteArray(0)
            var groupBuf: ByteArray? = null
            var color: ColorChoice? = null
            var pinnedDecoder: String? = null
            var firstPassKept = -1
            var photoIndex = 0
            var lastPreviewMs = 0L

            for (pass in 0 until passes) {
                if (cancelled) return cancelNow()
                val a = pass * pre.photosPerPass
                val b = planEnd(pass)
                val passLabel = if (passes > 1) "Pass ${pass + 1} of $passes: " else ""
                val base = pass.toFloat() / passes
                val slice = 1f / passes

                // ------------------------------------------------ decode and spool
                var canonical: CanonicalFrame? = null
                var geometry: FrameGeometry? = null
                val spoolDir = File(workDir, "spool")

                val listener = object : FrameListener {
                    override fun onAttemptStart() {
                        try { spool?.deleteFiles() } catch (_: Throwable) {}
                        spool = null
                        canonical = null
                        geometry = null
                    }

                    override fun onGeometry(g: FrameGeometry) {
                        geometry = g
                        val dw = com.centerline.slitscan.core.ColumnMapper.displayWidth(g.visibleW, g.visibleH, info.rotation)
                        val dh = com.centerline.slitscan.core.ColumnMapper.displayHeight(g.visibleW, g.visibleH, info.rotation)
                        val lay = layout
                        if (lay == null) {
                            layout = CubeLayout(dw, dh, cfg.colStep)
                            if (layout!!.photos != photos) {
                                photos = layout!!.photos
                                throw StopRetryException(
                                    "The decoder reports a different picture size (${dw}×$dh) than the file header; please try again.",
                                )
                            }
                        } else if (lay.displayW != dw || lay.displayH != dh) {
                            throw StopRetryException("Picture size changed between passes.")
                        }
                        val l = layout!!
                        val gsz = CubeSpool.chooseGroupSize(pre.plan.keptFrames, l.recLen, b - a)
                        spoolDir.deleteRecursively()
                        spool = CubeSpool(spoolDir, l, g.visibleW, g.visibleH, info.rotation, a, b, gsz)
                        canonical = CanonicalFrame(g.visibleW, g.visibleH)
                    }

                    override fun onFrame(image: Image, keptIndex: Int, ptsUs: Long): Boolean {
                        val g = geometry!!
                        val (py, pu, pv) = planeViews(image)
                        val cf = canonical!!
                        cf.load(py, pu, pv, g.cropLeft, g.cropTop, g.sampleByteOffset)
                        spool!!.addFrame(cf)
                        return true
                    }

                    override fun onProgress(decoded: Int, kept: Int, expected: Int) {
                        val f = if (expected > 0) decoded.toFloat() / expected else 0f
                        report(
                            VideoProgress(
                                "${passLabel}reading frames: $decoded / $expected",
                                base + slice * 0.5f * f.coerceIn(0f, 1f),
                            ),
                        )
                    }
                }

                val outcome = decoder.run(listener, pinnedDecoder)
                try { spool?.close() } catch (t: Throwable) {
                    throw IllegalStateException("Could not finish writing working data: ${t.message}")
                }
                if (pass == 0) {
                    problems = outcome.problems
                    notes.addAll(outcome.notes)
                    framesDecoded = outcome.decoded
                    keptFrames = outcome.kept
                    firstPassKept = outcome.kept
                    pinnedDecoder = outcome.decoderName
                }
                when (outcome.status) {
                    DecodeStatus.COMPLETE -> {}
                    DecodeStatus.CANCELLED -> return cancelNow()
                    else -> throw IllegalStateException(outcome.error ?: "Decoding failed")
                }
                if (outcome.kept != firstPassKept) {
                    throw IllegalStateException(
                        "The video decoded to ${outcome.kept} frames this time but $firstPassKept on the first pass; the result would be inconsistent.",
                    )
                }
                if (outcome.kept == 0) throw IllegalStateException("No frames were decoded.")

                val sp = spool!!
                val lay = layout!!
                val g = geometry!!

                // ------------------------------------------------ start the encoder once (after the first pass)
                if (writer == null) {
                    color = chooseColor(g.colorStandard, g.colorRange, g.visibleH)
                    var started: VideoWriter? = null
                    var canvasErr: Throwable? = null
                    val widths = listOf(evenUp(keptFrames), alignUp(keptFrames, 16), maxOf(alignUp(keptFrames, 16), 64)).distinct()
                    val heights = listOf(evenUp(lay.displayH), alignUp(lay.displayH, 16)).distinct()
                    val combos = widths.flatMap { w -> heights.map { h -> w to h } }.sortedBy { it.first.toLong() * it.second }
                    val bitrate = bitrateFor(widths.first(), heights.first(), cfg.fps, cfg.bitsPerPixel)
                    for ((cw, chh) in combos) {
                        val w = VideoWriter(cw, chh, cfg.fps, bitrate, g.colorStandard, g.colorRange, g.colorTransfer, outFile)
                        try {
                            w.start()
                            started = w
                            vw = cw
                            vh = chh
                            break
                        } catch (t: StopRetryException) {
                            canvasErr = t
                        }
                    }
                    if (started == null) throw canvasErr ?: IllegalStateException("No usable video encoder")
                    writer = started
                    assembler = PhotoAssembler(lay, keptFrames, vw, vh, color!!.fullRange)
                    frameBuf = ByteArray(assembler!!.frameBytes)
                    notes.add("Encoder: ${started.codecName} (${started.mime}), ${started.actualBitrate / 1000} kbit/s")
                    notes.add("Colour: ${color!!.matrix.name}, ${if (color!!.fullRange) "full" else "limited"} range (${color!!.origin})")
                    if (vw != keptFrames || vh != lay.displayH) {
                        notes.add(
                            "Canvas ${vw}×$vh: the photos are ${keptFrames}×${lay.displayH}; the extra area is black " +
                                "(needed by the encoder). Nothing is stretched.",
                        )
                    }
                    notes.add("Passes over the video: $passes")
                }
                val wr = writer!!
                val asm = assembler!!

                // ------------------------------------------------ build photos and encode them
                for (gi in 0 until sp.groups) {
                    val data = sp.readGroup(gi, groupBuf)
                    groupBuf = data
                    val cols = sp.groupColumns(gi)
                    for (j in 0 until cols) {
                        if (cancelled) return cancelNow()
                        asm.build(data, cols, j, frameBuf)
                        wr.writeFrame(frameBuf, photoIndex.toLong() * 1_000_000L / cfg.fps)
                        photoIndex++

                        val now = System.currentTimeMillis()
                        if (now - lastPreviewMs > 400) {
                            lastPreviewMs = now
                            onPreview(FramePreview.render(frameBuf, vw, vh, keptFrames, lay.displayH, color!!.matrix, color!!.fullRange))
                            val done = (photoIndex - a).toFloat() / (b - a)
                            report(
                                VideoProgress(
                                    "${passLabel}encoding photo $photoIndex / $photos",
                                    base + slice * (0.5f + 0.5f * done.coerceIn(0f, 1f)),
                                ),
                            )
                        }
                    }
                }
                sp.deleteFiles()
                spool = null
                File(workDir, "spool").deleteRecursively()
            }

            val wr = writer ?: throw IllegalStateException("No video was produced.")
            report(VideoProgress("finishing video file…", 0.99f))
            val written = wr.finish()
            finished = true
            writer = null
            if (written != photos) {
                throw IllegalStateException("Wrote $written video frames but expected $photos photos.")
            }
            return ScanVideoResult(
                VideoStatus.COMPLETE, outFile, vw, vh, photos, keptFrames, framesDecoded, info.sampleCount,
                passes, problems, notes, null,
            )
        } catch (t: Throwable) {
            val msg = if (t is OutOfMemoryError) "Out of memory" else (t.message ?: t.javaClass.simpleName)
            try { writer?.abort() } catch (_: Throwable) {}
            if (!finished) outFile.delete()
            return ScanVideoResult(
                VideoStatus.FAILED, null, vw, vh, photos, keptFrames, framesDecoded, info.sampleCount,
                passes, problems + "Processing failed: $msg", notes, msg,
            )
        } finally {
            try { spool?.deleteFiles() } catch (_: Throwable) {}
            try { File(workDir, "spool").deleteRecursively() } catch (_: Throwable) {}
        }
    }

    private fun cancelledResult(
        outFile: File, vw: Int, vh: Int, photos: Int, kept: Int, decoded: Int, passes: Int, notes: List<String>,
    ): ScanVideoResult {
        outFile.delete()
        return ScanVideoResult(
            VideoStatus.CANCELLED, null, vw, vh, photos, kept, decoded, info.sampleCount, passes,
            emptyList(), notes, null,
        )
    }
}
