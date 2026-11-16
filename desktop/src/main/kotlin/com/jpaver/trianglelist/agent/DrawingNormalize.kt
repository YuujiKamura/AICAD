package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.resized
import kotlin.math.abs
import kotlin.math.round

/**
 * A納図(デキスパート 5.52)の図面チェック「自動修正」と同じ直しを、変換時に AICAD 側で行う。
 * 規則は A納図で自動修正した C0PL004Z と元の AICAD 出力の差分から取った(construction-skills cad-denshi-nouhin、2026-11-04)。
 *
 * - 文字高: 横書きは紙の上の高さを基準系列 [TEXT_HEIGHTS_MM] の最も近い値へ。
 *   縦書きは A納図 5.52 の判定式で 1 文字の高さを求め、基準系列へ切り下げる(3.2083mm→2.5mm)。
 *   横書きを切り下げると 3.4mm が 2.5mm になり図が小さく見えるため、横書きの最寄り規則は維持する。
 * - 重複図形: 同じレイヤ・同じ両端(向き違いを含む)の線は 1 本に。
 * - 折れ線: 連続する同じ頂点を 1 つに(閉合の重複頂点 6→5 点)。
 * 用紙枠が見つからない(紙の縮尺が分からない)時は文字高を直さない。
 */
object DrawingNormalize {

    /** 文字高の基準系列(紙 mm)。縦書きはこの系列へ切り下げ、横書きは最寄りを選ぶ。 */
    val TEXT_HEIGHTS_MM = listOf(1.8, 2.5, 3.5, 5.0, 7.0, 10.0, 14.0, 20.0)

    data class Result(val fixed: DxfParseResult, val textHeights: Int, val duplicateLines: Int, val duplicateVertices: Int, val textChars: Int = 0)

    /** 紙 mm の文字高を基準系列の最も近い値へ(等距離なら大きい方) */
    fun standardHeight(mm: Double): Double = TEXT_HEIGHTS_MM.minWith(compareBy<Double> { Math.round(kotlin.math.abs(it - mm) * 1e9) }.thenByDescending { it })

    fun apply(src: DxfParseResult): Result {
        val sheet = DxfToSfc.findSheet(src)
        val sx = sheet?.let { 841.0 / (it[2] - it[0]) }

        var textHeights = 0
        var textChars = 0
        // A納図が「使用されています」と指摘する機種依存文字を置き換える(DenshiTextChars)
        val srcTexts = src.texts.map { t -> val n = DenshiTextChars.normalize(t.text); if (n == t.text) t else { textChars++; t.copy(text = n) } }
        val texts = if (sx == null) srcTexts else srcTexts.map { t ->
            // A納図は縦書きの文字範囲高から字間を引き、文字数で割った高さを検査する。
            val paper = if (t.vertical && t.text.isNotEmpty()) {
                val box = DxfToSfc.textBox(t, src.monospaceAdvance)
                (box.height - box.spacing * (t.text.length - 1)) / t.text.length * sx
            } else t.height * sx
            // 縦書き 3.2083mm は A納図で修正された 2.5mm に切り下げる。
            val std = if (t.vertical) TEXT_HEIGHTS_MM.lastOrNull { it <= paper + 1e-9 } ?: TEXT_HEIGHTS_MM.first() else standardHeight(paper)
            if (abs(std - paper) < 1e-9) t else {
                textHeights++
                // 文字高・字の幅・文字間隔を同じ比で(DxfScale.kt の resized。縦書きは字の幅が SFC の文字範囲幅になる)
                t.resized(std / paper)
            }
        }

        val q = (sheet?.let { it[2] - it[0] } ?: 1.0) * 1e-9
        fun k(v: Double) = round(v / q).toLong()
        val seen = HashSet<List<Any>>()
        var duplicateLines = 0
        val lines = src.lines.filter { l ->
            val a = k(l.x1) to k(l.y1); val b = k(l.x2) to k(l.y2)
            val (p, r) = if (a.first < b.first || (a.first == b.first && a.second <= b.second)) a to b else b to a
            // 納品レイヤ(変換後)で比べる。元のレイヤが違っても同じ納品レイヤに落ちれば重複
            val delivered = DenshiLayerMap.fold(DenshiLayerMap.standardLayer(l.layer) ?: "C-BGD", DxfToSfc.aciToSxf(l.color))
            seen.add(listOf(delivered, p.first, p.second, r.first, r.second)).also { if (!it) duplicateLines++ }
        }

        var duplicateVertices = 0
        val polys0 = src.lwPolylines.map { p ->
            val v = p.vertices.filterIndexed { i, (x, y) -> i == 0 || k(x) != k(p.vertices[i - 1].first) || k(y) != k(p.vertices[i - 1].second) }
            duplicateVertices += p.vertices.size - v.size
            if (v.size == p.vertices.size) p else p.copy(vertices = v)
        }
        // 円弧・円・折れ線の重複も消す(線種・線幅まで同じもの。始角=終角の円弧は全円なので残す)。A納図の自動修正が第1・5号でやった直し(2026-11-04、DNS2 に登録した版との差分)
        fun layerOf(layer: String, aci: Int) = DenshiLayerMap.fold(DenshiLayerMap.standardLayer(layer) ?: "C-BGD", DxfToSfc.aciToSxf(aci))
        fun ang(d: Double) = Math.round(((d % 360) + 360) % 360 * 1000)
        var duplicateShapes = 0
        val arcs = src.arcs.filter { a ->

            seen.add(listOf("arc", layerOf(a.layer, a.color), a.lineType, DenshiLayerMap.deliveredWidth(a.lineWidth), k(a.centerX), k(a.centerY), k(a.radius), ang(a.startAngle), ang(a.endAngle))).also { if (!it) duplicateShapes++ }
        }
        val circles = src.circles.filter { c ->
            seen.add(listOf("circle", layerOf(c.layer, c.color), c.lineType, DenshiLayerMap.deliveredWidth(c.lineWidth), k(c.centerX), k(c.centerY), k(c.radius))).also { if (!it) duplicateShapes++ }
        }
        val polys = polys0.filter { p ->
            seen.add(listOf<Any>("poly", layerOf(p.layer, p.color), p.lineType, DenshiLayerMap.deliveredWidth(p.lineWidth), p.isClosed) + p.vertices.flatMap { (x, y) -> listOf(k(x), k(y)) }).also { if (!it) duplicateShapes++ }
        }
        return Result(src.copy(texts = texts, lines = lines, lwPolylines = polys, arcs = arcs, circles = circles), textHeights, duplicateLines + duplicateShapes, duplicateVertices, textChars)
    }
}
