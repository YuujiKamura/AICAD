package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfLine
import com.jpaver.trianglelist.dxf.DxfLwPolyline
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FrameMarginFixTest {
    private val k = 500.0 // 1/500
    private val sw = 841.0 * k
    private val sh = 594.0 * k

    /** 用紙端 + 内枠(余白 oldMm) + 内枠の右下に接する表題欄(90x70mm) + 本体(内枠から bodyInsetMm 内側) */
    private fun source(oldMm: Double, repr: String, bodyInsetMm: Double = 60.0): DxfParseResult {
        val m = oldMm * k
        val x0 = m; val y0 = m; val x1 = sw - m; val y1 = sh - m
        val sheet = DxfLwPolyline(listOf(0.0 to 0.0, sw to 0.0, sw to sh, 0.0 to sh), true, 7, "FRAME")
        val frameLines = listOf(
            DxfLine(x0, y0, x1, y0, 7, "FRAME"), DxfLine(x1, y0, x1, y1, 7, "FRAME"),
            DxfLine(x1, y1, x0, y1, 7, "FRAME"), DxfLine(x0, y1, x0, y0, 7, "FRAME"),
        )
        val framePoly = when (repr) {
            "rect4" -> listOf(DxfLwPolyline(listOf(x0 to y0, x1 to y0, x1 to y1, x0 to y1), true, 7, "FRAME"))
            "rect6" -> listOf(DxfLwPolyline(listOf(x0 to y0, x1 to y0, x1 to y1, x0 to y1, x0 to y1, x0 to y0), false, 7, "FRAME"))
            else -> emptyList()
        }
        val tbw = 90.0 * k; val tbh = 70.0 * k
        val tb = listOf(
            DxfLine(x1 - tbw, y0, x1, y0, 7, "TITLE_BLOCK"), DxfLine(x1 - tbw, y0 + tbh, x1, y0 + tbh, 7, "TITLE_BLOCK"),
            DxfLine(x1 - tbw, y0, x1 - tbw, y0 + tbh, 7, "TITLE_BLOCK"),
        )
        val b = bodyInsetMm * k
        val body = DxfLine(b, b + 100 * k, sw / 2, sh - b, 7, "ROAD")
        return DxfParseResult(
            lines = (if (repr == "lines") frameLines else emptyList()) + tb + body,
            lwPolylines = listOf(sheet) + framePoly,
            texts = listOf(DxfText(x1 - tbw / 2, y0 + tbh / 2, "表題", 2000.0, 0.0, 7, 1, 2, "TITLE_BLOCK")),
        )
    }

    /** 直した結果の輪郭の余白(左,下,右,上 mm)。SheetFrame と同じ判定で読む */
    private fun marginsOf(r: DxfParseResult): List<Double> {
        val sheet = DxfToSfc.findSheetRect(r)!!
        val sx = 841.0 / (sheet[2] - sheet[0])
        val segs = mutableListOf<SheetFrame.Seg>()
        r.lines.forEachIndexed { i, l -> segs += SheetFrame.Seg(i, (minOf(l.x1, l.x2) - sheet[0]) * sx, (minOf(l.y1, l.y2) - sheet[1]) * sx, (maxOf(l.x1, l.x2) - sheet[0]) * sx, (maxOf(l.y1, l.y2) - sheet[1]) * sx) }
        r.lwPolylines.forEachIndexed { j, p ->
            val xs = p.vertices.map { (it.first - sheet[0]) * sx }; val ys = p.vertices.map { (it.second - sheet[1]) * sx }
            segs += SheetFrame.Seg(10_000 + j, xs.min(), ys.min(), xs.max(), ys.max(), isRect = p.vertices.size in 4..6)
        }
        return SheetFrame.find(segs, 841.0, 594.0)!!.margins(841.0, 594.0)
    }

    @Test
    fun `旧余白 × 表現 × 目標余白 の全組合せで内枠と表題欄が動き 本体は動かない`() {
        for (old in listOf(5.0, 10.0, 15.0)) for (repr in listOf("lines", "rect4", "rect6")) for (target in listOf(20.0, 22.0, 30.0)) {
            val src = source(old, repr)
            val tag = "old=$old repr=$repr target=$target"
            val r = assertNotNull(FrameMarginFix.apply(src, target), tag)
            marginsOf(r.fixed).forEach { assertEquals(target, it, 1e-6, "$tag margins=${marginsOf(r.fixed)}") }
            assertEquals(old, r.oldMarginMm, 1e-6, tag)
            // 本体は動かない
            assertEquals(src.lines.last(), r.fixed.lines.last(), tag)
            // 表題欄は新しい内枠の右下に接したまま(右端 = 内枠右、下端 = 内枠下)
            val tbLines = r.fixed.lines.filter { it.layer == "TITLE_BLOCK" }
            assertEquals(sw - target * k, tbLines.maxOf { maxOf(it.x1, it.x2) }, 1e-6, tag)
            assertEquals(target * k, tbLines.minOf { minOf(it.y1, it.y2) }, 1e-6, tag)
            // 表題欄の文字も同じ量だけ動く
            val d = (target - old) * k
            assertEquals(src.texts[0].x - d, r.fixed.texts[0].x, 1e-6, tag)
            assertEquals(src.texts[0].y + d, r.fixed.texts[0].y, 1e-6, tag)
            assertEquals(0, r.bodyOutside, tag)
            assertEquals(0, r.overlap, tag)
            assertEquals(4, r.moved, "$tag (表題欄の線3 + 文字1)")
        }
    }

    @Test
    fun `余白が既に基準以上なら何もしない`() {
        for (old in listOf(20.0, 25.0, 40.0)) for (repr in listOf("lines", "rect4", "rect6")) {
            assertNull(FrameMarginFix.apply(source(old, repr), 20.0), "old=$old repr=$repr")
        }
    }

    @Test
    fun `用紙枠も輪郭も無い図面は何もしない`() {
        assertNull(FrameMarginFix.apply(DxfParseResult(lines = listOf(DxfLine(0.0, 0.0, 10.0, 10.0, 7, "ROAD")))))
    }

    @Test
    fun `本体が新しい内枠にはみ出す時は件数で知らせる`() {
        val r = assertNotNull(FrameMarginFix.apply(source(10.0, "lines", bodyInsetMm = 14.0), 20.0))
        assertTrue(r.bodyOutside > 0, "outside=${r.bodyOutside}")
    }

    @Test
    fun `変換に通すと余白の警告が消える`() {
        for (repr in listOf("lines", "rect4", "rect6")) {
            val src = source(10.0, repr)
            val before = DenshiNohinSfcChecker.checkContent(DxfToSfc.convert(src, "t", "t.sfc").sfc).map { it.ruleId }
            assertTrue("E6-FRAME-MARGIN" in before, "repr=$repr before=$before")
            val fixed = FrameMarginFix.apply(src)!!.fixed
            val after = DenshiNohinSfcChecker.checkContent(DxfToSfc.convert(fixed, "t", "t.sfc").sfc).map { it.ruleId }
            assertTrue("E6-FRAME-MARGIN" !in after, "repr=$repr after=$after")
        }
    }
}
