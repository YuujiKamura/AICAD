package com.jpaver.trianglelist.agent

import com.google.gson.annotations.SerializedName
import java.nio.charset.Charset
import java.security.MessageDigest
import java.util.TreeMap

/** SFC layer transforms and their deterministic, data-only change record. */
object SfcLayerFix {
    private data class Layer(val lineIndex: Int, val name: String, val visible: Char)

    data class Result(val text: String, val record: TransformationRecord) : CharSequence by text
    data class FileDigest(@SerializedName("名前") val name: String, val sha256: String)
    data class LayerChange(
        @SerializedName("番号") val number: Int,
        @SerializedName("旧名") val oldName: String,
        @SerializedName("新名") val newName: String,
        @SerializedName("旧表示") val oldVisibility: String,
        @SerializedName("新表示") val newVisibility: String,
        @SerializedName("統合先の番号") val mergedIntoNumber: Int? = null,
    )
    data class Merge(@SerializedName("残した名前") val keptName: String, @SerializedName("統合した旧名") val mergedOldNames: List<String>)
    data class FeatureCount(@SerializedName("変換前") val before: Int, @SerializedName("変換後") val after: Int)
    data class TransformationRecord(
        @SerializedName("入力") val input: FileDigest?,
        @SerializedName("原本") val original: FileDigest?,
        @SerializedName("出力") val output: FileDigest?,
        @SerializedName("レイヤ") val layers: List<LayerChange>,
        @SerializedName("統合") val merges: List<Merge>,
        @SerializedName("非表示の復元") val restoredHidden: List<String>,
        @SerializedName("図形の個数") val featureCounts: Map<String, FeatureCount>,
    )

    // SXF layer-code references. DxfToSfc.kt emits line/circle/arc/polyline/text_string (247-296) and sfig_locate with layer code 0 (393). SXF reference book 3.3.3 defines point marker and hatch layer codes; OCF SFClib Sfigloc_Struct has a layer field (3292-3298).
    private val layerReferenceFeatureTypes = setOf("line_feature", "circle_feature", "arc_feature", "polyline_feature", "text_string_feature", "point_marker_feature", "fill_area_style_hatching_feature", "fill_area_style_colour_feature", "externally_defined_hatch_feature", "sfig_locate_feature")
    // composite_curve_org_feature has no layer code (SXF reference book 3.3.3(15)); its first argument is not remapped.
    private val knownNonLayerFirstArgumentTypes = setOf("composite_curve_org_feature")
    private val featureReference = Regex("""^(\s*#\d+\s*=\s*)([A-Za-z0-9_]+_feature)\(\s*'([0-9]+)'""")
    private val featureType = Regex("""(?m)^\s*#\d+\s*=\s*([A-Za-z0-9_]+_feature)\(""")
    private val cp932 = Charset.forName("MS932")

    /** `0` in sfig_locate_feature is the no-layer code and stays unchanged. */
    fun apply(
        text: String,
        toC: Boolean = false,
        restoreHiddenFrom: String? = null,
        inputName: String? = null,
        outputName: String? = null,
        originalName: String? = null,
    ): Result {
        val lines = splitLines(text)
        val originalLayers = readLayers(lines)
        val restoredHidden = mutableListOf<String>()
        if (restoreHiddenFrom != null) {
            val sourceLayers = readLayers(splitLines(restoreHiddenFrom))
            require(sourceLayers.size == originalLayers.size) { "レイヤ数が一致しません: 入力=${originalLayers.size} 原本=${sourceLayers.size}" }
            originalLayers.indices.forEach { i ->
                if (sourceLayers[i].visible == '0' && originalLayers[i].visible != '0') {
                    restoredHidden += originalLayers[i].name
                    lines[originalLayers[i].lineIndex] = setVisibility(lines[originalLayers[i].lineIndex], '0')
                }
            }
        }

        val transformed = if (toC) mergeAndRename(lines, readLayers(lines)) else joinLines(lines)
        val countsBefore = countFeatures(text)
        val countsAfter = countFeatures(transformed)
        require(countsBefore == countsAfter) { "図形 feature 数が変わりました: before=$countsBefore after=$countsAfter" }
        val finalLayers = readLayers(splitLines(transformed))
        val targetNames = originalLayers.map { targetName(it.name, toC) }
        val groups = originalLayers.indices.groupBy { targetNames[it] }
        val layerChanges = originalLayers.mapIndexed { i, layer ->
            val finalIndex = finalLayers.indexOfFirst { it.name == targetNames[i] }
            require(finalIndex >= 0) { "変換後レイヤが見つかりません: ${targetNames[i]}" }
            val mergedAway = toC && groups.getValue(targetNames[i]).first() != i
            LayerChange(i + 1, layer.name, targetNames[i], layer.visible.toString(), finalLayers[finalIndex].visible.toString(), if (mergedAway) finalIndex + 1 else null)
        }
        val merges = if (toC) groups.entries.filter { it.value.size > 1 }.map { (name, indexes) -> Merge(name, indexes.drop(1).map { originalLayers[it].name }) } else emptyList()
        val record = TransformationRecord(
            inputName?.let { FileDigest(it, sha256(text)) },
            if (restoreHiddenFrom != null) originalName?.let { FileDigest(it, sha256(restoreHiddenFrom)) } else null,
            outputName?.let { FileDigest(it, sha256(transformed)) },
            layerChanges,
            merges,
            restoredHidden,
            countsBefore.mapValues { (type, count) -> FeatureCount(count, countsAfter.getValue(type)) },
        )
        return Result(transformed, record)
    }

    private fun mergeAndRename(lines: MutableList<String>, originalLayers: List<Layer>): String {
        val names = mutableListOf<String>()
        val visibility = mutableListOf<Char>()
        val oldToNew = IntArray(originalLayers.size)
        originalLayers.forEachIndexed { oldIndex, layer ->
            val target = targetName(layer.name, true)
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

        val features = lines.mapIndexedNotNull { index, line -> featureReference.find(line)?.let { Triple(index, it, it.groupValues[2]) } }
        if (names.size < originalLayers.size) {
            val unsafe = features.firstOrNull { (_, match, type) ->
                val ref = match.groupValues[3].toIntOrNull() ?: 0
                ref in 1..originalLayers.size && type !in layerReferenceFeatureTypes && type !in knownNonLayerFirstArgumentTypes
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
        val seen = HashSet<String>()
        val remove = originalLayers.filter { !seen.add(targetName(it.name, true)) }.map { it.lineIndex }.toSet()
        val out = ArrayList<String>(lines.size - remove.size)
        lines.forEachIndexed { i, line ->
            if (i !in remove) {
                val layer = originalLayers.firstOrNull { it.lineIndex == i }
                if (layer == null) out += line
                else {
                    val idx = names.indexOf(targetName(layer.name, true))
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

    private fun targetName(name: String, toC: Boolean) = if (toC && (name.startsWith("D-") || name.startsWith("S-") || name.startsWith("M-"))) "C" + name.substring(1) else name
    private fun sha256(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(cp932)).joinToString("") { "%02x".format(it) }
    private fun countFeatures(text: String): Map<String, Int> = featureType.findAll(text).map { it.groupValues[1] }.filter { it != "layer_feature" }.groupingBy { it }.eachCount().toSortedMap()

    private fun readLayers(lines: List<String>): List<Layer> = lines.mapIndexedNotNull { i, line ->
        val marker = line.indexOf("layer_feature(")
        if (marker < 0) return@mapIndexedNotNull null
        val openQuote = line.indexOf('\'', marker)
        require(openQuote >= 0) { "layer_feature の名前が不正です (line ${i + 1})" }
        val nameStart = openQuote + 1
        val closeQuote = line.indexOf("\\'", nameStart).takeIf { it >= 0 } ?: line.indexOf('\'', nameStart)
        require(closeQuote > nameStart) { "layer_feature の名前が不正です (line ${i + 1})" }
        val flag = Regex(",\\s*'([01])'").find(line, closeQuote + 1) ?: error("layer_feature の表示フラグが不正です (line ${i + 1})")
        Layer(i, line.substring(nameStart, closeQuote), flag.groupValues[1][0])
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
        return setVisibility(line.substring(0, open) + name + line.substring(close), visible)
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
