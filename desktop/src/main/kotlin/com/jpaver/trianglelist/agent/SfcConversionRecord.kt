package com.jpaver.trianglelist.agent

import com.google.gson.annotations.SerializedName
import java.io.File
import java.nio.charset.Charset
import java.security.MessageDigest

/** Independent raw feature inventory; intentionally does not call SfcParser. */
object SfcConversionRecord {
    data class Digest(@SerializedName("名前") val name: String, @SerializedName("SHA256") val sha256: String)
    data class Drop(@SerializedName("ID") val id: Int, @SerializedName("種別") val featureType: String,
        @SerializedName("レイヤ") val layer: String?, @SerializedName("座標") val coordinate: String?,
        @SerializedName("理由") val reason: String, @SerializedName("置換先") val replacementType: String? = null)
    data class FeatureCount(@SerializedName("入力") val input: Int, @SerializedName("入力対応出力") val retained: Int,
        @SerializedName("出力総数") val outputTotal: Int, @SerializedName("出力での新規生成") val generated: Int,
        @SerializedName("除外理由別") val exclusions: Map<String, Int>)
    data class Record(@SerializedName("入力") val input: Digest, @SerializedName("出力") val output: Digest?,
        @SerializedName("図形の個数") val features: Map<String, FeatureCount>, @SerializedName("除外明細") val drops: List<Drop>,
        @SerializedName("未対応") val unsupported: Map<String, Int>, @SerializedName("切り詰めた件数") val trimmed: Map<String, Int>)

    private val featureLine = Regex("""^\s*#(\d+)\s*=\s*([A-Za-z0-9_]+_feature)\((.*)\)\s*;?\s*$""")
    fun scan(text: String): List<Triple<Int, String, String>> = text.lineSequence().mapNotNull { line ->
        val m = featureLine.find(line.trim()) ?: return@mapNotNull null
        Triple(m.groupValues[1].toInt(), m.groupValues[2], m.groupValues[3])
    }.toList()

    fun create(input: File, output: File?, conversionNotes: List<String>): Record {
        val enc = Charset.forName("MS932")
        val inText = input.readText(enc); val outText = output?.takeIf { it.isFile }?.readText(enc)
        val source = scan(inText); val emitted = outText?.let(::scan).orEmpty(); val outById = emitted.groupBy { it.first }
        val layers = source.filter { it.second == "layer_feature" }
        val layerNames = layers.map { clean(arg(it.third, 0)) }; val layerVisible = layers.map { clean(arg(it.third, 1)) != "0" }
        val outCounts = emitted.groupingBy { it.second }.eachCount()
        val types = (source.map { it.second }.filter { it != "layer_feature" } + outCounts.keys.filter { it != "layer_feature" }).toSortedSet()
        val drops = mutableListOf<Drop>(); val counts = linkedMapOf<String, FeatureCount>()
        for (type in types) {
            val inputs = source.filter { it.second == type }; var retained = 0; val excluded = linkedMapOf<String, Int>()
            for ((id, _, args) in inputs) {
                if (outById[id].orEmpty().any { it.second == type }) { retained++; continue }
                val replacement = outById[id].orEmpty().firstOrNull()
                val layerCode = clean(arg(args, 0)).toIntOrNull()
                val layerName = layerCode?.let { layerNames.getOrNull(it - 1) }
                val hidden = layerCode?.let { layerVisible.getOrNull(it - 1) == false } == true
                val reason = when { replacement != null -> "別の形に置き換え"; hidden -> "非表示レイヤ"; else -> explainDrop(type, conversionNotes) }
                excluded.merge(reason, 1, Int::plus)
                drops += Drop(id, type, layerName ?: layerCode?.toString(), coordinate(type, args), reason, replacement?.second)
            }
            val n = outCounts[type] ?: 0
            counts[type] = FeatureCount(inputs.size, retained, n, (n - retained).coerceAtLeast(0), excluded.toSortedMap())
        }
        val unsupported = source.filter { it.second !in SfcParserFeaturePolicy.names }.groupingBy { it.second }.eachCount().toSortedMap()
        val trimmed = conversionNotes.filter { it.startsWith("frame snap:") || it.startsWith("simplified:") }.associate { line ->
            val key = line.substringBefore(':'); val n = Regex("(?:clipped|removed|outside|paper outside|trimmed)=(\\d+)").findAll(line).sumOf { it.groupValues[1].toInt() }; key to n
        }.toSortedMap()
        return Record(digest(input.name, inText), output?.takeIf { it.isFile }?.let { digest(it.name, outText!!) }, counts,
            drops.sortedWith(compareBy(Drop::featureType, Drop::id)), unsupported, trimmed)
    }

    private fun clean(s: String) = s.trim().trim(' ', '\t').trim('"', 39.toChar(), 92.toChar())
    private fun arg(raw: String, wanted: Int): String {
        var quoted = false; var depth = 0; var start = 0; var idx = 0; var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c.code == 92 && i + 1 < raw.length && raw[i + 1].code == 39) { quoted = !quoted; i += 2; continue }
            if (c.code == 39) quoted = !quoted else if (!quoted) when (c) {
                '(' -> depth++; ')' -> depth--; ',' -> if (depth == 0) { if (idx == wanted) return raw.substring(start, i); start = i + 1; idx++ }
            }
            i++
        }
        return if (idx == wanted) raw.substring(start) else ""
    }
    private fun coordinate(type: String, args: String): String? {
        val ix = when (type) { "point_marker_feature" -> listOf(2, 3); "ellipse_feature" -> listOf(4, 5)
            "linear_dim_feature" -> listOf(4, 5, 6, 7, 35, 36); "line_feature" -> listOf(4, 5, 6, 7)
            "circle_feature", "arc_feature" -> listOf(4, 5); "text_string_feature" -> listOf(4, 5); else -> emptyList() }
        return ix.map { clean(arg(args, it)) }.filter { it.isNotEmpty() }.takeIf { it.isNotEmpty() }?.joinToString(",")
    }
    private fun explainDrop(type: String, notes: List<String>): String = when {
        notes.any { it.contains("paper outside") || it.contains("紙外") } -> "用紙外"
        notes.any { it.contains("frame snap") && it.contains("outside") } -> "輪郭外"
        notes.any { it.contains("duplicate") || it.contains("重複") } -> "重複統合"
        else -> "変換時除外: $type (原因記録なし)"
    }
    private fun digest(name: String, text: String) = Digest(name, MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) })
}

/** Test-owned expected source inventory, kept separate from SfcParser. */
private object SfcParserFeaturePolicy {
    val names = setOf("point_marker_feature", "line_feature", "polyline_feature", "circle_feature", "arc_feature", "ellipse_feature", "ellipse_arc_feature", "text_string_feature", "spline_feature", "clothoid_feature", "sfig_locate_feature", "externally_defined_symbol_feature", "linear_dim_feature", "curve_dim_feature", "angular_dim_feature", "radius_dim_feature", "diameter_dim_feature", "label_feature", "balloon_feature", "externally_defined_hatch_feature", "fill_area_style_colour_feature", "fill_area_style_hatching_feature", "fill_area_style_tiles_feature", "composite_curve_org_feature", "layer_feature", "drawing_attribute_feature", "drawing_sheet_feature", "sfig_org_feature", "pre_defined_colour_feature", "user_defined_colour_feature", "pre_defined_font_feature", "user_defined_font_feature", "width_feature", "text_font_feature", "face_fill_feature")
}
