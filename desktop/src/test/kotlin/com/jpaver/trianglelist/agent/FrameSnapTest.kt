package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfLine
import com.jpaver.trianglelist.dxf.DxfLwPolyline
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FrameSnapTest {
    private val k = 500.0 // 1/500
    private val sw = 841.0 * k
    private val sh = 594.0 * k
    private val m = 20.0 * k
    private val x0 = m; private val y0 = m; private val x1 = sw - m; private val y1 = sh - m

    private fun frame(repr: String): Pair<List<DxfLine>, List<DxfLwPolyline>> {
        val sheet = DxfLwPolyline(listOf(0.0 to 0.0, sw to 0.0, sw to sh, 0.0 to sh), true, 7, "FRAME")
        return when (repr) {
            "lines" -> listOf(
                DxfLine(x0, y0, x1, y0, 7, "FRAME"), DxfLine(x1, y0, x1, y1, 7, "FRAME"),
                DxfLine(x1, y1, x0, y1, 7, "FRAME"), DxfLine(x0, y1, x0, y0, 7, "FRAME"),
            ) to listOf(sheet)
            "rect4" -> emptyList<DxfLine>() to listOf(sheet, DxfLwPolyline(listOf(x0 to y0, x1 to y0, x1 to y1, x0 to y1), true, 7, "FRAME"))
            else -> emptyList<DxfLine>() to listOf(sheet, DxfLwPolyline(listOf(x0 to y0, x1 to y0, x1 to y1, x0 to y1, x0 to y1, x0 to y0), false, 7, "FRAME"))
        }
    }

    /** 辺 side の外へ outMm(紙 mm、負なら内側)出た点。辺の中ほど */
    private fun point(side: String, outMm: Double): Pair<Double, Double> {
        val d = outMm * k
        return when (side) {
            "left" -> (x0 - d) to sh / 2
            "bottom" -> sw * 0.8 to (y0 - d)
            "right" -> (x1 + d) to sh / 2
            else -> sw * 0.8 to (y1 + d)
        }
    }

    private fun edge(side: String) = when (side) { "left" -> x0; "bottom" -> y0; "right" -> x1; else -> y1 }
    private fun coord(side: String, p: Pair<Double, Double>) = if (side == "left" || side == "right") p.first else p.second

    @Test
    fun `表現 × 辺 × はみ出し量 × 図形種別 の全組合せ`() {
        val reprs = listOf("lines", "rect4", "rect6")
        val sides = listOf("left", "bottom", "right", "top")
        // はみ出し量(紙mm) -> 期待: inside=内側のまま / snap=輪郭上へ / far=動かさず outside に数える
        val amounts = listOf(-5.0 to "inside", 0.0 to "inside", 0.00003 to "snap", 0.099 to "snap", 0.2 to "far", 5.0 to "far")
        val kinds = listOf("line", "poly")
        var n = 0
        for (repr in reprs) for (side in sides) for ((amt, expect) in amounts) for (kind in kinds) {
            val (fl, fp) = frame(repr)
            val p = point(side, amt)
            val anchor = sw / 2 to sh / 2
            val src = when (kind) {
                "line" -> DxfParseResult(lines = fl + DxfLine(anchor.first, anchor.second, p.first, p.second, 7, "ROAD"), lwPolylines = fp)
                else -> DxfParseResult(lines = fl, lwPolylines = fp + DxfLwPolyline(listOf(anchor, p, anchor.first + 1000.0 to anchor.second), false, 7, "ROAD"))
            }
            val r = FrameSnap.apply(src)!!
            val got = when (kind) {
                "line" -> r.fixed.lines.last().let { it.x2 to it.y2 }
                else -> r.fixed.lwPolylines.last().vertices[1]
            }
            val label = "$repr/$side/$amt/$kind"
            when (expect) {
                "inside" -> { assertEquals(p, got, label); assertEquals(0, r.snapped, label); assertEquals(0, r.outside, label) }
                "snap" -> { assertEquals(edge(side), coord(side, got), label); assertEquals(1, r.snapped, label); assertEquals(0, r.outside, label) }
                else -> { assertEquals(p, got, label); assertEquals(0, r.snapped, label); assertEquals(1, r.outside, label) }
            }
            // 輪郭そのものは動かない
            assertEquals(fl, r.fixed.lines.dropLast(if (kind == "line") 1 else 0), label)
            assertEquals(fp, r.fixed.lwPolylines.dropLast(if (kind == "poly") 1 else 0), label)
            n++
        }
        assertEquals(3 * 4 * 6 * 2, n)
    }

    @Test
    fun `文字は動かさず 外に出ていれば数える`() {
        val (fl, fp) = frame("lines")
        for ((out, expect) in listOf(-1.0 to 0, 0.00003 to 1, 3.0 to 1)) {
            val t = DxfText(x0 - out * k, sh / 2, "a", 1250.0, 0.0, 7, 0, 0, "ROAD")
            val r = FrameSnap.apply(DxfParseResult(lines = fl, lwPolylines = fp, texts = listOf(t)))!!
            assertEquals(t, r.fixed.texts.single(), "$out")
            assertEquals(expect, r.outside, "$out")
        }
    }

    @Test
    fun `用紙枠が無ければ null`() {
        assertNull(FrameSnap.apply(DxfParseResult(lines = listOf(DxfLine(0.0, 0.0, 10.0, 10.0, 7, "ROAD")))))
    }

    @Test
    fun `実例 C0PL004Z 表題欄の縦線 19_99997mm は 20mm に戻り SFC でも輪郭の内側`() {
        val (fl, fp) = frame("rect6")
        val bad = DxfLine(360501.592294, 9999.983023, 360501.592294, 50012.609306, 7, "TITLE_BLOCK")
        val r = FrameSnap.apply(DxfParseResult(lines = fl + bad, lwPolylines = fp))!!
        assertEquals(1, r.snapped); assertEquals(0, r.outside)
        assertEquals(y0, r.fixed.lines.last().y1)
    }

    @Test
    fun `検査 E6-FRAME-OUTSIDE は 表現 × はみ出し量 で 直す前に出て 直した後は誤差分だけ消える`() {
        for (repr in listOf("lines", "rect4", "rect6")) for ((amt, afterExpected) in listOf(-1.0 to false, 0.00003 to false, 0.099 to false, 0.2 to true, 5.0 to true)) {
            val (fl, fp) = frame(repr)
            val bad = DxfLine(sw * 0.86, y0 - amt * k, sw * 0.86, y0 + 80 * k, 7, "TITLE_BLOCK")
            val src = DxfParseResult(lines = fl + bad, lwPolylines = fp)
            fun has(p: DxfParseResult) = DenshiNohinSfcChecker.checkContent(DxfToSfc.convert(p, "t", "t.sfc").sfc).any { it.ruleId == "E6-FRAME-OUTSIDE" }
            val label = "$repr/$amt"
            assertEquals(amt > 0, has(src), "before $label")
            assertEquals(afterExpected, has(FrameSnap.apply(src)!!.fixed), "after $label")
        }
    }

    @Test
    fun `輪郭の外に丸ごと出た円 円弧は消え 掛かっているものは残る`() {
        val (fl, fp) = frame("lines")
        for ((cx, expectRemoved) in listOf(5.0 * k to 1, 20.0 * k to 0, 400.0 * k to 0)) {
            val src = DxfParseResult(lines = fl, lwPolylines = fp,
                circles = listOf(com.jpaver.trianglelist.dxf.DxfCircle(cx, sh / 2, 1.0 * k, 7, "ROAD")),
                arcs = listOf(com.jpaver.trianglelist.dxf.DxfArc(cx, sh / 3, 1.0 * k, 10.0, 80.0, 7, "ROAD")))
            val r = FrameSnap.apply(src)!!
            assertEquals(expectRemoved * 2, r.removed, "cx=$cx")
            assertEquals(1 - expectRemoved, r.fixed.circles.size, "cx=$cx")
        }
    }

    /** clipLines: 丸ごと外の線は消え、掛かっている線は輪郭で切れ、中の線と輪郭は動かない。辺 × 表現 の全組合せ */
    @Test
    fun `線を輪郭で切る 辺 × 表現 × 位置`() {
        var n = 0
        for (repr in listOf("lines", "rect4", "rect6")) for (side in listOf("left", "bottom", "right", "top")) for (pos in listOf("whole", "cross", "inside")) {
            val (fl, fp) = frame(repr)
            val mid = sw / 2 to sh / 2
            val far = point(side, 10.0); val near = point(side, 3.0); val inn = point(side, -10.0)
            val line = when (pos) {
                "whole" -> DxfLine(far.first, far.second, near.first, near.second, 7, "ROAD")
                "cross" -> DxfLine(mid.first, mid.second, far.first, far.second, 7, "ROAD")
                else -> DxfLine(mid.first, mid.second, inn.first, inn.second, 7, "ROAD")
            }
            val src = DxfParseResult(lines = fl + line, lwPolylines = fp)
            val label = "$repr/$side/$pos"
            val off = FrameSnap.apply(src)!!
            assertEquals(src.lines, off.fixed.lines, "既定では切らない $label")
            val r = FrameSnap.apply(src, clipLines = true)!!
            assertEquals(fl, r.fixed.lines.take(fl.size), label)
            when (pos) {
                "whole" -> { assertEquals(fl.size, r.fixed.lines.size, label); assertEquals(1, r.removed, label); assertEquals(0, r.outside, label) }
                "cross" -> {
                    assertEquals(1, r.clipped, label); assertEquals(0, r.outside, label)
                    val c = r.fixed.lines.last()
                    assertEquals(edge(side), coord(side, c.x2 to c.y2), 1e-6, label)
                    assertEquals(mid, c.x1 to c.y1, label)
                }
                else -> { assertEquals(line, r.fixed.lines.last(), label); assertEquals(0, r.clipped + r.removed, label) }
            }
            n++
        }
        assertEquals(36, n)
    }

    @Test
    fun `線を輪郭で切ると 検査の E6-FRAME-OUTSIDE が消える`() {
        val (fl, fp) = frame("rect6")
        val src = DxfParseResult(lines = fl + DxfLine(0.0, 35000.0, 2000.0, 35000.0, 7, "ROAD") + DxfLine(5000.0, 30000.0, 30000.0, 30000.0, 7, "ROAD"), lwPolylines = fp)
        fun has(p: DxfParseResult) = DenshiNohinSfcChecker.checkContent(DxfToSfc.convert(p, "t", "t.sfc").sfc).any { it.ruleId == "E6-FRAME-OUTSIDE" }
        assertEquals(true, has(FrameSnap.apply(src)!!.fixed))
        assertEquals(false, has(FrameSnap.apply(src, clipLines = true)!!.fixed))
    }
}
