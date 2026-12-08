package com.centerline.slitscan.core

/**
 * One decoded frame copied out of the decoder's buffers into plain contiguous
 * 8-bit planes (Y, U, V as 4:2:0), in the *stored* orientation. Copying whole
 * rows with bulk reads is far faster than reading single bytes from a
 * ByteBuffer, and it lets the rest of the pipeline ignore strides, padding,
 * crop offsets, semi-planar chroma and 16-bit layouts.
 */
class CanonicalFrame(val w: Int, val h: Int) {
    val cw = (w + 1) / 2
    val chh = (h + 1) / 2
    val y = ByteArray(w * h)
    val u = ByteArray(cw * chh)
    val v = ByteArray(cw * chh)

    private var tmp = ByteArray(0)

    /** sampleByteOffset: 0 for 8-bit layouts, 1 for 16-bit little-endian words (reads the high byte). */
    fun load(py: PlaneView, pu: PlaneView, pv: PlaneView, cropLeft: Int, cropTop: Int, sampleByteOffset: Int) {
        copyPlane(py, y, w, h, cropLeft, cropTop, sampleByteOffset)
        copyPlane(pu, u, cw, chh, cropLeft / 2, cropTop / 2, sampleByteOffset)
        copyPlane(pv, v, cw, chh, cropLeft / 2, cropTop / 2, sampleByteOffset)
    }

    private fun copyPlane(p: PlaneView, dst: ByteArray, dw: Int, dh: Int, left: Int, top: Int, off: Int) {
        val ps = p.pixelStride
        val rs = p.rowStride
        val buf = p.buffer
        if (ps == 1 && off == 0) {
            for (r in 0 until dh) {
                buf.position((top + r) * rs + left)
                buf.get(dst, r * dw, dw)
            }
            return
        }
        val span = off + (dw - 1) * ps + 1
        if (tmp.size < span) tmp = ByteArray(span)
        for (r in 0 until dh) {
            buf.position((top + r) * rs + left * ps)
            buf.get(tmp, 0, span)
            var s = off
            var d = r * dw
            for (c in 0 until dw) {
                dst[d++] = tmp[s]
                s += ps
            }
        }
    }
}
