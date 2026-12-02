package com.centerline.slitscan.core

import java.io.DataInputStream
import java.io.FileInputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

/**
 * Streaming, lossless 8-bit RGB PNG encoder fed from a [ColumnSpool].
 *
 * The image is encoded one band (32 rows) at a time, so memory use is about
 * width * 32 * 3 bytes plus a few row buffers, independent of image height
 * and of the total pixel count. There is no Bitmap involved, hence no Bitmap
 * size limit. Pixel values are written exactly as spooled: no color
 * management, no scaling, no cropping.
 */
object PngStreamWriter {

    private val SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )

    /** Refuse bands that would need more than this much heap. */
    private const val MAX_BAND_BYTES = 160L * 1024 * 1024

    fun write(
        spool: ColumnSpool,
        out: OutputStream,
        textChunks: List<Pair<String, String>> = emptyList(),
        onRowsDone: (rowsDone: Int, totalRows: Int) -> Unit = { _, _ -> },
    ) {
        val width = spool.columns
        val height = spool.height
        require(width > 0) { "Nothing to write: 0 columns" }
        val bandBytes = width.toLong() * ColumnSpool.BAND_ROWS * 3
        require(bandBytes <= MAX_BAND_BYTES) {
            "Image too wide to export ($width columns); reduce the maximum output width."
        }

        out.write(SIGNATURE)

        val ihdr = ByteArray(13)
        putInt(ihdr, 0, width)
        putInt(ihdr, 4, height)
        ihdr[8] = 8 // bit depth
        ihdr[9] = 2 // color type: truecolor RGB
        ihdr[10] = 0 // deflate
        ihdr[11] = 0 // filter method 0
        ihdr[12] = 0 // no interlace
        writeChunk(out, "IHDR", ihdr, ihdr.size)

        for ((key, value) in textChunks) {
            val k = asciiOnly(key).take(79).ifEmpty { "Comment" }
            val v = asciiOnly(value)
            val data = (k + "\u0000" + v).toByteArray(Charsets.ISO_8859_1)
            writeChunk(out, "tEXt", data, data.size)
        }

        val rowBytes = width * 3
        val deflater = Deflater(6)
        val idat = IdatChunkStream(out)
        val dos = DeflaterOutputStream(idat, deflater, 64 * 1024)

        val band = ByteArray(bandBytes.toInt())
        var row = ByteArray(rowBytes)
        var prev = ByteArray(rowBytes)
        val cand = Array(4) { ByteArray(rowBytes) } // Sub, Up, Average, Paeth
        val line = ByteArray(1)

        var rowsDone = 0
        for (k in 0 until spool.bandCount) {
            val bh = spool.bandHeight(k)
            val need = width * bh * 3
            DataInputStream(FileInputStream(spool.bandFile(k)).buffered(1 shl 16)).use {
                it.readFully(band, 0, need)
            }
            for (r in 0 until bh) {
                // Transpose: band is column-major, [x][r][rgb]
                var src = r * 3
                var dst = 0
                val stride = bh * 3
                for (x in 0 until width) {
                    row[dst] = band[src]
                    row[dst + 1] = band[src + 1]
                    row[dst + 2] = band[src + 2]
                    dst += 3
                    src += stride
                }
                val type = chooseFilter(row, prev, rowBytes, cand)
                line[0] = type.toByte()
                dos.write(line, 0, 1)
                dos.write(if (type == 0) row else cand[type - 1], 0, rowBytes)
                val t = prev; prev = row; row = t
                rowsDone++
            }
            onRowsDone(rowsDone, height)
        }

        dos.finish()
        idat.flushChunk()
        deflater.end()
        writeChunk(out, "IEND", ByteArray(0), 0)
        out.flush()
    }

    /**
     * Fills the candidate arrays and returns the PNG filter type (0..4) with the
     * smallest sum of absolute signed residuals, the usual heuristic.
     * cand[0]=Sub(1) cand[1]=Up(2) cand[2]=Average(3) cand[3]=Paeth(4)
     */
    private fun chooseFilter(row: ByteArray, prev: ByteArray, n: Int, cand: Array<ByteArray>): Int {
        val sub = cand[0]
        val up = cand[1]
        val avg = cand[2]
        val paeth = cand[3]
        var s0 = 0L
        var s1 = 0L
        var s2 = 0L
        var s3 = 0L
        var s4 = 0L
        for (i in 0 until n) {
            val x = row[i].toInt() and 0xFF
            val a = if (i >= 3) row[i - 3].toInt() and 0xFF else 0
            val b = prev[i].toInt() and 0xFF
            val c = if (i >= 3) prev[i - 3].toInt() and 0xFF else 0

            s0 += abs8(x)

            val vSub = (x - a) and 0xFF
            sub[i] = vSub.toByte(); s1 += abs8(vSub)

            val vUp = (x - b) and 0xFF
            up[i] = vUp.toByte(); s2 += abs8(vUp)

            val vAvg = (x - ((a + b) shr 1)) and 0xFF
            avg[i] = vAvg.toByte(); s3 += abs8(vAvg)

            val vPaeth = (x - paethPredictor(a, b, c)) and 0xFF
            paeth[i] = vPaeth.toByte(); s4 += abs8(vPaeth)
        }
        var best = 0
        var bestSum = s0
        if (s1 < bestSum) { best = 1; bestSum = s1 }
        if (s2 < bestSum) { best = 2; bestSum = s2 }
        if (s3 < bestSum) { best = 3; bestSum = s3 }
        if (s4 < bestSum) { best = 4 }
        return best
    }

    private fun abs8(v: Int): Int = if (v < 128) v else 256 - v

    private fun paethPredictor(a: Int, b: Int, c: Int): Int {
        val p = a + b - c
        val pa = Math.abs(p - a)
        val pb = Math.abs(p - b)
        val pc = Math.abs(p - c)
        return if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
    }

    private fun asciiOnly(s: String): String =
        s.map { if (it.code in 32..126) it else '_' }.joinToString("")

    private fun putInt(b: ByteArray, o: Int, v: Int) {
        b[o] = (v ushr 24).toByte()
        b[o + 1] = (v ushr 16).toByte()
        b[o + 2] = (v ushr 8).toByte()
        b[o + 3] = v.toByte()
    }

    private fun writeChunk(out: OutputStream, type: String, data: ByteArray, len: Int) {
        val head = ByteArray(8)
        putInt(head, 0, len)
        val t = type.toByteArray(Charsets.US_ASCII)
        System.arraycopy(t, 0, head, 4, 4)
        out.write(head)
        out.write(data, 0, len)
        val crc = CRC32()
        crc.update(t, 0, 4)
        crc.update(data, 0, len)
        val tail = ByteArray(4)
        putInt(tail, 0, crc.value.toInt())
        out.write(tail)
    }

    /** Turns the compressed byte stream into a sequence of IDAT chunks. */
    private class IdatChunkStream(private val out: OutputStream) : OutputStream() {
        private val buf = ByteArray(1 shl 18)
        private var n = 0

        override fun write(b: Int) {
            if (n == buf.size) flushChunk()
            buf[n++] = b.toByte()
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var o = off
            var l = len
            while (l > 0) {
                if (n == buf.size) flushChunk()
                val c = minOf(l, buf.size - n)
                System.arraycopy(b, o, buf, n, c)
                n += c; o += c; l -= c
            }
        }

        fun flushChunk() {
            if (n > 0) {
                writeChunk(out, "IDAT", buf, n)
                n = 0
            }
        }

        // The DeflaterOutputStream must not flush/close the real output.
        override fun flush() {}
        override fun close() {}
    }
}
