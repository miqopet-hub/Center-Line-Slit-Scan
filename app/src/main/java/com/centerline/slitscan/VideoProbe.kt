package com.centerline.slitscan

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import com.centerline.slitscan.core.ColumnMapper
import java.util.Locale

/**
 * Everything learned about the video *without decoding it*:
 * stream metadata plus the presentation timestamp of every container sample,
 * read by walking the MediaExtractor. The sample count is the number of frames
 * the decoder is expected to produce, and the timestamps are later compared
 * with what the decoder actually outputs.
 */
class VideoInfo(
    val uri: Uri,
    val displayName: String,
    val mime: String,
    val trackIndex: Int,
    /** Width/height of the stored (unrotated) frame, from the container. */
    val codedWidth: Int,
    val codedHeight: Int,
    /** Clockwise display rotation: 0, 90, 180 or 270. */
    val rotation: Int,
    val durationUs: Long,
    val declaredFps: Float?,
    /** PTS (microseconds) of every sample, sorted ascending. */
    val sortedPtsUs: LongArray,
    val colorTransfer: Int?,
) {
    val displayWidth: Int get() = ColumnMapper.displayWidth(codedWidth, codedHeight, rotation)
    val displayHeight: Int get() = ColumnMapper.displayHeight(codedWidth, codedHeight, rotation)
    val sampleCount: Int get() = sortedPtsUs.size

    private val deltas: LongArray by lazy {
        if (sortedPtsUs.size < 2) LongArray(0)
        else LongArray(sortedPtsUs.size - 1) { sortedPtsUs[it + 1] - sortedPtsUs[it] }
    }

    val duplicateTimestamps: Int get() = deltas.count { it == 0L }

    /** Average frame rate measured from the actual timestamps. */
    val measuredFps: Double?
        get() {
            if (sortedPtsUs.size < 2) return null
            val span = sortedPtsUs.last() - sortedPtsUs.first()
            return if (span > 0) (sortedPtsUs.size - 1) * 1_000_000.0 / span else null
        }

    private val positiveDeltas: List<Long> get() = deltas.filter { it > 0 }

    val minDeltaUs: Long? get() = positiveDeltas.minOrNull()
    val maxDeltaUs: Long? get() = positiveDeltas.maxOrNull()

    /** True when frame spacing is visibly uneven (more than 10% spread). */
    val isVariableFrameRate: Boolean
        get() {
            val mn = minDeltaUs ?: return false
            val mx = maxDeltaUs ?: return false
            return (mx - mn) > mn / 10
        }

    fun describe(): String {
        val sb = StringBuilder()
        sb.append(displayName).append('\n')
        sb.append("Resolution: ${displayWidth} × ${displayHeight}")
        if (rotation != 0) sb.append("  (stored ${codedWidth} × ${codedHeight}, rotated $rotation°)")
        sb.append('\n')
        sb.append("Duration: ${String.format(Locale.US, "%.3f", durationUs / 1_000_000.0)} s\n")
        val m = measuredFps
        if (m != null) {
            sb.append("Frame rate: ${String.format(Locale.US, "%.3f", m)} fps measured")
            if (declaredFps != null) sb.append(" (declared ${String.format(Locale.US, "%.3f", declaredFps)})")
            sb.append(if (isVariableFrameRate) ", VARIABLE" else ", constant")
            sb.append('\n')
            if (isVariableFrameRate) {
                sb.append(
                    "Frame spacing: ${String.format(Locale.US, "%.2f", minDeltaUs!! / 1000.0)}–" +
                        "${String.format(Locale.US, "%.2f", maxDeltaUs!! / 1000.0)} ms\n",
                )
            }
        } else if (declaredFps != null) {
            sb.append("Frame rate: declared ${String.format(Locale.US, "%.3f", declaredFps)} fps\n")
        }
        sb.append("Frames in file: $sampleCount  ($mime)")
        if (duplicateTimestamps > 0) sb.append("\nWarning: $duplicateTimestamps duplicate timestamps in container")
        if (colorTransfer == MediaFormat.COLOR_TRANSFER_ST2084 || colorTransfer == MediaFormat.COLOR_TRANSFER_HLG) {
            sb.append("\nHDR source: pixel values are copied as stored, not tone-mapped.")
        }
        return sb.toString()
    }

    companion object {

        fun queryDisplayName(context: Context, uri: Uri): String {
            var name: String? = null
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) name = c.getString(0)
            }
            return name ?: uri.lastPathSegment ?: "video"
        }

        /** Throws with a readable message when the file cannot be used. */
        fun probe(context: Context, uri: Uri): VideoInfo {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                ?: throw IllegalStateException("Cannot open the selected file.")
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(pfd.fileDescriptor)
                var track = -1
                var format: MediaFormat? = null
                for (i in 0 until extractor.trackCount) {
                    val f = extractor.getTrackFormat(i)
                    if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("video/")) {
                        track = i; format = f; break
                    }
                }
                if (track < 0 || format == null) throw IllegalStateException("No video track found in this file.")

                val w = format.getInteger(MediaFormat.KEY_WIDTH)
                val h = format.getInteger(MediaFormat.KEY_HEIGHT)
                val rotation = ColumnMapper.normalizeRotation(
                    if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0,
                )
                val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
                val declared: Float? = if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                    val fps: Float = try {
                        format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat()
                    } catch (_: ClassCastException) {
                        format.getFloat(MediaFormat.KEY_FRAME_RATE)
                    }
                    if (fps > 0f) fps else null
                } else null
                val transfer = if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                    format.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
                } else null

                // Walk every sample of the video track: timestamps only, no decoding.
                extractor.selectTrack(track)
                var pts = LongArray(4096)
                var n = 0
                while (extractor.sampleTrackIndex >= 0) {
                    if (n == pts.size) pts = pts.copyOf(n * 2)
                    pts[n++] = extractor.sampleTime
                    if (!extractor.advance()) break
                }
                if (n == 0) throw IllegalStateException("The video track contains no frames.")
                val sorted = pts.copyOf(n)
                sorted.sort()

                return VideoInfo(
                    uri = uri,
                    displayName = queryDisplayName(context, uri),
                    mime = format.getString(MediaFormat.KEY_MIME)!!,
                    trackIndex = track,
                    codedWidth = w,
                    codedHeight = h,
                    rotation = rotation,
                    durationUs = duration,
                    declaredFps = declared,
                    sortedPtsUs = sorted,
                    colorTransfer = transfer,
                )
            } finally {
                extractor.release()
                pfd.close()
            }
        }
    }
}
