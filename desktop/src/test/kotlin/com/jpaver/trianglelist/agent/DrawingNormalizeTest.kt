package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfLine
import com.jpaver.trianglelist.dxf.DxfLwPolyline
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import kotlin.test.Test
import kotlin.test.assertEquals

class DrawingNormalizeTest {

    private fun sheet(k: Double) = DxfLwPolyline(listOf(0.0 to 0.0, 841.0 * k to 0.0, 841.0 * k to 594.0 * k, 0.0 to 594.0 * k), true, 7, "0")

    /** A納図が C0PL004Z で行った切り捨て(元 紙mm -> 修正後)。差分から取った実測値 */
    private val observed = listOf(
        1.957 to 1.8, 2.266 to 1.8, 2.369 to 1.8, 2.472 to 1.8, 2.575 to 2.5, 2.781 to 2.5, 2.884 to 2.5,
        3.090 to 2.5, 3.399 to 2.5, 4.171 to 3.5, 5.150 to 5.0, 7.210 to 7.0,
    )

    @Test
    fun `文字高 実測の切り捨て × 縮尺 で A納図と同じ値になる`() {
        for (k in listOf(100.0, 500.0, 1000.0)) for ((paper, want) in observed + listOf(1.8 to 1.8, 1.0 to 1.8, 25.0 to 20.0, 10.5 to 10.0)) {
            val t = DxfText(1000.0, 1000.0, "a", paper * k, 0.0, 7, 0, 0, "ROAD")
            val r = DrawingNormalize.apply(DxfParseResult(lwPolylines = listOf(sheet(k)), texts = listOf(t)))
            assertEquals(want, r.fixed.texts.single().height / k, 1e-9, "1/$k $paper")
            assertEquals(if (paper == want) 0 else 1, r.textHeights, "1/$k $paper")
        }
    }

    @Test
    fun `用紙枠が無ければ文字高は直さない`() {
        val t = DxfText(0.0, 0.0, "a", 1699.5, 0.0, 7, 0, 0, "ROAD")
        val r = DrawingNormalize.apply(DxfParseResult(texts = listOf(t)))
        assertEquals(t, r.fixed.texts.single()); assertEquals(0, r.textHeights)
    }

    @Test
    fun `重複線 向き × レイヤ × 誤差 の全組合せ`() {
        for (reversed in listOf(false, true)) for (sameLayer in listOf(true, false)) for (jitter in listOf(0.0, 1e-12, 1.0)) {
            val a = DxfLine(100.0, 200.0, 300.0, 400.0, 7, "ROAD")
            val b0 = if (reversed) DxfLine(300.0 + jitter, 400.0, 100.0, 200.0, 7, "ROAD") else DxfLine(100.0 + jitter, 200.0, 300.0, 400.0, 7, "ROAD")
            // 比べるのは納品レイヤ。元レイヤ名が違っても同じ納品レイヤ(C-BGD)なら重複、赤(C-STR)なら別
            val b = if (sameLayer) b0.copy(layer = "OTHER") else b0.copy(color = 1)
            val r = DrawingNormalize.apply(DxfParseResult(lwPolylines = listOf(sheet(500.0)), lines = listOf(a, b)))
            val dup = sameLayer && jitter < 1e-6
            val label = "rev=$reversed same=$sameLayer jit=$jitter"
            assertEquals(if (dup) 1 else 0, r.duplicateLines, label)
            assertEquals(if (dup) listOf(a) else listOf(a, b), r.fixed.lines, label)
        }
    }

    @Test
    fun `折れ線 重複頂点の位置 × 個数 の全組合せ`() {
        val base = listOf(0.0 to 0.0, 10.0 to 0.0, 10.0 to 10.0, 0.0 to 10.0, 0.0 to 0.0)
        for (at in base.indices) for (n in 0..2) {
            val v = base.toMutableList().apply { repeat(n) { add(at, base[at]) } }
            val r = DrawingNormalize.apply(DxfParseResult(lwPolylines = listOf(sheet(500.0), DxfLwPolyline(v, false, 7, "ROAD"))))
            assertEquals(base, r.fixed.lwPolylines.last().vertices, "at=$at n=$n")
            assertEquals(n, r.duplicateVertices, "at=$at n=$n")
        }
    }

    @Test
    fun `検査 E8 E9 は直す前に出て 直した後は出ない`() {
        val k = 500.0
        val frame = DxfLwPolyline(listOf(20 * k to 20 * k, 821 * k to 20 * k, 821 * k to 574 * k, 20 * k to 574 * k), true, 7, "FRAME")
        val l = DxfLine(30000.0, 30000.0, 40000.0, 40000.0, 7, "ROAD")
        val src = DxfParseResult(
            lwPolylines = listOf(sheet(k), frame),
            lines = listOf(l, l.copy(x1 = l.x2, y1 = l.y2, x2 = l.x1, y2 = l.y1)),
            texts = listOf(DxfText(30000.0, 30000.0, "a", 3.399 * k, 0.0, 7, 0, 0, "ROAD")),
        )
        fun rules(p: DxfParseResult) = DenshiNohinSfcChecker.checkContent(DxfToSfc.convert(p, "t", "t.sfc").sfc).map { it.ruleId }
        val before = rules(src)
        assertEquals(true, "E8-TEXT-HEIGHT" in before && "E9-DUPLICATE" in before, before.toString())
        val after = rules(DrawingNormalize.apply(src).fixed)
        assertEquals(false, "E8-TEXT-HEIGHT" in after || "E9-DUPLICATE" in after, after.toString())
    }
}
