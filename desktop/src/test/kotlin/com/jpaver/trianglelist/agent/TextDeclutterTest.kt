package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfCircle
import com.jpaver.trianglelist.dxf.DxfLine
import com.jpaver.trianglelist.dxf.DxfLwPolyline
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TextDeclutterTest {
    private val k = 500.0
    private val sheet = DxfLwPolyline(listOf(0.0 to 0.0, 841 * k to 0.0, 841 * k to 594 * k, 0.0 to 594 * k), true, 7, "0")

    /** 紙 (x,y) mm に 文字高 2.5mm の文字 */
    private fun text(x: Double, y: Double, s: String, rot: Double, h: Int = 0, v: Int = 0) = DxfText(x * k, y * k, s, 2.5 * k, rot, 7, h, v, "ROAD")

    @Test
    fun `回転 × 配置 × 線の向き の全組合せで 線に掛かる文字はずれて掛からなくなり 掛からない文字は動かない`() {
        var n = 0
        for (rot in listOf(0.0, 90.0, 279.69, 9.69)) for (h in 0..2) for (v in listOf(0, 2, 3)) for (lineDir in listOf("along", "across")) {
            val t = text(400.0, 300.0, "No.22+5.9", rot, h, v)
            val box = TextOverlap.box(t, 1.0, 0.0).corners
            val cx = box.sumOf { it.first } / 4; val cy = box.sumOf { it.second } / 4
            val a = Math.toRadians(rot + if (lineDir == "along") 0.0 else 90.0)
            val L = 30 * k
            val line = DxfLine(cx - L * Math.cos(a), cy - L * Math.sin(a), cx + L * Math.cos(a), cy + L * Math.sin(a), 7, "ROAD")
            val far = text(100.0, 100.0, "free", rot, h, v)
            val r = TextDeclutter.apply(DxfParseResult(lines = listOf(line), lwPolylines = listOf(sheet), texts = listOf(t, far)), maxMm = 6.0)
            val label = "rot=$rot h=$h v=$v $lineDir"
            assertEquals(listOf("No.22+5.9"), r.moved.map { it.before.text }, label)
            assertEquals(far, r.fixed.texts[1], label)
            val moved = r.fixed.texts[0]
            assertTrue(!TextOverlap.overlaps(TextOverlap.box(moved, 1.0, 0.08).corners, listOf(line.x1 to line.y1, line.x2 to line.y2)), label)
            assertEquals(Triple(t.text, t.height, t.rotation), Triple(moved.text, moved.height, moved.rotation), label)
            n++
        }
        assertEquals(4 * 3 * 3 * 2, n)
    }

    @Test
    fun `丸の中の文字はハッチが横切っても動かない`() {
        val c = DxfCircle(300 * k, 300 * k, 3.0 * k, 5, "ROAD")
        val t = DxfText(300 * k, 300 * k, "26", 2.5 * k, 0.0, 5, 1, 2, "ROAD")
        val hatch = DxfLine(295 * k, 295 * k, 305 * k, 305 * k, 1, "HATCH")
        val r = TextDeclutter.apply(DxfParseResult(lines = listOf(hatch), circles = listOf(c), lwPolylines = listOf(sheet), texts = listOf(t)))
        assertEquals(emptyList(), r.moved); assertEquals(emptyList(), r.unresolved)
    }

    @Test
    fun `周りが線で埋まって空きが無ければ動かさず unresolved に返す`() {
        val t = text(400.0, 300.0, "No.34+11.06", 0.0)
        val grid = (0..40).map { i -> DxfLine((390 + i * 0.5) * k, 290 * k, (390 + i * 0.5) * k, 310 * k, 7, "ROAD") }
        val r = TextDeclutter.apply(DxfParseResult(lines = grid, lwPolylines = listOf(sheet), texts = listOf(t)), maxMm = 2.0)
        assertEquals(listOf(t), r.unresolved); assertEquals(t, r.fixed.texts.single())
    }

    @Test
    fun `文字同士の重なりは 向きのある枠で判定する`() {
        val a = text(100.0, 100.0, "9.20", 279.69)
        assertEquals(1, TextOverlap.find(DxfParseResult(texts = listOf(a, text(101.0, 99.5, "9.22", 279.69)))).size)
        assertEquals(0, TextOverlap.find(DxfParseResult(texts = listOf(a, text(130.0, 100.0, "9.22", 279.69)))).size)
    }
}
