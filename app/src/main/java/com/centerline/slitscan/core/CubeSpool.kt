package com.centerline.slitscan.core

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream

/**
 * Geometry of the "photo per scan line" job, in *display* orientation.
 *
 * Photo k is the slit-scan taken at display column x = k * colStep. It is
 * (kept frames) wide and displayH tall.
 *
 * Each (frame, column) pair is stored as one record of [recLen] bytes:
 * displayH luma bytes followed by chroma (U,V pairs) for displayH/2 rows. The
 * chroma column is the one that covers the luma column in the 4:2:0 source.
 */
class CubeLayout(val displayW: Int, val displayH: Int, val colStep: Int) {
    init {
        require(displayW > 0 && displayH > 0 && colStep >= 1)
    }

    val photos: Int = (displayW + colStep - 1) / colStep
    val ch: Int = (displayH + 1) / 2
    val recLen: Int = displayH + 2 * ch

    fun colX(k: Int): Int = k * colStep
}

/**
 * Disk-backed transposition buffer.
 *
 * While the video is decoded, every frame contributes one record per selected
 * column. Records of neighbouring columns are grouped into group files (one
 * file per group, one strip appended per frame). Afterwards a group file is
 * read back whole and turned into that group's photos, so the "all frames of
 * column x" view is built without ever holding the whole video.
 *
 * A spool covers photos [firstPhoto, endPhoto) only, so storage-limited jobs
 * can be split into several decode passes.
 */
class CubeSpool(
    private val dir: File,
    val layout: CubeLayout,
    private val codedW: Int,
    private val codedH: Int,
    private val rotation: Int,
    val firstPhoto: Int,
    val endPhoto: Int,
    val groupSize: Int,
) : Closeable {

    companion object {
        private const val TARGET_GROUP_FILE_BYTES = 24L shl 20

        /** Columns per group file so that one group file stays around 24 MB. */
        fun chooseGroupSize(expectedFrames: Int, recLen: Int, columns: Int): Int {
            val perColumn = maxOf(1L, expectedFrames.toLong() * recLen)
            val bySize = (TARGET_GROUP_FILE_BYTES / perColumn).toInt().coerceIn(1, 64)
            val byFiles = (columns + 255) / 256
            return maxOf(bySize, byFiles, 1)
        }
    }

    val columns = endPhoto - firstPhoto
    val groups = (columns + groupSize - 1) / groupSize

    var framesAdded = 0
        private set

    private val lumaStart = IntArray(columns)
    private val lumaStep = IntArray(columns)
    private val chromaX0 = IntArray(columns)
    private val chromaY0 = IntArray(columns)
    private val chromaDx = IntArray(columns)
    private val chromaDy = IntArray(columns)

    private val buf = ByteArray(columns * layout.recLen)
    private val outs: Array<FileOutputStream>
    private var closed = false

    init {
        require(firstPhoto in 0 until endPhoto && endPhoto <= layout.photos)
        val r = ColumnMapper.normalizeRotation(rotation)
        for (j in 0 until columns) {
            val x = layout.colX(firstPhoto + j)
            val p = ColumnMapper.plan(codedW, codedH, r, x)
            lumaStart[j] = p.startY * codedW + p.startX
            lumaStep[j] = p.stepY * codedW + p.stepX
            val pc = ColumnMapper.plan(codedW, codedH, r, x and 1.inv())
            chromaX0[j] = pc.startX
            chromaY0[j] = pc.startY
            chromaDx[j] = pc.stepX * 2
            chromaDy[j] = pc.stepY * 2
        }
        dir.mkdirs()
        outs = Array(groups) { FileOutputStream(groupFile(it)) }
    }

    fun groupFile(g: Int) = File(dir, "cube_%05d.bin".format(g))

    /** Number of columns in group g (the last one may be smaller). */
    fun groupColumns(g: Int) = minOf(groupSize, columns - g * groupSize)

    /** Photo index of the first column of group g. */
    fun groupFirstPhoto(g: Int) = firstPhoto + g * groupSize

    fun addFrame(f: CanonicalFrame) {
        check(!closed) { "spool is closed" }
        require(f.w == codedW && f.h == codedH) { "Frame size ${f.w}x${f.h} differs from ${codedW}x$codedH" }
        val h = layout.displayH
        val ch = layout.ch
        val recLen = layout.recLen
        val y = f.y
        val u = f.u
        val v = f.v
        val cw = f.cw
        val chMaxY = f.chh - 1
        val chMaxX = cw - 1
        for (j in 0 until columns) {
            var o = j * recLen
            var idx = lumaStart[j]
            val st = lumaStep[j]
            for (i in 0 until h) {
                buf[o++] = y[idx]
                idx += st
            }
            var px = chromaX0[j]
            var py = chromaY0[j]
            val dx = chromaDx[j]
            val dy = chromaDy[j]
            for (i in 0 until ch) {
                val cy = minOf(py shr 1, chMaxY)
                val cx = minOf(px shr 1, chMaxX)
                val ci = cy * cw + cx
                buf[o++] = u[ci]
                buf[o++] = v[ci]
                px += dx
                py += dy
            }
        }
        for (g in 0 until groups) {
            outs[g].write(buf, g * groupSize * recLen, groupColumns(g) * recLen)
        }
        framesAdded++
    }

    /** Reads a whole group file back: framesAdded * groupColumns(g) * recLen bytes. */
    fun readGroup(g: Int, into: ByteArray? = null): ByteArray {
        check(closed) { "close() the spool before reading groups" }
        val size = framesAdded.toLong() * groupColumns(g) * layout.recLen
        require(size <= Int.MAX_VALUE) { "Group too large" }
        val arr = if (into != null && into.size >= size) into else ByteArray(size.toInt())
        java.io.FileInputStream(groupFile(g)).use { ins ->
            var off = 0
            while (off < size) {
                val n = ins.read(arr, off, (size - off).toInt())
                if (n < 0) throw java.io.IOException("Working file ${groupFile(g).name} is shorter than expected")
                off += n
            }
        }
        return arr
    }

    override fun close() {
        if (closed) return
        closed = true
        var first: Throwable? = null
        for (o in outs) {
            try {
                o.flush(); o.close()
            } catch (t: Throwable) {
                if (first == null) first = t
            }
        }
        if (first != null) throw first
    }

    fun deleteFiles() {
        try { close() } catch (_: Throwable) {}
        for (g in 0 until groups) groupFile(g).delete()
    }
}
