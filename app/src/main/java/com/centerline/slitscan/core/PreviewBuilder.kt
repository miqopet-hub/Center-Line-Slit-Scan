package com.centerline.slitscan.core

/**
 * Small, display-only downscale built while processing (nearest neighbour,
 * aspect ratio preserved). It is never used for the exported PNG.
 */
class PreviewBuilder(private val srcHeight: Int, private val expectedColumns: Int) {

    val width: Int
    val height: Int
    val pixels: IntArray

    private val exp = maxOf(1, expectedColumns)
    private var lastT = -1

    init {
        val s = minOf(1.0, 1600.0 / exp, 1200.0 / srcHeight)
        width = maxOf(1, Math.round(exp * s).toInt())
        height = maxOf(1, Math.round(srcHeight * s).toInt())
        pixels = IntArray(width * height)
    }

    /** Columns of the preview that have been filled so far. */
    val filledWidth: Int get() = lastT + 1

    fun addColumn(index: Int, rgb: ByteArray) {
        val t = minOf(width - 1, ((index.toLong() * width) / exp).toInt())
        if (t == lastT) return
        lastT = t
        for (j in 0 until height) {
            val sy = minOf(srcHeight - 1, (((2L * j + 1) * srcHeight) / (2L * height)).toInt())
            val o = sy * 3
            val r = rgb[o].toInt() and 0xFF
            val g = rgb[o + 1].toInt() and 0xFF
            val b = rgb[o + 2].toInt() and 0xFF
            pixels[j * width + t] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
}
