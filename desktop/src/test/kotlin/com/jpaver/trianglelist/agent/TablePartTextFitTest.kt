package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfLine
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TablePartTextFitTest {
    private val rows = listOf(
        listOf("3", "交差点マーク", "実線 W=30cm", "2.30", "703"),
        listOf("1", "外側線", "実線 W=15cm", "41.30", "701"),
        listOf("5", "路面カラー標示", "W=30cm", "15.20", "734"),
        listOf("2", "中央線", "実線 W=15cm", "18.60", "701"),
    )

    private fun parse(ents: List<Any>) = DxfParseResult(
        lines = ents.filterIsInstance<DxfLine>(), texts = ents.filterIsInstance<DxfText>())

    @Test
    fun `列の指定 幅あり無し 右寄せ と 字高 の全組合せで 表の字は罫線から余白を保つ`() {
        val specs = listOf(
            "No.|線種|規格|数量(m)::r|単価番号::r",
            "No.:8.6|線種:31.7|規格:25.7|数量(m):17:r|単価番号:19:r",
            "No.|線種:14|規格|数量(m)::r|単価番号:12:r",          // 狭い列は折り返す
        )
        for (spec in specs) for (h in listOf(2.5, 3.0, 3.5)) for (sort in listOf(null, "単価番号", "1")) {
            val cols = TablePart.parseCols(spec)
            val b = TablePart.build(300.0, 250.0, cols, TablePart.sortRows(rows, cols, sort), h)
            val issues = TextFit.check(parse(b.entities), pad = 0.8, minHeight = 2.0).filter { it.kind == "line" }
            assertTrue(issues.isEmpty(), "spec=$spec h=$h sort=$sort: ${TextFit.summary(issues)}")
        }
    }

    @Test
    fun `幅を省いた列は中身の最長に合わせ 折り返さない`() {
        val cols = TablePart.parseCols("No.|線種|規格|数量(m)::r|単価番号::r")
        val b = TablePart.build(0.0, 0.0, cols, rows, 3.0)
        assertTrue(b.wrapped.isEmpty())
        assertEquals(TablePart.textWidth("路面カラー標示", 3.0) + 2.0, b.widths[1], 1e-9)
    }

    @Test
    fun `狭い列は折り返し 行頭に閉じ括弧や読点を置かない`() {
        val lines = TablePart.wrap("区画線（溶融式）、実線", TablePart.textWidth("区画線（溶融", 3.0), 3.0)
        assertTrue(lines.size > 1)
        assertTrue(lines.none { it.first() in "）)、。" }, lines.toString())
        assertEquals("区画線（溶融式）、実線", lines.joinToString(""))
    }

    @Test
    fun `並べ替えは数の順で 同じ値は元の順を保つ`() {
        val cols = TablePart.parseCols("No.|線種|規格|数量(m)::r|単価番号::r")
        val s = TablePart.sortRows(rows, cols, "単価番号")
        assertEquals(listOf("1", "2", "3", "5"), s.map { it[0] })
        assertEquals(listOf("1", "2", "3", "5"), TablePart.sortRows(rows, cols, "1").map { it[0] })
    }

    @Test
    fun `右寄せの列は右端から余白をとって置き 見出しは左寄せ`() {
        val cols = TablePart.parseCols("項目|数量(m):20:r")
        val b = TablePart.build(0.0, 0.0, cols, listOf(listOf("701", "129.10")), 3.0)
        val texts = b.entities.filterIsInstance<DxfText>()
        val v = texts.first { it.text == "129.10" }
        assertEquals(2, v.alignH); assertEquals(b.widths.sum() - 1.0, v.x, 1e-9)
        assertEquals(0, texts.first { it.text == "数量(m)" }.alignH)
    }

    @Test
    fun `part table で置ける`() {
        val ents = Parts.build("table", parseArgs("cols=\"項目|数量::r\" rows=\"a|1;b|2\" x=10 y=100 h=3"), "T")!!
        assertEquals(6, ents.filterIsInstance<DxfText>().size)
        assertTrue("table" in Parts.kinds)
    }

    @Test
    fun `回転 と 配置 の全組合せで 線に掛かる字は line 掛からない字は無し`() {
        for (rot in listOf(0.0, 30.0, 90.0, -45.0)) for (ah in 0..2) for (av in 0..3) {
            val t = DxfText(100.0, 100.0, "外側線 L=8.7", 3.0, rot, 7, ah, av)
            // 字の中心を通る線（必ず掛かる）
            val c = TextOverlap.box(t, 1.0, 0.0).corners
            val cx = c.sumOf { it.first } / 4; val cy = c.sumOf { it.second } / 4
            val through = DxfLine(cx - 50, cy - 1, cx + 50, cy + 1)
            val far = DxfLine(cx - 50, cy + 60, cx + 50, cy + 60)
            assertTrue(TextFit.check(DxfParseResult(lines = listOf(through), texts = listOf(t))).any { it.kind == "line" }, "rot=$rot ah=$ah av=$av")
            assertFalse(TextFit.check(DxfParseResult(lines = listOf(far), texts = listOf(t))).any { it.kind == "line" }, "rot=$rot ah=$ah av=$av")
        }
    }

    @Test
    fun `緑の字と小さい字を挙げる`() {
        val r = DxfParseResult(texts = listOf(
            DxfText(0.0, 0.0, "緑", 3.0, color = 3), DxfText(0.0, 50.0, "小", 1.5), DxfText(0.0, 100.0, "並", 3.0)))
        val kinds = TextFit.check(r).map { it.kind to it.text.text }
        assertEquals(listOf("green" to "緑", "small" to "小"), kinds)
    }
}
