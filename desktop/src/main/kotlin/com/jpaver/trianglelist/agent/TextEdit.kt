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

    private fun indexOf(p: DxfParseResult, text: String, xMm: Double, yMm: Double): Int? {
        val k = k(p); val (ox, oy) = origin(p)
        return p.texts.indices.filter { p.texts[it].text == text }
            .minByOrNull { hypot((p.texts[it].x - ox) / k - xMm, (p.texts[it].y - oy) / k - yMm) }
    }

    /**
     * 文字を自分の読む向きに沿って([sign] = -1 で読む向きと逆、+1 で同じ)、文字と交差する線から [gapMm] 離れる所まで動かす。
     * 文字と平行な線(角度差 10 度未満、例: 幅員の数字が沿う測点線)は障害物にしない。最大 [maxMm]。
     * 動かす必要が無ければそのまま、見つからなければ null。戻り値の Double は動かした量(紙 mm)。
     */
    fun clearAlong(p: DxfParseResult, text: String, xMm: Double, yMm: Double, gapMm: Double = 1.0, sign: Int = -1, maxMm: Double = 12.0): Pair<DxfParseResult, Double>? {
        val i = indexOf(p, text, xMm, yMm) ?: return null
        val k = k(p); val t = p.texts[i]; val adv = p.monospaceAdvance ?: 1.0
        val a = Math.toRadians(t.rotation); val ux = Math.cos(a); val uy = Math.sin(a)
        val segs = mutableListOf<List<Pair<Double, Double>>>()
        fun add(x1: Double, y1: Double, x2: Double, y2: Double) {
            val dx = x2 - x1; val dy = y2 - y1; val len = hypot(dx, dy); if (len == 0.0) return
            val cos = Math.abs((dx * ux + dy * uy) / len)
            if (cos > Math.cos(Math.toRadians(10.0))) return // 文字と平行な線は除く
            segs += listOf(x1 to y1, x2 to y2)
        }
        p.lines.forEach { add(it.x1, it.y1, it.x2, it.y2) }
        p.lwPolylines.forEach { pl -> val v = if (pl.isClosed && pl.vertices.size > 2) pl.vertices + pl.vertices.first() else pl.vertices; for (j in 0 until v.size - 1) add(v[j].first, v[j].second, v[j + 1].first, v[j + 1].second) }
        fun hits(tt: DxfText): Boolean {
            val c = TextOverlap.box(tt, adv, shrink = 0.0, pad = gapMm * k).corners
            return segs.any { TextOverlap.overlaps(c, it) }
        }
        if (!hits(t)) return p to 0.0
        var d = 0.25
        while (d <= maxMm + 1e-9) {
            val nt = t.copy(x = t.x + sign * d * ux * k, y = t.y + sign * d * uy * k)
            if (!hits(nt)) return p.copy(texts = p.texts.toMutableList().also { it[i] = nt }) to d
            d += 0.25
        }
        return null
    }

    /** [centerBetween] の 1 件の結果。fits=false は線の間が文字より狭くて動かさなかったもの */
    data class Centered(val text: DxfText, val movedMm: Double, val fits: Boolean)

    /**
     * 「基線に対してセンター」(2026-11-04 ユーザー案): 文字が沿う線(文字と平行で [nearMm] 以内の線 = 幅員なら測点線)を延ばし、
     * 文字の前後で最初に交わる線(幅員なら 帯の縁 と 寸法の基線)の**真ん中**に文字の中心を置く。線からの横の離れは保つ。
     * 対象は文字列が [pattern] に合うもの。間が文字の長さ + 2×[gapMm] より狭いものは動かさず fits=false で返す。
     */
    fun centerBetween(p: DxfParseResult, pattern: Regex, nearMm: Double = 3.0, gapMm: Double = 0.5, rotationDeg: Double? = null): Pair<DxfParseResult, List<Centered>> {
        val k = k(p); val adv = p.monospaceAdvance ?: 1.0
        data class Seg(val x1: Double, val y1: Double, val x2: Double, val y2: Double)
        val segs = mutableListOf<Seg>()
        p.lines.forEach { segs += Seg(it.x1, it.y1, it.x2, it.y2) }
        p.lwPolylines.forEach { pl -> val v = if (pl.isClosed && pl.vertices.size > 2) pl.vertices + pl.vertices.first() else pl.vertices; for (j in 0 until v.size - 1) segs += Seg(v[j].first, v[j].second, v[j + 1].first, v[j + 1].second) }
        val texts = p.texts.toMutableList(); val out = mutableListOf<Centered>()
        for (i in texts.indices) {
            val t = texts[i]
            if (!pattern.matches(t.text)) continue
            // 向きでも絞る(表の数字など、同じ形の別の文字を巻き込まないため。2026-11-04 表の面積の列が中央に寄った)
            if (rotationDeg != null && Math.abs(((t.rotation - rotationDeg) % 360 + 540) % 360 - 180) > 1.0) continue
            val a = Math.toRadians(t.rotation); val ux = Math.cos(a); val uy = Math.sin(a); val vx = -uy; val vy = ux
            // 中心(配置に関係なく枠の中心)
            val c = TextOverlap.box(t, adv, 0.0).corners
            val cx = c.sumOf { it.first } / 4; val cy = c.sumOf { it.second } / 4
            val len = TextOverlap.box(t.copy(rotation = 0.0), adv, 0.0).corners.let { q -> q.maxOf { it.first } - q.minOf { it.first } }
            // 沿う線: 文字と平行(10 度以内)で、中心からの横の距離が nearMm 以内、文字の範囲に掛かっているもの
            val along = segs.filter { s ->
                val dx = s.x2 - s.x1; val dy = s.y2 - s.y1; val l = hypot(dx, dy)
                if (l == 0.0 || Math.abs((dx * ux + dy * uy) / l) < Math.cos(Math.toRadians(10.0))) return@filter false
                Math.abs((cx - s.x1) * vx + (cy - s.y1) * vy) <= nearMm * k
            }.minByOrNull { s -> Math.abs((cx - s.x1) * vx + (cy - s.y1) * vy) } ?: continue
            val lat = (cx - along.x1) * vx + (cy - along.y1) * vy
            val s0 = (cx - along.x1) * ux + (cy - along.y1) * uy
            // 沿う線を延ばした直線と、平行でない線分の交点(線分の内側だけ)
            val hits = segs.mapNotNull { s ->
                val dx = s.x2 - s.x1; val dy = s.y2 - s.y1
                val den = ux * dy - uy * dx
                if (Math.abs(den) < 1e-9 * hypot(dx, dy)) return@mapNotNull null
                val wx = s.x1 - along.x1; val wy = s.y1 - along.y1
                val sp = (wx * dy - wy * dx) / den; val q = (wx * uy - wy * ux) / den
                if (q < -1e-9 || q > 1 + 1e-9) null else sp
            }
            val before = hits.filter { it < s0 }.maxOrNull(); val after = hits.filter { it > s0 }.minOrNull()
            if (before == null || after == null) continue
            val fits = after - before >= len + 2 * gapMm * k
            if (!fits) { out += Centered(t, 0.0, false); continue }
            val sm = (before + after) / 2
            val ncx = along.x1 + sm * ux + lat * vx; val ncy = along.y1 + sm * uy + lat * vy
            val nt = t.copy(x = t.x + (ncx - cx), y = t.y + (ncy - cy))
            texts[i] = nt
            out += Centered(t, hypot(ncx - cx, ncy - cy) / k, true)
        }
        return p.copy(texts = texts) to out
    }

    /** 文字の中身を書き換える(位置・大きさ・向きはそのまま)。見つからなければ null */
    fun setText(p: DxfParseResult, text: String, xMm: Double, yMm: Double, newText: String): DxfParseResult? {
        val i = indexOf(p, text, xMm, yMm) ?: return null
        return p.copy(texts = p.texts.toMutableList().also { it[i] = it[i].copy(text = newText) })
    }

    /** 文字を消す。見つからなければ null */
    fun delete(p: DxfParseResult, text: String, xMm: Double, yMm: Double): DxfParseResult? {
        val i = indexOf(p, text, xMm, yMm) ?: return null
        return p.copy(texts = p.texts.filterIndexed { j, _ -> j != i })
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
