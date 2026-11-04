package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import java.nio.charset.Charset
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * 紙の上で重なっている文字の組を探す。印刷して読めない所を、人が直す前に一覧にするため。
 *
 * 文字の枠: 幅 = SJIS バイト数 × 文字高 × 0.5 × 字送り(advance、CADWe'll は 1.0607)、高さ = 文字高。
 * 配置(左/中/右 × 基準/下/中/上)と回転を入れて、向きのある矩形同士を分離軸で判定する。
 * 枠の縁が触れているだけのものは数えない([shrink] だけ内側に縮めて判定)。
 */
object TextOverlap {

    data class Box(val text: DxfText, val corners: List<Pair<Double, Double>>)
    data class Pair2(val a: DxfText, val b: DxfText)

    private val MS932: Charset = Charset.forName("MS932")

    /** [pad]: 縁を外へ広げる量(モデル単位)。余白込みの判定用 */
    fun box(t: DxfText, advance: Double, shrink: Double = 0.05, pad: Double = 0.0): Box {
        val w = t.text.toByteArray(MS932).size * t.height * 0.5 * advance
        val h = t.height
        val fx = when (t.alignH) { 1 -> 0.5; 2 -> 1.0; else -> 0.0 }
        val fy = when (t.alignV) { 2 -> 0.5; 3 -> 1.0; else -> 0.0 }
        val dw = w * shrink - pad; val dh = h * shrink - pad
        val x0 = -w * fx + dw; val x1 = w * (1 - fx) - dw
        val y0 = -h * fy + dh; val y1 = h * (1 - fy) - dh
        val a = Math.toRadians(t.rotation); val c = cos(a); val s = sin(a)
        val corners = listOf(x0 to y0, x1 to y0, x1 to y1, x0 to y1).map { (x, y) -> (t.x + x * c - y * s) to (t.y + x * s + y * c) }
        return Box(t, corners)
    }

    /** 向きのある矩形 2 つが重なるか(分離軸) */
    fun overlaps(a: List<Pair<Double, Double>>, b: List<Pair<Double, Double>>): Boolean {
        for (poly in listOf(a, b)) for (i in poly.indices) {
            val (x1, y1) = poly[i]; val (x2, y2) = poly[(i + 1) % poly.size]
            val nx = y1 - y2; val ny = x2 - x1
            if (abs(nx) + abs(ny) == 0.0) continue
            val pa = a.map { it.first * nx + it.second * ny }; val pb = b.map { it.first * nx + it.second * ny }
            if (pa.max() <= pb.min() || pb.max() <= pa.min()) return false
        }
        return true
    }

    fun find(src: DxfParseResult, advance: Double = src.monospaceAdvance?.let { it } ?: 1.0): List<Pair2> {
        val boxes = src.texts.filter { it.text.isNotBlank() && it.height > 0 }.map { box(it, advance) }
        val out = mutableListOf<Pair2>()
        // 外接矩形で絞ってから判定
        val bb = boxes.map { b -> doubleArrayOf(b.corners.minOf { it.first }, b.corners.minOf { it.second }, b.corners.maxOf { it.first }, b.corners.maxOf { it.second }) }
        val order = boxes.indices.sortedBy { bb[it][0] }
        for ((k, i) in order.withIndex()) {
            for (m in k + 1 until order.size) {
                val j = order[m]
                if (bb[j][0] >= bb[i][2]) break
                if (bb[j][1] >= bb[i][3] || bb[i][1] >= bb[j][3]) continue
                if (overlaps(boxes[i].corners, boxes[j].corners)) out += Pair2(boxes[i].text, boxes[j].text)
            }
        }
        return out
    }
}
