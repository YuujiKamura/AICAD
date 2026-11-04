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

    data class StationRowResult(
        val parsed: DxfParseResult,
        val moved: Int,
        val unmatched: List<DxfText>,
        val guides: List<Any>,
    )

    /**
     * 測点名を横断方向(赤の横断線の向き)に回し、センターラインとの交点(横断線と [edgeColor] の縁が交わる上下端の中点)を起点に
     * 同じオフセット距離で書き出して、道路の軸と平行な 1 列にそろえる(2026-11-04 ユーザー「赤の横断線を基準にセンターラインとの交点を起点にしてそろえたら全部の測点が揃う」「幅員テキストと同じにしたらいい」)。
     * 距離 = 全測点で一番広い所の半幅 + [gapMm]。横位置は幅員テキストと同じ側(横断線の右側 +[sideMm])に統一する。
     */
    fun stationRow(p: DxfParseResult, pattern: Regex, edgeColor: Int = 1, nearMm: Double = 6.0, gapMm: Double = 2.0, sideMm: Double = 0.5, reachMm: Double = 25.0, textGapMm: Double = 0.8): Pair<DxfParseResult, Int> =
        stationRowWithGuides(p, pattern, edgeColor, nearMm, gapMm, sideMm, reachMm, textGapMm).let { it.parsed to it.moved }

    fun stationRowWithGuides(p: DxfParseResult, pattern: Regex, edgeColor: Int = 1, nearMm: Double = 6.0, gapMm: Double = 2.0, sideMm: Double = 0.5, reachMm: Double = 25.0, textGapMm: Double = 0.8): StationRowResult {
        val k = k(p)
        data class Seg(val x1: Double, val y1: Double, val x2: Double, val y2: Double, val color: Int)
        // 帯の縁は折れ線で描かれていることがあるので折れ線の辺も入れる(入れないと下の縁を拾えず中心が上にずれた、2026-11-04)
        val segs = p.lines.map { Seg(it.x1, it.y1, it.x2, it.y2, it.color) } + p.lwPolylines.flatMap { pl ->
            val v = if (pl.isClosed && pl.vertices.size > 2) pl.vertices + pl.vertices.first() else pl.vertices
            (0 until (v.size - 1).coerceAtLeast(0)).map { j -> Seg(v[j].first, v[j].second, v[j + 1].first, v[j + 1].second, pl.color) }
        }
        // 背景の黒線(D-BGD)を誤って拾わないよう、まず赤の横断線(edgeColor)から探す
        val candidateLines = p.lines.filter { it.color == edgeColor }.ifEmpty { p.lines }.map { Seg(it.x1, it.y1, it.x2, it.y2, it.color) }
        data class Plan(val i: Int, val ox: Double, val oy: Double, val ux: Double, val uy: Double, val sc: Double, val half: Double)
        val plans = mutableListOf<Plan>()
        val unmatched = mutableListOf<DxfText>()
        for ((i, t) in p.texts.withIndex()) {
            if (!pattern.matches(t.text)) continue
            // 表の中の水平文字(0度)は除外し、横断方向(250..300度 または 70..120度)の測点文字だけを対象にする
            val normRot = ((t.rotation % 360) + 360) % 360
            if (normRot !in 70.0..120.0 && normRot !in 250.0..300.0) continue
            val a = Math.toRadians(t.rotation); val tx = Math.cos(a); val ty = Math.sin(a)
            // 沿う赤の横断線: 文字の向きと 15 度以内、文字の位置から nearMm 以内(同一直線上に短い目盛線がある場合は長い横断本線を優先)
            val line = candidateLines.filter { s ->
                val dx = s.x2 - s.x1; val dy = s.y2 - s.y1; val l = hypot(dx, dy)
                l > 0 && Math.abs((dx * tx + dy * ty) / l) > Math.cos(Math.toRadians(15.0)) &&
                    Math.abs((t.x - s.x1) * (-dy / l) + (t.y - s.y1) * (dx / l)) <= nearMm * k
            }.minWithOrNull(
                compareBy<Seg> { s ->
                    val dx = s.x2 - s.x1; val dy = s.y2 - s.y1; val l = hypot(dx, dy)
                    (Math.abs((t.x - s.x1) * (-dy / l) + (t.y - s.y1) * (dx / l)) / (0.1 * k)).toInt()
                }.thenByDescending { s -> hypot(s.x2 - s.x1, s.y2 - s.y1) }
            )
            if (line == null) { unmatched += t; continue }
            var ux = line.x2 - line.x1; var uy = line.y2 - line.y1; val l = hypot(ux, uy); ux /= l; uy /= l
            val flip = ux * tx + uy * ty < 0
            if (flip) { ux = -ux; uy = -uy } // 文字を読む向き(下向き 279.69度)にそろえる
            val ss = segs.filter { it.color == edgeColor }.mapNotNull { s ->
                val dx = s.x2 - s.x1; val dy = s.y2 - s.y1; val sl = hypot(dx, dy)
                val den = ux * dy - uy * dx
                // 斜めハッチ線(45度)を除き、横断線とほぼ直交する舗装縁(角度差60〜120度)との交点だけを拾う
                if (sl < 1e-9 || Math.abs(dx * ux + dy * uy) > 0.5 * sl || Math.abs(den) < 1e-9 * sl) return@mapNotNull null
                val wx = s.x1 - line.x1; val wy = s.y1 - line.y1
                val sp = (wx * dy - wy * dx) / den; val q = (wx * uy - wy * ux) / den
                // 測点線の範囲(前後 [reachMm] まで)で交わるものだけ。延長の遠くで別の赤い線(表の罫線など)を拾わないため
                val lo = if (flip) -l else 0.0; val hi = if (flip) 0.0 else l
                if (q < -1e-9 || q > 1 + 1e-9 || sp < lo - reachMm * k || sp > hi + reachMm * k) null else sp
            }
            if (ss.size < 2) { unmatched += t; continue }
            val sc = (ss.min() + ss.max()) / 2
            plans += Plan(i, line.x1, line.y1, ux, uy, sc, ss.max() - sc)
        }
        if (plans.isEmpty()) return StationRowResult(p, 0, unmatched, emptyList())
        val off = plans.maxOf { it.half } + gapMm * k
        val texts = p.texts.toMutableList()
        val guides = mutableListOf<Any>()
        val centerPts = mutableListOf<Pair<Double, Double>>()
        val offsetPts = mutableListOf<Pair<Double, Double>>()
        val sorted = plans.sortedBy { it.ox }
        val basePts = sorted.map { pl ->
            val s = pl.sc + off
            (pl.ox + s * pl.ux) to (pl.oy + s * pl.uy)
        }
        val vx0 = -sorted.first().uy; val vy0 = sorted.first().ux
        val bx0 = basePts.first().first; val by0 = basePts.first().second
        val vLine = basePts.map { (bx, by) -> (bx - bx0) * vx0 + (by - by0) * vy0 }
        val lat0 = sorted.map { pl -> texts[pl.i].height / 2 + sideMm * k }
        val vPos = DoubleArray(sorted.size) { m -> vLine[m] + lat0[m] }
        fun minDist(m: Int): Double = (texts[sorted[m].i].height + texts[sorted[m + 1].i].height) / 2 + textGapMm * k
        // 測点同士が重なる箇所(1mピッチの端など)はお互いの間を空けて重ならないように広げる(2026-11-04 ユーザー指示)
        var aIdx = 0
        while (aIdx < sorted.size) {
            var bIdx = aIdx
            while (bIdx + 1 < sorted.size && vPos[bIdx + 1] - vPos[bIdx] < minDist(bIdx)) {
                bIdx++
            }
            if (bIdx > aIdx) {
                val lo0 = vLine[aIdx] - lat0[aIdx]
                val hi0 = vLine[bIdx] + lat0[bIdx]
                val reqSpan = (aIdx until bIdx).sumOf { m -> minDist(m) }
                val span = maxOf(hi0 - lo0, reqSpan)
                val mid = (lo0 + hi0) / 2.0
                val start = mid - span / 2.0
                for (m in aIdx..bIdx) {
                    vPos[m] = start + span * (m - aIdx).toDouble() / (bIdx - aIdx).toDouble()
                }
            }
            aIdx = bIdx + 1
        }
        for ((m, pl) in sorted.withIndex()) {
            val t = texts[pl.i]
            val lat = vPos[m] - vLine[m]
            val sc = pl.sc
            val cx = pl.ox + sc * pl.ux; val cy = pl.oy + sc * pl.uy
            val (bx, by) = basePts[m]
            centerPts += cx to cy
            offsetPts += bx to by
            guides += com.jpaver.trianglelist.dxf.DxfCircle(cx, cy, 0.8 * k, 4, "_GUIDE")
            guides += DxfLine(cx, cy, bx, by, 4, "_GUIDE")
            texts[pl.i] = t.copy(
                x = bx - lat * pl.uy, y = by + lat * pl.ux,
                rotation = Math.toDegrees(Math.atan2(pl.uy, pl.ux)).let { if (it < 0) it + 360 else it },
                alignH = 0, alignV = 2,
            )
        }
        if (centerPts.size >= 2) guides += com.jpaver.trianglelist.dxf.DxfLwPolyline(centerPts, false, 4, "_GUIDE")
        if (offsetPts.size >= 2) guides += com.jpaver.trianglelist.dxf.DxfLwPolyline(offsetPts, false, 3, "_GUIDE")
        return StationRowResult(p.copy(texts = texts), plans.size, unmatched, guides)
    }

    /**
     * 紙の範囲 (x0,y0)-(x1,y1) mm に**丸ごと入っている**図形(線・円・円弧・折れ線・文字)を (dx,dy) mm だけ動かす。
     * 方位記号などの部品をまとめて枠の内側へ寄せる用(2026-11-04 第5号 区画線平面図)。戻り値の Int は動かした数。
     */
    fun moveRegion(p: DxfParseResult, x0: Double, y0: Double, x1: Double, y1: Double, dxMm: Double, dyMm: Double): Pair<DxfParseResult, Int> {
        val k = k(p); val (ox, oy) = origin(p)
        val ax = ox + x0 * k; val ay = oy + y0 * k; val bx = ox + x1 * k; val by = oy + y1 * k
        fun inR(x: Double, y: Double) = x in ax..bx && y in ay..by
        val dx = dxMm * k; val dy = dyMm * k
        var n = 0
        val lines = p.lines.map { if (inR(it.x1, it.y1) && inR(it.x2, it.y2)) { n++; it.copy(x1 = it.x1 + dx, y1 = it.y1 + dy, x2 = it.x2 + dx, y2 = it.y2 + dy) } else it }
        val circles = p.circles.map { if (inR(it.centerX - it.radius, it.centerY - it.radius) && inR(it.centerX + it.radius, it.centerY + it.radius)) { n++; it.copy(centerX = it.centerX + dx, centerY = it.centerY + dy) } else it }
        val arcs = p.arcs.map { if (inR(it.centerX - it.radius, it.centerY - it.radius) && inR(it.centerX + it.radius, it.centerY + it.radius)) { n++; it.copy(centerX = it.centerX + dx, centerY = it.centerY + dy) } else it }
        val polys = p.lwPolylines.map { pl -> if (pl.vertices.isNotEmpty() && pl.vertices.all { (x, y) -> inR(x, y) }) { n++; pl.copy(vertices = pl.vertices.map { (x, y) -> (x + dx) to (y + dy) }) } else pl }
        val texts = p.texts.map { if (inR(it.x, it.y)) { n++; it.copy(x = it.x + dx, y = it.y + dy) } else it }
        return p.copy(lines = lines, circles = circles, arcs = arcs, lwPolylines = polys, texts = texts) to n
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
