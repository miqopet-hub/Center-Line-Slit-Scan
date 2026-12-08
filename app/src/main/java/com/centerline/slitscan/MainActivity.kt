package com.centerline.slitscan

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import com.centerline.slitscan.core.ColumnMapper
import com.centerline.slitscan.core.FramePreview
import com.centerline.slitscan.core.PreviewBuilder
import com.centerline.slitscan.core.ScanVideoPlan
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())

    private lateinit var btnSelect: Button
    private lateinit var btnMakeVideo: Button
    private lateinit var btnStart: Button
    private lateinit var btnSave: Button
    private lateinit var txtInfo: TextView
    private lateinit var txtPlan: TextView
    private lateinit var txtPosition: TextView
    private lateinit var txtStatus: TextView
    private lateinit var txtReport: TextView
    private lateinit var seek: SeekBar
    private lateinit var spinInterval: Spinner
    private lateinit var spinMax: Spinner
    private lateinit var spinColStep: Spinner
    private lateinit var spinFps: Spinner
    private lateinit var spinQuality: Spinner
    private lateinit var progress: ProgressBar
    private lateinit var img: ImageView

    private val intervals = intArrayOf(1, 2, 3, 5, 10)
    private val intervalLabels = arrayOf("Every frame", "Every 2 frames", "Every 3 frames", "Every 5 frames", "Every 10 frames")
    private val colSteps = intArrayOf(1, 2, 4, 8)
    private val colStepLabels = arrayOf("Every column (most photos)", "Every 2nd column", "Every 4th column", "Every 8th column")
    private val fpsValues = intArrayOf(24, 30, 60)
    private val fpsLabels = arrayOf("24 fps", "30 fps", "60 fps")
    private val qualityBpp = doubleArrayOf(0.25, 0.6, 1.5)
    private val qualityLabels = arrayOf("Standard", "High", "Maximum")
    private val maxWidths = intArrayOf(0, 1000, 2000, 5000, 10000, 20000, 50000)
    private val maxWidthLabels = arrayOf(
        "No limit", "1,000 columns", "2,000 columns", "5,000 columns", "10,000 columns", "20,000 columns", "50,000 columns",
    )

    private val MODE_NONE = 0
    private val MODE_VIDEO = 1
    private val MODE_SINGLE = 2

    private var info: VideoInfo? = null
    private var result: ScanResult? = null
    private var singleProcessor: SlitScanProcessor? = null
    private var videoProcessor: ScanVideoProcessor? = null
    private var worker: Thread? = null
    private var mode = MODE_NONE
    private var cancelling = false
    private var saving = false
    private var settingsUsed = ""
    private var lastBitmap: Bitmap? = null

    private val singleSpoolDir: File get() = File(cacheDir, "spool")
    private val videoWorkDir: File get() = File(cacheDir, "videowork")
    private val videoOutFile: File get() = File(cacheDir, "videoout/scan.mp4")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // targetSdk 35 draws edge-to-edge: without this the top button sits under the status bar and taps never reach it.
        findViewById<View>(android.R.id.content).setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(b.left, b.top, b.right, b.bottom)
                WindowInsets.CONSUMED
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                insets
            }
        }

        btnSelect = findViewById(R.id.btnSelect)
        btnMakeVideo = findViewById(R.id.btnMakeVideo)
        btnStart = findViewById(R.id.btnStart)
        btnSave = findViewById(R.id.btnSave)
        txtInfo = findViewById(R.id.txtInfo)
        txtPlan = findViewById(R.id.txtPlan)
        txtPosition = findViewById(R.id.txtPosition)
        txtStatus = findViewById(R.id.txtStatus)
        txtReport = findViewById(R.id.txtReport)
        seek = findViewById(R.id.seekPosition)
        spinInterval = findViewById(R.id.spinInterval)
        spinMax = findViewById(R.id.spinMaxWidth)
        spinColStep = findViewById(R.id.spinColStep)
        spinFps = findViewById(R.id.spinFps)
        spinQuality = findViewById(R.id.spinQuality)
        progress = findViewById(R.id.progress)
        img = findViewById(R.id.imgPreview)

        fun adapter(items: Array<String>) = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)
        spinInterval.adapter = adapter(intervalLabels)
        spinMax.adapter = adapter(maxWidthLabels)
        spinColStep.adapter = adapter(colStepLabels)
        spinFps.adapter = adapter(fpsLabels)
        spinFps.setSelection(1)
        spinQuality.adapter = adapter(qualityLabels)
        spinQuality.setSelection(1)

        val refresh = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) = updateLabels()
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        spinInterval.onItemSelectedListener = refresh
        spinColStep.onItemSelectedListener = refresh
        spinFps.onItemSelectedListener = refresh
        spinQuality.onItemSelectedListener = refresh

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) = updateLabels()
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        btnSelect.setOnClickListener { pickVideo() }
        btnMakeVideo.setOnClickListener { if (mode == MODE_VIDEO) cancelProcessing() else startVideo() }
        btnStart.setOnClickListener { if (mode == MODE_SINGLE) cancelProcessing() else startSingle() }
        btnSave.setOnClickListener { savePng() }

        // Leftovers from a previous run that was killed.
        Thread {
            deleteDir(singleSpoolDir)
            videoWorkDir.deleteRecursively()
            File(cacheDir, "videoout").deleteRecursively()
        }.start()
        updateLabels()
        updateControls()
    }

    override fun onDestroy() {
        singleProcessor?.cancelled = true
        videoProcessor?.cancelled = true
        super.onDestroy()
    }

    // ---------------------------------------------------------------- picking

    @Suppress("DEPRECATION")
    private fun pickVideo() {
        txtInfo.text = "Opening file picker…"
        val openDocument = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "video/*"
        }
        val getContent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "video/*"
        }
        for (intent in listOf(openDocument, getContent)) {
            try {
                startActivityForResult(intent, REQ_PICK)
                return
            } catch (_: ActivityNotFoundException) {
                // try the next kind of picker
            } catch (t: Throwable) {
                txtInfo.text = "Could not open the file picker: ${t.message ?: t.javaClass.simpleName}"
                return
            }
        }
        txtInfo.text = "No file picker app was found on this device."
    }

    @Deprecated("Framework Activity API; keeps the app free of AndroidX")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK) return
        if (resultCode != RESULT_OK) {
            if (info == null) txtInfo.text = "No video selected."
            return
        }
        val uri = data?.data
        if (uri == null) {
            txtInfo.text = "The picker returned no file."
            return
        }
        loadVideo(uri)
    }

    private fun loadVideo(uri: Uri) {
        if (worker != null) return
        discardResult()
        info = null
        updateControls()
        txtInfo.text = "Reading video…"
        txtStatus.text = ""
        txtReport.text = ""
        Thread {
            try {
                val vi = VideoInfo.probe(applicationContext, uri)
                ui.post {
                    info = vi
                    txtInfo.text = vi.describe()
                    updateLabels()
                    updateControls()
                }
            } catch (t: Throwable) {
                ui.post {
                    txtInfo.text = "Cannot use this file: ${t.message ?: t.javaClass.simpleName}"
                }
            }
        }.start()
    }

    private fun videoConfig() = ScanVideoConfig(
        interval = intervals[spinInterval.selectedItemPosition],
        colStep = colSteps[spinColStep.selectedItemPosition],
        fps = fpsValues[spinFps.selectedItemPosition],
        bitsPerPixel = qualityBpp[spinQuality.selectedItemPosition],
    )

    private fun updateLabels() {
        val permille = seek.progress
        val sb = StringBuilder(String.format(Locale.US, "Scan position: %.1f%%", permille / 10.0))
        val vi = info
        if (vi != null) {
            val x = ColumnMapper.columnX(vi.displayWidth, permille)
            sb.append("  →  column x = $x of ${vi.displayWidth}")
            val k = intervals[spinInterval.selectedItemPosition]
            sb.append("\nOutput will be about ${(vi.sampleCount + k - 1) / k} × ${vi.displayHeight} px")
        }
        txtPosition.text = sb.toString()

        if (vi == null) {
            txtPlan.text = ""
        } else {
            try {
                val pre = ScanVideoProcessor.preflight(vi, videoConfig(), cacheDir.usableSpace)
                val t = StringBuilder(pre.plan.describe())
                t.append(String.format(Locale.US, "\nEstimated video size: %s.", ScanVideoPlan.humanBytes(pre.videoBytes)))
                if (pre.interval != pre.requestedInterval) {
                    t.append("\nFrame interval raised from ${pre.requestedInterval} to ${pre.interval}: this phone's video encoder allows photos at most ${pre.maxWidth} px wide.")
                }
                when {
                    pre.passes == 0 -> t.append("\nNOT ENOUGH FREE STORAGE for this setting. Use a larger frame interval or fewer photos.")
                    pre.passes > 1 -> t.append("\nStorage is limited, so the video will be read ${pre.passes} times (slower).")
                }
                txtPlan.text = t.toString()
            } catch (t: Throwable) {
                txtPlan.text = ""
            }
        }
    }

    // ---------------------------------------------------------------- state

    private fun updateControls() {
        val running = worker != null
        val has = info != null
        btnSelect.isEnabled = !running
        seek.isEnabled = !running
        spinInterval.isEnabled = !running
        spinMax.isEnabled = !running
        spinColStep.isEnabled = !running
        spinFps.isEnabled = !running
        spinQuality.isEnabled = !running
        btnMakeVideo.isEnabled = has && !saving && (if (running) mode == MODE_VIDEO && !cancelling else true)
        btnStart.isEnabled = has && !saving && (if (running) mode == MODE_SINGLE && !cancelling else true)
        btnMakeVideo.text = if (running && mode == MODE_VIDEO) "Cancel" else "Make Video"
        btnStart.text = if (running && mode == MODE_SINGLE) "Cancel" else "Start Processing"
        btnSave.isEnabled = !running && !saving && result?.spool != null
        if (running || saving) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun cancelProcessing() {
        cancelling = true
        singleProcessor?.cancelled = true
        videoProcessor?.cancelled = true
        txtStatus.text = "Cancelling…"
        updateControls()
    }

    private fun showPixels(pv: FramePreview.Result) {
        val bmp = Bitmap.createBitmap(pv.pixels, pv.width, pv.height, Bitmap.Config.ARGB_8888)
        img.setImageBitmap(bmp)
        lastBitmap?.recycle()
        lastBitmap = bmp
    }

    private fun discardResult() {
        result?.spool?.let { try { it.deleteFiles() } catch (_: Throwable) {} }
        result = null
        img.setImageDrawable(null)
        lastBitmap?.recycle()
        lastBitmap = null
    }

    // ------------------------------------------------------- scan video mode

    private fun startVideo() {
        val vi = info ?: return
        if (worker != null) return
        discardResult()
        val cfg = videoConfig()
        val effInterval = ScanVideoProcessor.preflight(vi, cfg, cacheDir.usableSpace).interval
        val p = ScanVideoProcessor(applicationContext, vi, cfg)
        videoProcessor = p
        mode = MODE_VIDEO
        cancelling = false
        progress.progress = 0
        txtReport.text = ""
        txtStatus.text = "Starting…"

        val base = vi.displayName.substringBeforeLast('.').replace(Regex("[^A-Za-z0-9._-]+"), "_").take(60).ifEmpty { "video" }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "${base}_scanvideo_${cfg.fps}fps_col${cfg.colStep}_every${effInterval}_$stamp.mp4"

        worker = Thread {
            val out = videoOutFile
            val res = p.run(
                videoWorkDir, out,
                { pr ->
                    ui.post {
                        progress.progress = (pr.fraction * 1000).toInt().coerceIn(0, 1000)
                        txtStatus.text = pr.label
                    }
                },
                { pv -> ui.post { showPixels(pv) } },
            )
            var savedName: String? = null
            var saveError: String? = null
            if (res.status == VideoStatus.COMPLETE && res.outFile != null) {
                ui.post { txtStatus.text = "Saving video…"; progress.progress = 995 }
                try {
                    savedName = VideoExporter.saveToMovies(applicationContext, res.outFile, name)
                    res.outFile.delete()
                } catch (t: Throwable) {
                    saveError = t.message ?: t.javaClass.simpleName
                }
            }
            ui.post { finishVideo(res, savedName, saveError) }
        }.also { it.start() }
        updateControls()
    }

    private fun finishVideo(res: ScanVideoResult, savedName: String?, saveError: String?) {
        worker = null
        mode = MODE_NONE
        cancelling = false
        val head = when {
            res.status == VideoStatus.COMPLETE && savedName != null -> {
                progress.progress = 1000
                "Done. Saved ${res.photos}-frame video (${res.videoW} × ${res.videoH}) to ${VideoExporter.FOLDER}/$savedName"
            }
            res.status == VideoStatus.COMPLETE -> "The video was made but saving it failed: $saveError"
            res.status == VideoStatus.CANCELLED -> "Cancelled. Nothing was saved."
            else -> "FAILED. No video was saved."
        }
        txtStatus.text = head

        val sb = StringBuilder()
        if (res.status == VideoStatus.COMPLETE) {
            sb.append("Photos (video frames): ${res.photos}\n")
            sb.append("Each photo: ${res.keptFrames} frames wide, ${res.videoH} px tall (video canvas ${res.videoW} × ${res.videoH})\n")
            sb.append("Frames decoded: ${res.framesDecoded}   Frames in file: ${res.framesInContainer}\n")
        }
        for (n in res.notes) sb.append(n).append('\n')
        if (res.problems.isNotEmpty()) {
            sb.append("\nPROBLEMS:\n")
            for (p in res.problems) sb.append("• ").append(p).append('\n')
        } else if (res.status == VideoStatus.COMPLETE) {
            sb.append("\nFrame check passed: every frame in the file was decoded once, in order.\n")
        }
        if (res.error != null && res.problems.none { it.contains(res.error) }) sb.append("\n").append(res.error).append('\n')
        txtReport.text = sb.toString()
        updateLabels()
        updateControls()
    }

    // ------------------------------------------------------ single photo mode

    private fun startSingle() {
        val vi = info ?: return
        if (worker != null) return
        discardResult()
        val cfg = ScanConfig(
            positionPermille = seek.progress,
            interval = intervals[spinInterval.selectedItemPosition],
            maxWidth = maxWidths[spinMax.selectedItemPosition],
        )
        settingsUsed = "x${String.format(Locale.US, "%.1f", cfg.positionPermille / 10.0)}pct_every${cfg.interval}"
        val p = SlitScanProcessor(applicationContext, vi, cfg)
        singleProcessor = p
        mode = MODE_SINGLE
        cancelling = false
        progress.progress = 0
        txtReport.text = ""
        txtStatus.text = "Starting…"

        var lastPreviewMs = 0L
        worker = Thread {
            deleteDir(singleSpoolDir)
            val res = p.run(singleSpoolDir) { pr ->
                val now = System.currentTimeMillis()
                val showPreview = now - lastPreviewMs > 500
                if (showPreview) lastPreviewMs = now
                ui.post {
                    val total = maxOf(1, pr.expectedFrames)
                    progress.progress = (1000L * pr.framesDecoded / total).toInt().coerceIn(0, 1000)
                    txtStatus.text = "Frames decoded: ${pr.framesDecoded} / ${pr.expectedFrames}   Columns: ${pr.columns}"
                    if (showPreview) showPreview(p.currentPreview)
                }
            }
            ui.post { finishSingle(res) }
        }.also { it.start() }
        updateControls()
    }

    private fun showPreview(pv: PreviewBuilder?) {
        if (pv == null) return
        val w = pv.filledWidth
        if (w <= 0) return
        val bmp = Bitmap.createBitmap(w, pv.height, Bitmap.Config.ARGB_8888)
        bmp.setPixels(pv.pixels, 0, pv.width, 0, 0, w, pv.height)
        img.setImageBitmap(bmp)
        lastBitmap?.recycle()
        lastBitmap = bmp
    }

    private fun finishSingle(res: ScanResult) {
        worker = null
        mode = MODE_NONE
        cancelling = false
        result = res
        progress.progress = if (res.status == ScanStatus.COMPLETE) 1000 else progress.progress
        res.preview?.let { showPreview(it) }

        val head = when (res.status) {
            ScanStatus.COMPLETE -> "Done."
            ScanStatus.STOPPED_AT_MAX_WIDTH -> "Stopped at the maximum width (not an error)."
            ScanStatus.CANCELLED -> "Cancelled. Columns collected so far can still be saved."
            ScanStatus.FAILED_PARTIAL -> "FAILED PART WAY. Only the columns before the failure were kept; saving gives a PARTIAL image."
            ScanStatus.FAILED -> "FAILED. No columns were produced."
        }
        txtStatus.text = head

        val sb = StringBuilder()
        if (res.columns > 0) {
            sb.append("Output: ${res.columns} × ${res.height} px\n")
            sb.append("Frames decoded: ${res.framesDecoded}   Frames in file: ${res.framesInContainer}\n")
            sb.append("Column x = ${res.columnX} of ${res.displayWidth}\n")
        }
        for (n in res.notes) sb.append(n).append('\n')
        if (res.problems.isNotEmpty()) {
            sb.append("\nPROBLEMS:\n")
            for (p in res.problems) sb.append("• ").append(p).append('\n')
        } else if (res.status == ScanStatus.COMPLETE) {
            sb.append("\nFrame check passed: every frame in the file was decoded once, in order.\n")
        }
        txtReport.text = sb.toString()
        updateControls()
    }

    private fun savePng() {
        val res = result ?: return
        val spool = res.spool ?: return
        val vi = info ?: return
        if (saving) return
        saving = true
        progress.progress = 0
        txtStatus.text = "Saving PNG…"
        updateControls()

        val partial = res.status == ScanStatus.FAILED_PARTIAL || res.status == ScanStatus.CANCELLED
        val base = vi.displayName.substringBeforeLast('.').replace(Regex("[^A-Za-z0-9._-]+"), "_").take(60).ifEmpty { "video" }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "${base}_slitscan_${settingsUsed}_$stamp${if (partial) "_PARTIAL" else ""}.png"
        val comments = listOf(
            "Software" to "Center-Line Slit Scan",
            "Comment" to "source=${vi.displayName}; columns=${res.columns}; height=${res.height}; " +
                "column_x=${res.columnX}/${res.displayWidth}; frames_decoded=${res.framesDecoded}; " +
                "frames_in_file=${res.framesInContainer}; settings=$settingsUsed",
        )

        Thread {
            try {
                val finalName = PngExporter.saveToPictures(applicationContext, spool, name, comments) { done, total ->
                    ui.post { progress.progress = (1000L * done / maxOf(1, total)).toInt() }
                }
                ui.post {
                    txtStatus.text = "Saved ${res.columns} × ${res.height} PNG to ${PngExporter.FOLDER}/$finalName"
                    progress.progress = 1000
                }
            } catch (t: Throwable) {
                ui.post { txtStatus.text = "Saving failed: ${t.message ?: t.javaClass.simpleName}" }
            } finally {
                ui.post {
                    saving = false
                    updateControls()
                }
            }
        }.start()
    }

    private fun deleteDir(dir: File) {
        dir.listFiles()?.forEach { it.delete() }
        dir.delete()
    }

    private companion object {
        const val REQ_PICK = 1001
    }
}
