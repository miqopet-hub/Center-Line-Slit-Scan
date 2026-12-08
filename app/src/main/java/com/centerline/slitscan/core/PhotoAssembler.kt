package com.centerline.slitscan.core

/**
 * Turns spooled records into finished photos as planar YUV 4:2:0 (I420)
 * frames, ready for the video encoder.
 *
 * Photo layout: x axis = kept frame number (time), y axis = display rows.
 *  - Luma is copied byte for byte from the source.
 *  - Chroma is already half resolution in the source. Across time it must be
 *    halved too, so each pair of neighbouring frames contributes the average
 *    of its two chroma samples (the standard 4:2:0 reduction).
 *  - If the canvas is wider/taller than the photo (encoder alignment or an odd
 *    frame count) the extra area is black. Nothing is stretched or repeated.
 */
class PhotoAssembler(
    private val layout: CubeLayout,
    private val frames: Int,
    val outW: Int,
    val outH: Int,
    fullRange: Boolean,
) {
    init {
        require(outW % 2 == 0 && outH % 2 == 0) { "Canvas must have even size" }
        require(outW >= frames && outH >= layout.displayH)
    }

    private val blackY: Byte = (if (fullRange) 0 else 16).toByte()
    private val cwp = outW / 2
    private val chp = outH / 2
    private val uOff = outW * outH
    private val vOff = uOff + cwp * chp

    val frameBytes: Int = outW * outH + 2 * cwp * chp

    /**
     * @param data group file contents, as returned by CubeSpool.readGroup
     * @param groupCols number of columns stored in that group
     * @param j column within the group
     */
    fun build(data: ByteArray, groupCols: Int, j: Int, out: ByteArray) {
        require(out.size >= frameBytes)
        val h = layout.displayH
        val ch = layout.ch
        val recLen = layout.recLen
        java.util.Arrays.fill(out, 0, uOff, blackY)
        java.util.Arrays.fill(out, uOff, frameBytes, 128.toByte())

        val stride = groupCols * recLen
        for (t in 0 until frames) {
            val base = t * stride + j * recLen
            var o = t
            for (y in 0 until h) {
                out[o] = data[base + y]
                o += outW
            }
            val ct = t shr 1
            val even = (t and 1) == 0
            var iu = uOff + ct
            var iv = vOff + ct
            var s = base + h
            for (cy in 0 until ch) {
                val u = data[s]
                val v = data[s + 1]
                if (even) {
                    out[iu] = u
                    out[iv] = v
                } else {
                    out[iu] = (((out[iu].toInt() and 0xFF) + (u.toInt() and 0xFF) + 1) shr 1).toByte()
                    out[iv] = (((out[iv].toInt() and 0xFF) + (v.toInt() and 0xFF) + 1) shr 1).toByte()
                }
                iu += cwp
                iv += cwp
                s += 2
            }
        }
    }
}
