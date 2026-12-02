package com.centerline.slitscan

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import com.centerline.slitscan.core.ColumnSpool
import com.centerline.slitscan.core.PngStreamWriter
import java.io.BufferedOutputStream

object PngExporter {

    const val FOLDER = "Pictures/SlitScan"

    /**
     * Streams the spooled image into a new PNG in Pictures/SlitScan/ via MediaStore
     * (no storage permission needed on Android 10+). The file is hidden
     * (IS_PENDING) until fully written; on any failure the partial entry is removed.
     *
     * Returns the final display name.
     */
    fun saveToPictures(
        context: Context,
        spool: ColumnSpool,
        fileName: String,
        textChunks: List<Pair<String, String>>,
        onRowsDone: (Int, Int) -> Unit,
    ): String {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, FOLDER)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri: Uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Could not create a file in $FOLDER.")
        try {
            val raw = resolver.openOutputStream(uri, "w")
                ?: throw IllegalStateException("Could not open the output file.")
            BufferedOutputStream(raw, 256 * 1024).use { out ->
                PngStreamWriter.write(spool, out, textChunks, onRowsDone)
            }
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        } catch (t: Throwable) {
            try { resolver.delete(uri, null, null) } catch (_: Throwable) {}
            throw t
        }

        // MediaStore may have renamed the file to avoid a clash; report the real name.
        var finalName = fileName
        resolver.query(uri, arrayOf(MediaStore.Images.Media.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) finalName = c.getString(0) ?: fileName
        }
        return finalName
    }
}
