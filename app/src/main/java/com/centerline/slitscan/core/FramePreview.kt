package com.centerline.slitscan.core

/**
 * Small display-only ARGB preview of an assembled I420 photo (nearest
 * neighbour). Never used for the video itself.
 */
object FramePreview {

    class Result(val width: Int, val height: Int, val pixels: IntArray)

    fun render(
        frame: ByteArray,
        outW: Int,
        outH: Int,
        validW: Int,
        validH: Int,
        matrix: YuvMatrix,
        fullRange: Boolean,
        maxW: Int = 1000,
        maxH: Int = 540,
    ): Result {
        val s = minOf(1.0, maxW.toDouble() / validW, maxH.toDouble() / validH)
        val w = maxOf(1, Math.round(validW * s).toInt())
        val h = maxOf(1, Math.round(validH * s).toInt())
        val conv = YuvToRgb(matrix, fullRange)
        val cwp = outW / 2
        val uOff = outW * outH
        val vOff = uOff + cwp * (outH / 2)
        val px = IntArray(w * h)
        val rgb = ByteArray(3)
        for (j in 0 until h) {
            val sy = minOf(validH - 1, ((2L * j + 1) * validH / (2L * h)).toInt())
            for (i in 0 until w) {
                val sx = minOf(validW - 1, ((2L * i + 1) * validW / (2L * w)).toInt())
                val y = frame[sy * outW + sx].toInt() and 0xFF
                val ci = (sy shr 1) * cwp + (sx shr 1)
                val u = frame[uOff + ci].toInt() and 0xFF
                val v = frame[vOff + ci].toInt() and 0xFF
                conv.convert(y, u, v, rgb, 0)
                px[j * w + i] = (0xFF shl 24) or ((rgb[0].toInt() and 0xFF) shl 16) or
                    ((rgb[1].toInt() and 0xFF) shl 8) or (rgb[2].toInt() and 0xFF)
            }
        }
        return Result(w, h, px)
    }
}
