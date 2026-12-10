package com.jpaver.trianglelist.cadview

import com.jpaver.trianglelist.dxf.DxfLayout
import com.jpaver.trianglelist.dxf.DxfViewport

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

// The view center is expressed in the rotated display coordinates.
internal val DxfViewport.screenX: Double get() = centerX - viewCenterX * scale
internal val DxfViewport.screenY: Double get() = -centerY + viewCenterY * scale
