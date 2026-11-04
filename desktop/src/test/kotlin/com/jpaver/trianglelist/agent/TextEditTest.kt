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

    @Test
    fun `測点名を赤の横断線とセンターライン交点基準で一括配置すると全測点が同じ向きと側で1列に揃う`() {
        val rot = 279.69
        // 2 つの測点: 1 つ目は幅 14mm(s=-7..7)、2 つ目は幅 18mm(s=-9..9)。背景の黒線(color=7)が近くにあっても赤(color=1)の横断線を基準にする
        val o1 = 200.0 to 340.0
        val o2 = (o1.first - 20.0 * Math.sin(Math.toRadians(rot))) to (o1.second + 20.0 * Math.cos(Math.toRadians(rot)))
        fun crossLine(o: Pair<Double, Double>, half: Double): DxfLine {
            val (x1, y1) = pt(o.first, o.second, rot, -half, 0.0)
            val (x2, y2) = pt(o.first, o.second, rot, half, 0.0)
            return DxfLine(x1, y1, x2, y2, 1, "D-STR")
        }
        val edgeTop = DxfLwPolyline(listOf(pt(o1.first, o1.second, rot, -7.0, -5.0), pt(o1.first, o1.second, rot, -7.0, 5.0), pt(o2.first, o2.second, rot, -9.0, -5.0), pt(o2.first, o2.second, rot, -9.0, 5.0)), false, 1, "D-STR")
        val edgeBot = DxfLwPolyline(listOf(pt(o1.first, o1.second, rot, 7.0, -5.0), pt(o1.first, o1.second, rot, 7.0, 5.0), pt(o2.first, o2.second, rot, 9.0, -5.0), pt(o2.first, o2.second, rot, 9.0, 5.0)), false, 1, "D-STR")
        val noiseBlack = DxfLine(199 * k, 320 * k, 201 * k, 335 * k, 7, "D-BGD")
        // 元の測点文字は 270 度(垂直)で、1 つ目は線の少し左(-0.01mm)、2 つ目は少し右(+4.5mm)に置かれていても、両方とも横断線の右側(+v)に揃う
        val (t1x, t1y) = pt(o1.first, o1.second, rot, 10.0, -0.01)
        val (t2x, t2y) = pt(o2.first, o2.second, rot, 12.0, 4.5)
        val t1 = DxfText(t1x, t1y, "22+10", 2.5 * k, 270.0, 7, 0, 3, "D-STR")
        val t2 = DxfText(t2x, t2y, "No.23", 2.5 * k, 270.0, 7, 0, 3, "D-STR")
        val tableText = DxfText(450 * k, 238 * k, "22+10  -  No.23", 3.5 * k, 0.0, 7, 1, 2, "D-TTL")
        val src = DxfParseResult(
            lines = listOf(crossLine(o1, 7.0), crossLine(o2, 9.0), noiseBlack),
            lwPolylines = listOf(sheet, edgeTop, edgeBot),
            texts = listOf(t1, t2, tableText),
        )
        val res = TextEdit.stationRowWithGuides(src, Regex("""(No\.|\d+\+).*"""), gapMm = 2.0, sideMm = 0.5)
        assertEquals(2, res.moved)
        assertTrue(res.unmatched.isEmpty())
        val m1 = res.parsed.texts[0]; val m2 = res.parsed.texts[1]
        assertEquals(rot, m1.rotation, 1e-2)
        assertEquals(rot, m2.rotation, 1e-2)
        // 最大半幅 9mm + gap 2mm = 中心から 11mm、横は +(2.5/2 + 0.5) = +1.75mm で両方とも一致
        val (e1x, e1y) = pt(o1.first, o1.second, rot, 11.0, 1.75)
        val (e2x, e2y) = pt(o2.first, o2.second, rot, 11.0, 1.75)
        assertEquals(e1x, m1.x, 1e-3); assertEquals(e1y, m1.y, 1e-3)
        assertEquals(e2x, m2.x, 1e-3); assertEquals(e2y, m2.y, 1e-3)
        // 表の中の水平文字(0度)は動かない
        assertEquals(tableText, res.parsed.texts[2])
    }

    @Test
    fun `ウィンドウ位置サイズとズームパン状態が保存復元される`() {
        val tmp = java.io.File.createTempFile("view_states_test", ".properties").apply { deleteOnExit() }
        val m1 = com.jpaver.trianglelist.cadview.ViewStateManager(tmp)
        m1.saveWindowBounds(120, 240, 1440, 920)
        m1.saveViewState("C:/test/sample.tfv", 0.025f, androidx.compose.ui.geometry.Offset(-450f, 1800f))
        m1.saveLastOpenedFile("C:/test/sample.tfv")

        val m2 = com.jpaver.trianglelist.cadview.ViewStateManager(tmp)
        val wb = m2.loadWindowBounds()
        assertEquals(com.jpaver.trianglelist.cadview.WindowBounds(120, 240, 1440, 920), wb)
        val vs = m2.loadViewState("C:/test/sample.tfv")!!
        assertEquals(0.025f, vs.first, 1e-6f)
        assertEquals(-450f, vs.second.x, 1e-3f)
        assertEquals(1800f, vs.second.y, 1e-3f)
        assertEquals("C:/test/sample.tfv", m2.getLastOpenedFile())
    }
}
