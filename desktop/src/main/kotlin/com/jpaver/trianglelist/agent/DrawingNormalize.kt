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

    data class Result(val fixed: DxfParseResult, val textHeights: Int, val duplicateLines: Int, val duplicateVertices: Int)

    /** 紙 mm の文字高を基準系列の最も近い値へ(等距離なら大きい方) */
    fun standardHeight(mm: Double): Double = TEXT_HEIGHTS_MM.minWith(compareBy<Double> { Math.round(kotlin.math.abs(it - mm) * 1e9) }.thenByDescending { it })

    fun apply(src: DxfParseResult): Result {
        val sheet = DxfToSfc.findSheetRect(src)
        val sx = sheet?.let { 841.0 / (it[2] - it[0]) }

        var textHeights = 0
        val texts = if (sx == null) src.texts else src.texts.map { t ->
            val paper = t.height * sx
            val std = standardHeight(paper)
            if (abs(std - paper) < 1e-9) t else { textHeights++; t.copy(height = std / sx) }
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
        val polys = src.lwPolylines.map { p ->
            val v = p.vertices.filterIndexed { i, (x, y) -> i == 0 || k(x) != k(p.vertices[i - 1].first) || k(y) != k(p.vertices[i - 1].second) }
            duplicateVertices += p.vertices.size - v.size
            if (v.size == p.vertices.size) p else p.copy(vertices = v)
        }
        return Result(src.copy(texts = texts, lines = lines, lwPolylines = polys), textHeights, duplicateLines, duplicateVertices)
    }
}
