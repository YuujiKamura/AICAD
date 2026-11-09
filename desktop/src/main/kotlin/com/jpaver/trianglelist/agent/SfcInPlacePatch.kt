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
    /** レイヤ番号を第 1 引数に持つが、色を持たない配置。畳んだ後のレイヤ番号に付け替える(付け替えないと範囲外の番号が残る) */
    private val layerOnly = setOf("sfig_locate_feature")
    /** A納図が縦書き文字の高さと読む値 / 高さ(紙の mm)。A納図の自動修正結果から求めた(1.8 ÷ (359.067358 ÷ 350) ÷ 3.5)。 */
    private const val VERTICAL_VIEW_RATIO = 0.501298
    private val widthTable = listOf(0.13, 0.18, 0.25, 0.35, 0.50, 0.70, 1.0, 1.4, 2.0)

    // 診断用: -Dip.skip=colour,width,text,layer で種類ごとに無効化(CADWe'll 実表示での切り分け)。既定は全部有効。
    private val skip: Set<String> = System.getProperty("ip.skip", "").split(',').filter { it.isNotBlank() }.toSet()

    /** SXF の実数は固定小数(6 桁)で書く。Double.toString の `6440.000000000001` や `1.0E-5` は CADWe'll が正しく読まず、
     *  文字が帯になった (2026-11-08 実表示: 幅だけを toString の値に変えた版で再現、高さだけの版は正常)。 */
    private fun num(v: Double): String = String.format(java.util.Locale.ROOT, "%.6f", v)

    /** simplify=true: 基準の標準レイヤ(C-TTL/C-TTL-FRAM/C-BGD/C-STR 等)だけに畳み、非表示レイヤの図形は消す(簡素化オプション)。 */
    fun apply(source: String, simplify: Boolean = false): Result {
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
            // 対応表に無い名前は C-DOC 扱いにして色で C-BGD/C-STR へ振り分ける。名前は unsupported に残して報告する。
            val std = standard ?: "C-DOC"
            val colors = usedColors[i].orEmpty().ifEmpty { setOf<Int?>(null) }
            val visibilityValue = visibility[i]
            if (simplify && visibilityValue == "0") return@forEachIndexed
            for (color in colors) {
                val base = DenshiLayerMap.fold(std, if (color == 2) 2 else 8)
                // 原本のレイヤの区分を残す: 標準名 + 元レイヤごとの一意な接尾辞(基準の「任意 4 文字」)。
                // 同名レイヤを複数置く/別の元レイヤを同名に統合すると CADWe'll の表示が壊れる
                // (同名は図面全体が消え、5 本に統合した版は一部の線が消えた。17 本を別名で残した版は原本と同じに表示された。2026-11-08)。
                // 枠の C-TTL / C-TTL-FRAM は名前そのまま(元も 1 レイヤずつ)。
                val destination = if (simplify || base == "C-TTL" || base == "C-TTL-FRAM") base else "$base-L%03d".format(i + 1)
                val key = Layer(destination, visibilityValue)
                var ix = layers.indexOf(key)
                if (ix < 0) { layers.add(key); ix = layers.lastIndex }
                layerRefs[i to color] = ix + 1
            }
        }
        layers.groupBy { it.name }.forEach { (name, variants) ->
            if (variants.map { it.visible }.distinct().size > 1) unsupported["duplicate_layer_visibility:$name"] = variants.size
        }
        // 部品の実効縮尺 = 配置の縮尺 × (その配置を含む部品の実効縮尺)。部品は入れ子で、内側の配置の縮尺は 1.0 でも
        // 外側が 0.002/0.01 などになる。内側の縮尺だけで紙の上の文字高を求めると 350→20 のように桁違いに直してしまい、
        // 注記が太い帯になる (2026-11-08 CADWe'll 実表示で確認)。ROOT(図面シート直下)は紙の mm なので 1.0。
        data class Placement(val sx: Double, val container: String)
        val placements = mutableMapOf<String, MutableList<Placement>>()
        parsed.forEachIndexed { i, f -> if (f?.name == "sfig_locate_feature") {
            val a = SfcFeatureArguments.values(f.args); val name = a.getOrNull(1); val sx = a.getOrNull(5)?.toDoubleOrNull()
            if (name != null && sx != null && sx > 0.0) placements.getOrPut(name) { mutableListOf() } += Placement(sx, ownerByLine[i])
        } }
        val effMemo = mutableMapOf<String, Double?>()
        fun effectiveScale(name: String, visiting: Set<String> = emptySet()): Double? {
            if (name == "ROOT") return 1.0
            if (effMemo.containsKey(name)) return effMemo[name]
            if (name in visiting) return null
            val ps = placements[name] ?: return null
            val values = ps.map { p -> effectiveScale(p.container, visiting + name)?.let { p.sx * it } }
            val result = if (values.any { it == null }) null else {
                val distinct = values.map { Math.round(it!! * 1e9) }.toSet()
                if (distinct.size == 1) values.first() else { unsupported["ambiguous_part_scale:$name"] = distinct.size; null }
            }
            effMemo[name] = result
            return result
        }
        val removed = mutableListOf<Int>()
        parsed.forEachIndexed { idx, f ->
            if (f == null) return@forEachIndexed
            if (simplify && f.name in layered) {
                val li = SfcFeatureArguments.values(f.args).firstOrNull()?.toIntOrNull()?.minus(1)
                if (li != null && li in visibility.indices && visibility[li] == "0") {
                    removed += idx; changes += Change(idx + 1, "removed_hidden_layer_entity", lines[idx].trimEnd(), ""); return@forEachIndexed
                }
            }
            var updated = f.args
            val args = SfcFeatureArguments.values(f.args)
            val updates = mutableMapOf<Int, String>()
            if ("layer" !in skip && f.name in layerOnly) {
                val li = args.firstOrNull()?.toIntOrNull()?.minus(1)
                if (li != null && li in layerNames.indices) {
                    val ref = layerRefs.entries.filter { it.key.first == li }.minByOrNull { it.value }?.value
                    if (ref != null) { if (ref.toString() != args[0]) updates[0] = ref.toString() }
                    else if (simplify && visibility[li] == "0") { removed += idx; changes += Change(idx + 1, "removed_hidden_layer_entity", lines[idx].trimEnd(), ""); return@forEachIndexed }
                    else unsupported["layer_reference:${f.name}"] = (unsupported["layer_reference:${f.name}"] ?: 0) + 1
                }
            }
            val currentPart = ownerByLine[idx]
            val oldLayer = args.firstOrNull()?.toIntOrNull()?.minus(1).takeIf { f.name in layered }
            if (oldLayer != null && oldLayer in layerNames.indices) {
                val colour = effectiveColor(f.name, args)
                val index = layerRefs[oldLayer to colour] ?: layerRefs[oldLayer to null]
                if (index != null) { if ("layer" !in skip) updates[0] = index.toString() }
                else unsupported["layer_reference:${f.name}"] = (unsupported["layer_reference:${f.name}"] ?: 0) + 1
            }
            if ("colour" !in skip) colorArg[f.name]?.let { ci -> args.getOrNull(ci)?.toIntOrNull()?.let { old ->
                val next = if (old == 2) 2 else 8
                if (next != old) updates[ci] = next.toString()
            } }
            // 複合曲線の色(第 1 引数)。レイヤ番号ではない(layered には入れない)。A納図が「線色に 緑」と指摘する。
            if ("colour" !in skip && f.name == "composite_curve_org_feature") args.getOrNull(0)?.toIntOrNull()?.let { old ->
                val next = if (old == 2) 2 else 8; if (next != old) updates[0] = next.toString()
            }
            if ("colour" !in skip && f.name == "fill_area_style_hatching_feature") {
                updated = SfcFeatureArguments.mapHatchPatterns(updated) { c, lt, w, x, y, spacing, angle -> listOf((if (c == 2) 2 else 8).toDouble(), lt.toDouble(), DenshiLayerMap.deliveredWidth(w).toDouble(), x, y, spacing, angle) }
            }
            if ("width" !in skip && f.name in widthArg) args.getOrNull(3)?.toIntOrNull()?.let { old ->
                val next = DenshiLayerMap.deliveredWidth(old.coerceAtLeast(1)); if (next != old) updates[3] = next.toString()
            }
            // width_feature(線幅の表)は書き換えない。値を重複させる書き換えで、ハッチ・寸法線・複合曲線の描画が全部消えた
            // (2026-11-08 CADWe'll 実表示。要素の線幅引数だけを変えた版は原本と同じに表示された)。
            if ("text" !in skip && f.name == "text_string_feature") {
                // text_string の幅は文字列全体の幅。文字数が変わる置き換え(① → (1))は表示幅の比で幅も変える。
                // 変えないと 3 文字が 1 文字分の幅に詰まって潰れる (2026-11-08 CADWe'll 実表示で確認)。
                var widthFactor = 1.0
                if ("textchar" !in skip) args.getOrNull(3)?.let { text ->
                    val normalized = normalizeSxfText(text)
                    if (normalized != text) {
                        updates[3] = normalized
                        val before = displayLength(text); val after = displayLength(normalized)
                        if (before > 0.0 && after > 0.0) widthFactor = after / before
                    }
                }
                if (widthFactor != 1.0) args.getOrNull(7)?.toDoubleOrNull()?.let { updates[7] = num(it * widthFactor) }
                val scale = effectiveScale(currentPart)
                val height = args.getOrNull(6)?.toDoubleOrNull()
                val vertical = args.getOrNull(12) == "2"
                if (vertical) {
                    // 縦書き(方向=2)は幅(第 7 引数)と高さ(第 8 引数)が入れ替わる。A納図は縦書きの文字高を「高さ × 0.50125」(1.7545mm 等)と読み、
                    // 基準の系列(1.8mm 等)に直す: 幅・高さ・字間を同じ比で拡大する。当初発注図 5 枚の A納図の自動修正結果(縦書き 48 個すべて、縦書き以外は 0 個)
                    // と、直した後の値(2000/350/14 → 2051.813472/359.067358/14.362694)が一致することを確かめて決めた(2026-11-09)。
                    val charHeight = args.getOrNull(7)?.toDoubleOrNull()
                    if ("textsize" !in skip && scale != null && charHeight != null && scale > 0.0 && charHeight > 0.0) {
                        val view = charHeight * scale * VERTICAL_VIEW_RATIO
                        val standard = DrawingNormalize.standardHeight(view)
                        val ratio = standard / view
                        if (abs(standard - view) > 1e-7) {
                            args.getOrNull(6)?.toDoubleOrNull()?.let { updates[6] = num(it * ratio * widthFactor) }
                            updates[7] = num(charHeight * ratio)
                            args.getOrNull(8)?.toDoubleOrNull()?.let { updates[8] = num(it * ratio) }
                        }
                    } else unsupported[if (scale == null) "text_height_scale_unresolved" else "text_height_invalid"] = (unsupported[if (scale == null) "text_height_scale_unresolved" else "text_height_invalid"] ?: 0) + 1
                } else
                if ("textsize" !in skip && scale != null && height != null && scale > 0.0 && height > 0.0) {
                    val paper = height * scale
                    val standard = DrawingNormalize.standardHeight(paper)
                    val ratio = standard / paper
                    if (abs(standard - paper) > 1e-7) {
                        // 幅は高さの比では変えない: 幅も縮めた版は CADWe'll で文字が帯になり、高さだけを変えた版は正常だった (2026-11-08 実表示)。
                        updates[6] = num(height * ratio)
                        args.getOrNull(7)?.toDoubleOrNull()?.let { updates[7] = num(it * widthFactor) }
                    }
                } else unsupported[if (scale == null) "text_height_scale_unresolved" else "text_height_invalid"] = (unsupported[if (scale == null) "text_height_scale_unresolved" else "text_height_invalid"] ?: 0) + 1
            }
            if ("text" !in skip && f.name == "linear_dim_feature") {
                args.getOrNull(34)?.let { text -> normalizeSxfText(text).takeIf { it != text }?.let { updates[34] = it } }
                val scale = effectiveScale(currentPart)
                // 寸法値の文字が空(引数 34 が '')の寸法は、文字高の欄がダミー値(1.0)。高さを直すと 900 倍になる。
                val hasDimText = args.getOrNull(34)?.replace("\\'", "")?.isNotBlank() == true
                val height = if (hasDimText) args.getOrNull(37)?.toDoubleOrNull() else null
                if (scale != null && height != null && height > 0) {
                    val paperHeight = height * scale
                    val standard = DrawingNormalize.standardHeight(paperHeight)
                    val ratio = standard / paperHeight
                    if (abs(standard - paperHeight) > 1e-7) {
                        updates[37] = num(height * ratio)
                        args.getOrNull(38)?.toDoubleOrNull()?.let { updates[38] = num(it * ratio) }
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
        if ("layer" !in skip && layerFeatures.isNotEmpty()) {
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
        for (idx in removed) {
            val block = idx > 0 && lines[idx - 1].trim() == "/*SXF" && idx + 1 < lines.size && lines[idx + 1].trim() == "SXF*/"
            lines[idx] = ""
            if (block) { lines[idx - 1] = ""; lines[idx + 1] = ""; if (idx + 2 < lines.size && lines[idx + 2].isBlank()) lines[idx + 2] = "" }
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
