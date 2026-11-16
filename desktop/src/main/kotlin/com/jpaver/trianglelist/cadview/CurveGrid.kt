package com.jpaver.trianglelist.cadview

import java.awt.Shape
import java.awt.geom.AffineTransform
import java.awt.geom.Path2D
import java.awt.geom.PathIterator
import java.awt.geom.Point2D

object CurveGrid {
    /**
     * [shape](ワールド座標)を折れ線にし、各頂点を出力座標([toDevice] 後)の [grid] 間隔の格子に丸めてワールド座標に戻す。
     * 連続して同じ格子点になった頂点は 1 つにする。全頂点が 1 点に潰れたら null(描かない)。
     * 折れ線の細かさは格子の半分の弦の高さ(格子に丸めると区別できない細かさ)。
     */
    fun gridPolyline(shape: Shape, toDevice: AffineTransform, grid: Double): Path2D.Double? {
        val inv = runCatching { toDevice.createInverse() }.getOrNull() ?: return null
        val worldPerDevice = 1.0 / Math.sqrt(Math.abs(toDevice.determinant))
        val it = shape.getPathIterator(null, grid * 0.5 * worldPerDevice)
        val c = DoubleArray(6)
        val dev = mutableListOf<MutableList<Point2D.Double>>()
        val closed = mutableListOf<Boolean>()
        val tmp = Point2D.Double()
        while (!it.isDone) {
            when (val seg = it.currentSegment(c)) {
                PathIterator.SEG_MOVETO, PathIterator.SEG_LINETO -> {
                    toDevice.transform(Point2D.Double(c[0], c[1]), tmp)
                    val q = Point2D.Double(Math.round(tmp.x / grid) * grid, Math.round(tmp.y / grid) * grid)
                    if (seg == PathIterator.SEG_MOVETO || dev.isEmpty()) { dev += mutableListOf(q); closed += false }
                    else if (dev.last().last() != q) dev.last() += q
                }
                PathIterator.SEG_CLOSE -> if (closed.isNotEmpty()) closed[closed.size - 1] = true
            }
            it.next()
        }
        val out = Path2D.Double()
        var any = false
        for ((i, pts) in dev.withIndex()) {
            if (closed[i] && pts.size > 1 && pts.first() == pts.last()) pts.removeAt(pts.size - 1)
            if (pts.size < 2) continue
            val w = pts.map { p -> Point2D.Double().also { r -> inv.transform(p, r) } }
            out.moveTo(w[0].x, w[0].y)
            for (k in 1 until w.size) out.lineTo(w[k].x, w[k].y)
            if (closed[i] && pts.size > 2) out.closePath()
            any = true
        }
        return if (any) out else null
    }
}
