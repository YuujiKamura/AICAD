package com.jpaver.trianglelist.cadview

import java.awt.geom.Point2D
import java.awt.Shape

/** 描画時に使った字形の実寸を、反転済みワールド座標で保持する。 */
data class DrawnText(
    val index: Int,
    val content: String,
    val sourceId: Int?,
    val layer: String,
    val color: Int,
    val vertical: Boolean,
    val height: Double,
    val rotation: Double,
    val corners: List<Point2D.Double>,
    val glyphs: List<Glyph>,
) {
    data class Glyph(val character: Char, val corners: List<Point2D.Double>, val outline: Shape? = null)
}
