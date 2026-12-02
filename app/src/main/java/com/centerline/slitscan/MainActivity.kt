package com.centerline.slitscan

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.view.WindowInsets
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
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
import com.centerline.slitscan.core.PreviewBuilder
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())

    private lateinit var btnSelect: Button
    private lateinit var btnStart: Button
    private lateinit var btnSave: Button
    private lateinit var txtInfo: TextView
    private lateinit var txtPosition: TextView
    private lateinit var txtStatus: TextView
    private lateinit var txtReport: TextView
    private lateinit var seek: SeekBar
    private lateinit var spinInterval: Spinner
    private lateinit var spinMax: Spinner
    private lateinit var progress: ProgressBar
    private lateinit var img: ImageView

    private val intervals = intArrayOf(1, 2, 3, 5, 10)
    private val intervalLabels = arrayOf("Every frame", "Every 2 frames", "Every 3 frames", "Every 5 frames", "Every 10 frames")
    private val maxWidths = intArrayOf(0, 1000, 2000, 5000, 10000, 20000, 50000)
    private val maxWidthLabels = arrayOf(
        "No limit", "1,000 columns", "2,000 columns", "5,000 columns", "10,000 columns", "20,000 columns", "50,000 columns",
    )

    private var info: VideoInfo? = null
    private var result: ScanResult? = null
    private var processor: SlitScanProcessor? = null
    private var worker: Thread? = null
    private var saving = false
    private var settingsUsed = ""

    private val spoolDir: File get() = File(cacheDir, "spool")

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
        btnStart = findViewById(R.id.btnStart)
        btnSave = findViewById(R.id.btnSave)
        txtInfo = findViewById(R.id.txtInfo)
        txtPosition = findViewById(R.id.txtPosition)
        txtStatus = findViewById(R.id.txtStatus)
        txtReport = findViewById(R.id.txtReport)
        seek = findViewById(R.id.seekPosition)
        spinInterval = findViewById(R.id.spinInterval)
        spinMax = findViewById(R.id.spinMaxWidth)
        progress = findViewById(R.id.progress)
        img = findViewById(R.id.imgPreview)

        spinInterval.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, intervalLabels)
        spinMax.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, maxWidthLabels)

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) = updatePositionLabel()
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        spinInterval.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) = updatePositionLabel()
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        btnSelect.setOnClickListener { pickVideo() }
        btnStart.setOnClickListener { if (worker != null) cancelProcessing() else startProcessing() }
        btnSave.setOnClickListener { savePng() }

        // Leftovers from a previous run that was killed.
        Thread { deleteDir(spoolDir) }.start()
        updatePositionLabel()
    }

    override fun onDestroy() {
        processor?.cancelled = true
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
        btnStart.isEnabled = false
        txtInfo.text = "Reading video…"
        txtStatus.text = ""
        txtReport.text = ""
        Thread {
            try {
                val vi = VideoInfo.probe(applicationContext, uri)
                ui.post {
                    info = vi
                    txtInfo.text = vi.describe()
                    btnStart.isEnabled = true
                    updatePositionLabel()
                }
            } catch (t: Throwable) {
                ui.post {
                    txtInfo.text = "Cannot use this file: ${t.message ?: t.javaClass.simpleName}"
                }
            }
        }.start()
    }

    private fun updatePositionLabel() {
        val permille = seek.progress
        val sb = StringBuilder(String.format(Locale.US, "Scan position: %.1f%%", permille / 10.0))
        info?.let {
            val x = ColumnMapper.columnX(it.displayWidth, permille)
            sb.append("  →  column x = $x of ${it.displayWidth}")
            val n = (it.sampleCount + intervals[spinInterval.selectedItemPosition] - 1) / intervals[spinInterval.selectedItemPosition]
            sb.append("\nOutput will be about $n × ${it.displayHeight} px")
        }
        txtPosition.text = sb.toString()
    }

    // ------------------------------------------------------------- processing

    private fun startProcessing() {
        val vi = info ?: return
        discardResult()
        val cfg = ScanConfig(
            positionPermille = seek.progress,
            interval = intervals[spinInterval.selectedItemPosition],
            maxWidth = maxWidths[spinMax.selectedItemPosition],
        )
        settingsUsed = "x${String.format(Locale.US, "%.1f", cfg.positionPermille / 10.0)}pct_every${cfg.interval}"
        val p = SlitScanProcessor(applicationContext, vi, cfg)
        processor = p

        btnStart.text = "Cancel"
        btnSelect.isEnabled = false
        btnSave.isEnabled = false
        seek.isEnabled = false
        spinInterval.isEnabled = false
        spinMax.isEnabled = false
        progress.progress = 0
        txtReport.text = ""
        txtStatus.text = "Starting…"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        var lastPreviewMs = 0L
        worker = Thread {
            deleteDir(spoolDir)
            val res = p.run(spoolDir) { pr ->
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
            ui.post { finishProcessing(res) }
        }.also { it.start() }
    }

    private fun cancelProcessing() {
        processor?.cancelled = true
        btnStart.isEnabled = false
        txtStatus.text = "Cancelling…"
    }

    private fun finishProcessing(res: ScanResult) {
        worker = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        result = res
        btnStart.text = "Start Processing"
        btnStart.isEnabled = true
        btnSelect.isEnabled = true
        seek.isEnabled = true
        spinInterval.isEnabled = true
        spinMax.isEnabled = true
        progress.progress = if (res.status == ScanStatus.COMPLETE) 1000 else progress.progress
        res.preview?.let { showPreview(it) }

        val canSave = res.spool != null && res.columns > 0
        btnSave.isEnabled = canSave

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
    }

    private var lastBitmap: Bitmap? = null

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

    private fun discardResult() {
        result?.spool?.let { try { it.deleteFiles() } catch (_: Throwable) {} }
        result = null
        btnSave.isEnabled = false
        img.setImageDrawable(null)
        lastBitmap?.recycle()
        lastBitmap = null
    }

    // ----------------------------------------------------------------- saving

    private fun savePng() {
        val res = result ?: return
        val spool = res.spool ?: return
        val vi = info ?: return
        if (saving) return
        saving = true
        btnSave.isEnabled = false
        btnStart.isEnabled = false
        btnSelect.isEnabled = false
        progress.progress = 0
        txtStatus.text = "Saving PNG…"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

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
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    btnSave.isEnabled = true
                    btnStart.isEnabled = true
                    btnSelect.isEnabled = true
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
