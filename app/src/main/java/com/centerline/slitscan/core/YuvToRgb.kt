package com.centerline.slitscan.core

import java.nio.ByteBuffer

/** One plane of an android.media.Image, without the Android types. */
class PlaneView(val buffer: ByteBuffer, val rowStride: Int, val pixelStride: Int)

enum class YuvMatrix(val kr: Double, val kb: Double) {
    BT601(0.299, 0.114),
    BT709(0.2126, 0.0722),
    BT2020(0.2627, 0.0593),
}

/**
 * Converts only the samples of a single column from planar/semi-planar 4:2:0 to
 * 8-bit RGB. No resampling happens in the picture plane: every output pixel
 * uses its own luma sample. Chroma is 4:2:0 in the source, so each chroma
 * sample is simply shared by its 2x2 luma block (nearest, no interpolation).
 *
 * For 16-bit layouts (P010, 10 significant bits in the top of a little-endian
 * 16-bit word) pass sampleByteOffset = 1 to read the high byte, i.e. the top
 * 8 bits of each sample. For 8-bit layouts pass 0.
 */
class YuvToRgb(matrix: YuvMatrix, private val fullRange: Boolean) {

    private val yOff: Int = if (fullRange) 0 else 16
    private val yMul: Int
    private val rCr: Int
    private val bCb: Int
    private val gCb: Int
    private val gCr: Int

    init {
        val kr = matrix.kr
        val kb = matrix.kb
        val kg = 1.0 - kr - kb
        val yScale = if (fullRange) 1.0 else 255.0 / 219.0
        val cScale = if (fullRange) 1.0 else 255.0 / 224.0
        fun fx(v: Double) = Math.round(v * 65536.0).toInt()
        yMul = fx(yScale)
        rCr = fx(2.0 * (1.0 - kr) * cScale)
        bCb = fx(2.0 * (1.0 - kb) * cScale)
        gCb = fx(-(kb / kg) * 2.0 * (1.0 - kb) * cScale)
        gCr = fx(-(kr / kg) * 2.0 * (1.0 - kr) * cScale)
    }

    fun convert(y: Int, cb: Int, cr: Int, out: ByteArray, o: Int) {
        val yy = yMul * (y - yOff)
        val u = cb - 128
        val v = cr - 128
        out[o] = clamp((yy + rCr * v + 32768) shr 16)
        out[o + 1] = clamp((yy + gCb * u + gCr * v + 32768) shr 16)
        out[o + 2] = clamp((yy + bCb * u + 32768) shr 16)
    }

    private fun clamp(v: Int): Byte = (if (v < 0) 0 else if (v > 255) 255 else v).toByte()

    /**
     * @param cropLeft/cropTop offset of the visible picture inside the coded buffer
     * @param out receives plan.length * 3 bytes, R,G,B per pixel, top to bottom
     */
    fun readColumn(
        y: PlaneView,
        u: PlaneView,
        v: PlaneView,
        cropLeft: Int,
        cropTop: Int,
        sampleByteOffset: Int,
        plan: ColumnPlan,
        out: ByteArray,
    ) {
        require(out.size >= plan.length * 3)
        var cx = plan.startX
        var cy = plan.startY
        val yb = y.buffer
        val ub = u.buffer
        val vb = v.buffer
        var o = 0
        for (i in 0 until plan.length) {
            val px = cropLeft + cx
            val py = cropTop + cy
            val yy = yb.get(py * y.rowStride + px * y.pixelStride + sampleByteOffset).toInt() and 0xFF
            val cxs = px shr 1
            val cys = py shr 1
            val cb = ub.get(cys * u.rowStride + cxs * u.pixelStride + sampleByteOffset).toInt() and 0xFF
            val cr = vb.get(cys * v.rowStride + cxs * v.pixelStride + sampleByteOffset).toInt() and 0xFF
            convert(yy, cb, cr, out, o)
            o += 3
            cx += plan.stepX
            cy += plan.stepY
        }
    }
}
