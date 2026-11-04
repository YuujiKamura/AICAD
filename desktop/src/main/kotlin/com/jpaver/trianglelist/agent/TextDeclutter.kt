package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * 印刷して読めない文字(線・丸・他の文字とぶつかっている文字)を、近くの空いている位置へずらす。
 *
 * - ぶつかり: 文字の枠([TextOverlap.box]、縁を少し縮める)が、線分・折れ線の辺・円周・他の文字の枠と交わる。
 *   丸の中に収まっている文字(丸番号)は円とぶつかったとは数えない。
 * - ずらし方: 文字の向きに対して 横(読む方向) と 縦(行の上下) に、[step] 刻みで最大 [maxMm](紙 mm)までの候補を
 *   近い順に試し、どれともぶつからない最初の位置へ動かす。見つからなければ動かさず [Result.unresolved] に返す。
 * - 文字の大きさ・向き・文言は変えない。直すのは位置だけ。動かした文字は次の文字の障害物として扱う。
 * - 丸の中に収まる文字(丸番号)は動かさない。
 */
private typealias P = Pair<Double, Double>

object TextDeclutter {

    data class Move(val before: DxfText, val after: DxfText, val dxMm: Double, val dyMm: Double)
    data class Result(val fixed: DxfParseResult, val moved: List<Move>, val unresolved: List<DxfText>)


    fun apply(src: DxfParseResult, maxMm: Double = 4.0, step: Double = 0.25, advance: Double = src.monospaceAdvance ?: 1.0): Result {
        val sheet = DxfToSfc.findSheetRect(src)
        val k = sheet?.let { (it[2] - it[0]) / 841.0 } ?: 1.0 // モデル / 紙 mm

        // 線の障害物(用紙の端の矩形は除く)
        val segs = mutableListOf<Pair<P, P>>()
        src.lines.forEach { segs += (it.x1 to it.y1) to (it.x2 to it.y2) }
        src.lwPolylines.forEach { p ->
            if (sheet != null && p.vertices.size in 4..6 && p.vertices.minOf { it.first } <= sheet[0] + 1e-6 && p.vertices.maxOf { it.first } >= sheet[2] - 1e-6) return@forEach
            val v = if (p.isClosed && p.vertices.size > 2) p.vertices + p.vertices.first() else p.vertices
            for (i in 0 until v.size - 1) segs += v[i] to v[i + 1]
        }
        val circles = src.circles.map { Triple(it.centerX, it.centerY, it.radius) }

        val texts = src.texts.toMutableList()
        val boxes = texts.map { TextOverlap.box(it, advance, shrink = 0.08).corners }.toMutableList()

        fun bbox(c: List<P>) = doubleArrayOf(c.minOf { it.first }, c.minOf { it.second }, c.maxOf { it.first }, c.maxOf { it.second })
        fun hitsSeg(c: List<P>, b: DoubleArray, s: Pair<P, P>): Boolean {
            val (p, q) = s
            if (maxOf(p.first, q.first) < b[0] || minOf(p.first, q.first) > b[2] || maxOf(p.second, q.second) < b[1] || minOf(p.second, q.second) > b[3]) return false
            return TextOverlap.overlaps(c, listOf(p, q))
        }
        /** 円周が枠を横切るか(枠が丸の中にすっぽり入っているなら横切らない) */
        fun hitsCircle(c: List<P>, b: DoubleArray, cx: Double, cy: Double, r: Double): Boolean {
            if (cx + r < b[0] || cx - r > b[2] || cy + r < b[1] || cy - r > b[3]) return false
            if (c.all { hypot(it.first - cx, it.second - cy) <= r }) return false
            // 枠の中に円の中心が無く、枠の辺までの最短距離が r より大きければ交わらない
            val inside = TextOverlap.overlaps(c, listOf(cx to cy, cx + 1e-9 to cy))
            if (inside) return true
            var dmin = Double.MAX_VALUE
            for (i in c.indices) dmin = minOf(dmin, distToSeg(cx, cy, c[i], c[(i + 1) % c.size]))
            return dmin < r
        }
        fun collides(i: Int, c: List<P>): Boolean {
            val b = bbox(c)
            if (segs.any { hitsSeg(c, b, it) }) return true
            if (circles.any { (x, y, r) -> hitsCircle(c, b, x, y, r) }) return true
            for (j in boxes.indices) if (j != i && texts[j].text.isNotBlank()) {
                val o = boxes[j]; val ob = bbox(o)
                if (ob[0] > b[2] || ob[2] < b[0] || ob[1] > b[3] || ob[3] < b[1]) continue
                if (TextOverlap.overlaps(c, o)) return true
            }
            return false
        }

        // 候補のずらし量(紙 mm): 近い順
        val n = (maxMm / step).toInt()
        val cands = buildList { for (a in -n..n) for (bb in -n..n) if (a != 0 || bb != 0) add(a * step to bb * step) }
            .filter { hypot(it.first, it.second) <= maxMm + 1e-9 }.sortedBy { hypot(it.first, it.second * 1.2) }

        val moved = mutableListOf<Move>(); val unresolved = mutableListOf<DxfText>()
        for (i in texts.indices) {
            val t = texts[i]
            if (t.text.isBlank() || !collides(i, boxes[i])) continue
            // 丸の中の文字(丸番号)は丸と一体なので動かさない。丸を横切る線(ハッチ等)が原因でも文字を出すと番号が丸から離れる
            if (circles.any { (x, y, r) -> boxes[i].all { hypot(it.first - x, it.second - y) <= r } }) continue
            val a = Math.toRadians(t.rotation); val ux = cos(a); val uy = sin(a); val vx = -uy; val vy = ux
            var done = false
            for ((along, across) in cands) {
                val dx = (along * ux + across * vx) * k; val dy = (along * uy + across * vy) * k
                val nt = t.copy(x = t.x + dx, y = t.y + dy)
                val nc = TextOverlap.box(nt, advance, shrink = 0.08).corners
                if (!collides(i, nc)) {
                    texts[i] = nt; boxes[i] = nc
                    moved += Move(t, nt, dx / k, dy / k); done = true; break
                }
            }
            if (!done) unresolved += t
        }
        return Result(src.copy(texts = texts), moved, unresolved)
    }

    private fun distToSeg(px: Double, py: Double, a: P, b: P): Double {
        val dx = b.first - a.first; val dy = b.second - a.second
        val l2 = dx * dx + dy * dy
        val t = if (l2 == 0.0) 0.0 else (((px - a.first) * dx + (py - a.second) * dy) / l2).coerceIn(0.0, 1.0)
        return hypot(px - (a.first + t * dx), py - (a.second + t * dy))
    }
}
