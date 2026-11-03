package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfArc
import com.jpaver.trianglelist.dxf.DxfCircle
import com.jpaver.trianglelist.dxf.DxfHatch
import com.jpaver.trianglelist.dxf.DxfLine
import com.jpaver.trianglelist.dxf.DxfLwPolyline
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 輪郭(内枠)の余白を基準値まで広げる。国交省 CAD製図基準 令和7年12月 1-4-3 表1-2（A1 は 20mm 以上）。
 *
 * 表題欄は内枠の右下に接しているので、内枠を内側へ動かした分だけ表題欄(とその中の図形)も動かす。
 * 図の本体は動かさない。動かした結果、本体が新しい内枠にはみ出す・表題欄と重なる場合は件数を返す(直しは強行する)。
 * 余白が既に基準以上、または用紙枠/輪郭が見つからない場合は null（何も直さない）。
 */
object FrameMarginFix {

    data class Result(
        val fixed: DxfParseResult,
        /** 動かした図形(表題欄と中身)の件数 */
        val moved: Int,
        val oldMarginMm: Double,
        val newMarginMm: Double,
        /** 動かさなかった本体の図形のうち、新しい内枠の外に出るもの */
        val bodyOutside: Int,
        /** 動かさなかった本体の図形のうち、動かした表題欄と外接矩形が重なるもの */
        val overlap: Int,
    )

    private const val SHEET_W = 841.0
    private const val SHEET_H = 594.0
    private const val TITLE_PAD = 0.02

    private class Box(val x0: Double, val y0: Double, val x1: Double, val y1: Double) {
        fun inside(o: Box) = x0 >= o.x0 && y0 >= o.y0 && x1 <= o.x1 && y1 <= o.y1
        fun overlaps(o: Box) = x0 < o.x1 && x1 > o.x0 && y0 < o.y1 && y1 > o.y0
        fun union(o: Box) = Box(min(x0, o.x0), min(y0, o.y0), max(x1, o.x1), max(y1, o.y1))
    }

    private fun box(l: DxfLine) = Box(min(l.x1, l.x2), min(l.y1, l.y2), max(l.x1, l.x2), max(l.y1, l.y2))
    private fun box(c: DxfCircle) = Box(c.centerX - c.radius, c.centerY - c.radius, c.centerX + c.radius, c.centerY + c.radius)
    private fun box(a: DxfArc) = Box(a.centerX - a.radius, a.centerY - a.radius, a.centerX + a.radius, a.centerY + a.radius)
    private fun box(v: List<Pair<Double, Double>>) = Box(v.minOf { it.first }, v.minOf { it.second }, v.maxOf { it.first }, v.maxOf { it.second })
    private fun box(t: DxfText) = Box(t.x, t.y, t.x, t.y)

    private fun isTitleLayer(layer: String) = DenshiLayerMap.standardLayer(layer) == "C-TTL"

    fun apply(src: DxfParseResult, targetMarginMm: Double = SheetFrame.SPECS.getValue(1).marginMm): Result? {
        val sheet = DxfToSfc.findSheetRect(src) ?: return null
        val sx = SHEET_W / (sheet[2] - sheet[0]) // 紙mm / モデル
        fun px(x: Double) = (x - sheet[0]) * sx
        fun py(y: Double) = (y - sheet[1]) * sx

        // 紙座標の軸平行線分・矩形から輪郭を探す
        val nL = src.lines.size
        val segs = mutableListOf<SheetFrame.Seg>()
        src.lines.forEachIndexed { i, l ->
            segs += SheetFrame.Seg(i, px(min(l.x1, l.x2)), py(min(l.y1, l.y2)), px(max(l.x1, l.x2)), py(max(l.y1, l.y2)))
        }
        src.lwPolylines.forEachIndexed { j, p ->
            if (p.vertices.size in 4..6 && isRect(p.vertices)) {
                val b = box(p.vertices)
                segs += SheetFrame.Seg(nL + j, px(b.x0), py(b.y0), px(b.x1), py(b.y1), isRect = true)
            }
        }
        val frame = SheetFrame.find(segs, SHEET_W, SHEET_H) ?: return null
        val margins = frame.margins(SHEET_W, SHEET_H)
        if (margins.all { it >= targetMarginMm - 1e-6 }) return null

        val m = targetMarginMm / sx // 新しい余白(モデル)
        val nx0 = sheet[0] + m; val ny0 = sheet[1] + m; val nx1 = sheet[2] - m; val ny1 = sheet[3] - m
        val frameX0 = sheet[0] + frame.left / sx; val frameY0 = sheet[1] + frame.bottom / sx
        val frameX1 = sheet[0] + frame.right / sx; val frameY1 = sheet[1] + frame.top / sx
        val dxMove = -(targetMarginMm - margins[2]) / sx // 右の余白が増えた分だけ左へ
        val dyMove = (targetMarginMm - margins[1]) / sx  // 下の余白が増えた分だけ上へ

        val memberLine = frame.members.filter { it < nL }.toSet()
        val memberPoly = frame.members.filter { it >= nL }.map { it - nL }.toSet()
        val edgeLine = frame.paperEdge.filter { it < nL }.toSet() // 紙の端そのものの線(輪郭ではない)

        // 表題欄: 表題欄レイヤの図形の外接矩形(+2%)に収まる図形。輪郭の構成図形は含めない
        var tb: Box? = null
        fun grow(b: Box) { tb = tb?.union(b) ?: b }
        src.lines.forEachIndexed { i, l -> if (i !in memberLine && isTitleLayer(l.layer)) grow(box(l)) }
        src.lwPolylines.forEachIndexed { j, p -> if (j !in memberPoly && isTitleLayer(p.layer)) grow(box(p.vertices)) }
        src.texts.forEach { if (isTitleLayer(it.layer)) grow(box(it)) }
        val region = tb?.let {
            val pad = TITLE_PAD * (sheet[2] - sheet[0])
            Box(it.x0 - pad, it.y0 - pad, it.x1 + pad, it.y1 + pad)
        }
        fun isTitle(layer: String, b: Box) = region != null && (isTitleLayer(layer) || b.inside(region))

        var moved = 0
        val movedBoxes = mutableListOf<Box>()
        val bodyBoxes = mutableListOf<Box>()
        fun shift(b: Box) = Box(b.x0 + dxMove, b.y0 + dyMove, b.x1 + dxMove, b.y1 + dyMove)

        val lines = src.lines.mapIndexed { i, l ->
            when {
                i in edgeLine -> l
                i in memberLine -> newFrameLine(l, frameX0, frameY0, frameX1, frameY1, nx0, ny0, nx1, ny1)
                isTitle(l.layer, box(l)) -> { moved++; movedBoxes += shift(box(l)); l.copy(x1 = l.x1 + dxMove, y1 = l.y1 + dyMove, x2 = l.x2 + dxMove, y2 = l.y2 + dyMove) }
                else -> { bodyBoxes += box(l); l }
            }
        }
        val polys = src.lwPolylines.mapIndexed { j, p ->
            when {
                j in memberPoly -> p.copy(vertices = p.vertices.map { (x, y) ->
                    (if (abs(x - frameX0) < abs(x - frameX1)) nx0 else nx1) to (if (abs(y - frameY0) < abs(y - frameY1)) ny0 else ny1)
                })
                p.vertices.isNotEmpty() && isTitle(p.layer, box(p.vertices)) ->
                    { moved++; movedBoxes += shift(box(p.vertices)); p.copy(vertices = p.vertices.map { (x, y) -> (x + dxMove) to (y + dyMove) }) }
                else -> { if (p.vertices.isNotEmpty() && !(j == sheetIndex(src, sheet))) bodyBoxes += box(p.vertices); p }
            }
        }
        val texts = src.texts.map { t ->
            if (isTitle(t.layer, box(t))) { moved++; movedBoxes += shift(box(t)); t.copy(x = t.x + dxMove, y = t.y + dyMove) } else { bodyBoxes += box(t); t }
        }
        val circles = src.circles.map { c ->
            if (isTitle(c.layer, box(c))) { moved++; movedBoxes += shift(box(c)); c.copy(centerX = c.centerX + dxMove, centerY = c.centerY + dyMove) } else { bodyBoxes += box(c); c }
        }
        val arcs = src.arcs.map { a ->
            if (isTitle(a.layer, box(a))) { moved++; movedBoxes += shift(box(a)); a.copy(centerX = a.centerX + dxMove, centerY = a.centerY + dyMove) } else { bodyBoxes += box(a); a }
        }
        val hatches = src.hatches.map { h ->
            if (h.vertices.isNotEmpty() && isTitle(h.layer, box(h.vertices))) { moved++; movedBoxes += shift(box(h.vertices)); h.copy(vertices = h.vertices.map { (x, y) -> (x + dxMove) to (y + dyMove) }) } else { if (h.vertices.isNotEmpty()) bodyBoxes += box(h.vertices); h }
        }

        val newFrame = Box(nx0 - 1.0, ny0 - 1.0, nx1 + 1.0, ny1 + 1.0)
        val outside = bodyBoxes.count { !it.inside(newFrame) }
        val tbMoved = movedBoxes.reduceOrNull { a, b -> a.union(b) }
        val overlap = if (tbMoved == null) 0 else bodyBoxes.count { it.overlaps(tbMoved) }
        val oldMin = margins.min()
        return Result(
            src.copy(lines = lines, lwPolylines = polys, texts = texts, circles = circles, arcs = arcs, hatches = hatches),
            moved, oldMin, targetMarginMm, outside, overlap,
        )
    }

    private fun isRect(v: List<Pair<Double, Double>>): Boolean {
        val b = box(v)
        val eps = max(b.x1 - b.x0, b.y1 - b.y0) * 1e-9
        return v.all { (x, y) -> (abs(x - b.x0) < eps || abs(x - b.x1) < eps) && (abs(y - b.y0) < eps || abs(y - b.y1) < eps) }
    }

    /** 用紙端の矩形(輪郭ではない)が lwPolylines の何番目か。本体の数え上げから除く */
    private fun sheetIndex(src: DxfParseResult, sheet: DoubleArray): Int =
        src.lwPolylines.indexOfFirst { p ->
            p.vertices.size in 4..6 && isRect(p.vertices) &&
                box(p.vertices).let { abs(it.x0 - sheet[0]) < 1e-6 && abs(it.y0 - sheet[1]) < 1e-6 && abs(it.x1 - sheet[2]) < 1e-6 && abs(it.y1 - sheet[3]) < 1e-6 }
        }

    /** 輪郭を構成する線を、新しい内枠の対応する辺へ写す（水平なら y と x 範囲、垂直なら x と y 範囲） */
    private fun newFrameLine(l: DxfLine, fx0: Double, fy0: Double, fx1: Double, fy1: Double, nx0: Double, ny0: Double, nx1: Double, ny1: Double): DxfLine {
        val horizontal = abs(l.y1 - l.y2) < 1e-9
        return if (horizontal) {
            val y = if (abs(l.y1 - fy0) < abs(l.y1 - fy1)) ny0 else ny1
            val forward = l.x1 <= l.x2
            l.copy(x1 = if (forward) nx0 else nx1, y1 = y, x2 = if (forward) nx1 else nx0, y2 = y)
        } else {
            val x = if (abs(l.x1 - fx0) < abs(l.x1 - fx1)) nx0 else nx1
            val forward = l.y1 <= l.y2
            l.copy(x1 = x, y1 = if (forward) ny0 else ny1, x2 = x, y2 = if (forward) ny1 else ny0)
        }
    }
}
