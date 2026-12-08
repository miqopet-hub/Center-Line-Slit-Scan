package com.centerline.slitscan.core

import java.util.Locale

/**
 * Numbers for the "photo per scan line, then a video of the photos" job.
 * Pure arithmetic so it can be shown before processing starts and tested.
 */
class ScanVideoPlan(
    val displayW: Int,
    val displayH: Int,
    val sourceFrames: Int,
    val interval: Int,
    val colStep: Int,
    val fps: Int,
) {
    val layout = CubeLayout(displayW, displayH, colStep)

    /** Frames kept after the sampling interval = width of every photo. */
    val keptFrames: Int = (sourceFrames + interval - 1) / interval

    /** Number of photos = number of frames in the final video. */
    val photos: Int get() = layout.photos

    val durationSec: Double get() = photos.toDouble() / fps

    /** Temporary working data for ALL photos, in bytes. */
    val workBytes: Long get() = keptFrames.toLong() * photos * layout.recLen

    /** Rough size of the encoded video for a given bit rate. */
    fun videoBytes(bitrate: Long): Long = (bitrate * durationSec / 8).toLong()

    /**
     * How many photos one decode pass can handle with the given free space.
     * 0 means not even a single photo fits.
     */
    fun photosPerPass(freeBytes: Long, reserveBytes: Long): Int {
        val perPhoto = keptFrames.toLong() * layout.recLen
        val avail = freeBytes - reserveBytes
        if (avail < perPhoto) return 0
        return minOf(photos.toLong(), avail / perPhoto).toInt()
    }

    fun passes(photosPerPass: Int): Int =
        if (photosPerPass <= 0) 0 else (photos + photosPerPass - 1) / photosPerPass

    fun describe(): String = String.format(
        Locale.US,
        "Video: about %d × %d px, %d photos (frames), %.1f s at %d fps. Working space: %s.",
        keptFrames, displayH, photos, durationSec, fps, humanBytes(workBytes),
    )

    companion object {
        fun humanBytes(b: Long): String = when {
            b >= 1L shl 30 -> String.format(Locale.US, "%.1f GB", b / (1024.0 * 1024 * 1024))
            b >= 1L shl 20 -> String.format(Locale.US, "%.0f MB", b / (1024.0 * 1024))
            else -> String.format(Locale.US, "%d KB", b / 1024)
        }
    }
}
