package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfHatch
import com.jpaver.trianglelist.dxf.DxfLine
import com.jpaver.trianglelist.dxf.DxfLwPolyline
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfSfcFeature
import com.jpaver.trianglelist.dxf.DxfSfcFeatureMember
import com.jpaver.trianglelist.dxf.DxfText
import com.jpaver.trianglelist.dxf.SfcParser
import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * tfv→SFC 変換の欠陥 4 件の修正(2026-11-13)のうち、DxfToSfc / DenshiPipeline / SfcParser 側。
 * - 用紙矩形が無い図面は輪郭線から用紙を決める([DxfToSfc.findSheet])。輪郭・表題欄が落ちる時は書かずに ERROR
 * - 単色の塗り(DxfHatch.solid)を CADWe'll と同じ形(境界の折れ線 → 複合曲線 → fill_area_style_colour)で書く
 */
class TfvSfcDefectFixTest {

    private val ms932 = Charset.forName("MS932")
    private val feat = Regex("""#(\d+) = ([a-z_]+)\((.*)\)""")

    private data class F(val id: Int, val type: String, val args: List<String>)
    private fun feats(sfc: String) = feat.findAll(sfc).map { F(it.groupValues[1].toInt(), it.groupValues[2], SfcFidelity.args(it.groupValues[3]).map(SfcFidelity::unquote)) }.toList()

    // ---- 塗り ------------------------------------------------------------------------------------------

    /**
     * 軸: 輪郭の折れ線 {無し, 同じレイヤ・同じ頂点 1 本, 同じ頂点 2 本, 別レイヤ} × 色 {白, 赤} × 元の SFC から保持した複合曲線+塗り {無し, 有り}
     * × 塗りの数 {1, 3}。期待: 複合曲線を通常図形より先にまとめ、塗りの外形番号 = 対応する複合曲線の通し番号、
     * 輪郭の折れ線は 1 本だけ境界に吸収され(印 1)、無ければ境界は非表示(印 0)。保持した塗りの外形番号は 1 のまま(先頭の複合曲線)。
     */
    @Test
    fun `塗りは境界の折れ線と複合曲線と塗りの3行で書き 外形番号が複合曲線の通し番号と合う`() {
        val body = (0 until 10).map { DxfLine(it * 10.0, 0.0, it * 10.0, 100.0, 7, "D-BGD") }
        var n = 0
        for (outline in listOf("none", "same1", "same2", "otherLayer")) for (aci in listOf(7, 1)) for (preserved in listOf(false, true)) for (count in listOf(1, 3)) {
            val tag = "outline=$outline aci=$aci preserved=$preserved count=$count"
            val tris = (0 until count).map { k -> listOf(10.0 + k * 20, 10.0, 20.0 + k * 20, 10.0, 15.0 + k * 20, 20.0).chunked(2).map { it[0] to it[1] } }
            val layer = "C-COL-TXT1-下り-数量等"
            val hatches = tris.map { DxfHatch(it, aci, layer, solid = true, lineWidth = 1) }
            val polys = tris.flatMap { v ->
                when (outline) {
                    "same1" -> listOf(DxfLwPolyline(v, false, aci, layer, 1, 1))
                    "same2" -> listOf(DxfLwPolyline(v, false, aci, layer, 1, 1), DxfLwPolyline(v, false, aci, layer, 1, 1))
                    "otherLayer" -> listOf(DxfLwPolyline(v, false, 1, "D-STR", 1, 1).let { if (aci == 1) it.copy(color = 7) else it })
                    else -> emptyList()
                }
            }
            val pres = if (!preserved) emptyList() else listOf(
                DxfSfcFeature(900, "composite_curve_org_feature", "'8','1','1','0'", null, 7,
                    listOf(DxfSfcFeatureMember(890, "polyline_feature", "'1','8','1','1','4','(0,1,1,0)','(0,0,1,0)'", "D-BGD", 7))),
                DxfSfcFeature(910, "fill_area_style_colour_feature", "'1','8','1','0','()'", "D-BGD", 7),
            )
            val r = DxfToSfc.convert(DxfParseResult(lines = body, lwPolylines = polys, hatches = hatches, preservedSfcFeatures = pres), "t", "t.sfc")
            val fs = feats(r.sfc)
            val composites = fs.withIndex().filter { it.value.type == "composite_curve_org_feature" }
            val fills = fs.withIndex().filter { it.value.type == "fill_area_style_colour_feature" }
            assertEquals(count + (if (preserved) 1 else 0), fills.size, tag)
            assertEquals(fills.size, composites.size, tag)
            if (preserved) assertEquals("1", fs.first { it.id == 910 }.args[2], "$tag 保持した塗りの外形番号")
            val newFills = fills.filter { it.value.id != 910 }
            val absorbed = outline == "same1" || outline == "same2"
            val firstBody = fs.indexOfFirst { it.type == "line_feature" }
            assertTrue(composites.all { it.index < firstBody }, tag)
            for ((i, f) in newFills.withIndex()) {
                val fill = f.value
                val ordinal = fill.args[2].toInt()
                val compPos = composites[ordinal - 1].index
                val comp = fs[compPos]; val member = fs[compPos - 1]
                assertEquals("composite_curve_org_feature", comp.type, tag)
                assertEquals("polyline_feature", member.type, tag)
                assertEquals(ordinal.toString(), fill.args[2], "$tag 外形番号")
                assertEquals(if (absorbed) "1" else "0", comp.args[3], "$tag 複合曲線の印")
                assertEquals("4", member.args[4], "$tag 境界は閉じる(3 頂点 + 始点)")
                val xs = member.args[5].trim('(', ')').split(",").map { it.toDouble() }
                assertEquals(tris[i].map { it.first } + tris[i].first().first, xs, tag)
                assertEquals(member.args[0], fill.args[0], "$tag 境界と塗りは同じレイヤ")
                assertEquals(if (aci == 1) "2" else "8", fill.args[1], "$tag 色(赤は C-STR で赤のまま)")
            }
            // 輪郭の折れ線: 吸収した 1 本は単独では出ない。残り(2 本目・別レイヤ)は単独の折れ線
            val standalone = fs.withIndex().count { (i, f) -> f.type == "polyline_feature" && fs.getOrNull(i + 1)?.type != "composite_curve_org_feature" }
            val expectStandalone = when (outline) { "same2" -> count; "otherLayer" -> count; else -> 0 }
            assertEquals(expectStandalone, standalone, tag)
            // 読み戻し: SfcParser が塗りを描画用の写し(displayOnly)にし、DxfToSfc はそれを書かない(SFC→SFC で塗りが増えない)
            val back = SfcParser().parse(r.sfc)
            assertEquals(newFills.size + (if (preserved) 1 else 0), back.hatches.count { it.displayOnly }, tag)
            assertTrue(back.hatches.all { it.vertices.size >= 3 }, tag)
            val again = DxfToSfc.convert(back, "t", "t.sfc").sfc
            assertEquals(fills.size, feats(again).count { it.type == "fill_area_style_colour_feature" }, "$tag 読み戻して書き直しても塗りの数は同じ")
            n++
        }
        println("塗りの書き出し: $n 件")
    }

    @Test
    fun `陰性対照 solid でない hatch は従来どおり輪郭線だけ`() {
        val v = listOf(0.0 to 0.0, 10.0 to 0.0, 5.0 to 8.0)
        val r = DxfToSfc.convert(DxfParseResult(hatches = listOf(DxfHatch(v, 7, "D-BGD"))), "t", "t.sfc")
        val fs = feats(r.sfc)
        assertEquals(0, fs.count { it.type == "fill_area_style_colour_feature" || it.type == "composite_curve_org_feature" })
        assertEquals(1, fs.count { it.type == "polyline_feature" })
        assertEquals(1, r.skipped["hatch塗り(輪郭のみ出力)"])
    }

    // ---- 用紙矩形と輪郭・表題欄 ----------------------------------------------------------------------------

    private val K = 500.0 // 1/500
    private fun frameLines() = listOf(
        DxfLine(20 * K, 20 * K, 821 * K, 20 * K, 7, "C-TTL", 1, 8), DxfLine(821 * K, 20 * K, 821 * K, 574 * K, 7, "C-TTL", 1, 8),
        DxfLine(821 * K, 574 * K, 20 * K, 574 * K, 7, "C-TTL", 1, 8), DxfLine(20 * K, 574 * K, 20 * K, 20 * K, 7, "C-TTL", 1, 8))
    private fun framePoly() = DxfLwPolyline(listOf(20 * K to 20 * K, 821 * K to 20 * K, 821 * K to 574 * K, 20 * K to 574 * K), true, 7, "C-TTL", 1, 8)
    private fun paperRect() = DxfLwPolyline(listOf(0.0 to 0.0, 841 * K to 0.0, 841 * K to 594 * K, 0.0 to 594 * K, 0.0 to 0.0), false, 7, "通常")
    /** 表題欄: 内枠の右下に接する罫線と文字 */
    private fun title() = listOf(DxfLine(700 * K, 20 * K, 700 * K, 120 * K, 7, "C-TTL-FRAM"), DxfLine(700 * K, 120 * K, 821 * K, 120 * K, 7, "C-TTL-FRAM")) to
        listOf(DxfText(710 * K, 100 * K, "全　5　葉　第　5　号", 2.5 * K, layer = "C-TTL-FRAM"), DxfText(710 * K, 60 * K, "発注機関名", 2.5 * K, layer = "C-TTL-FRAM"))
    /** 本体: 紙の中央に密集した線 */
    private fun body(n: Int) = (0 until n).map { DxfLine((300 + it * 0.5) * K, 250 * K, (300 + it * 0.5) * K, 300 * K, 7, "C-BGD") }

    private fun source(paper: Boolean, frame: String, items: Int): DxfParseResult {
        val (tl, tt) = title()
        val lines = body(items) + tl + (if (frame == "lines") frameLines() else emptyList())
        val polys = (if (frame == "polyline") listOf(framePoly()) else emptyList()) + (if (paper) listOf(paperRect()) else emptyList())
        return DxfParseResult(lines = lines, lwPolylines = polys, texts = tt)
    }

    /**
     * 軸: 紙の端の矩形 {有り, 無し} × 輪郭線 {4 本の線, 矩形の折れ線, 無し} × 図形の数 {少ない 50(外れ値除外しない), 多い 400(する)}。
     * 期待: 紙の端の矩形か輪郭線のどちらかがあれば用紙が決まり、縮尺 1/500、表題欄の図形は全て残り、輪郭は C-TTL。
     * どちらも無く図形が多い時だけ、表題欄が密集範囲の外として落ち droppedTitle に出る(陰性対照)。
     */
    @Test
    fun `用紙は紙の端の矩形か輪郭線から決まり 表題欄が落ちる時だけ droppedTitle`() {
        var n = 0
        for (paper in listOf(true, false)) for (frame in listOf("lines", "polyline", "none")) for (items in listOf(50, 400)) {
            val tag = "paper=$paper frame=$frame items=$items"
            val src = source(paper, frame, items)
            val sheet = DxfToSfc.findSheet(src)
            val hasSheet = paper || frame != "none"
            if (hasSheet) {
                assertNotNull(sheet, tag)
                assertTrue(doubleArrayOf(0.0, 0.0, 841 * K, 594 * K).zip(sheet.toList()).all { (a, b) -> Math.abs(a - b) < 1e-6 * K }, "$tag ${sheet.toList()}")
            } else assertNull(sheet, tag)
            val r = DxfToSfc.convert(src, "t", "t.sfc")
            val texts = feats(r.sfc).filter { it.type == "text_string_feature" }.map { it.args[3] }
            val dropExpected = !hasSheet && items >= 200
            if (dropExpected) {
                assertTrue(r.droppedTitle.isNotEmpty(), "$tag ${r.skipped}")
                assertTrue(r.droppedTitle.keys.all { it.startsWith("C-TTL") }, tag)
            } else {
                assertEquals(emptyMap(), r.droppedTitle, "$tag ${r.skipped}")
                assertEquals(listOf("全　5　葉　第　5　号", "発注機関名").sorted(), texts.sorted(), tag)
            }
            if (hasSheet) {
                assertEquals(1.0 / 500, r.scale, 1e-12, tag)
                if (frame != "none") assertTrue("C-TTL" in r.layers, "$tag ${r.layers}")
                assertEquals(listOf(20.0, 20.0, 20.0, 20.0).takeIf { frame != "none" }, r.frameMargins?.map { Math.round(it * 1000) / 1000.0 }, tag)
            }
            n++
        }
        println("用紙矩形 × 輪郭 × 件数: $n 件")
    }

    /** 変換の入口: 表題欄が落ちる図面は SFC を書かずに ERROR(ok=false)。落ちない図面は書いて ok */
    @Test
    fun `denshi_convert は表題欄が落ちる時 ERROR で書かない`() {
        val dir = Files.createTempDirectory("ttl-drop").toFile()
        try {
            for ((frame, expectOk) in listOf("lines" to true, "none" to false)) {
                val src = source(paper = false, frame = frame, items = 400)
                val dxf = File(dir, "in_$frame.dxf").also { it.writeText(toDxf(src)) }
                val out = File(dir, "out_$frame.sfc")
                val o = DenshiPipeline.convert(dxf.path, out.path)
                assertEquals(expectOk, o.ok, "$frame ${o.lines}")
                assertEquals(expectOk, out.isFile, frame)
                assertEquals(!expectOk, o.lines.any { it.startsWith("[E6-TITLE-DROPPED] ERROR") }, "$frame ${o.lines}")
                if (expectOk) assertTrue(String(out.readBytes(), ms932).contains("発注機関名"), frame)
            }
        } finally { dir.deleteRecursively() }
    }

    /** 線・文字だけの最小 DXF(R12 相当) */
    private fun toDxf(p: DxfParseResult): String {
        val sb = StringBuilder("0\nSECTION\n2\nENTITIES\n")
        for (l in p.lines) sb.append("0\nLINE\n8\n${l.layer}\n62\n${l.color}\n10\n${l.x1}\n20\n${l.y1}\n11\n${l.x2}\n21\n${l.y2}\n")
        for (t in p.texts) sb.append("0\nTEXT\n8\n${t.layer}\n62\n${t.color}\n10\n${t.x}\n20\n${t.y}\n40\n${t.height}\n1\n${t.text}\n")
        sb.append("0\nENDSEC\n0\nEOF\n")
        return sb.toString()
    }

    @Test
    fun `陰性対照 縦横比が A1 の輪郭でない矩形からは用紙を決めない`() {
        for (h in listOf(500.0, 600.0, 554.0 * 1.01)) {
            val p = DxfParseResult(lwPolylines = listOf(DxfLwPolyline(listOf(20 * K to 20 * K, 821 * K to 20 * K, 821 * K to (20 + h) * K, 20 * K to (20 + h) * K))))
            assertNull(DxfToSfc.innerFrameSheet(p), "h=$h")
        }
        assertFalse(DxfToSfc.findSheet(DxfParseResult(lines = body(10))) != null)
    }
}
