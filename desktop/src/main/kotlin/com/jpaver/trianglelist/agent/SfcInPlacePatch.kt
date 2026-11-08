package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.SfcFeatureArguments
import kotlin.math.abs

/** Edits only source feature lines; all unrelated bytes and line endings pass through unchanged. */
object SfcInPlacePatch {
    /** `line` is the 1-based source line; table-row additions/removals use their source anchor line. */
    data class Change(val line: Int, val kind: String, val before: String, val after: String)
    /** `unchangedLines` counts original source lines that were not edited or removed. */
    data class Result(val text: String, val changes: List<Change>, val unchangedLines: Int, val unsupported: Map<String, Int>)
    private data class Feature(val prefix: String, val name: String, val args: String, val suffix: String)

    private val linePattern = Regex("^(\\s*#\\d+\\s*=\\s*)(\\w+)(\\()(.*)(\\)\\s*;?\\s*(?:\\r?\\n)?)$")
    private val colorArg = mapOf("line_feature" to 1, "polyline_feature" to 1, "circle_feature" to 1, "arc_feature" to 1,
        "ellipse_feature" to 1, "ellipse_arc_feature" to 1, "text_string_feature" to 1, "point_marker_feature" to 1,
        "linear_dim_feature" to 1, "curve_dim_feature" to 1, "angular_dim_feature" to 1, "radius_dim_feature" to 1,
        "diameter_dim_feature" to 1, "label_feature" to 1, "balloon_feature" to 1,
        "spline_feature" to 1, "clothoid_feature" to 1, "externally_defined_symbol_feature" to 1, "face_fill_feature" to 1,
        "fill_area_style_colour_feature" to 1, "fill_area_style_tiles_feature" to 2)
    private val widthArg = setOf("line_feature", "polyline_feature", "circle_feature", "arc_feature", "ellipse_feature", "ellipse_arc_feature", "spline_feature", "clothoid_feature", "linear_dim_feature", "curve_dim_feature", "angular_dim_feature", "radius_dim_feature", "diameter_dim_feature")
    private val layered = colorArg.keys + setOf("fill_area_style_hatching_feature", "externally_defined_hatch_feature")
    private val widthTable = listOf(0.13, 0.18, 0.25, 0.35, 0.50, 0.70, 1.0, 1.4, 2.0)

    fun apply(source: String): Result {
        val lines = source.split(Regex("(?<=\\n)" )).toMutableList()
        val parsed = lines.map { line -> linePattern.matchEntire(line)?.let { Feature(it.groupValues[1], it.groupValues[2], it.groupValues[4], it.groupValues[5]) } }
        val unsupported = sortedMapOf<String, Int>()
        val changes = mutableListOf<Change>()
        val featureStart = Regex("^\\s*#\\d+\\s*=\\s*(\\w+)\\s*\\(")
        lines.forEachIndexed { index, line ->
            if (parsed[index] == null) featureStart.find(line)?.groupValues?.get(1)?.let { name ->
                unsupported["unparsed_feature:$name"] = (unsupported["unparsed_feature:$name"] ?: 0) + 1
            }
        }
        val ownerByLine = Array(lines.size) { "ROOT" }
        run {
            var nextOwner = "ROOT"
            for (i in parsed.indices.reversed()) {
                val f = parsed[i]
                if (f?.name == "sfig_org_feature") SfcFeatureArguments.values(f.args).firstOrNull()?.let { nextOwner = it }
                ownerByLine[i] = nextOwner
            }
        }
        val layerFeatures = parsed.mapIndexedNotNull { i, f -> if (f?.name == "layer_feature") i to f else null }
        val layerNames = layerFeatures.map { (_, f) -> SfcFeatureArguments.values(f.args).firstOrNull().orEmpty() }
        layerFeatures.count { (_, f) -> SfcFeatureArguments.values(f.args).size > 2 }
            .takeIf { it > 0 }?.let { unsupported["layer_feature_extra_args"] = it }
        val visibility = layerFeatures.map { (_, f) -> SfcFeatureArguments.values(f.args).getOrNull(1) ?: "1" }
        val usedColors = mutableMapOf<Int, MutableSet<Int?>>()
        parsed.forEach { f ->
            if (f != null) {
                val args = SfcFeatureArguments.values(f.args)
                val li = args.firstOrNull()?.toIntOrNull()?.minus(1)
                val ci = colorArg[f.name]
                if (li != null && li in layerNames.indices) {
                    val color = effectiveColor(f.name, args)
                    usedColors.getOrPut(li) { mutableSetOf() } += color
                    if (f.name == "fill_area_style_hatching_feature") {
                        val tuples = args.getOrNull(2).orEmpty().removePrefix("(").removeSuffix(")").split(',')
                        tuples.chunked(7).mapNotNull { it.firstOrNull()?.toIntOrNull() }.forEach { usedColors.getOrPut(li) { mutableSetOf() } += it }
                    }
                }
            }
        }
        data class Layer(val name: String, val visible: String)
        val layers = mutableListOf<Layer>()
        val layerRefs = mutableMapOf<Pair<Int, Int?>, Int>()
        layerNames.forEachIndexed { i, old ->
            val standard = DenshiLayerMap.standardLayer(old)
            if (standard == null) unsupported["layer_name:$old"] = (unsupported["layer_name:$old"] ?: 0) + 1
            val std = standard ?: old
            val colors = usedColors[i].orEmpty().ifEmpty { setOf<Int?>(null) }
            for (color in colors) {
                val visibilityValue = visibility[i]
                // 非表示レイヤの内容は消さず、表示レイヤが使わない基準名 C-DOC(非表示)に集める。
                // 同じ名前に表示と非表示を混ぜると CADWe'll が名前で統合して全部が消える (2026-11-08 実表示で確認)。
                val destination = if (visibilityValue != "1") "C-DOC"
                    else DenshiLayerMap.fold(std, if (color == 2) 2 else 8)
                // Visibility remains part of the key so a hidden source layer never exposes its entities.
                val key = Layer(destination, visibilityValue)
                var ix = layers.indexOf(key)
                if (ix < 0) { layers.add(key); ix = layers.lastIndex }
                layerRefs[i to color] = ix + 1
            }
        }
        layers.count { it.name == "C-DOC" }.takeIf { it > 0 }?.let { unsupported["hidden_layer_routed_C-DOC"] = it }
        layers.groupBy { it.name }.forEach { (name, variants) ->
            if (variants.map { it.visible }.distinct().size > 1) unsupported["duplicate_layer_visibility:$name"] = variants.size
        }
        val locateScaleCandidates = mutableMapOf<String, MutableSet<Double>>()
        parsed.forEach { f -> if (f?.name == "sfig_locate_feature") {
            val a = SfcFeatureArguments.values(f.args); val name = a.getOrNull(1); val sx = a.getOrNull(5)?.toDoubleOrNull()
            if (name != null && sx != null && sx > 0.0) locateScaleCandidates.getOrPut(name) { mutableSetOf() } += sx
        } }
        val locateScale = locateScaleCandidates.mapNotNull { (name, scales) ->
            if (scales.size == 1) name to scales.single() else {
                unsupported["ambiguous_part_scale:$name"] = scales.size
                null
            }
        }.toMap()
        parsed.forEachIndexed { idx, f ->
            if (f == null) return@forEachIndexed
            var updated = f.args
            val args = SfcFeatureArguments.values(f.args)
            val updates = mutableMapOf<Int, String>()
            val currentPart = ownerByLine[idx]
            val oldLayer = args.firstOrNull()?.toIntOrNull()?.minus(1).takeIf { f.name in layered }
            if (oldLayer != null && oldLayer in layerNames.indices) {
                val colour = effectiveColor(f.name, args)
                val index = layerRefs[oldLayer to colour] ?: layerRefs[oldLayer to null]
                if (index != null) updates[0] = index.toString()
                else unsupported["layer_reference:${f.name}"] = (unsupported["layer_reference:${f.name}"] ?: 0) + 1
            }
            colorArg[f.name]?.let { ci -> args.getOrNull(ci)?.toIntOrNull()?.let { old ->
                val next = if (old == 2) 2 else 8
                if (next != old) updates[ci] = next.toString()
            } }
            if (f.name == "fill_area_style_hatching_feature") {
                updated = SfcFeatureArguments.mapHatchPatterns(updated) { c, lt, w, x, y, spacing, angle -> listOf((if (c == 2) 2 else 8).toDouble(), lt.toDouble(), DenshiLayerMap.deliveredWidth(w).toDouble(), x, y, spacing, angle) }
            }
            if (f.name in widthArg) args.getOrNull(3)?.toIntOrNull()?.let { old ->
                val next = DenshiLayerMap.deliveredWidth(old.coerceAtLeast(1)); if (next != old) updates[3] = next.toString()
            }
            // width_feature(線幅の表)は書き換えない。値を重複させる書き換えで、ハッチ・寸法線・複合曲線の描画が全部消えた
            // (2026-11-08 CADWe'll 実表示。要素の線幅引数だけを変えた版は原本と同じに表示された)。
            if (f.name == "text_string_feature") {
                // text_string の幅は文字列全体の幅。文字数が変わる置き換え(① → (1))は表示幅の比で幅も変える。
                // 変えないと 3 文字が 1 文字分の幅に詰まって潰れる (2026-11-08 CADWe'll 実表示で確認)。
                var widthFactor = 1.0
                args.getOrNull(3)?.let { text ->
                    val normalized = normalizeSxfText(text)
                    if (normalized != text) {
                        updates[3] = normalized
                        val before = displayLength(text); val after = displayLength(normalized)
                        if (before > 0.0 && after > 0.0) widthFactor = after / before
                    }
                }
                if (widthFactor != 1.0) args.getOrNull(7)?.toDoubleOrNull()?.let { updates[7] = (it * widthFactor).toString() }
                val scale = locateScale[currentPart]
                val height = args.getOrNull(6)?.toDoubleOrNull()
                if (scale != null && height != null && scale > 0.0 && height > 0.0) {
                    val paper = height * scale
                    val standard = DrawingNormalize.standardHeight(paper)
                    val ratio = standard / paper
                    if (abs(standard - paper) > 1e-7) {
                        updates[6] = (height * ratio).toString()
                        args.getOrNull(7)?.toDoubleOrNull()?.let { updates[7] = (it * widthFactor * ratio).toString() }
                    }
                } else unsupported[if (scale == null) "text_height_scale_unresolved" else "text_height_invalid"] = (unsupported[if (scale == null) "text_height_scale_unresolved" else "text_height_invalid"] ?: 0) + 1
            }
            if (f.name == "linear_dim_feature") {
                args.getOrNull(34)?.let { text -> normalizeSxfText(text).takeIf { it != text }?.let { updates[34] = it } }
                val scale = locateScale[currentPart]
                val height = args.getOrNull(37)?.toDoubleOrNull()
                if (scale != null && height != null && height > 0) {
                    val paperHeight = height * scale
                    val standard = DrawingNormalize.standardHeight(paperHeight)
                    val ratio = standard / paperHeight
                    if (abs(standard - paperHeight) > 1e-7) {
                        updates[37] = (height * ratio).toString()
                        args.getOrNull(38)?.toDoubleOrNull()?.let { updates[38] = (it * ratio).toString() }
                    }
                } else if (height != null) {
                    unsupported["dimension_text_height_scale_unresolved"] = (unsupported["dimension_text_height_scale_unresolved"] ?: 0) + 1
                }
            }
            if (f.name == "drawing_sheet_feature") {
                val w = args.getOrNull(3)?.toDoubleOrNull(); val h = args.getOrNull(4)?.toDoubleOrNull()
                val standard = when (setOf(w, h)) {
                    setOf(1189.0, 841.0) -> "0"
                    setOf(841.0, 594.0) -> "1"
                    setOf(594.0, 420.0) -> "2"
                    setOf(420.0, 297.0) -> "3"
                    setOf(297.0, 210.0) -> "4"
                    else -> null
                }
                if (standard == null) unsupported["sheet_size_unresolved"] = (unsupported["sheet_size_unresolved"] ?: 0) + 1
                else if (args.getOrNull(1) == "9") updates[1] = standard
            }
            if (updates.isNotEmpty()) updated = SfcFeatureArguments.replace(updated, updates)
            if (updated != f.args) {
                val after = f.prefix + f.name + "(" + updated + f.suffix
                val granular = updates.mapNotNull { (argIndex, value) ->
                    val beforeValue = args.getOrNull(argIndex) ?: return@mapNotNull null
                    val kind = when {
                        f.name == "text_string_feature" && argIndex == 3 -> "text_character"
                        f.name == "text_string_feature" && argIndex in setOf(6, 7) -> if (argIndex == 6) "text_height" else "text_width"
                        f.name == "linear_dim_feature" && argIndex == 34 -> "text_character"
                        f.name == "linear_dim_feature" && argIndex in setOf(37, 38) -> if (argIndex == 37) "text_height" else "text_width"
                        f.name == "drawing_sheet_feature" -> "sheet_size"
                        f.name == "width_feature" || f.name in widthArg && argIndex == 3 -> "line_width"
                        f.name == "layer_feature" || argIndex == 0 && oldLayer != null -> "layer_reference"
                    f.name == "fill_area_style_hatching_feature" -> "hatch_pattern"
                        argIndex in colorArg.values || f.name == "fill_area_style_hatching_feature" -> "colour"
                        else -> "feature_argument"
                    }
                    if (beforeValue != value) Change(idx + 1, kind, beforeValue, value) else null
                }
                if (granular.isEmpty()) changes += Change(idx + 1, if (f.name == "fill_area_style_hatching_feature") "hatch_pattern" else "feature", lines[idx].trimEnd(), after.trimEnd())
                else changes += granular
                lines[idx] = after
            }
        }
        if (layerFeatures.isNotEmpty()) {
            // 原本は layer_feature 1 行ごとに /*SXF … SXF*/ の 1 ブロック。1 ブロックに複数行を詰める/空ブロックを残すと
            // CADWe'll が読めず図形が全部消える (2026-11-08 実表示で確認)。原本の枠(スロット)を順に使い、余った枠はブロックごと消す。
            val allIds = Regex("#(\\d+)\\s*=").findAll(source).mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
            var generatedId = (allIds.maxOrNull() ?: 0) + 1
            fun layerLine(template: Feature, layer: Layer, newId: Int?): String {
                val rawArgs = SfcFeatureArguments.replace(template.args, mapOf(0 to layer.name, 1 to layer.visible))
                val prefix = if (newId == null) template.prefix else template.prefix.replaceFirst(Regex("#\\d+"), "#$newId")
                return prefix + "layer_feature(" + rawArgs + template.suffix
            }
            val slots = layerFeatures.map { it.first }
            layers.forEachIndexed { i, layer ->
                if (i < slots.size) {
                    val slot = slots[i]
                    val line = layerLine(parsed[slot]!!, layer, null)
                    if (line != lines[slot]) changes += Change(slot + 1, "layer_table_rewrite", lines[slot].trimEnd(), line.trimEnd())
                    lines[slot] = line
                } else {
                    val last = slots.last()
                    val template = parsed[last]!!
                    val eol = if (template.suffix.contains("\r")) "\r\n" else "\n"
                    val line = layerLine(template, layer, generatedId++)
                    lines[last] = lines[last] + "SXF*/" + eol + eol + "/*SXF" + eol + line
                    changes += Change(last + 1, "layer_table_fold_add", "", line.trimEnd())
                }
            }
            for (k in layers.size until slots.size) {
                val slot = slots[k]
                changes += Change(slot + 1, "layer_table_fold_remove", lines[slot].trimEnd(), "")
                val hasBlock = slot > 0 && lines[slot - 1].trim() == "/*SXF" && slot + 1 < lines.size && lines[slot + 1].trim() == "SXF*/"
                lines[slot] = ""
                if (hasBlock) {
                    lines[slot - 1] = ""; lines[slot + 1] = ""
                    if (slot + 2 < lines.size && lines[slot + 2].isBlank()) lines[slot + 2] = ""
                }
            }
        }
        val touched = changes.map { it.line }.toSet()
        val sourceLineCount = lines.size - if (source.endsWith("\n")) 1 else 0
        return Result(lines.joinToString(""), changes, sourceLineCount - touched.size, unsupported)
    }

    private fun effectiveColor(type: String, args: List<String>): Int? = when (type) {
        "fill_area_style_hatching_feature" -> args.getOrNull(2).orEmpty().removePrefix("(").removeSuffix(")").split(',').firstOrNull()?.toIntOrNull()
        else -> colorArg[type]?.let { args.getOrNull(it)?.toIntOrNull() }
    }

    /** 表示幅(全角=1、半角=0.5)。\X2\ 表記は復号して数える。 */
    private fun displayLength(raw: String): Double {
        val decoded = Regex("""\\X2\\([0-9A-Fa-f]*)\\X0\\""").replace(raw) { m ->
            m.groupValues[1].chunked(4).filter { it.length == 4 }.joinToString("") { it.toInt(16).toChar().toString() }
        }
        return decoded.sumOf { c -> if (c.code < 0x80 || c.code in 0xFF61..0xFF9F) 0.5 else 1.0 }
    }

    private fun normalizeSxfText(raw: String): String {
        val startToken = "\\X2\\"
        val endToken = "\\X0\\"
        val result = StringBuilder()
        var cursor = 0
        while (cursor < raw.length) {
            val start = raw.indexOf(startToken, cursor)
            if (start < 0) { result.append(raw.substring(cursor)); break }
            result.append(raw.substring(cursor, start))
            val contentStart = start + startToken.length
            val end = raw.indexOf(endToken, contentStart)
            if (end < 0) { result.append(raw.substring(start)); break }
            val block = raw.substring(start, end + endToken.length)
            val body = raw.substring(contentStart, end)
            if (body.length % 4 != 0 || body.any { it.digitToIntOrNull(16) == null }) { result.append(block); cursor = end + endToken.length; continue }
            val decoded = buildString { body.chunked(4).forEach { append(it.toInt(16).toChar()) } }
            val normalized = DenshiTextChars.normalize(decoded)
            if (normalized == decoded) result.append(block)
            else result.append(startToken).append(normalized.toCharArray().joinToString("") { "%04X".format(it.code) }).append(endToken)
            cursor = end + endToken.length
        }
        return DenshiTextChars.normalize(result.toString())
    }
}
