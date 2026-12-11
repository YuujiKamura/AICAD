package com.jpaver.trianglelist.cadview

import com.jpaver.trianglelist.dxf.DxfLayout
import com.jpaver.trianglelist.dxf.DxfViewport
import java.awt.Shape
import java.awt.geom.Path2D
import java.awt.geom.Rectangle2D

// Rendering coordinates have Y increasing downwards.
internal fun DxfLayout.sheetBounds(): List<Double>? {
    val w = width ?: return null
    val h = height ?: return null
    return listOf(0.0, w, -h, 0.0)
}

internal fun DxfViewport.clipBounds(): List<Double> = listOf(
    centerX - width / 2, centerX + width / 2,
    -centerY - height / 2, -centerY + height / 2
)

internal inline fun DxfViewport.traceClipPolygon(
    moveTo: (Double, Double) -> Unit,
    lineTo: (Double, Double) -> Unit,
    close: () -> Unit
) {
    val vertices = clipPolygon ?: return
    val (x, y) = vertices.first()
    moveTo(x, -y)
    for (index in 1 until vertices.size) {
        val (nextX, nextY) = vertices[index]
        lineTo(nextX, -nextY)
    }
    close()
}

internal fun DxfViewport.clipShape(): Shape {
    if (clipPolygon != null) {
        return Path2D.Double().apply {
            traceClipPolygon(::moveTo, ::lineTo, ::closePath)
        }
    }
    val (left, right, top, bottom) = clipBounds()
    return Rectangle2D.Double(left, top, right - left, bottom - top)
}

// The view center is expressed in the rotated display coordinates.
internal val DxfViewport.screenX: Double get() = centerX - viewCenterX * scale
internal val DxfViewport.screenY: Double get() = -centerY + viewCenterY * scale
