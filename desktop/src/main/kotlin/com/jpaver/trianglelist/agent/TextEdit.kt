package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfLine
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import kotlin.math.hypot

/**
 * 文字を 1 つずつ人の指示で動かす(機械的な一括配置はしない。2026-11-04 ユーザー指示「気になったのをいっこずつ」)。
 * 位置は紙の mm(用紙の左下が 0,0)。同じ文字列が複数あるときは指定位置に最も近いもの。
 */
object TextEdit {

    /** モデル単位 / 紙 mm */
    fun k(p: DxfParseResult): Double = DxfToSfc.findSheetRect(p)?.let { (it[2] - it[0]) / 841.0 } ?: 1.0
    private fun origin(p: DxfParseResult): Pair<Double, Double> = DxfToSfc.findSheetRect(p)?.let { it[0] to it[1] } ?: (0.0 to 0.0)

    /** [sub] を含む文字と、その紙の位置 */
    fun find(p: DxfParseResult, sub: String): List<Pair<DxfText, Pair<Double, Double>>> {
        val k = k(p); val (ox, oy) = origin(p)
        return p.texts.filter { sub in it.text }.map { it to ((it.x - ox) / k to (it.y - oy) / k) }
    }

    /**
     * 文字列が [text] と一致し (x,y) に最も近い文字を (dx,dy) だけ動かす。[leader] なら元の文字の中心から
     * 動かした文字の枠の最も近い点まで、文字と同じ色・レイヤの細線を引く。見つからなければ null。
     */
    fun move(p: DxfParseResult, text: String, xMm: Double, yMm: Double, dxMm: Double, dyMm: Double, leader: Boolean = false): DxfParseResult? {
        val k = k(p); val (ox, oy) = origin(p)
        val i = p.texts.indices.filter { p.texts[it].text == text }
            .minByOrNull { hypot((p.texts[it].x - ox) / k - xMm, (p.texts[it].y - oy) / k - yMm) } ?: return null
        val t = p.texts[i]
        val nt = t.copy(x = t.x + dxMm * k, y = t.y + dyMm * k)
        val texts = p.texts.toMutableList().also { it[i] = nt }
        if (!leader) return p.copy(texts = texts)
        val adv = p.monospaceAdvance ?: 1.0
        val c0 = TextOverlap.box(t, adv, 0.0).corners
        val sx = c0.sumOf { it.first } / 4; val sy = c0.sumOf { it.second } / 4
        val nc = TextOverlap.box(nt, adv, 0.0).corners
        var best = nc[0]; var bd = Double.MAX_VALUE
        for (e in nc.indices) {
            val a = nc[e]; val b = nc[(e + 1) % 4]
            val dx = b.first - a.first; val dy = b.second - a.second; val l2 = dx * dx + dy * dy
            val u = if (l2 == 0.0) 0.0 else (((sx - a.first) * dx + (sy - a.second) * dy) / l2).coerceIn(0.0, 1.0)
            val q = (a.first + u * dx) to (a.second + u * dy)
            val d = hypot(q.first - sx, q.second - sy)
            if (d < bd) { bd = d; best = q }
        }
        return p.copy(texts = texts, lines = p.lines + DxfLine(sx, sy, best.first, best.second, t.color, t.layer, 1, 1))
    }
}
