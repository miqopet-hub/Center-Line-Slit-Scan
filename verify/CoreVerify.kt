// JVM verification of the pure-Kotlin core (no Android needed).
// Uses ffmpeg as an independent reference decoder / colour converter / PNG decoder.
// Run with verify/run_verify.sh.

import com.centerline.slitscan.core.ColumnMapper
import com.centerline.slitscan.core.ColumnSpool
import com.centerline.slitscan.core.PlaneView
import com.centerline.slitscan.core.PngStreamWriter
import com.centerline.slitscan.core.PreviewBuilder
import com.centerline.slitscan.core.YuvMatrix
import com.centerline.slitscan.core.YuvToRgb
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Random
import javax.imageio.ImageIO
import kotlin.math.abs

lateinit var work: File
var failures = 0

fun check(name: String, ok: Boolean, detail: String = "") {
    println((if (ok) "PASS  " else "FAIL  ") + name + (if (detail.isNotEmpty()) "  [$detail]" else ""))
    if (!ok) failures++
}

fun sh(vararg cmd: String) {
    val log = File(work, "cmd.log")
    val p = ProcessBuilder(*cmd).redirectErrorStream(true).redirectOutput(log).start()
    val rc = p.waitFor()
    require(rc == 0) { "command failed ($rc): ${cmd.joinToString(" ")}\n" + log.readText().takeLast(1500) }
}

fun readFully(f: File): ByteArray = f.readBytes()

class Frames(val w: Int, val h: Int, val n: Int, val yuv: ByteArray, val rgb: ByteArray) {
    val yuvSize = w * h * 3 / 2
    fun yPlane(i: Int) = i * yuvSize
    fun uPlane(i: Int) = i * yuvSize + w * h
    fun vPlane(i: Int) = i * yuvSize + w * h + (w / 2) * (h / 2)
}

/** Encode a synthetic clip with ffmpeg (H.264, tagged BT.709 limited), decode raw yuv and a reference RGB. */
fun makeClip(name: String, w: Int, h: Int, frames: Int, geq: String, refTransform: String): Frames {
    val mp4 = File(work, "$name.mp4")
    sh(
        "ffmpeg", "-y", "-f", "lavfi", "-i", "color=c=black:s=${w}x$h:r=30,format=gbrp,geq=$geq," +
            "scale=out_color_matrix=bt709:out_range=tv:flags=accurate_rnd+full_chroma_int,format=yuv420p",
        "-frames:v", "$frames", "-pix_fmt", "yuv420p", "-c:v", "libx264", "-crf", "10",
        "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709", "-color_range", "tv",
        mp4.path,
    )
    val yuvF = File(work, "$name.yuv")
    sh("ffmpeg", "-y", "-i", mp4.path, "-f", "rawvideo", "-pix_fmt", "yuv420p", yuvF.path)
    val rgbF = File(work, "$name.rgb")
    // Reference conversion + rotation entirely inside ffmpeg (independent of our code).
    val vf = "scale=in_color_matrix=bt709:in_range=tv:out_range=pc:flags=accurate_rnd+full_chroma_int+bitexact,format=rgb24" +
        (if (refTransform.isEmpty()) "" else ",$refTransform")
    sh("ffmpeg", "-y", "-i", mp4.path, "-vf", vf, "-f", "rawvideo", "-pix_fmt", "rgb24", rgbF.path)
    val yuv = readFully(yuvF)
    val n = yuv.size / (w * h * 3 / 2)
    return Frames(w, h, n, yuv, readFully(rgbF))
}

fun planar(f: Frames, i: Int): Triple<PlaneView, PlaneView, PlaneView> {
    val y = PlaneView(ByteBuffer.wrap(f.yuv, f.yPlane(i), f.w * f.h).slice(), f.w, 1)
    val u = PlaneView(ByteBuffer.wrap(f.yuv, f.uPlane(i), (f.w / 2) * (f.h / 2)).slice(), f.w / 2, 1)
    val v = PlaneView(ByteBuffer.wrap(f.yuv, f.vPlane(i), (f.w / 2) * (f.h / 2)).slice(), f.w / 2, 1)
    return Triple(y, u, v)
}

/** Slit-scan an entire clip through the real core classes and return the decoded PNG pixels. */
fun scanToPng(f: Frames, rotation: Int, permille: Int, interval: Int, dir: File): Triple<java.awt.image.BufferedImage, Int, Int> {
    val dw = ColumnMapper.displayWidth(f.w, f.h, rotation)
    val dh = ColumnMapper.displayHeight(f.w, f.h, rotation)
    val x = ColumnMapper.columnX(dw, permille)
    val plan = ColumnMapper.plan(f.w, f.h, rotation, x)
    val conv = YuvToRgb(YuvMatrix.BT709, false)
    dir.mkdirs()
    val spool = ColumnSpool(dir, dh)
    val rgb = ByteArray(dh * 3)
    for (i in 0 until f.n) {
        if (i % interval != 0) continue
        val (y, u, v) = planar(f, i)
        conv.readColumn(y, u, v, 0, 0, 0, plan, rgb)
        spool.append(rgb)
    }
    spool.close()
    val png = File(dir, "out.png")
    BufferedOutputStream(FileOutputStream(png)).use { PngStreamWriter.write(spool, it, listOf("Comment" to "test")) }
    spool.deleteFiles()
    return Triple(ImageIO.read(png), x, spool.columns)
}

fun px(img: java.awt.image.BufferedImage, x: Int, y: Int): IntArray {
    val p = img.getRGB(x, y)
    return intArrayOf((p shr 16) and 255, (p shr 8) and 255, p and 255)
}

// ------------------------------------------------------------------ tests

fun testMapper() {
    check("columnX 50% of 3840 = 1920", ColumnMapper.columnX(3840, 500) == 1920)
    check("columnX 0% = 0", ColumnMapper.columnX(3840, 0) == 0)
    check("columnX 100% = 3839 (clamped)", ColumnMapper.columnX(3840, 1000) == 3839)
    check("columnX 50% of 1 px wide = 0", ColumnMapper.columnX(1, 500) == 0)
    check("columnX 50% of 1919 = 959", ColumnMapper.columnX(1919, 500) == 959)
    check("rotation 90 swaps display size", ColumnMapper.displayWidth(1920, 1080, 90) == 1080 && ColumnMapper.displayHeight(1920, 1080, 90) == 1920)
    check("rotation -90 normalises to 270", ColumnMapper.normalizeRotation(-90) == 270)
    val bad = try { ColumnMapper.normalizeRotation(45); false } catch (e: IllegalArgumentException) { true }
    check("rotation 45 rejected", bad)
}

fun testSolidConversion() {
    // Solid colour per frame => chroma upsampling cannot matter, so this isolates the YUV->RGB matrix.
    val f = makeClip("solid", 128, 96, 40, "r='mod(N*37,256)':g='mod(N*91,256)':b='mod(N*53,256)'", "")
    check("solid clip decodes 40 frames", f.n == 40, "n=${f.n}")
    val conv = YuvToRgb(YuvMatrix.BT709, false)
    var maxDiff = 0
    var sum = 0L
    var cnt = 0L
    val out = ByteArray(3)
    for (i in 0 until f.n) {
        val (y, u, v) = planar(f, i)
        for (pos in listOf(Pair(10, 10), Pair(64, 48), Pair(127, 95))) {
            val yy = y.buffer.get(pos.second * f.w + pos.first).toInt() and 255
            val cb = u.buffer.get((pos.second / 2) * (f.w / 2) + pos.first / 2).toInt() and 255
            val cr = v.buffer.get((pos.second / 2) * (f.w / 2) + pos.first / 2).toInt() and 255
            conv.convert(yy, cb, cr, out, 0)
            val o = (i * f.w * f.h + pos.second * f.w + pos.first) * 3
            for (c in 0 until 3) {
                val d = abs((out[c].toInt() and 255) - (f.rgb[o + c].toInt() and 255))
                maxDiff = maxOf(maxDiff, d); sum += d; cnt++
            }
        }
    }
    check("BT.709 limited-range matrix matches ffmpeg within 1 level", maxDiff <= 1, "max diff=$maxDiff, mean=${"%.3f".format(sum.toDouble() / cnt)}")
    val c = YuvToRgb(YuvMatrix.BT709, false)
    val o = ByteArray(3)
    c.convert(16, 128, 128, o, 0); check("limited black (16,128,128) -> 0,0,0", o.all { it.toInt() == 0 })
    c.convert(235, 128, 128, o, 0); check("limited white (235,128,128) -> 255,255,255", o.all { (it.toInt() and 255) == 255 })
    val fr = YuvToRgb(YuvMatrix.BT709, true)
    fr.convert(0, 128, 128, o, 0); check("full black -> 0", o.all { it.toInt() == 0 })
    fr.convert(255, 128, 128, o, 0); check("full white -> 255", o.all { (it.toInt() and 255) == 255 })
}

fun testGeometry() {
    val w = 640
    val h = 360
    val frames = 90
    val geq = "r='X*255/W':g='mod(N*11,256)':b='Y*255/H'"
    for (rot in listOf(0, 90, 180, 270)) {
        val refT = when (rot) { 90 -> "transpose=clock"; 180 -> "hflip,vflip"; 270 -> "transpose=cclock"; else -> "" }
        val f = makeClip("grad_r$rot", w, h, frames, geq, refT)
        val dw = ColumnMapper.displayWidth(w, h, rot)
        val dh = ColumnMapper.displayHeight(w, h, rot)
        for (permille in listOf(0, 250, 500, 1000)) {
            val (img, x, cols) = scanToPng(f, rot, permille, 1, File(work, "sp_${rot}_$permille"))
            val okDims = img.width == f.n && img.height == dh && cols == f.n
            // Reference: column x of each rotated full frame from ffmpeg's own rotation.
            var maxD = 0
            var sum = 0L
            var cnt = 0L
            for (i in 0 until f.n) {
                val base = i * dw * dh * 3
                for (yy in 0 until dh) {
                    val o = base + (yy * dw + x) * 3
                    val p = px(img, i, yy)
                    for (c in 0 until 3) {
                        val d = abs(p[c] - (f.rgb[o + c].toInt() and 255))
                        maxD = maxOf(maxD, d); sum += d; cnt++
                    }
                }
            }
            val mean = sum.toDouble() / cnt
            check(
                "rot=$rot pos=${permille / 10.0}% x=$x: ${img.width}x${img.height} (frames=${f.n}), matches ffmpeg reference",
                okDims && mean < 1.0 && maxD <= 12,
                "dimsOk=$okDims mean|d|=${"%.3f".format(mean)} max|d|=$maxD",
            )
            if (rot == 0) {
                // Independent of ffmpeg's conversion: the source encodes frame index in G and column in R.
                var gBad = 0
                for (i in 0 until f.n) {
                    val g = px(img, i, dh / 2)[1]
                    val exp = (i * 11) % 256
                    val dd = minOf(abs(g - exp), 256 - abs(g - exp))
                    if (dd > 8) gBad++
                }
                val rMid = px(img, 5, dh / 2)[0]
                val rExp = x * 255 / w
                check("rot=0 pos=${permille / 10.0}%: frame order encoded in G is intact", gBad == 0, "bad=$gBad")
                check("rot=0 pos=${permille / 10.0}%: R reflects source column x=$x", abs(rMid - rExp) <= 8, "R=$rMid expected~$rExp")
            }
        }
    }
    // Sampling interval: width must be ceil(n / interval), and be exactly frames 0, k, 2k...
    val f = makeClip("grad_int", w, h, frames, geq, "")
    for (k in listOf(2, 3, 5, 10)) {
        val (img, _, cols) = scanToPng(f, 0, 500, k, File(work, "sp_int$k"))
        val expW = (f.n + k - 1) / k
        var ok = img.width == expW && cols == expW
        for (c in 0 until expW) {
            val g = px(img, c, h / 2)[1]
            val exp = ((c * k) * 11) % 256
            val dd = minOf(abs(g - exp), 256 - abs(g - exp))
            if (dd > 8) ok = false
        }
        check("interval $k: width=$expW and columns come from frames 0,$k,${2 * k},...", ok, "got ${img.width}")
    }
}

/** Planar vs semi-planar, row padding and crop offsets must all give identical columns. */
fun testLayouts() {
    val w = 320
    val h = 180
    val f = makeClip("layout", w, h, 6, "r='X*255/W':g='mod(N*40,256)':b='Y*255/H'", "")
    val conv = YuvToRgb(YuvMatrix.BT709, false)
    var allEqual = true
    for (rot in listOf(0, 90, 180, 270)) {
        val dw = ColumnMapper.displayWidth(w, h, rot)
        val dh = ColumnMapper.displayHeight(w, h, rot)
        val plan = ColumnMapper.plan(w, h, rot, ColumnMapper.columnX(dw, 500))
        for (i in 0 until f.n) {
            val (y, u, v) = planar(f, i)
            val a = ByteArray(dh * 3)
            conv.readColumn(y, u, v, 0, 0, 0, plan, a)

            // Padded rows + visible area starting at (cropLeft, cropTop), NV12-style interleaved chroma.
            val cl = 4
            val ct = 2
            val yStride = w + cl + 48
            val yBuf = ByteArray(yStride * (h + ct + 6)) { 0x55 }
            for (r in 0 until h) System.arraycopy(f.yuv, f.yPlane(i) + r * w, yBuf, (r + ct) * yStride + cl, w)
            val cStride = yStride // interleaved UV: (w/2)*2 bytes per row + padding
            val uvBuf = ByteArray(cStride * ((h + ct + 6) / 2)) { 0x33 }
            for (r in 0 until h / 2) for (c in 0 until w / 2) {
                uvBuf[(r + ct / 2) * cStride + (c + cl / 2) * 2] = f.yuv[f.uPlane(i) + r * (w / 2) + c]
                uvBuf[(r + ct / 2) * cStride + (c + cl / 2) * 2 + 1] = f.yuv[f.vPlane(i) + r * (w / 2) + c]
            }
            val yv = PlaneView(ByteBuffer.wrap(yBuf), yStride, 1)
            val uv = PlaneView(ByteBuffer.wrap(uvBuf), cStride, 2)
            val vv = PlaneView(ByteBuffer.wrap(uvBuf, 1, uvBuf.size - 1).slice(), cStride, 2)
            val b = ByteArray(dh * 3)
            conv.readColumn(yv, uv, vv, cl, ct, 0, plan, b)
            if (!a.contentEquals(b)) allEqual = false
        }
    }
    check("padded stride + crop offset + interleaved chroma == planar, all rotations", allEqual)

    // 16-bit (P010-like) layout: value<<6 in little-endian words, read through the high byte.
    val i0 = 0
    val (y, u, v) = planar(f, i0)
    val p010Y = ByteArray(w * h * 2)
    for (k in 0 until w * h) {
        val s8 = f.yuv[f.yPlane(i0) + k].toInt() and 255
        val s10 = s8 shl 2
        val word = s10 shl 6
        p010Y[k * 2] = (word and 255).toByte(); p010Y[k * 2 + 1] = (word shr 8).toByte()
    }
    val p010C = ByteArray((w / 2) * (h / 2) * 4)
    for (k in 0 until (w / 2) * (h / 2)) {
        val uu = (f.yuv[f.uPlane(i0) + k].toInt() and 255) shl 8
        val vv = (f.yuv[f.vPlane(i0) + k].toInt() and 255) shl 8
        p010C[k * 4] = (uu and 255).toByte(); p010C[k * 4 + 1] = (uu shr 8).toByte()
        p010C[k * 4 + 2] = (vv and 255).toByte(); p010C[k * 4 + 3] = (vv shr 8).toByte()
    }
    val plan = ColumnMapper.plan(w, h, 0, 160)
    val a = ByteArray(h * 3)
    val b = ByteArray(h * 3)
    conv.readColumn(y, u, v, 0, 0, 0, plan, a)
    conv.readColumn(
        PlaneView(ByteBuffer.wrap(p010Y), w * 2, 2),
        PlaneView(ByteBuffer.wrap(p010C), (w / 2) * 4, 4),
        PlaneView(ByteBuffer.wrap(p010C, 2, p010C.size - 2).slice(), (w / 2) * 4, 4),
        0, 0, 1, plan, b,
    )
    check("P010-style 16-bit layout read via high byte == 8-bit result", a.contentEquals(b))
}

fun testPngRoundTrips() {
    val rnd = Random(7)
    for ((w, h) in listOf(1 to 1, 1 to 33, 7 to 100, 100 to 1, 257 to 65, 1000 to 2160, 3 to 64, 5 to 32, 5 to 31)) {
        val dir = File(work, "png_${w}x$h")
        val spool = ColumnSpool(dir, h)
        val expected = Array(w) { ByteArray(h * 3) }
        for (x in 0 until w) {
            val col = expected[x]
            for (y in 0 until h) {
                if (x % 3 == 0) { // noisy columns, incompressible
                    col[y * 3] = rnd.nextInt(256).toByte(); col[y * 3 + 1] = rnd.nextInt(256).toByte(); col[y * 3 + 2] = rnd.nextInt(256).toByte()
                } else { // smooth columns, exercise all filters
                    col[y * 3] = ((x + y) and 255).toByte(); col[y * 3 + 1] = ((x * 2) and 255).toByte(); col[y * 3 + 2] = ((y * 3) and 255).toByte()
                }
            }
            spool.append(col)
        }
        spool.close()
        val bos = ByteArrayOutputStream()
        PngStreamWriter.write(spool, bos)
        val img = ImageIO.read(bos.toByteArray().inputStream())
        var ok = img.width == w && img.height == h
        if (ok) loop@ for (x in 0 until w) for (y in 0 until h) {
            val p = px(img, x, y)
            val e = expected[x]
            if (p[0] != (e[y * 3].toInt() and 255) || p[1] != (e[y * 3 + 1].toInt() and 255) || p[2] != (e[y * 3 + 2].toInt() and 255)) { ok = false; break@loop }
        }
        check("PNG ${w}x$h decodes (ImageIO) bit-exact, size=${bos.size()}", ok)
        spool.deleteFiles()
    }
    // Zero-column spool must be refused, not produce a corrupt file.
    val dir = File(work, "png_empty")
    val s = ColumnSpool(dir, 10); s.close()
    val refused = try { PngStreamWriter.write(s, ByteArrayOutputStream()); false } catch (e: IllegalArgumentException) { true }
    check("0-column image is refused", refused)
    s.deleteFiles()
}

fun testPreview() {
    val pv = PreviewBuilder(2160, 36000)
    check("preview of 36000x2160 stays small", pv.width <= 1600 && pv.height <= 1200 && pv.width * pv.height <= 1_920_000, "${pv.width}x${pv.height}")
    val rgb = ByteArray(2160 * 3) { 7 }
    for (i in 0 until 36000) pv.addColumn(i, rgb)
    check("preview fills every column when all frames arrive", pv.filledWidth == pv.width)
}

// ----- streaming / memory test (run with -Xmx64m) -----

fun bigPixel(x: Int, y: Int, c: Int): Int = when (c) {
    0 -> (x / 7 + y / 3) and 255
    1 -> ((x * 13) xor (y * 7)) and 255
    else -> ((x * y) shr 6) and 255
}

fun bigTest() {
    val w = 20000
    val h = 2160
    val dir = File(work, "big")
    val t0 = System.currentTimeMillis()
    val spool = ColumnSpool(dir, h)
    val col = ByteArray(h * 3)
    for (x in 0 until w) {
        for (y in 0 until h) for (c in 0 until 3) col[y * 3 + c] = bigPixel(x, y, c).toByte()
        spool.append(col)
    }
    spool.close()
    val png = File(work, "big.png")
    BufferedOutputStream(FileOutputStream(png), 1 shl 18).use { PngStreamWriter.write(spool, it) }
    val t1 = System.currentTimeMillis()
    println("  wrote ${w}x$h PNG, ${png.length() / 1024 / 1024} MB (raw ${w.toLong() * h * 3 / 1024 / 1024} MB) in ${t1 - t0} ms, heap max ${Runtime.getRuntime().maxMemory() / 1024 / 1024} MB")

    val md = MessageDigest.getInstance("MD5")
    val row = ByteArray(w * 3)
    for (y in 0 until h) {
        for (x in 0 until w) for (c in 0 until 3) row[x * 3 + c] = bigPixel(x, y, c).toByte()
        md.update(row)
    }
    val expected = md.digest().joinToString("") { "%02x".format(it) }
    val log = File(work, "md5.log")
    ProcessBuilder("ffmpeg", "-v", "error", "-y", "-i", png.path, "-pix_fmt", "rgb24", "-c:v", "rawvideo", "-f", "md5", "-")
        .redirectErrorStream(true).redirectOutput(log).start().waitFor()
    val got = log.readText().trim().removePrefix("MD5=")
    check("20000x2160 PNG written with a 64 MB heap; ffmpeg decode md5 == expected", got == expected, "expected=$expected got=$got")
    spool.deleteFiles()
}

fun main(args: Array<String>) {
    work = File(System.getProperty("work") ?: error("pass -Dwork=<dir>"))
    work.mkdirs()
    if (args.firstOrNull() == "big") {
        bigTest()
    } else {
        println("== mapper"); testMapper()
        println("== solid-colour conversion vs ffmpeg"); testSolidConversion()
        println("== layouts"); testLayouts()
        println("== PNG round trips"); testPngRoundTrips()
        println("== preview"); testPreview()
        println("== geometry, rotation, order, interval vs ffmpeg reference"); testGeometry()
        println("== canonical frame layouts"); testCanonicalLayouts()
        println("== plan"); testPlan()
        println("== photo-per-scan-line cube vs ffmpeg"); testCube()
    }
    println(if (failures == 0) "\nALL CHECKS PASSED" else "\n$failures CHECK(S) FAILED")
    System.exit(if (failures == 0) 0 else 1)
}
