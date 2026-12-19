package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText

/**
 * 紙面の文字の検査 (2026-12-19)。文字同士の重なりは [TextOverlap]、こちらは
 *  - line:  文字の枠（[pad] だけ外へ広げる）が線分・折れ線の辺にかかる（表の罫線に触る・枠からはみ出す）
 *  - green: 緑の字（ACI 3）。白い紙に印刷すると読めない（ユーザー「文字に緑は使うな、みえん」）
 *  - small: 字高が [minHeight] 未満
 * を一覧にする。直すのは人かエージェント。ここは測るだけ。
 */
object TextFit {
    data class Issue(val kind: String, val text: DxfText, val detail: String)

    fun check(
        r: DxfParseResult, advance: Double = r.monospaceAdvance ?: 1.0, pad: Double = 0.8,
        minHeight: Double = 2.0, paperOnly: Boolean = false
    ): List<Issue> {
        val texts = r.texts.filter { it.text.isNotBlank() && it.height > 0 && (!paperOnly || it.paperSpace) }
        val segs = mutableListOf<Pair<Pair<Double, Double>, Pair<Double, Double>>>()
        r.lines.filter { !paperOnly || it.paperSpace }.forEach { segs += (it.x1 to it.y1) to (it.x2 to it.y2) }
        r.lwPolylines.filter { !paperOnly || it.paperSpace }.forEach { p ->
            val v = p.vertices
            for (i in 0 until v.size - 1) segs += v[i] to v[i + 1]
            if (p.isClosed && v.size > 2) segs += v.last() to v.first()
        }
        val out = mutableListOf<Issue>()
        for (t in texts) {
            if (t.color == 3) out += Issue("green", t, "色 3（緑）")
            if (t.height < minHeight) out += Issue("small", t, "字高 %.2f < %.2f".format(t.height, minHeight))
            val c = TextOverlap.box(t, advance, shrink = 0.0, pad = pad).corners
            val x0 = c.minOf { it.first }; val x1 = c.maxOf { it.first }
            val y0 = c.minOf { it.second }; val y1 = c.maxOf { it.second }
            val hit = segs.firstOrNull { (p, q) ->
                maxOf(p.first, q.first) >= x0 && minOf(p.first, q.first) <= x1 &&
                    maxOf(p.second, q.second) >= y0 && minOf(p.second, q.second) <= y1 &&
                    TextOverlap.overlaps(c, listOf(p, q))
            }
            if (hit != null) out += Issue("line", t, "線 (%.1f,%.1f)-(%.1f,%.1f) に %.1f 以内".format(hit.first.first, hit.first.second, hit.second.first, hit.second.second, pad))
        }
        return out
    }

    fun summary(issues: List<Issue>): String {
        val by = issues.groupingBy { it.kind }.eachCount()
        val top = issues.take(10).joinToString("; ") { "${it.kind}「${it.text.text}」(%.1f,%.1f) ${it.detail}".format(it.text.x, it.text.y) }
        return "textfit line=${by["line"] ?: 0} green=${by["green"] ?: 0} small=${by["small"] ?: 0}" + if (top.isEmpty()) "" else " top=$top"
    }
}
