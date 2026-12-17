package com.jpaver.trianglelist.cadview

import com.jpaver.trianglelist.dxf.DxfLayout
import com.jpaver.trianglelist.dxf.DxfViewport

// Rendering coordinates have Y increasing downwards.
internal fun DxfLayout.sheetBounds(): List<Double>? {
    val w = width ?: return null
    val h = height ?: return null
    return listOf(0.0, w, -h, 0.0)
}

internal fun com.jpaver.trianglelist.dxf.DxfParseResult.visibleIn(viewport: DxfViewport): com.jpaver.trianglelist.dxf.DxfParseResult {
    if (viewport.frozenLayers.isEmpty()) return this
    fun shown(layer: String?) = layer?.lowercase() !in viewport.frozenLayers
    return copy(
        lines = lines.filter { shown(it.layer) },
        circles = circles.filter { shown(it.layer) },
        arcs = arcs.filter { shown(it.layer) },
        lwPolylines = lwPolylines.filter { shown(it.layer) },
        texts = texts.filter { shown(it.layer) },
        hatches = hatches.filter { shown(it.layer) },
        ellipses = ellipses.filter { shown(it.layer) },
        images = images.filter { shown(it.layer) },
    )
}

internal fun DxfViewport.clipBounds(): List<Double> = listOf(
    centerX - width / 2, centerX + width / 2,
    -centerY - height / 2, -centerY + height / 2
)

// The view center is expressed in the rotated display coordinates.
internal val DxfViewport.screenX: Double get() = centerX - viewCenterX * scale
internal val DxfViewport.screenY: Double get() = -centerY + viewCenterY * scale
