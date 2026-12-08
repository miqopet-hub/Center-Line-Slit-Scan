package com.centerline.slitscan

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import java.io.File

object VideoExporter {

    const val FOLDER = "Movies/SlitScan"

    /**
     * Copies the finished MP4 into Movies/SlitScan/ via MediaStore (no storage permission
     * needed on Android 10+). The entry stays hidden (IS_PENDING) until fully copied and is
     * removed again on failure. Returns the final display name.
     */
    fun saveToMovies(context: Context, source: File, fileName: String): String {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, FOLDER)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Could not create a file in $FOLDER.")
        try {
            resolver.openOutputStream(uri, "w")?.use { out ->
                source.inputStream().use { it.copyTo(out, 256 * 1024) }
            } ?: throw IllegalStateException("Could not open the output file.")
            val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        } catch (t: Throwable) {
            try { resolver.delete(uri, null, null) } catch (_: Throwable) {}
            throw t
        }
        var finalName = fileName
        resolver.query(uri, arrayOf(MediaStore.Video.Media.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) finalName = c.getString(0) ?: fileName
        }
        return finalName
    }
}
