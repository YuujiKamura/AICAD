package com.jpaver.trianglelist.agent

import kotlin.math.abs

/**
 * 図面の輪郭(外枠)の探索と基準値。国土交通省 CAD製図基準 令和7年12月 1-4-3「輪郭（外枠）と余白」表1-2。
 *
 * 輪郭は「紙の端より内側にある、紙の7割以上の長さの軸平行な線(または矩形)」の外接矩形。
 * 紙の端そのものにある線・矩形は輪郭ではなく用紙の縁として別に返す。
 * 座標は全て用紙座標(mm)。検査(SFC を読む側)と変換(書く側)で同じ判定を使う。
 */
object SheetFrame {

    /** 表1-2 の A0〜A3。用紙コード(SXF: 0=A0 1=A1 2=A2 3=A3)で引く。 */
    data class Spec(val code: Int, val name: String, val lineWidthMm: String, val lineWidthIdx: Int, val marginMm: Double)

    val SPECS: Map<Int, Spec> = listOf(
        Spec(0, "A0", "2.0", 9, 28.0),
        Spec(1, "A1", "1.4", 8, 20.0),
        Spec(2, "A2", "1.0", 7, 14.0),
        Spec(3, "A3", "0.7", 6, 10.0),
    ).associateBy { it.code }

    const val SRC = "${DenshiNohinRules.STANDARD} 1-4-3 表1-2"

    /** 軸平行な線分、または矩形(isRect)。[key] は呼び出し側が図形を引き戻すための番号。 */
    data class Seg(val key: Int, val x0: Double, val y0: Double, val x1: Double, val y1: Double, val isRect: Boolean = false)

    data class Found(
        val left: Double, val bottom: Double, val right: Double, val top: Double,
        /** 輪郭を構成する図形の key */
        val members: List<Int>,
        /** 紙の端そのものにある図形の key（輪郭ではない） */
        val paperEdge: List<Int>,
    ) {
        fun margins(w: Double, h: Double) = listOf(left, bottom, w - right, h - top)
    }

    private const val LONG = 0.7
    private const val EDGE_TOL = 1.0
    private const val EPS = 1e-6

    fun find(segs: List<Seg>, w: Double, h: Double): Found? {
        val members = mutableListOf<Seg>()
        val edge = mutableListOf<Int>()
        for (s in segs) {
            // 紙の外にある図形(縮尺・配置の違う部分図の長い線など)は輪郭の候補にしない
            if (s.x0 < -EDGE_TOL || s.y0 < -EDGE_TOL || s.x1 > w + EDGE_TOL || s.y1 > h + EDGE_TOL) continue
            val sw = s.x1 - s.x0; val sh = s.y1 - s.y0
            if (s.isRect) {
                if (sw < LONG * w || sh < LONG * h) continue
                val onEdge = abs(s.x0) < EDGE_TOL && abs(s.y0) < EDGE_TOL && abs(w - s.x1) < EDGE_TOL && abs(h - s.y1) < EDGE_TOL
                if (onEdge) edge += s.key else members += s
            } else if (sh < EPS && sw >= LONG * w) { // 水平
                if (abs(s.y0) < EDGE_TOL || abs(h - s.y0) < EDGE_TOL) edge += s.key else members += s
            } else if (sw < EPS && sh >= LONG * h) { // 垂直
                if (abs(s.x0) < EDGE_TOL || abs(w - s.x0) < EDGE_TOL) edge += s.key else members += s
            }
        }
        if (members.isEmpty()) return null
        val left = members.minOf { it.x0 }; val right = members.maxOf { it.x1 }
        val bottom = members.minOf { it.y0 }; val top = members.maxOf { it.y1 }
        // 4辺が揃っていること（矩形1つ、または 水平2本以上+垂直2本以上の外側）
        val hasRect = members.any { it.isRect }
        val hLow = members.any { !it.isRect && abs(it.y0 - bottom) < EPS }
        val hHigh = members.any { !it.isRect && abs(it.y0 - top) < EPS }
        val vLow = members.any { !it.isRect && abs(it.x0 - left) < EPS }
        val vHigh = members.any { !it.isRect && abs(it.x0 - right) < EPS }
        if (!hasRect && !(hLow && hHigh && vLow && vHigh)) return null
        // 輪郭の外周に載る図形だけを輪郭の構成とする（内側の長い線は輪郭ではない）
        val outer = members.filter { m ->
            if (m.isRect) abs(m.x0 - left) < EPS && abs(m.y0 - bottom) < EPS && abs(m.x1 - right) < EPS && abs(m.y1 - top) < EPS
            else if (m.y1 - m.y0 < EPS) abs(m.y0 - bottom) < EPS || abs(m.y0 - top) < EPS
            else abs(m.x0 - left) < EPS || abs(m.x0 - right) < EPS
        }
        return Found(left, bottom, right, top, outer.map { it.key }, edge)
    }
}
