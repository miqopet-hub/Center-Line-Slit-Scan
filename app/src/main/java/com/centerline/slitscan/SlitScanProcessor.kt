package com.centerline.slitscan

import android.content.Context
import android.media.Image
import com.centerline.slitscan.core.ColumnMapper
import com.centerline.slitscan.core.ColumnPlan
import com.centerline.slitscan.core.ColumnSpool
import com.centerline.slitscan.core.PreviewBuilder
import com.centerline.slitscan.core.YuvToRgb
import java.io.File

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
 * Single slit-scan photo: one column of every kept frame, appended left to right
 * into a disk spool that is later written as a lossless PNG.
 */
class SlitScanProcessor(
    private val context: Context,
    private val info: VideoInfo,
    private val cfg: ScanConfig,
) {
    private val decoder = FrameDecoder(context, info, cfg.interval)

    var cancelled: Boolean
        get() = decoder.cancelled
        set(v) { decoder.cancelled = v }

    /** Display-only preview, readable from the UI thread while processing runs. */
    @Volatile
    var currentPreview: PreviewBuilder? = null
        private set

    fun run(spoolDir: File, onProgress: (Progress) -> Unit): ScanResult {
        val interval = cfg.interval.coerceAtLeast(1)
        val expectedColumns = run {
            val byFrames = (info.sampleCount + interval - 1) / interval
            if (cfg.maxWidth > 0) minOf(byFrames, cfg.maxWidth) else byFrames
        }

        var spool: ColumnSpool? = null
        var preview: PreviewBuilder? = null
        var plan: ColumnPlan? = null
        var reader: YuvToRgb? = null
        var rgb = ByteArray(0)
        var geometry: FrameGeometry? = null
        var height = 0
        var columnX = 0
        var displayW = info.displayWidth
        var columns = 0
        val extraNotes = ArrayList<String>()
        var spoolError: String? = null
        val report = onProgress

        val listener = object : FrameListener {
            override fun onAttemptStart() {
                try { spool?.deleteFiles() } catch (_: Throwable) {}
                spool = null
                preview = null
                currentPreview = null
                plan = null
                reader = null
                geometry = null
                columns = 0
                extraNotes.clear()
                spoolDir.listFiles()?.forEach { it.delete() }
            }

            override fun onGeometry(g: FrameGeometry) {
                geometry = g
                displayW = ColumnMapper.displayWidth(g.visibleW, g.visibleH, info.rotation)
                height = ColumnMapper.displayHeight(g.visibleW, g.visibleH, info.rotation)
                columnX = ColumnMapper.columnX(displayW, cfg.positionPermille)
                plan = ColumnMapper.plan(g.visibleW, g.visibleH, info.rotation, columnX)

                val needBytes = expectedColumns.toLong() * height * 3
                val free = spoolDir.apply { mkdirs() }.usableSpace
                if (needBytes + (64L shl 20) > free) {
                    throw StopRetryException(
                        "Not enough free storage for the working data: need about " +
                            "${needBytes shr 20} MB, ${free shr 20} MB free.",
                    )
                }
                spool = ColumnSpool(spoolDir, height)
                preview = PreviewBuilder(height, expectedColumns).also { currentPreview = it }
                rgb = ByteArray(height * 3)

                val color = chooseColor(g.colorStandard, g.colorRange, g.visibleH)
                reader = YuvToRgb(color.matrix, color.fullRange)
                extraNotes.add("Color: ${color.matrix.name}, ${if (color.fullRange) "full" else "limited"} range (${color.origin})")
                extraNotes.add("Scan column: x = $columnX of $displayW (display orientation)")
            }

            override fun onFrame(image: Image, keptIndex: Int, ptsUs: Long): Boolean {
                val g = geometry!!
                val (py, pu, pv) = planeViews(image)
                reader!!.readColumn(py, pu, pv, g.cropLeft, g.cropTop, g.sampleByteOffset, plan!!, rgb)
                spool!!.append(rgb)
                preview!!.addColumn(columns, rgb)
                columns++
                return !(cfg.maxWidth > 0 && columns >= cfg.maxWidth)
            }

            override fun onProgress(decoded: Int, kept: Int, expected: Int) {
                report(Progress(decoded, columns, expected))
            }
        }

        val outcome = decoder.run(listener)

        val problems = ArrayList(outcome.problems)
        try {
            spool?.close()
        } catch (t: Throwable) {
            spoolError = t.message
            problems.add("Could not finish writing working data: ${t.message}")
        }

        var status = when (outcome.status) {
            DecodeStatus.COMPLETE -> ScanStatus.COMPLETE
            DecodeStatus.STOPPED -> ScanStatus.STOPPED_AT_MAX_WIDTH
            DecodeStatus.CANCELLED -> ScanStatus.CANCELLED
            DecodeStatus.FAILED_PARTIAL -> ScanStatus.FAILED_PARTIAL
            DecodeStatus.FAILED -> ScanStatus.FAILED
        }
        if (spoolError != null && (status == ScanStatus.COMPLETE || status == ScanStatus.STOPPED_AT_MAX_WIDTH)) {
            status = ScanStatus.FAILED
        }

        return ScanResult(
            status = status,
            spool = if (columns > 0) spool else null,
            columns = columns,
            height = height,
            columnX = columnX,
            displayWidth = displayW,
            framesDecoded = outcome.decoded,
            framesInContainer = info.sampleCount,
            problems = problems,
            notes = outcome.notes + extraNotes,
            error = outcome.error ?: spoolError,
            preview = preview,
        )
    }
}
