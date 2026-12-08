// Verification of the "photo per scan line" core: CanonicalFrame -> CubeSpool -> PhotoAssembler.
// Expected photos are computed here straight from ffmpeg's own (rotated) raw frames, by a plain
// triple loop, so the check does not share code with the implementation.

import com.centerline.slitscan.core.CanonicalFrame
import com.centerline.slitscan.core.ColumnMapper
import com.centerline.slitscan.core.CubeLayout
import com.centerline.slitscan.core.CubeSpool
import com.centerline.slitscan.core.PhotoAssembler
import com.centerline.slitscan.core.PlaneView
import com.centerline.slitscan.core.ScanVideoPlan
import java.io.File
import java.nio.ByteBuffer

fun expectedPhoto(
    ry: ByteArray, dw: Int, dh: Int, srcFrames: Int, interval: Int, x: Int, outW: Int, outH: Int,
): ByteArray {
    val fs = dw * dh * 3 / 2
    val kept = (srcFrames + interval - 1) / interval
    val cwp = outW / 2
    val chp = outH / 2
    val e = ByteArray(outW * outH + 2 * cwp * chp)
    java.util.Arrays.fill(e, 0, outW * outH, 16.toByte())
    java.util.Arrays.fill(e, outW * outH, e.size, 128.toByte())
    val uOff = outW * outH
    val vOff = uOff + cwp * chp
    for (t in 0 until kept) {
        val src = t * interval
        for (y in 0 until dh) e[y * outW + t] = ry[src * fs + y * dw + x]
    }
    val cr = dw / 2
    for (ct in 0 until (kept + 1) / 2) {
        for (cy in 0 until dh / 2) {
            for (plane in 0..1) {
                val vals = ArrayList<Int>()
                for (t in listOf(2 * ct, 2 * ct + 1)) {
                    if (t >= kept) continue
                    val base = t * interval * fs + dw * dh + plane * cr * (dh / 2)
                    vals.add(ry[base + cy * cr + (x shr 1)].toInt() and 255)
                }
                val v = if (vals.size == 2) (vals[0] + vals[1] + 1) shr 1 else vals[0]
                e[(if (plane == 0) uOff else vOff) + cy * cwp + ct] = v.toByte()
            }
        }
    }
    return e
}

fun testCube() {
    val w = 128
    val h = 96
    val n = 20
    val f = makeClip("cube", w, h, n, "r='X*255/W':g='mod(N*40,256)':b='Y*255/H'", "")
    check("cube clip has $n frames", f.n == n, "n=${f.n}")
    val mp4 = File(work, "cube.mp4")

    for (rot in listOf(0, 90, 180, 270)) {
        val vf = when (rot) { 90 -> "transpose=clock"; 180 -> "hflip,vflip"; 270 -> "transpose=cclock"; else -> "null" }
        val rotYuv = File(work, "cube_r$rot.yuv")
        sh("ffmpeg", "-y", "-i", mp4.path, "-vf", vf, "-f", "rawvideo", "-pix_fmt", "yuv420p", rotYuv.path)
        val ry = rotYuv.readBytes()
        val dw = ColumnMapper.displayWidth(w, h, rot)
        val dh = ColumnMapper.displayHeight(w, h, rot)

        for ((interval, colStep) in listOf(1 to 1, 3 to 5, 7 to 2)) {
            val layout = CubeLayout(dw, dh, colStep)
            val kept = (n + interval - 1) / interval
            val outW = (kept + 1) / 2 * 2 + 2 // even, with 1-2 padding columns
            val outH = dh + 2
            val asm = PhotoAssembler(layout, kept, outW, outH, false)
            val mid = layout.photos / 2
            var bad = 0
            var compared = 0
            var padBad = 0
            // two decode passes over disjoint photo ranges, small groups to exercise several group files
            for ((a, b) in listOf(0 to mid, mid to layout.photos)) {
                val spool = CubeSpool(File(work, "cube_sp_${rot}_${interval}_${colStep}_$a"), layout, w, h, rot, a, b, 3)
                val cf = CanonicalFrame(w, h)
                for (i in 0 until n) {
                    if (i % interval != 0) continue
                    val (y, u, v) = planar(f, i)
                    cf.load(y, u, v, 0, 0, 0)
                    spool.addFrame(cf)
                }
                spool.close()
                if (spool.framesAdded != kept) bad++
                val out = ByteArray(asm.frameBytes)
                for (g in 0 until spool.groups) {
                    val data = spool.readGroup(g)
                    for (j in 0 until spool.groupColumns(g)) {
                        val k = spool.groupFirstPhoto(g) + j
                        asm.build(data, spool.groupColumns(g), j, out)
                        val exp = expectedPhoto(ry, dw, dh, n, interval, layout.colX(k), outW, outH)
                        if (!out.contentEquals(exp)) bad++
                        // padding must be black / neutral
                        for (y in 0 until outH) for (t in kept until outW) if (out[y * outW + t].toInt() != 16) padBad++
                        for (t in 0 until outW) for (y in dh until outH) if (out[y * outW + t].toInt() != 16) padBad++
                        compared++
                    }
                }
                spool.deleteFiles()
            }
            check(
                "cube rot=$rot interval=$interval colStep=$colStep: ${layout.photos} photos of $kept x $dh bit-exact vs ffmpeg frames (2 passes)",
                bad == 0 && compared == layout.photos && padBad == 0,
                "bad=$bad compared=$compared padBad=$padBad",
            )
        }
    }
}

/** Padded strides, crop offsets, NV12-style interleaved chroma and 16-bit words give the same canonical frame. */
fun testCanonicalLayouts() {
    val w = 320
    val h = 180
    val f = makeClip("canon", w, h, 2, "r='X*255/W':g='mod(N*40,256)':b='Y*255/H'", "")
    val (y, u, v) = planar(f, 1)
    val ref = CanonicalFrame(w, h)
    ref.load(y, u, v, 0, 0, 0)

    val cl = 4
    val ct = 2
    val yStride = w + cl + 48
    val yBuf = ByteArray(yStride * (h + ct + 6)) { 0x55 }
    for (r in 0 until h) System.arraycopy(f.yuv, f.yPlane(1) + r * w, yBuf, (r + ct) * yStride + cl, w)
    val uvBuf = ByteArray(yStride * ((h + ct + 6) / 2)) { 0x33 }
    for (r in 0 until h / 2) for (c in 0 until w / 2) {
        uvBuf[(r + ct / 2) * yStride + (c + cl / 2) * 2] = f.yuv[f.uPlane(1) + r * (w / 2) + c]
        uvBuf[(r + ct / 2) * yStride + (c + cl / 2) * 2 + 1] = f.yuv[f.vPlane(1) + r * (w / 2) + c]
    }
    val nv = CanonicalFrame(w, h)
    nv.load(
        PlaneView(ByteBuffer.wrap(yBuf), yStride, 1),
        PlaneView(ByteBuffer.wrap(uvBuf), yStride, 2),
        PlaneView(ByteBuffer.wrap(uvBuf, 1, uvBuf.size - 1).slice(), yStride, 2),
        cl, ct, 0,
    )
    check("canonical frame from padded NV12 with crop == planar", nv.y.contentEquals(ref.y) && nv.u.contentEquals(ref.u) && nv.v.contentEquals(ref.v))

    val p010Y = ByteArray(w * h * 2)
    for (k in 0 until w * h) {
        val word = ((f.yuv[f.yPlane(1) + k].toInt() and 255) shl 2) shl 6
        p010Y[k * 2] = (word and 255).toByte(); p010Y[k * 2 + 1] = (word shr 8).toByte()
    }
    val p010C = ByteArray((w / 2) * (h / 2) * 4)
    for (k in 0 until (w / 2) * (h / 2)) {
        val uu = (f.yuv[f.uPlane(1) + k].toInt() and 255) shl 8
        val vv = (f.yuv[f.vPlane(1) + k].toInt() and 255) shl 8
        p010C[k * 4] = (uu and 255).toByte(); p010C[k * 4 + 1] = (uu shr 8).toByte()
        p010C[k * 4 + 2] = (vv and 255).toByte(); p010C[k * 4 + 3] = (vv shr 8).toByte()
    }
    val pc = CanonicalFrame(w, h)
    pc.load(
        PlaneView(ByteBuffer.wrap(p010Y), w * 2, 2),
        PlaneView(ByteBuffer.wrap(p010C), (w / 2) * 4, 4),
        PlaneView(ByteBuffer.wrap(p010C, 2, p010C.size - 2).slice(), (w / 2) * 4, 4),
        0, 0, 1,
    )
    check("canonical frame from 16-bit (P010-style) layout == 8-bit planar", pc.y.contentEquals(ref.y) && pc.u.contentEquals(ref.u) && pc.v.contentEquals(ref.v))
}

fun testPlan() {
    val p = ScanVideoPlan(1920, 1080, 300, 1, 1, 30)
    check("plan 1920x1080, 300 frames: 1920 photos of 300 x 1080", p.photos == 1920 && p.keptFrames == 300 && p.layout.recLen == 2160)
    check("plan duration = 64 s at 30 fps", Math.abs(p.durationSec - 64.0) < 1e-9)
    check("plan working bytes = 300*1920*2160", p.workBytes == 300L * 1920 * 2160)
    val per = p.photosPerPass(1L shl 30, 0)
    check("plan splits into passes when space is short", per in 1 until 1920 && p.passes(per) == (1920 + per - 1) / per, "perPass=$per passes=${p.passes(per)}")
    check("plan reports 0 when not even one photo fits", p.photosPerPass(1000, 0) == 0 && p.passes(0) == 0)
    val q = ScanVideoPlan(1080, 1920, 301, 2, 4, 24)
    check("plan interval/colStep round up", q.keptFrames == 151 && q.photos == 270)
    val spoolGroup = CubeSpool.chooseGroupSize(300, 2160, 1920)
    check("group size keeps file count <= 256", (1920 + spoolGroup - 1) / spoolGroup <= 256, "G=$spoolGroup")
}
