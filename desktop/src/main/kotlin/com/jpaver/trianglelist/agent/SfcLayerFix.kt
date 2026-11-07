package com.jpaver.trianglelist.agent

/** Pure text transformation for SFC layer names, visibility and one-based geometry layer indexes. */
object SfcLayerFix {
    private data class Layer(val lineIndex: Int, val name: String, val visible: Char, val nameStart: Int, val nameEnd: Int, val visibleAt: Int)
    // SXF layer-code references, all one-based. DxfToSfc.kt emits line/circle/arc/polyline/text_string (lines 247-296); it emits sfig_locate with layer code 0 at line 393. SXF reference book 3.3.3 (point marker) and 3.3.3 (hatches) specifies layer codes; OCF SFClib Sfigloc_Struct has `layer` at lines 3292-3298.
    private val layerReferenceFeatureTypes = setOf("line_feature", "circle_feature", "arc_feature", "polyline_feature", "text_string_feature", "point_marker_feature", "fill_area_style_hatching_feature", "fill_area_style_colour_feature", "externally_defined_hatch_feature", "sfig_locate_feature")
    // composite_curve_org_feature has no layer code (SXF reference book 3.3.3(15)); its first argument is not remapped.
    private val knownNonLayerFirstArgumentTypes = setOf("composite_curve_org_feature")
    private val featureReference = Regex("""^(\s*#\d+\s*=\s*)([A-Za-z0-9_]+_feature)\(\s*'([0-9]+)'""")
    fun apply(text: String, toC: Boolean = false, restoreHiddenFrom: String? = null): String {
        require(toC || restoreHiddenFrom != null) { "少なくとも --to-c または --restore-hidden-from が必要です" }
        val lines = splitLines(text)
        val current = readLayers(lines)
        if (restoreHiddenFrom != null) {
            val original = readLayers(splitLines(restoreHiddenFrom))
            require(original.size == current.size) { "レイヤ数が一致しません: 入力=${current.size} 原本=${original.size}" }
            current.indices.forEach { i -> if (original[i].visible == '0') lines[current[i].lineIndex] = setVisibility(lines[current[i].lineIndex], '0') }
        }
        if (!toC) return joinLines(lines)

        val before = readLayers(lines)
        val names = mutableListOf<String>()
        val visibility = mutableListOf<Char>()
        val oldToNew = IntArray(before.size)
        before.forEachIndexed { oldIndex, layer ->
            // Project-specific responsibility prefixes that become C. V, C and Japanese names stay intact.
            val target = if ((layer.name.startsWith("D-") || layer.name.startsWith("S-") || layer.name.startsWith("M-"))) "C" + layer.name.substring(1) else layer.name
            val existing = names.indexOf(target)
            if (existing >= 0) {
                oldToNew[oldIndex] = existing + 1
                visibility[existing] = if (visibility[existing] == '0' && layer.visible == '0') '0' else '1'
            } else {
                names += target
                visibility += layer.visible
                oldToNew[oldIndex] = names.size
            }
        }

        val merged = names.size < before.size
        val features = lines.mapIndexedNotNull { index, line -> featureReference.find(line)?.let { match -> Triple(index, match, match.groupValues[2]) } }
        if (merged) {
            val unsafe = features.firstOrNull { (_, match, type) ->
                val ref = match.groupValues[3].toIntOrNull() ?: 0
                ref in 1..before.size && type !in layerReferenceFeatureTypes && type !in knownNonLayerFirstArgumentTypes
            }
            require(unsafe == null) { "統合時に未対応 feature のレイヤ参照を安全に判定できません: ${unsafe?.third}" }
        }
        features.forEach { (lineIndex, match, type) ->
            if (type in layerReferenceFeatureTypes) {
                val oldIndex = match.groupValues[3].toInt()
                if (oldIndex in 1..oldToNew.size) {
                    val newIndex = oldToNew[oldIndex - 1]
                    if (newIndex != oldIndex) lines[lineIndex] = lines[lineIndex].replaceRange(match.groups[3]!!.range, newIndex.toString())
                }
            }
        }
        // Replace layer rows in place, dropping only rows folded into an earlier target name.
        val seen = HashSet<String>()
        val remove = before.filter { layer ->
            val target = if ((layer.name.startsWith("D-") || layer.name.startsWith("S-") || layer.name.startsWith("M-"))) "C" + layer.name.substring(1) else layer.name
            !seen.add(target)
        }.map { it.lineIndex }.toSet()
        val out = ArrayList<String>(lines.size - remove.size)
        lines.forEachIndexed { i, line ->
            if (i !in remove) {
                val layer = before.firstOrNull { it.lineIndex == i }
                if (layer == null) out += line
                else {
                    val idx = names.indexOf(if ((layer.name.startsWith("D-") || layer.name.startsWith("S-") || layer.name.startsWith("M-"))) "C" + layer.name.substring(1) else layer.name)
                    out += setLayer(line, names[idx], visibility[idx])
                }
            }
        }
        out.forEach { line ->
            val match = featureReference.find(line) ?: return@forEach
            if (match.groupValues[2] in layerReferenceFeatureTypes) {
                val ref = match.groupValues[3].toInt()
                require(ref == 0 || ref in 1..names.size) { "統合後のレイヤ参照が範囲外です: $ref / ${names.size}" }
            }
        }
        return joinLines(out)
    }

    private fun readLayers(lines: List<String>): List<Layer> = lines.mapIndexedNotNull { i, line ->
        val marker = line.indexOf("layer_feature(")
        if (marker < 0) return@mapIndexedNotNull null
        val openQuote = line.indexOf('\'', marker)
        require(openQuote >= 0) { "layer_feature の名前が不正です (line ${i + 1})" }
        val nameStart = openQuote + 1
        val closeQuote = line.indexOf("\\'", nameStart).takeIf { it >= 0 } ?: line.indexOf('\'', nameStart)
        require(closeQuote > nameStart) { "layer_feature の名前が不正です (line ${i + 1})" }
        val flag = Regex(",\\s*'([01])'").find(line, closeQuote + 1)
            ?: error("layer_feature の表示フラグが不正です (line ${i + 1})")
        Layer(i, line.substring(nameStart, closeQuote), flag.groupValues[1][0], nameStart, closeQuote, flag.groups[1]!!.range.first)
    }

    private fun setVisibility(line: String, value: Char): String {
        val marker = line.indexOf("layer_feature(")
        val opening = line.indexOf('\'', marker)
        val close = line.indexOf("\\'", opening + 1).takeIf { it >= 0 } ?: line.indexOf('\'', opening + 1)
        val flag = Regex(",\\s*'([01])'").find(line, close + 1) ?: error("layer_feature の表示フラグが不正です")
        val at = flag.groups[1]!!.range.first
        return line.replaceRange(at, at + 1, value.toString())
    }
    private fun setLayer(line: String, name: String, visible: Char): String {
        val marker = line.indexOf("layer_feature(")
        val open = line.indexOf('\'', marker) + 1
        val close = line.indexOf("\\'", open).takeIf { it >= 0 } ?: line.indexOf('\'', open)
        val prefix = line.substring(0, open) + name + line.substring(close)
        return setVisibility(prefix, visible)
    }

    private fun splitLines(text: String): MutableList<String> {
        val out = mutableListOf<String>(); var start = 0; var i = 0
        while (i < text.length) {
            if (text[i] == '\r' || text[i] == '\n') {
                out += text.substring(start, i)
                if (text[i] == '\r' && i + 1 < text.length && text[i + 1] == '\n') { out += "\r\n"; i += 2 }
                else { out += text.substring(i, i + 1); i++ }
                start = i
            } else i++
        }
        if (start < text.length) out += text.substring(start)
        return out
    }
    private fun joinLines(parts: List<String>): String = buildString { var i = 0; while (i < parts.size) { append(parts[i++]); if (i < parts.size && (parts[i] == "\r\n" || parts[i] == "\n" || parts[i] == "\r")) append(parts[i++]) } }
}
