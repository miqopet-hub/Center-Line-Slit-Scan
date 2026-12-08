package com.centerline.slitscan

import android.content.Context
import android.media.Image
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.centerline.slitscan.core.CanonicalFrame
import com.centerline.slitscan.core.YuvMatrix
import com.centerline.slitscan.core.YuvToRgb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.abs

/**
 * Runs the real MediaExtractor/MediaCodec pipeline on the emulator against test clips whose
 * pixels are known: R = x*255/128 (coded), G = 2*frame, B = y*255/96 (coded).
 */
@RunWith(AndroidJUnit4::class)
class PipelineTest {
    private val testCtx: Context = InstrumentationRegistry.getInstrumentation().context
    private val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext

    private val codedW = 128
    private val codedH = 96

    private fun asset(name: String): Uri {
        val f = File(ctx.cacheDir, name)
        testCtx.assets.open(name).use { i -> f.outputStream().use { o -> i.copyTo(o) } }
        return Uri.fromFile(f)
    }

    private fun fresh(name: String): File {
        val d = File(ctx.cacheDir, "t_$name")
        d.deleteRecursively()
        d.mkdirs()
        return d
    }

    @Test
    fun probeReadsRealDimensionsAndFrameCount() {
        val info = VideoInfo.probe(ctx, asset("test_pattern.mp4"))
        assertEquals(128, info.codedWidth)
        assertEquals(96, info.codedHeight)
        assertEquals(0, info.rotation)
        assertEquals(120, info.sampleCount)
        assertEquals(128, info.displayWidth)
        assertEquals(96, info.displayHeight)
    }

    @Test
    fun singlePhotoHasOneColumnPerFrame() {
        val info = VideoInfo.probe(ctx, asset("test_pattern.mp4"))
        val res = SlitScanProcessor(ctx, info, ScanConfig(500, 1, 0)).run(fresh("single")) {}
        assertEquals("status, error=${res.error} problems=${res.problems}", ScanStatus.COMPLETE, res.status)
        assertEquals(120, res.columns)
        assertEquals(96, res.height)
        assertEquals(64, res.columnX)
        assertTrue("problems: ${res.problems}", res.problems.isEmpty())
        val spool = res.spool!!
        val band = spool.bandFile(0).readBytes()
        val bh = spool.bandHeight(0)
        for (t in listOf(5, 60, 110)) {
            val o = t * bh * 3 // top pixel of column t
            val r = band[o].toInt() and 255
            val g = band[o + 1].toInt() and 255
            val b = band[o + 2].toInt() and 255
            assertNear("single R t=$t", r, 64 * 255 / 128)
            assertNear("single G t=$t", g, 2 * t)
            assertNear("single B t=$t", b, 0)
        }
        spool.deleteFiles()
    }

    @Test
    fun videoEveryColumnEveryFrame() {
        runVideo("test_pattern.mp4", interval = 1, colStep = 1, fps = 30, maxPerPass = 0, expectPasses = 1)
    }

    @Test
    fun videoRotatedSource() {
        val info = VideoInfo.probe(ctx, asset("test_pattern_rot.mp4"))
        assertTrue("rotation should be 90 or 270, was ${info.rotation}", info.rotation == 90 || info.rotation == 270)
        assertEquals(96, info.displayWidth)
        assertEquals(128, info.displayHeight)
        runVideo("test_pattern_rot.mp4", interval = 2, colStep = 4, fps = 24, maxPerPass = 0, expectPasses = 1)
    }

    @Test
    fun videoInSeveralPasses() {
        runVideo("test_pattern.mp4", interval = 3, colStep = 2, fps = 60, maxPerPass = 20, expectPasses = 4)
    }

    @Test
    fun tooWideForEncoderRaisesIntervalInsteadOfFailing() {
        val info = VideoInfo.probe(ctx, asset("test_long.mp4"))
        assertEquals(2000, info.sampleCount)
        val maxW = VideoWriter.maxSupportedWidth(96)
        val dir = fresh("toowide")
        val res = ScanVideoProcessor(ctx, info, ScanVideoConfig(1, 8, 30, 1.0)).run(File(dir, "work"), File(dir, "out.mp4"), {}, {})
        val msg = "maxW=$maxW status=${res.status} error=${res.error} problems=${res.problems} notes=${res.notes}"
        assertEquals(msg, VideoStatus.COMPLETE, res.status)
        assertTrue(msg, res.keptFrames <= maxW)
        assertEquals(msg, 16, res.photos)
        if (2000 > maxW) assertTrue(msg, res.notes.any { it.contains("Frame interval raised") })
        val v = VideoInfo.probe(ctx, Uri.fromFile(File(dir, "out.mp4")))
        assertEquals(msg, 16, v.sampleCount)
    }

    // ------------------------------------------------------------------------------------

    private fun runVideo(asset: String, interval: Int, colStep: Int, fps: Int, maxPerPass: Int, expectPasses: Int) {
        val info = VideoInfo.probe(ctx, asset(asset))
        val rot = info.rotation
        val dw = info.displayWidth
        val dh = info.displayHeight
        val kept = (120 + interval - 1) / interval
        val photos = (dw + colStep - 1) / colStep
        val dir = fresh("video_${asset}_${interval}_$colStep")
        val out = File(dir, "out.mp4")
        val cfg = ScanVideoConfig(interval, colStep, fps, 1.5, maxPerPass)

        val res = ScanVideoProcessor(ctx, info, cfg).run(File(dir, "work"), out, {}, {})
        val ctxMsg = "asset=$asset interval=$interval colStep=$colStep: status=${res.status} error=${res.error} " +
            "problems=${res.problems} notes=${res.notes}"
        assertEquals(ctxMsg, VideoStatus.COMPLETE, res.status)
        assertTrue("problems: ${res.problems}", res.problems.isEmpty())
        assertEquals(ctxMsg, photos, res.photos)
        assertEquals(ctxMsg, expectPasses, res.passes)
        assertEquals(ctxMsg, 120, res.framesDecoded)
        assertEquals(ctxMsg, kept, res.keptFrames)
        assertTrue("canvas ${res.videoW}x${res.videoH} must hold ${kept}x$dh", res.videoW >= kept && res.videoH >= dh)
        assertTrue(out.exists() && out.length() > 0)

        // --- the video file itself: size, frame count, timestamps
        val vinfo = VideoInfo.probe(ctx, Uri.fromFile(out))
        assertEquals("video frame count ($ctxMsg)", photos, vinfo.sampleCount)
        assertEquals(res.videoW, vinfo.codedWidth)
        assertEquals(res.videoH, vinfo.codedHeight)
        for (i in 0 until photos) {
            val expectUs = i * 1_000_000L / fps
            assertTrue("pts[$i]=${vinfo.sortedPtsUs[i]} expected ~$expectUs", abs(vinfo.sortedPtsUs[i] - expectUs) <= 2000)
        }

        // --- decode the video back and compare real pixels of a few photos with the known pattern
        val wanted = setOf(0, photos / 2, photos - 1)
        val grabbed = HashMap<Int, CanonicalFrame>()
        val decodeOutcome = FrameDecoder(ctx, vinfo, 1).run(object : FrameListener {
            var geom: FrameGeometry? = null
            override fun onAttemptStart() { grabbed.clear() }
            override fun onGeometry(g: FrameGeometry) { geom = g }
            override fun onFrame(image: Image, keptIndex: Int, ptsUs: Long): Boolean {
                if (keptIndex in wanted) {
                    val g = geom!!
                    val (y, u, v) = planeViews(image)
                    grabbed[keptIndex] = CanonicalFrame(g.visibleW, g.visibleH).also {
                        it.load(y, u, v, g.cropLeft, g.cropTop, g.sampleByteOffset)
                    }
                }
                return true
            }
            override fun onProgress(decoded: Int, kept: Int, expected: Int) {}
        })
        assertEquals("decoding the output video: ${decodeOutcome.error} ${decodeOutcome.problems}", DecodeStatus.COMPLETE, decodeOutcome.status)

        val conv = YuvToRgb(YuvMatrix.BT709, false)
        val rgb = ByteArray(3)
        for (p in wanted) {
            assertNotNull("photo $p not decoded", grabbed[p])
            val f = grabbed[p]!!
            val x = p * colStep
            for (t in listOf(3, kept / 2, kept - 4)) {
                for (y in listOf(10, dh / 2, dh - 10)) {
                    val yy = f.y[y * f.w + t].toInt() and 255
                    val ci = (y / 2) * f.cw + (t / 2)
                    conv.convert(yy, f.u[ci].toInt() and 255, f.v[ci].toInt() and 255, rgb, 0)
                    val r = rgb[0].toInt() and 255
                    val g = rgb[1].toInt() and 255
                    val b = rgb[2].toInt() and 255
                    // expected (see class comment); rotation maps display (x, y) to coded pixels
                    val (cx, cy) = when (rot) {
                        0 -> x to y
                        90 -> y to (codedH - 1 - x)
                        180 -> (codedW - 1 - x) to (codedH - 1 - y)
                        else -> (codedW - 1 - y) to x
                    }
                    val where = "photo=$p x=$x t=$t y=$y rot=$rot"
                    assertNear("R $where", r, cx * 255 / codedW)
                    assertNear("G $where", g, 2 * (t * interval))
                    assertNear("B $where", b, cy * 255 / codedH)
                }
            }
        }
    }

    private fun assertNear(what: String, actual: Int, expected: Int, tol: Int = 18) {
        assertTrue("$what: got $actual, expected about $expected (±$tol)", abs(actual - expected) <= tol)
    }
}
