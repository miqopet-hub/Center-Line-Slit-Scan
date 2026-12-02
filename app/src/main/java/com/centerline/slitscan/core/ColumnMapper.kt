package com.centerline.slitscan.core

/**
 * Describes a straight line of pixels in *coded* (unrotated, decoder-native)
 * coordinates. Walking it from i = 0 until [length] yields the displayed
 * vertical column top-to-bottom:
 *
 *   coded x = startX + i * stepX
 *   coded y = startY + i * stepY
 */
class ColumnPlan(
    val startX: Int,
    val startY: Int,
    val stepX: Int,
    val stepY: Int,
    val length: Int,
)

/**
 * Maps "column x of the picture as the viewer sees it" onto decoder coordinates.
 *
 * Phone video is often stored sideways with a rotation flag (90/270). The user
 * wants the vertical column of the *displayed* picture, so for those files the
 * column is a row of the coded frame. Rotation is clockwise display rotation,
 * as in MediaFormat.KEY_ROTATION.
 */
object ColumnMapper {

    fun normalizeRotation(degrees: Int): Int {
        val r = ((degrees % 360) + 360) % 360
        require(r % 90 == 0) { "Unsupported rotation: $degrees degrees" }
        return r
    }

    fun displayWidth(codedW: Int, codedH: Int, rotation: Int): Int =
        if (rotation == 90 || rotation == 270) codedH else codedW

    fun displayHeight(codedW: Int, codedH: Int, rotation: Int): Int =
        if (rotation == 90 || rotation == 270) codedW else codedH

    /**
     * Position slider (0..1000 permille) to a pixel column.
     * 0 -> first column, 500 -> displayWidth/2 (for 3840 wide: x = 1920, one of
     * the two central columns), 1000 -> last column (clamped to width-1).
     */
    fun columnX(displayWidth: Int, permille: Int): Int {
        require(displayWidth > 0)
        val p = permille.coerceIn(0, 1000)
        return minOf(displayWidth - 1, ((displayWidth.toLong() * p) / 1000L).toInt())
    }

    fun plan(codedW: Int, codedH: Int, rotation: Int, displayX: Int): ColumnPlan {
        val r = normalizeRotation(rotation)
        val dw = displayWidth(codedW, codedH, r)
        require(displayX in 0 until dw) { "Column $displayX outside 0..${dw - 1}" }
        return when (r) {
            // display (x, y) <- coded (x, y)
            0 -> ColumnPlan(displayX, 0, 0, 1, codedH)
            // display (x, y) <- coded (y, H-1-x)
            90 -> ColumnPlan(0, codedH - 1 - displayX, 1, 0, codedW)
            // display (x, y) <- coded (W-1-x, H-1-y)
            180 -> ColumnPlan(codedW - 1 - displayX, codedH - 1, 0, -1, codedH)
            // display (x, y) <- coded (W-1-y, x)
            else -> ColumnPlan(codedW - 1, displayX, -1, 0, codedW)
        }
    }
}
