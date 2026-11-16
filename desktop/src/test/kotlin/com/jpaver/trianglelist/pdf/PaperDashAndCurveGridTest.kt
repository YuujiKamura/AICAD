package com.jpaver.trianglelist.pdf

import com.jpaver.trianglelist.cadview.AwtCadPanel
import com.jpaver.trianglelist.cadview.CurveGrid
import com.jpaver.trianglelist.cadview.PaperStroke
import com.jpaver.trianglelist.dxf.DxfCircle
import com.jpaver.trianglelist.dxf.DxfLine
import com.jpaver.trianglelist.dxf.DxfParseResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.geom.AffineTransform
import java.awt.geom.Arc2D
import java.awt.geom.Ellipse2D
import java.awt.geom.PathIterator
import java.awt.image.BufferedImage

/**
 * 破線・鎖線の区切り([PaperStroke.pieces]、両端が余りを受け持つ)と、円・円弧の格子丸め([CurveGrid])。
 * 期待値は CADWe'll の PDF(golden 5 枚、2026-11-16)の実測。
 */
class PaperDashAndCurveGridTest {
    private val ptPerMm = 72.0 / 25.4

    // ---- 線種の寸法 -------------------------------------------------------------------------------

    @Test
    fun patternMmAt600DpiMatchesCadwellPdf() {
        // 破線: 内側の線 17.04pt(142 ドット) 空白 4.2pt(35 ドット)。一点鎖線: 長線 33.96pt 空白 4.2pt 短線 9.96pt。点線: 点 0.72pt 空白 4.2pt
        val expectPt = mapOf(
            2 to doubleArrayOf(17.04, 4.2),
            7 to doubleArrayOf(0.72, 4.2),
            8 to doubleArrayOf(33.96, 4.2, 9.96, 4.2),
        )
        for ((lt, pt) in expectPt) {
            val p = PaperStroke.patternMm(lt, 600)!!
            assertEquals(pt.size, p.size)
            for (i in pt.indices) assertEquals("lt=$lt [$i]", pt[i], p[i] * ptPerMm, 0.005)
        }
        for (lt in listOf(0, 1, 11, 99)) { assertNull(PaperStroke.patternMm(lt, 600)); assertNull(PaperStroke.patternMm(lt, null)) }
    }

    // ---- 区切り: 軸 = 線種(表の全種) × 長さ(周期の倍率) × dpi -----------------------------------------------

    @Test
    fun piecesAllLineTypesTimesLengthsTimesDpi() {
        val lengthsInPeriods = listOf(0.0, 0.3, 0.99, 1.0, 1.01, 1.49, 1.5, 1.51, 2.0, 2.49, 2.5, 2.51, 3.7, 10.0, 37.3)
        for (lt in PaperStroke.SXF_DASH_MM.keys.sorted()) for (dpi in listOf<Int?>(null, 600)) for (f in lengthsInPeriods) {
            val pat = PaperStroke.patternMm(lt, dpi)!!
            val period = pat.sum(); val d0 = pat[0]
            val len = period * f
            val case = "lt=$lt dpi=$dpi len=${"%.3f".format(len)}"
            val pcs = PaperStroke.pieces(len, pat)
            if (len < period) { assertNull("$case shorter than one period = solid", pcs); continue }
            assertNotNull(case, pcs); pcs!!
            // 線で始まり線で終わる、端は同じ長さで d0/2 以上、もう 1 周期入れると d0/2 未満
            assertEquals(case, 0.0, pcs.first()[0], 1e-9)
            assertEquals(case, len, pcs.last()[1], 1e-9)
            val e = pcs.first()[1]
            assertEquals("$case ends equal", e, pcs.last()[1] - pcs.last()[0], 1e-9)
            assertTrue("$case end >= d0/2", e >= d0 / 2 - 1e-9)
            assertTrue("$case one more period would make the end < d0/2", e - period / 2 < d0 / 2)
            // 内側はパターンどおり: 端の後の空白 g0 から始まり、線・空白がパターンの順で並ぶ
            var idx = 1
            for (i in 0 until pcs.size - 1) {
                val gap = pcs[i + 1][0] - pcs[i][1]
                assertEquals("$case gap #$i", pat[idx], gap, 1e-9)
                idx = (idx + 1) % pat.size
                if (i + 1 < pcs.size - 1) {
                    assertEquals("$case dash #${i + 1}", pat[idx], pcs[i + 1][1] - pcs[i + 1][0], 1e-9)
                    idx = (idx + 1) % pat.size
                }
            }
            assertEquals("$case last gap is the pattern's last gap", 0, idx)
        }
    }

    @Test
    fun piecesReproduceCadwellExamples() {
        fun pt(lt: Int, lenPt: Double) = PaperStroke.pieces(lenPt / ptPerMm, PaperStroke.patternMm(lt, 600)!!)!!.map { (it[1] - it[0]) * ptPerMm }
        // 完成図面_第1号_平面図 の実測(pt、±0.15)
        val cases = listOf(
            Triple(2, 47.54, listOf(10.95, 17.06, 10.97)),
            Triple(2, 61.18, listOf(17.78, 17.03, 17.77)),
            Triple(2, 105.2, listOf(18.55, 17.0, 17.0, 17.0, 18.55)),
            Triple(2, 31.37, listOf(13.55, 13.55)),
            Triple(8, 56.69, listOf(19.2, 9.96, 19.2)),
            Triple(8, 100.39, listOf(40.95, 9.98, 40.9)),
            Triple(8, 113.3, listOf(21.25, 9.9, 34.0, 9.9, 21.2)),
        )
        for ((lt, len, expect) in cases) {
            val got = pt(lt, len)
            assertEquals("lt=$lt len=$len count $got", expect.size, got.size)
            for (i in expect.indices) assertEquals("lt=$lt len=$len [$i] $got", expect[i], got[i], 0.15)
        }
    }

    @Test
    fun dashedLineIsDrawnAsPieces() {
        // 1 紙 mm = 10 px。横線を破線(2)で描き、区切りの中央に線があり、空白の中央に無いこと
        val k = 10.0
        for (lenMm in listOf(9.0, 20.0, 47.5)) {
            val x0 = 20.0; val y = 100.0
            val p = DxfParseResult(lines = listOf(DxfLine(x0, y, x0 + lenMm * k, y, lineType = 2, lineWidth = 3)))
            val img = render(p, 600) { it.paperUnitsPerMm = k }
            val pcs = PaperStroke.pieces(lenMm, PaperStroke.patternMm(2)!!)!!
            val row = 600 - y.toInt()
            for (pc in pcs) assertTrue("len=$lenMm piece $pc", dark(img, (x0 + (pc[0] + pc[1]) / 2 * k).toInt(), row))
            for (i in 0 until pcs.size - 1) {
                val gx = (x0 + (pcs[i][1] + pcs[i + 1][0]) / 2 * k).toInt()
                assertTrue("len=$lenMm gap after #$i", !dark(img, gx, row))
            }
        }
    }

    // ---- 円・円弧の格子丸め: 軸 = 図形(円/円弧) × 半径(格子の倍率) × 中心の格子からのずれ -------------------------

    @Test
    fun gridPolylineAllShapesTimesRadiiTimesOffsets() {
        val grid = 72.0 / 600
        val tx = AffineTransform(2.0, 0.0, 0.0, -2.0, 0.0, 1000.0) // ワールド → 出力(Y 反転、2 倍)
        for (arc in listOf(false, true)) for (rGrid in listOf(0.2, 0.6, 1.2, 3.0, 50.0)) for (off in listOf(0.0, 0.25, 0.5)) {
            val rDev = rGrid * grid
            val rWorld = rDev / 2.0
            val cxDev = 100 * grid + off * grid; val cyDev = 200 * grid + off * grid
            val cx = cxDev / 2.0; val cy = (1000.0 - cyDev) / 2.0
            val shape = if (arc) Arc2D.Double(cx - rWorld, cy - rWorld, 2 * rWorld, 2 * rWorld, 10.0, 200.0, Arc2D.OPEN)
                        else Ellipse2D.Double(cx - rWorld, cy - rWorld, 2 * rWorld, 2 * rWorld)
            val case = "arc=$arc r=${rGrid}grid off=$off"
            val path = CurveGrid.gridPolyline(shape, tx, grid)
            if (path == null) { assertTrue("$case only tiny curves vanish", rGrid < 1.0); continue }
            val it = path.getPathIterator(tx); val c = DoubleArray(6)
            var prev: Pair<Double, Double>? = null; var n = 0
            while (!it.isDone) {
                val seg = it.currentSegment(c)
                if (seg != PathIterator.SEG_CLOSE) {
                    // 頂点は出力の格子の上、円から格子 1 個以内
                    assertEquals(case, 0.0, Math.IEEEremainder(c[0], grid), 1e-6)
                    assertEquals(case, 0.0, Math.IEEEremainder(c[1], grid), 1e-6)
                    val d = Math.hypot(c[0] - cxDev, c[1] - cyDev)
                    assertTrue("$case vertex off the circle d=$d r=$rDev", Math.abs(d - rDev) <= grid * 1.0)
                    val cur = Math.round(c[0] / grid).toDouble() to Math.round(c[1] / grid).toDouble()
                    assertTrue("$case consecutive duplicate", cur != prev)
                    prev = cur; n++
                }
                it.next()
            }
            assertTrue("$case at least a segment", n >= 2)
            if (rGrid >= 3.0) assertTrue("$case a real polygon n=$n", n >= (if (arc) 4 else 8))
        }
    }

    @Test
    fun circleWithoutGridIsUnchangedAndTinyCircleVanishesWithGrid() {
        val p = DxfParseResult(circles = listOf(DxfCircle(100.0, 100.0, 40.0)))
        val plain = render(p, 200) { it.paperUnitsPerMm = 10.0 }
        val gridded = render(p, 200) { it.paperUnitsPerMm = 10.0; it.curveGridDpi = 72 } // 1 px 格子
        assertTrue(dark(plain, 140, 100)); assertTrue(dark(gridded, 140, 100))
        assertTrue(!dark(plain, 100, 100)); assertTrue(!dark(gridded, 100, 100))
        // 格子 1 個未満の半径の円は 1 点に潰れて描かれない
        val tiny = DxfParseResult(circles = listOf(DxfCircle(100.0, 100.0, 0.2)))
        assertTrue(!dark(render(tiny, 200) { it.paperUnitsPerMm = 10.0; it.curveGridDpi = 72 }, 100, 100, 3))
    }

    private fun render(p: DxfParseResult, size: Int, setup: (AwtCadPanel) -> Unit): BufferedImage {
        System.setProperty("java.awt.headless", "true")
        val panel = AwtCadPanel(); panel.setBounds(0, 0, size, size); panel.showGuides = false
        setup(panel)
        panel.setParseResult(p)
        panel.setView(1.0, 0.0, size.toDouble())
        return BufferedImage(size, size, BufferedImage.TYPE_INT_RGB).also { img -> img.createGraphics().also { g -> panel.paint(g); g.dispose() } }
    }

    private fun dark(img: BufferedImage, x: Int, y: Int, r: Int = 1): Boolean {
        for (dy in -r..r) for (dx in -r..r) {
            val xx = x + dx; val yy = y + dy
            if (xx !in 0 until img.width || yy !in 0 until img.height) continue
            val c = img.getRGB(xx, yy) and 0xFFFFFF
            if (((c shr 16) and 0xFF) + ((c shr 8) and 0xFF) + (c and 0xFF) < 3 * 128) return true
        }
        return false
    }
}
