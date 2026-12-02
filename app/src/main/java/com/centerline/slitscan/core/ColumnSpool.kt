package com.centerline.slitscan.core

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream

/**
 * Disk-backed store for the output image while it is being built.
 *
 * Every extracted column (height * 3 bytes of RGB) is split into horizontal
 * bands of [BAND_ROWS] rows and each slice is appended to that band's file.
 * Memory use is constant no matter how many frames are processed, and the PNG
 * writer later reads one band at a time, which turns "column-major while
 * recording" into "row-major for PNG" without ever holding the whole image.
 */
class ColumnSpool(private val dir: File, val height: Int) : Closeable {

    companion object {
        const val BAND_ROWS = 32
    }

    val bandCount = (height + BAND_ROWS - 1) / BAND_ROWS

    /** Number of columns appended so far = output image width. */
    var columns: Int = 0
        private set

    private var closed = false
    private val outs: Array<BufferedOutputStream>

    init {
        require(height > 0)
        dir.mkdirs()
        outs = Array(bandCount) { k ->
            BufferedOutputStream(FileOutputStream(bandFile(k)), 32 * 1024)
        }
    }

    fun bandFile(k: Int) = File(dir, "band_%04d.raw".format(k))

    fun bandHeight(k: Int) = minOf(BAND_ROWS, height - k * BAND_ROWS)

    fun append(rgb: ByteArray) {
        check(!closed) { "spool is closed" }
        require(rgb.size >= height * 3)
        for (k in 0 until bandCount) {
            outs[k].write(rgb, k * BAND_ROWS * 3, bandHeight(k) * 3)
        }
        columns++
    }

    /** Flushes everything to disk. Safe to call more than once. */
    override fun close() {
        if (closed) return
        closed = true
        var firstError: Throwable? = null
        for (o in outs) {
            try {
                o.close()
            } catch (t: Throwable) {
                if (firstError == null) firstError = t
            }
        }
        if (firstError != null) throw firstError
    }

    fun deleteFiles() {
        close()
        for (k in 0 until bandCount) bandFile(k).delete()
    }
}
