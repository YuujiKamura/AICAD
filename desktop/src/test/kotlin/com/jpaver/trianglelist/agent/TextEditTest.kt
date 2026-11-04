package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfLine
import com.jpaver.trianglelist.dxf.DxfLwPolyline
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TextEditTest {
    private val k = 500.0
    private val sheet = DxfLwPolyline(listOf(0.0 to 0.0, 841 * k to 0.0, 841 * k to 594 * k, 0.0 to 594 * k), true, 7, "0")

    /** 紙 mm の点を、原点 (ox,oy) から角度 rot の向き u と直角 v で表したモデル座標 */
    private fun pt(ox: Double, oy: Double, rot: Double, s: Double, l: Double): Pair<Double, Double> {
        val a = Math.toRadians(rot)
        return (ox + s * cos(a) - l * sin(a)) * k to (oy + s * sin(a) + l * cos(a)) * k
    }

    @Test
    fun `基線に対してセンター 向き × 置いた位置 × 横の離れ の全組合せで 2 本の線の真ん中に来る`() {
        var n = 0
        for (rot in listOf(279.69, 270.0, 90.0, 9.69)) for (start in listOf(3.0, 10.0, 16.0)) for (lat in listOf(-1.5, 1.5)) {
            val o = 400.0 to 300.0
            // 沿う線(測点線): 向き rot、s=-5..25。交わる線: s=0 と s=20 で直交
            val (ax, ay) = pt(o.first, o.second, rot, -5.0, 0.0); val (bx, by) = pt(o.first, o.second, rot, 25.0, 0.0)
            val station = DxfLine(ax, ay, bx, by, 7, "ROAD")
            fun cross(s: Double): DxfLine { val (x1, y1) = pt(o.first, o.second, rot, s, -10.0); val (x2, y2) = pt(o.first, o.second, rot, s, 10.0); return DxfLine(x1, y1, x2, y2, 1, "ROAD") }
            val (tx, ty) = pt(o.first, o.second, rot, start, lat)
            val t = DxfText(tx, ty, "6.80", 2.5 * k, rot, 7, 1, 2, "ROAD")
            val (r, res) = TextEdit.centerBetween(DxfParseResult(lines = listOf(station, cross(0.0), cross(20.0)), lwPolylines = listOf(sheet), texts = listOf(t)), Regex("""\d+\.\d\d"""))
            val label = "rot=$rot start=$start lat=$lat"
            assertEquals(1, res.count { it.fits }, label)
            val (ex, ey) = pt(o.first, o.second, rot, 10.0, lat)
            val m = r.texts.single()
            assertEquals(ex, m.x, 1e-6, label); assertEquals(ey, m.y, 1e-6, label)
            n++
        }
        assertEquals(4 * 3 * 2, n)
    }

    @Test
    fun `線の間が文字より狭ければ動かさず notfit に返す`() {
        val station = DxfLine(400 * k, 290 * k, 400 * k, 320 * k, 7, "ROAD")
        val l1 = DxfLine(390 * k, 300 * k, 410 * k, 300 * k, 7, "ROAD"); val l2 = DxfLine(390 * k, 302 * k, 410 * k, 302 * k, 7, "ROAD")
        val t = DxfText(401.5 * k, 301 * k, "6.80", 2.5 * k, 90.0, 7, 1, 2, "ROAD")
        val (r, res) = TextEdit.centerBetween(DxfParseResult(lines = listOf(station, l1, l2), lwPolylines = listOf(sheet), texts = listOf(t)), Regex("""\d+\.\d\d"""))
        assertEquals(listOf(false), res.map { it.fits }); assertEquals(t, r.texts.single())
    }

    @Test
    fun `向きで絞ると 形が同じでも向きの違う文字は動かない`() {
        val row = DxfLine(380 * k, 300 * k, 420 * k, 300 * k, 7, "TABLE")
        val c1 = DxfLine(385 * k, 295 * k, 385 * k, 305 * k, 7, "TABLE"); val c2 = DxfLine(415 * k, 295 * k, 415 * k, 305 * k, 7, "TABLE")
        val t = DxfText(412 * k, 301 * k, "68.25", 2.5 * k, 0.0, 7, 2, 2, "TABLE")
        val src = DxfParseResult(lines = listOf(row, c1, c2), lwPolylines = listOf(sheet), texts = listOf(t))
        assertEquals(t, TextEdit.centerBetween(src, Regex("""\d+\.\d\d"""), rotationDeg = 279.69).first.texts.single())
        assertTrue(TextEdit.centerBetween(src, Regex("""\d+\.\d\d""")).first.texts.single() != t, "向きで絞らなければ表の数字も動く(だから絞る)")
    }

    @Test
    fun `動かす 書き換え 消す は 最も近い同じ文字列に効き 無ければ null`() {
        val a = DxfText(100 * k, 100 * k, "9.20", 2.5 * k, 0.0, 7, 0, 0, "R"); val b = DxfText(200 * k, 100 * k, "9.20", 2.5 * k, 0.0, 7, 0, 0, "R")
        val p = DxfParseResult(lwPolylines = listOf(sheet), texts = listOf(a, b))
        assertEquals(listOf(a, b.copy(x = b.x + 3 * k)), TextEdit.move(p, "9.20", 199.0, 100.0, 3.0, 0.0)!!.texts)
        assertEquals(listOf(a.copy(text = "W=9.20"), b), TextEdit.setText(p, "9.20", 101.0, 100.0, "W=9.20")!!.texts)
        assertEquals(listOf(a), TextEdit.delete(p, "9.20", 199.0, 99.0)!!.texts)
        assertNull(TextEdit.move(p, "9.99", 0.0, 0.0, 1.0, 1.0))
    }
}
