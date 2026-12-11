package com.jpaver.trianglelist.dxf

data class DxfLayout(
    val name: String,
    val blockRecordHandle: String?,
    val tabOrder: Int,
    val width: Double?,
    val height: Double?
)

data class DxfViewport(
    val centerX: Double,
    val centerY: Double,
    val width: Double,
    val height: Double,
    val status: Int,
    val id: Int,
    val viewCenterX: Double,
    val viewCenterY: Double,
    val viewHeight: Double,
    val viewTwist: Double,
    val paperSpace: Boolean,
    val ownerHandle: String?,
    val statusFlags: Int = 0,
    val clipBoundaryHandle: String? = null,
    val clipPolygon: List<Pair<Double, Double>>? = null,
    val frozenLayers: Set<String> = emptySet()
) {
    val hasNonRectangularClip: Boolean get() = statusFlags and 0x10000 != 0
    val scale: Double get() = height / viewHeight
    val displaysModel: Boolean
        get() = id >= 2 && status > 0 && width > 0 && height > 0 && viewHeight > 0
}

fun DxfParseResult.visibleInViewport(viewport: DxfViewport): DxfParseResult {
    if (viewport.frozenLayers.isEmpty()) return this
    val frozen = viewport.frozenLayers.map { it.uppercase() }.toSet()
    fun visible(layer: String): Boolean = layer.uppercase() !in frozen
    return copy(
        lines = lines.filter { visible(it.layer) },
        circles = circles.filter { visible(it.layer) },
        arcs = arcs.filter { visible(it.layer) },
        lwPolylines = lwPolylines.filter { visible(it.layer) },
        texts = texts.filter { visible(it.layer) },
        hatches = hatches.filter { visible(it.layer) },
        pointMarkers = pointMarkers.filter { visible(it.layer) },
        ellipses = ellipses.filter { visible(it.layer) }
    )
}

val DxfParseResult.paperLayouts: List<DxfLayout>
    get() = layouts.filterNot { it.name.equals("Model", ignoreCase = true) }

fun DxfParseResult.entitiesIn(layout: DxfLayout? = null): DxfParseResult {
    fun matches(paperSpace: Boolean, owner: String?): Boolean = when {
        layout == null -> !paperSpace
        !paperSpace -> false
        owner == null || layout.blockRecordHandle == null -> paperLayouts.singleOrNull() == layout
        else -> owner.equals(layout.blockRecordHandle, ignoreCase = true)
    }
    return copy(
        lines = lines.filter { matches(it.paperSpace, it.ownerHandle) },
        circles = circles.filter { matches(it.paperSpace, it.ownerHandle) },
        arcs = arcs.filter { matches(it.paperSpace, it.ownerHandle) },
        lwPolylines = lwPolylines.filter { matches(it.paperSpace, it.ownerHandle) },
        texts = texts.filter { matches(it.paperSpace, it.ownerHandle) },
        hatches = hatches.filter { matches(it.paperSpace, it.ownerHandle) },
        viewports = viewports.filter { matches(it.paperSpace, it.ownerHandle) },
        header = if (layout == null) header else null,
        pointMarkers = if (layout == null) pointMarkers else emptyList(),
        ellipses = if (layout == null) ellipses else emptyList()
    )
}

internal fun parseDxfLayout(fields: List<Pair<Int, String>>): DxfLayout? {
    val layoutStart = fields.indexOf(100 to "AcDbLayout")
    if (layoutStart < 0) return null
    val plot = fields.take(layoutStart).toMap()
    val layout = fields.drop(layoutStart + 1).toMap()
    val name = layout[1]?.takeIf { it.isNotBlank() } ?: return null
    val rotated = plot[73]?.toIntOrNull() in listOf(1, 3)
    fun dimension(plotCode: Int, minCode: Int, maxCode: Int): Double? {
        val min = layout.number(minCode)
        val max = layout.number(maxCode)
        return (max - min).takeIf { it > 0 } ?: plot.number(plotCode).takeIf { it > 0 }
    }
    return DxfLayout(
        name, layout[330], layout[71]?.toIntOrNull() ?: 0,
        dimension(if (rotated) 45 else 44, 10, 11),
        dimension(if (rotated) 44 else 45, 20, 21)
    )
}

internal fun parseDxfViewport(
    fields: Map<Int, String>,
    paperSpace: Boolean,
    owner: String?
): DxfViewport? {
    val id = fields[69]?.toIntOrNull() ?: return null
    return DxfViewport(
        fields.number(10), fields.number(20), fields.number(40), fields.number(41),
        fields[68]?.toIntOrNull() ?: 0, id,
        fields.number(12), fields.number(22), fields.number(45), fields.number(51),
        paperSpace, owner, fields[90]?.toIntOrNull() ?: 0, fields[340]
    )
}

private fun Map<Int, String>.number(code: Int): Double =
    get(code)?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
