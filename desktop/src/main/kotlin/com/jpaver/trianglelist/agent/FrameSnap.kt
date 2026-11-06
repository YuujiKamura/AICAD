package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfParseResult
import kotlin.math.max
import kotlin.math.min

/**
 * 輪郭(内枠)からごく僅かにはみ出した点を、輪郭の線上へ戻す。
 *
 * A納図の図面チェックは輪郭の外に 1 点でも出ていると「外枠 20mm 以上」を指摘する。
 * 実例: C0PL004Z 舗装展開図の表題欄の縦線 2 本が 紙 19.99997mm(輪郭 20mm の 0.00003mm 外)。座標計算の誤差。
 * 戻すのは [tolMm](紙 mm)以内のはみ出しだけ。それより大きく出ている図形は直さず件数で返す(切ると図の意味が変わり得る)。
 * 用紙枠/輪郭が見つからなければ null。
 */
object FrameSnap {

    data class Result(
        val fixed: DxfParseResult,
        /** 輪郭上へ戻した座標値の数 */
        val snapped: Int,
        /** 戻した後もなお輪郭の外に出ている図形の数(線・折れ線・文字・円・円弧・塗り) */
        val outside: Int,
        /** 輪郭の外に丸ごと出ていて消した円・円弧の数(clipLines なら線も含む) */
        val removed: Int = 0,
        /** [apply] の clipLines で輪郭の線上まで切り詰めた線の数(丸ごと外の線は removed に数える) */
        val clipped: Int = 0,
    )

    private const val SHEET_W = 841.0
    private const val SHEET_H = 594.0

    /**
     * [clipLines] なら、誤差(tolMm)を超えて輪郭の外に出た線を直す: 丸ごと外の線は消し、掛かっている線は輪郭の線上で切る。
     * 実例: 2026-11-06 変更図面の横断図で、発注者の「DL=標高」の線が紙の左端(輪郭の外)に出ていた(E6-FRAME-OUTSIDE)。
     * 図の内容を変えるので、利用者が補正を選んだ時(--fix-frame)だけ使う。
     */
    fun apply(src: DxfParseResult, tolMm: Double = 0.1, clipLines: Boolean = false): Result? {
        val sheet = DxfToSfc.findSheetRect(src) ?: return null
        val sx = SHEET_W / (sheet[2] - sheet[0])
        fun px(x: Double) = (x - sheet[0]) * sx
        fun py(y: Double) = (y - sheet[1]) * sx

        val nL = src.lines.size
        val segs = mutableListOf<SheetFrame.Seg>()
        src.lines.forEachIndexed { i, l ->
            segs += SheetFrame.Seg(i, px(min(l.x1, l.x2)), py(min(l.y1, l.y2)), px(max(l.x1, l.x2)), py(max(l.y1, l.y2)))
        }
        src.lwPolylines.forEachIndexed { j, p ->
            if (p.vertices.size in 4..6) {
                val xs = p.vertices.map { it.first }; val ys = p.vertices.map { it.second }
                val rect = p.vertices.all { (x, y) -> (x == xs.min() || x == xs.max()) && (y == ys.min() || y == ys.max()) }
                if (rect) segs += SheetFrame.Seg(nL + j, px(xs.min()), py(ys.min()), px(xs.max()), py(ys.max()), isRect = true)
            }
        }
        val frame = SheetFrame.find(segs, SHEET_W, SHEET_H) ?: return null
        val fx0 = sheet[0] + frame.left / sx; val fy0 = sheet[1] + frame.bottom / sx
        val fx1 = sheet[0] + frame.right / sx; val fy1 = sheet[1] + frame.top / sx
        val tol = tolMm / sx
        val eps = 1e-9 * (sheet[2] - sheet[0])

        // 輪郭そのもの・紙の端の図形は対象外
        val skip = (frame.members + frame.paperEdge).toSet()
        val skipLine = skip.filter { it < nL }.toSet()
        val skipPoly = skip.filter { it >= nL }.map { it - nL }.toSet() +
            src.lwPolylines.indices.filter { j -> src.lwPolylines[j].vertices.let { v -> v.isNotEmpty() && v.minOf { it.first } <= sheet[0] + eps && v.maxOf { it.first } >= sheet[2] - eps } }

        var snapped = 0
        fun snapX(x: Double): Double = when {
            x < fx0 && fx0 - x <= tol -> { snapped++; fx0 }
            x > fx1 && x - fx1 <= tol -> { snapped++; fx1 }
            else -> x
        }
        fun snapY(y: Double): Double = when {
            y < fy0 && fy0 - y <= tol -> { snapped++; fy0 }
            y > fy1 && y - fy1 <= tol -> { snapped++; fy1 }
            else -> y
        }
        fun out(x: Double, y: Double) = x < fx0 - eps || x > fx1 + eps || y < fy0 - eps || y > fy1 + eps
        var outside = 0
        var removed: Int

        var clipped = 0
        var removedLines = 0
        val lines = src.lines.mapIndexed { i, l ->
            if (i in skipLine) l else l.copy(x1 = snapX(l.x1), y1 = snapY(l.y1), x2 = snapX(l.x2), y2 = snapY(l.y2))
        }.mapIndexedNotNull { i, l ->
            if (i in skipLine || !(out(l.x1, l.y1) || out(l.x2, l.y2))) return@mapIndexedNotNull l
            if (!clipLines) { outside++; return@mapIndexedNotNull l }
            val c = clipToRect(l, fx0, fy0, fx1, fy1)
            if (c == null) { removedLines++; null } else { clipped++; c }
        }
        val polys = src.lwPolylines.mapIndexed { j, p ->
            if (j in skipPoly) p else p.copy(vertices = p.vertices.map { (x, y) -> snapX(x) to snapY(y) }).also {
                if (it.vertices.any { (x, y) -> out(x, y) }) outside++
            }
        }
        val hatches = src.hatches.map { h ->
            h.copy(vertices = h.vertices.map { (x, y) -> snapX(x) to snapY(y) }).also {
                if (it.vertices.any { (x, y) -> out(x, y) }) outside++
            }
        }
        // 文字・円・円弧は位置を動かさない(動かすと見た目が変わる)。外に出ているものは数えるだけ
        outside += src.texts.count { out(it.x, it.y) }
        outside += src.circles.count { c -> out(c.centerX - c.radius, c.centerY - c.radius) || out(c.centerX + c.radius, c.centerY + c.radius) }
        // 円・円弧で輪郭の外に丸ごと出ているもの(余白に落ちたごみ)は消す。A納図が第1号の用紙の隅の円弧を消した(2026-11-04)。
        // 線・折れ線・文字は消さない(観測していない)
        fun wholly(cx: Double, cy: Double, r: Double) = cx + r < fx0 - eps || cx - r > fx1 + eps || cy + r < fy0 - eps || cy - r > fy1 + eps
        val circles = src.circles.filterNot { wholly(it.centerX, it.centerY, it.radius) }
        val arcs = src.arcs.filterNot { wholly(it.centerX, it.centerY, it.radius) }
        removed = (src.circles.size - circles.size) + (src.arcs.size - arcs.size) + removedLines
        outside += arcs.count { a -> out(a.centerX, a.centerY) }

        return Result(src.copy(lines = lines, lwPolylines = polys, hatches = hatches, circles = circles, arcs = arcs), snapped, outside, removed, clipped)
    }

    /** 線を矩形で切る(Liang–Barsky)。矩形と交わらなければ null */
    internal fun clipToRect(l: com.jpaver.trianglelist.dxf.DxfLine, xmin: Double, ymin: Double, xmax: Double, ymax: Double): com.jpaver.trianglelist.dxf.DxfLine? {
        val dx = l.x2 - l.x1; val dy = l.y2 - l.y1
        var t0 = 0.0; var t1 = 1.0
        val p = doubleArrayOf(-dx, dx, -dy, dy)
        val q = doubleArrayOf(l.x1 - xmin, xmax - l.x1, l.y1 - ymin, ymax - l.y1)
        for (i in 0..3) {
            if (p[i] == 0.0) { if (q[i] < 0) return null }
            else {
                val t = q[i] / p[i]
                if (p[i] < 0) { if (t > t1) return null; if (t > t0) t0 = t } else { if (t < t0) return null; if (t < t1) t1 = t }
            }
        }
        if (t1 <= t0) return null
        return l.copy(x1 = l.x1 + t0 * dx, y1 = l.y1 + t0 * dy, x2 = l.x1 + t1 * dx, y2 = l.y1 + t1 * dy)
    }
}
