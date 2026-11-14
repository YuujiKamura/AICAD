package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfParseResult
import kotlin.math.abs
import kotlin.math.round

/**
 * A納図(デキスパート 5.52)の図面チェック「自動修正」と同じ直しを、変換時に AICAD 側で行う。
 * 規則は A納図で自動修正した C0PL004Z と元の AICAD 出力の差分から取った(construction-skills cad-denshi-nouhin、2026-11-04)。
 *
 * - 文字高: 紙の上の高さを基準系列 [TEXT_HEIGHTS_MM] の**最も近い値**へ。A納図の自動修正は切り捨てだが、それだと 3.4mm が 2.5mm になり
 *   図が小さく見える(CADWe'll で確認、2026-11-04)。検査は系列の値であれば通るので最寄りにする。等距離なら大きい方。1.8 未満は 1.8。
 * - 重複図形: 同じレイヤ・同じ両端(向き違いを含む)の線は 1 本に。
 * - 折れ線: 連続する同じ頂点を 1 つに(閉合の重複頂点 6→5 点)。
 * 用紙枠が見つからない(紙の縮尺が分からない)時は文字高を直さない。
 */
object DrawingNormalize {

    /** 文字高の基準系列(紙 mm)。A納図の自動修正で 1.8/2.5/3.5/5/7 への切り捨てを確認。10 以上は製図の推奨系列 */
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
            val paper = t.height * sx
            val std = standardHeight(paper)
            if (abs(std - paper) < 1e-9) t else {
                textHeights++
                // 字の幅・文字間隔も同じ比で(縦書きは字の幅が SFC の文字範囲幅 = 字の大きさになる)
                val r = std / paper
                t.copy(height = std / sx, charWidth = t.charWidth?.times(r), charSpacing = t.charSpacing * r)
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
