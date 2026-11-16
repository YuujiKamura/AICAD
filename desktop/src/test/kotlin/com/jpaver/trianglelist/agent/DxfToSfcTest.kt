package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.*
import java.time.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DxfToSfcTest {
    private val fixed = LocalDateTime.of(2026, 11, 3, 12, 0, 0)

    @Test
    fun `塗りの境界曲線を通常図形より先に置き外形番号を保つ`() {
        val triangle = listOf(0.0 to 0.0, 100.0 to 0.0, 0.0 to 100.0)
        val second = triangle.map { (x, y) -> x + 200.0 to y }
        val src = DxfParseResult(
            lines = listOf(DxfLine(500.0, 500.0, 600.0, 500.0, 7, "ROAD")),
            hatches = listOf(DxfHatch(triangle, 7, "ROAD", solid = true), DxfHatch(second, 7, "ROAD", solid = true)),
        )
        val sfc = DxfToSfc.convert(src, "架空図", "sample.sfc", now = fixed).sfc
        val bodies = Regex("#\\d+ = ([^\\r\\n]+)").findAll(sfc).map { it.groupValues[1] }.toList()
        val firstLine = bodies.indexOfFirst { it.startsWith("line_feature(") }
        val curves = bodies.withIndex().filter { it.value.startsWith("composite_curve_org_feature(") }.map { it.index }
        assertEquals(2, curves.size)
        assertTrue(curves.all { it < firstLine })
        assertTrue(curves.all { bodies[it - 1].startsWith("polyline_feature(") })
        assertEquals(listOf("1", "2"), bodies.filter { it.startsWith("fill_area_style_colour_feature(") }
            .map { Regex("fill_area_style_colour_feature\\('[^']+','[^']+','([^']+)'").find(it)!!.groupValues[1] })
    }

    private fun sample(layer: String) = DxfParseResult(
        lines = listOf(DxfLine(0.0, 0.0, 100000.0, 0.0, 7, layer)),
        circles = listOf(DxfCircle(500.0, 500.0, 200.0, 7, layer)),
        arcs = listOf(DxfArc(0.0, 0.0, 300.0, 0.0, 90.0, 7, layer)),
        lwPolylines = listOf(DxfLwPolyline(listOf(0.0 to 0.0, 10.0 to 0.0, 10.0 to 10.0), true, 7, layer)),
        texts = listOf(DxfText(50.0, 50.0, "測点 NO.1", 1000.0, 0.0, 7, 1, 2, layer)),
        hatches = listOf(DxfHatch(listOf(0.0 to 0.0, 5.0 to 0.0, 5.0 to 5.0), 3, layer)),
    )

    private fun conv(layer: String) = DxfToSfc.convert(sample(layer), "テスト図", "テスト.sfc", now = fixed)

    @Test
    fun `対応表にある元レイヤは全て基準レイヤになり検査にエラーが出ない`() {
        for ((src, std) in DenshiLayerMap.DEFAULT) {
            val r = conv(src)
            assertEquals(emptySet(), r.unmapped, "src=$src")
            assertEquals(listOf(DenshiLayerMap.fold(std, 8)), r.layers, "src=$src std=$std")
            val errors = DenshiNohinSfcChecker.checkContent(r.sfc).filter { it.severity == Severity.ERROR }
            // 単一レイヤ図面は TTL 不在なので E2 だけが出る。それ以外のエラーは無いこと
            assertEquals(emptyList(), errors.filter { it.ruleId != "E2-LAYER-REQUIRED" }, "src=$src std=$std")
        }
    }


    // ---- 輪郭(外枠): 表現(4線/矩形5点/矩形6点) × 余白 の全組合せ ------------------------------------

    private fun frameSource(marginMm: Double, repr: String): DxfParseResult {
        val k = 500.0 // 1/500
        val sw = 841.0 * k; val sh = 594.0 * k
        val m = marginMm * k
        val x0 = m; val y0 = m; val x1 = sw - m; val y1 = sh - m
        val sheet = DxfLwPolyline(listOf(0.0 to 0.0, sw to 0.0, sw to sh, 0.0 to sh), true, 7, "0")
        val inner = (0 until 30).map { i -> DxfLine(x0 + 5000.0 + i * 3000, y0 + 5000.0 + i * 2000, x0 + 6000.0 + i * 3000, y0 + 6000.0 + i * 2000, 7, "ROAD") }
        val frame: Pair<List<DxfLine>, List<DxfLwPolyline>> = when (repr) {
            "lines" -> listOf(
                DxfLine(x0, y0, x1, y0, 7, "0"), DxfLine(x1, y0, x1, y1, 7, "0"), DxfLine(x1, y1, x0, y1, 7, "0"), DxfLine(x0, y1, x0, y0, 7, "0"),
            ) to emptyList()
            "rect4" -> emptyList<DxfLine>() to listOf(DxfLwPolyline(listOf(x0 to y0, x1 to y0, x1 to y1, x0 to y1), true, 7, "FRAME"))
            else -> emptyList<DxfLine>() to listOf(DxfLwPolyline(listOf(x0 to y0, x1 to y0, x1 to y1, x0 to y1, x0 to y1, x0 to y0), false, 7, "FRAME"))
        }
        return DxfParseResult(lines = inner + frame.first, lwPolylines = listOf(sheet) + frame.second)
    }

    @Test
    fun `基準どおりの枠・構造物・表題を持つ図面は検査に完全合格する`() {
        val base = frameSource(20.0, "rect4")
        val src = base.copy(
            lines = base.lines + DxfLine(21000.0, 21000.0, 25000.0, 25000.0, 1, "PAVEMENT_HATCH"),
            texts = listOf(DxfText(21000.0, 21000.0, "表題", 2500.0, 0.0, 7, 0, 0, "TITLE_BLOCK")),
        )
        val r = DxfToSfc.convert(src, "枠あり", "枠あり.sfc", now = fixed)
        assertEquals(emptyList(), DenshiNohinSfcChecker.checkContent(r.sfc))
    }

    @Test
    fun `対応表に無い元レイヤは C-DOC に落ち unmapped に必ず返る`() {
        val r = conv("MY_ODD_LAYER")
        assertEquals(setOf("MY_ODD_LAYER"), r.unmapped)
        assertEquals(listOf("C-BGD"), r.layers)
    }

    @Test
    fun `AICAD の SfcParser で読み戻して図形数が保たれる`() {
        val r = conv("ROAD")
        val back = SfcParser().parse(r.sfc)
        assertTrue(back.lines.isNotEmpty(), "線が読み戻せる")
        assertEquals(1, back.circles.size)
        assertEquals(1, back.arcs.size)
        assertEquals(0.0, back.arcs.single().startAngle, 1e-3)
        assertEquals(90.0, back.arcs.single().endAngle, 1e-3)
        assertEquals(1, back.texts.size)
        assertEquals("測点 NO.1", back.texts.single().text)
    }

    @Test
    fun `色は ACI から SXF 定義済み色へ`() {
        val exp = mapOf(1 to 2, 2 to 5, 3 to 3, 4 to 7, 5 to 4, 6 to 6, 7 to 8, 0 to 8, 255 to 8)
        for ((aci, sxf) in exp) assertEquals(sxf, DxfToSfc.aciToSxf(aci), "aci=$aci")
    }

    @Test
    fun `文字配置は水平3 × 垂直4 の全組合せでテンキー1から9に収まる`() {
        val seen = mutableSetOf<Int>()
        for (h in 0..2) for (v in 0..3) {
            val k = DxfToSfc.tenkey(h, v)
            assertTrue(k in 1..9, "h=$h v=$v k=$k")
            seen += k
        }
        assertEquals((1..9).toSet(), seen)
    }

    @Test
    fun `FILE_NAME の日本語は X2 エンコードされ ASCII のみで始まる`() {
        assertEquals("\\X2\\5B9F65BD\\X0\\1.sfc", DxfToSfc.x2("実施1.sfc"))
        assertEquals("abc.sfc", DxfToSfc.x2("abc.sfc"))
    }

    @Test
    fun `範囲が A1 に収まる縮尺が標準分母から選ばれる`() {
        val r = DxfToSfc.convert(DxfParseResult(lines = listOf(DxfLine(0.0, 0.0, 300000.0, 100000.0, 7, "ROAD"))), "t", "t.sfc", now = fixed)
        val denom = Math.round(1.0 / r.scale).toInt()
        assertTrue(denom in listOf(300, 500), "denom=$denom")
        assertTrue(300000.0 * r.scale <= 841.0 - 40.0)
    }

    @Test
    fun `密集範囲から離れた飛び地図形は除外されて報告され 縮尺は本体で決まる`() {
        for (outlier in listOf(1_000_000.0)) {
            val fw = 420_500.0; val fh = 297_000.0
            val inner = (0 until 400).map { i -> DxfLine(1000.0 + i * 900, 1000.0 + i * 600, 1500.0 + i * 900, 1500.0 + i * 600, 7, "ROAD") }
            val frame = listOf(
                DxfLine(0.0, 0.0, fw, 0.0, 7, "FRAME"), DxfLine(fw, 0.0, fw, fh, 7, "FRAME"),
                DxfLine(fw, fh, 0.0, fh, 7, "FRAME"), DxfLine(0.0, fh, 0.0, 0.0, 7, "FRAME"),
            )
            val far = (0 until 3).map { DxfLine(outlier, outlier, outlier + 10, outlier + 10, 7, "ROAD") }
            val r = DxfToSfc.convert(DxfParseResult(lines = inner + frame + far), "t", "t.sfc", now = fixed)
            assertEquals(500L, Math.round(1.0 / r.scale), "outlier=$outlier")
            // 用紙枠が無いので密集範囲の外として除外(2026-11-13 から紙外とは別の鍵)
            assertEquals(3, r.skipped["${DxfToSfc.TRIM_PREFIX}(C-BGD)"], "outlier=$outlier skipped=${r.skipped}")
            assertEquals(emptyMap(), r.droppedTitle)
            assertEquals(404, SfcParser().parse(r.sfc).lines.size)
        }
    }

    @Test
    fun `飛び地が多く密集範囲を決められない時は図形を1件も失わない`() {
        val inner = (0 until 300).map { i -> DxfLine(i * 100.0, 0.0, i * 100.0 + 50, 50.0, 7, "ROAD") }
        val far = (0 until 300).map { i -> DxfLine(5_000_000.0 + i, 5_000_000.0, 5_000_010.0 + i, 5_000_010.0, 7, "ROAD") }
        val r = DxfToSfc.convert(DxfParseResult(lines = inner + far), "t", "t.sfc", now = fixed)
        assertEquals(600, SfcParser().parse(r.sfc).lines.size)
    }

    @Test
    fun `A判比率の矩形が用紙枠として使われ 外の図形は数が多くても除外される`() {
        val fw = 420_500.0; val fh = 297_000.0
        val rect = DxfLwPolyline(listOf(0.0 to 0.0, fw to 0.0, fw to fh, 0.0 to fh, 0.0 to 0.0), true, 7, "0")
        val inner = (0 until 50).map { i -> DxfLine(1000.0 + i * 900, 1000.0 + i * 600, 1500.0 + i * 900, 1500.0 + i * 600, 7, "ROAD") }
        val far = (0 until 500).map { i -> DxfLine(3_000_000.0 + i, 3_000_000.0, 3_000_010.0 + i, 3_000_010.0, 7, "ROAD") }
        val r = DxfToSfc.convert(DxfParseResult(lines = inner + far, lwPolylines = listOf(rect)), "t", "t.sfc", now = fixed)
        assertEquals(500L, Math.round(1.0 / r.scale))
        assertEquals(500, r.skipped["紙外の図形を除外(C-BGD)"])
        assertEquals(50, SfcParser().parse(r.sfc).lines.size)
    }

    @Test
    fun `用紙枠の判定は比率と形で決まり 全組合せで誤検出しない`() {
        val ratios = listOf(1.0, 1.2, Math.sqrt(2.0), 1.43, 1.5, 2.0)
        val shapes = listOf("rect4", "rect5closed", "triangle", "skewed")
        for (ratio in ratios) for (shape in shapes) {
            val w = 1000.0 * ratio; val h = 1000.0
            val v = when (shape) {
                "rect4" -> listOf(0.0 to 0.0, w to 0.0, w to h, 0.0 to h)
                "rect5closed" -> listOf(0.0 to 0.0, w to 0.0, w to h, 0.0 to h, 0.0 to 0.0)
                "triangle" -> listOf(0.0 to 0.0, w to 0.0, w to h)
                else -> listOf(0.0 to 0.0, w to 0.0, w to h, 10.0 to h)
            }
            val found = DxfToSfc.findSheetRect(DxfParseResult(lwPolylines = listOf(DxfLwPolyline(v, true, 7, "0"))))
            val expect = ratio == Math.sqrt(2.0) && (shape == "rect4" || shape == "rect5closed")
            assertEquals(expect, found != null, "ratio=$ratio shape=$shape")
        }
    }

    @Test
    fun `枠が無ければ全図形の範囲で縮尺を決め 何も除外しない`() {
        val src = DxfParseResult(lines = listOf(
            DxfLine(0.0, 0.0, 100000.0, 0.0, 7, "ROAD"), DxfLine(900000.0, 900000.0, 900010.0, 900010.0, 7, "ROAD")))
        val r = DxfToSfc.convert(src, "t", "t.sfc", now = fixed)
        assertEquals(emptyMap(), r.skipped)
    }

    @Test
    fun `図形が使う色番号は全て色定義で宣言されている(CADWell は未宣言の色を描かない)`() {
        for (aci in listOf(1, 2, 3, 4, 5, 6, 7, 9, 0, 255)) {
            val src = DxfParseResult(lines = listOf(DxfLine(0.0, 0.0, 10.0, 10.0, aci, "ROAD")))
            val sfc = DxfToSfc.convert(src, "t", "t.sfc", now = fixed).sfc
            val declared = Regex("""pre_defined_colour_feature\(\\'(\w+)\\'\)""").findAll(sfc).map { it.groupValues[1] }.toSet()
            val used = Regex("""line_feature\('\d+','(\d+)'""").find(sfc)!!.groupValues[1].toInt()
            // 納品の色: 赤(C-STR に畳まれる)だけ残り、他は白(A納図の自動修正と同じ、2026-11-04)
            assertEquals(if (DxfToSfc.aciToSxf(aci) == 2) 2 else 8, used, "aci=$aci")
            assertTrue(DxfToSfc.SXF_COLOUR_NAMES.getValue(used) in declared, "aci=$aci used=$used declared=$declared")
        }
    }

    @Test
    fun `輪郭は C-TTL の A1 標準線幅にそろい 紙の端の矩形は除かれ 余白不足だけが警告される`() {
        for (repr in listOf("lines", "rect4", "rect6")) for (margin in listOf(10.0, 15.0, 20.0, 25.0, 40.0)) {
            val r = DxfToSfc.convert(frameSource(margin, repr), "t", "t.sfc", now = fixed)
            val tag = "repr=$repr margin=$margin skipped=${r.skipped}"
            assertTrue(r.layers.contains("C-TTL"), tag)
            assertEquals(1, r.skipped["用紙の端の線/矩形を除去"], tag)
            val fm = r.frameMargins
            assertTrue(fm != null && fm.all { Math.abs(it - margin) < 0.01 }, "$tag margins=$fm")
            val f = DenshiNohinSfcChecker.checkContent(r.sfc)
            assertEquals(margin < 20.0, "E6-FRAME-MARGIN" in f.map { it.ruleId }, "$tag $f")
            assertTrue("E7-FRAME-WIDTH" !in f.map { it.ruleId }, "$tag $f")
            assertTrue("E7-FRAME-LAYER" !in f.map { it.ruleId }, "$tag $f")
            assertTrue("E6-FRAME-MISSING" !in f.map { it.ruleId }, "$tag $f")
        }
    }

    @Test
    fun `変換が出すレイヤ名は全て半角英数で 基準の形式に合う`() {
        val form = Regex("^[SDCM]-[A-Z]{3}(-[A-Z0-9]+)?$")
        for ((src, std) in DenshiLayerMap.DEFAULT) {
            assertTrue(std.all { it.code in 0x21..0x7E }, "src=$src std=$std")
            assertTrue(form.matches(std), "src=$src std=$std")
        }
    }

    @Test
    fun `円弧の向きの印は 0=反時計回り 1=時計回り で 書き出しと読み込みが一致する`() {
        for ((s0, e0) in listOf(0.0 to 90.0, 10.0 to 100.0, 270.0 to 30.0, 332.0 to 297.0)) {
            val src = DxfParseResult(arcs = listOf(com.jpaver.trianglelist.dxf.DxfArc(0.0, 0.0, 300.0, s0, e0, 7, "ROAD")))
            val sfc = DxfToSfc.convert(src, "t", "t.sfc", now = fixed).sfc
            // 書き出し: 向きの印は 0 (反時計回り、始角→終角)
            assertTrue(Regex("""arc_feature\('\d+','\d+','\d+','\d+','[^']*','[^']*','[^']*','0','""").containsMatchIn(sfc), "s=$s0 e=$e0")
            val back = SfcParser().parse(sfc).arcs.single()
            assertEquals(s0, back.startAngle, 1e-3, "s=$s0 e=$e0")
            assertEquals(e0, back.endAngle, 1e-3, "s=$s0 e=$e0")
            // 向きの印だけ 1(時計回り) に替えると、同じ弧を反時計回りで表した始終が入れ替わる
            val cw = sfc.replace("','0','", "','1','")
            val backCw = SfcParser().parse(cw).arcs.single()
            assertEquals(e0, backCw.startAngle, 1e-3, "cw s=$s0 e=$e0")
            assertEquals(s0, backCw.endAngle, 1e-3, "cw s=$s0 e=$e0")
        }
    }

    @Test
    fun `図形のレイヤは 輪郭と枠は C-TTL 系 赤は C-STR それ以外は C-BGD の4種に畳まれる`() {
        val stds = (DenshiLayerMap.DEFAULT.values + listOf("C-DOC", "C-DCR", "C-MTR", "C-BMK", "C-BYP", "C-SUV")).toSet()
        for (std in stds) for (colour in 1..16) {
            val f = DenshiLayerMap.fold(std, colour)
            val expect = when {
                std == "C-TTL" || std == "C-TTL-FRAM" -> std
                colour == 2 -> "C-STR"
                else -> "C-BGD"
            }
            assertEquals(expect, f, "std=$std colour=$colour")
            assertTrue(f in DenshiLayerMap.DELIVERED_LAYERS, "std=$std colour=$colour")
        }
    }

    @Test
    fun `変換した SFC のレイヤは赤の有無で C-STR の有無が決まり 4種の外には出ない`() {
        for (red in listOf(true, false)) for (src in listOf("ROAD", "AREA_TABLE", "DIMENSION", "TEXT", "SURVEY_POINT", "PAVEMENT_HATCH")) {
            val s = DxfParseResult(lines = listOf(DxfLine(0.0, 0.0, 10.0, 10.0, if (red) 1 else 7, src), DxfLine(0.0, 0.0, 5.0, 5.0, 7, src)))
            val r = DxfToSfc.convert(s, "t", "t.sfc", now = fixed)
            assertTrue(r.layers.all { it in DenshiLayerMap.DELIVERED_LAYERS }, "src=$src red=$red layers=${r.layers}")
            assertEquals(red, "C-STR" in r.layers, "src=$src red=$red layers=${r.layers}")
            assertTrue("C-BGD" in r.layers, "src=$src red=$red layers=${r.layers}")
        }
    }

    @Test
    fun `空の図面は空文字を返す`() {
        assertEquals("", DxfToSfc.convert(DxfParseResult(), "t", "t.sfc", now = fixed).sfc)
    }
}
