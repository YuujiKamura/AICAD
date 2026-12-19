
import com.jpaver.trianglelist.agent.AgentEdit
import com.jpaver.trianglelist.agent.AgentLayers
import com.jpaver.trianglelist.agent.Parts
import com.jpaver.trianglelist.agent.TextOverlap
import com.jpaver.trianglelist.dxf.DxfText
import com.jpaver.trianglelist.dxf.DxfLine
import com.jpaver.trianglelist.dxf.DxfLwPolyline
import kotlin.test.assertFailsWith
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AgentEditTest {

    private fun reset() { AgentLayers.clearAll() }

    @Test fun `テキストを掴んで動かせる`() {
        reset()
        AgentLayers.claim("L", "a")
        AgentLayers.add("L", Parts.build("text", mapOf("x" to "100", "y" to "50", "t" to "作業帯", "h" to "3.5"), "L")!!)
        val i = AgentEdit.hitTest(101.0, 51.0, 5.0)
        assertNotNull(i, "テキストの上をクリックしたら当たること")
        AgentEdit.move(i, 10.0, -4.0)
        val t = AgentLayers.flat()[i].second as DxfText
        assertEquals(110.0, t.x, 1e-9)
        assertEquals(46.0, t.y, 1e-9)
    }

    @Test fun `テキストを書き換えられる`() {
        reset()
        AgentLayers.claim("L", "a")
        AgentLayers.add("L", Parts.build("text", mapOf("x" to "0", "y" to "0", "t" to "旧"), "L")!!)
        assertEquals("旧", AgentEdit.textOf(0))
        AgentEdit.setText(0, "新しい文字")
        assertEquals("新しい文字", AgentEdit.textOf(0))
    }

    @Test fun `線を掴んで動かせる`() {
        reset()
        AgentLayers.claim("L", "a")
        AgentLayers.add("L", Parts.build("line", mapOf("x1" to "0", "y1" to "0", "x2" to "100", "y2" to "0"), "L")!!)
        val i = AgentEdit.hitTest(50.0, 1.0, 3.0)
        assertNotNull(i, "線の近傍をクリックしたら当たること")
        AgentEdit.move(i, 0.0, 20.0)
        val l = AgentLayers.flat()[i].second as DxfLine
        assertEquals(20.0, l.y1, 1e-9)
        assertEquals(20.0, l.y2, 1e-9)
    }

    @Test fun `離れた位置をクリックしても掴まない`() {
        reset()
        AgentLayers.claim("L", "a")
        AgentLayers.add("L", Parts.build("line", mapOf("x1" to "0", "y1" to "0", "x2" to "100", "y2" to "0"), "L")!!)
        assertNull(AgentEdit.hitTest(50.0, 999.0, 3.0))
    }

    @Test fun `削除するとflatから消える`() {
        reset()
        AgentLayers.claim("L", "a")
        AgentLayers.add("L", Parts.build("line", mapOf("x1" to "0", "y1" to "0", "x2" to "10", "y2" to "0"), "L")!!)
        AgentLayers.add("L", Parts.build("line", mapOf("x1" to "0", "y1" to "5", "x2" to "10", "y2" to "5"), "L")!!)
        assertEquals(2, AgentLayers.flat().size)
        AgentEdit.deleteAt(0)
        assertEquals(1, AgentLayers.flat().size)
        assertEquals(5.0, (AgentLayers.flat()[0].second as DxfLine).y1, 1e-9)
    }

    @Test fun `他エージェントのレイヤは掴めるが所有権は奪えない`() {
        reset()
        assertTrue(AgentLayers.claim("X", "a1"))
        assertTrue(!AgentLayers.claim("X", "a2"), "別エージェントは同じレイヤを取れない")
        assertTrue(AgentLayers.claim("X", "a1"), "同一エージェントは再取得できる")
    }

    @Test fun `島は点の並びどおりの閉じた多角形になる`() {
        val e = Parts.build("island", mapOf("pts" to "0,0 10,0 10,5.5;0,5"), "島")!!.single() as DxfLwPolyline
        assertEquals(listOf(0.0 to 0.0, 10.0 to 0.0, 10.0 to 5.5, 0.0 to 5.0), e.vertices)
        assertTrue(e.isClosed)
    }

    @Test fun `島は3点未満なら理由つきで断る`() {
        val err = assertFailsWith<IllegalArgumentException> { Parts.build("island", mapOf("pts" to "0,0 1,1"), "島") }
        assertTrue(err.message!!.contains("3点以上"))
    }

    @Test fun `書き出した島は AcDbPolyline の印つきで、読み戻すと同じ形`() {
        val island = Parts.build("island", mapOf("pts" to "0,0 10,0 10,5.5 0,5", "color" to "1"), "島")!!.single() as DxfLwPolyline
        val text = com.jpaver.trianglelist.agent.exportDxf(com.jpaver.trianglelist.dxf.DxfParseResult(lwPolylines = listOf(island)))
        val lines = text.lines()
        val at = lines.indexOf("LWPOLYLINE")
        val body = lines.drop(at).takeWhile { it != "ENDSEC" }
        assertTrue(body.windowed(2).any { it == listOf("100", "AcDbEntity") })
        assertTrue(body.windowed(2).any { it == listOf("100", "AcDbPolyline") })
        val back = com.jpaver.trianglelist.dxf.DxfParser().parse(text).lwPolylines.single()
        assertEquals(island.vertices, back.vertices)
        assertEquals("島", back.layer)
        assertTrue(back.isClosed)
    }

    @Test fun `書き出しは版 AC1015 で、線・円・文字も読み戻すと同じ`() {
        val src = com.jpaver.trianglelist.dxf.DxfParseResult(
            lines = listOf(DxfLine(0.0, 0.0, 3.0, 4.0, 3, "方眼")),
            circles = listOf(com.jpaver.trianglelist.dxf.DxfCircle(1.0, 2.0, 0.5, 5, "誘導員")),
            texts = listOf(DxfText(7.0, 8.0, "B", 1.5, 0.0, 5, 0, 0, "誘導員")),
        )
        val text = com.jpaver.trianglelist.agent.exportDxf(src)
        assertTrue(text.lines().windowed(4).any { it == listOf("9", "\$ACADVER", "1", "AC1015") })
        for (sub in listOf("AcDbLine", "AcDbCircle", "AcDbText")) assertTrue(text.contains("100\n$sub\n"), sub)
        val back = com.jpaver.trianglelist.dxf.DxfParser().parse(text)
        assertEquals(src.lines, back.lines)
        assertEquals(src.circles, back.circles)
        assertEquals(listOf("B" to "誘導員"), back.texts.map { it.text to it.layer })
        assertEquals(7.0 to 8.0, back.texts.single().let { it.x to it.y })
    }

    @Test fun `島は掴んで丸ごと動かせる`() {
        reset()
        AgentLayers.claim("島", "a")
        AgentLayers.add("島", Parts.build("island", mapOf("pts" to "0,0 10,0 10,10 0,10"), "島")!!)
        AgentEdit.move(0, 2.0, -1.0)
        val e = AgentLayers.flat()[0].second as DxfLwPolyline
        assertEquals(2.0 to -1.0, e.vertices.first())
    }

    // 線の太さ w(SXF 線幅番号) は line / circle / island に付き、DXF には 370(1/100mm) で書く。w=0 は書かない
    @Test fun partLineWidthAllKindsAndExport() {
        val mm = listOf(13, 18, 25, 35, 50, 70, 100, 140, 200)
        for (kind in listOf("line", "circle", "island")) for (w in 0..9) {
            val a = mapOf("x1" to "0", "y1" to "0", "x2" to "1", "y2" to "1", "x" to "0", "y" to "0", "r" to "1",
                "pts" to "0,0 1,0 0,1", "w" to "$w")
            val e = Parts.build(kind, a, "L")!!.single()
            val lw = when (e) { is DxfLine -> e.lineWidth; is com.jpaver.trianglelist.dxf.DxfCircle -> e.lineWidth
                is DxfLwPolyline -> e.lineWidth; else -> error("$e") }
            assertEquals(w, lw, "$kind w=$w")
            val r = com.jpaver.trianglelist.dxf.DxfParseResult(
                lines = listOfNotNull(e as? DxfLine), circles = listOfNotNull(e as? com.jpaver.trianglelist.dxf.DxfCircle),
                lwPolylines = listOfNotNull(e as? DxfLwPolyline))
            val text = com.jpaver.trianglelist.agent.exportDxf(r)
            val nl = '\u000A'
            if (w == 0) assertTrue("${nl}370$nl" !in text, "$kind w=0")
            else assertTrue("${nl}370$nl${mm[w - 1]}$nl" in text, "$kind w=$w")
        }
    }

    // 縮尺の無い図面の画面の線: 0 と細い線は 1px、0.5mm 2px、1.0mm 4px、2.0mm 8px
    @Test fun screenPxFromSxfWidth() {
        val px = (0..10).map { com.jpaver.trianglelist.cadview.PaperStroke.screenPx(it) }
        assertEquals(listOf(1.0, 1.0, 1.0, 1.0, 1.0, 2.0, 3.0, 4.0, 6.0, 8.0, 1.0), px)
    }

    // AICAD は図面を DXF に書いて読み直すので、線幅は書いて読んでも同じ番号に戻る
    @Test fun lineWidthSurvivesDxfRoundTrip() {
        for (kind in listOf("line", "circle", "island")) for (w in 0..9) {
            val a = mapOf("x1" to "0", "y1" to "0", "x2" to "1", "y2" to "1", "x" to "0", "y" to "0", "r" to "1",
                "pts" to "0,0 1,0 0,1", "w" to "$w")
            val e = Parts.build(kind, a, "L")!!.single()
            val r = com.jpaver.trianglelist.dxf.DxfParseResult(
                lines = listOfNotNull(e as? DxfLine), circles = listOfNotNull(e as? com.jpaver.trianglelist.dxf.DxfCircle),
                lwPolylines = listOfNotNull(e as? DxfLwPolyline))
            val back = com.jpaver.trianglelist.dxf.DxfParser().parse(com.jpaver.trianglelist.agent.exportDxf(r))
            val lw = back.lines.map { it.lineWidth } + back.circles.map { it.lineWidth } + back.lwPolylines.map { it.lineWidth }
            assertEquals(listOf(w), lw, "$kind w=$w")
        }
    }

    // 誘導員の円は r で大きさが決まり、字も同じ割合で縮む。r<=0 は断る
    @Test fun guardRadiusScalesCircleAndLetter() {
        for (r in listOf(0.5, 1.0, 1.2, 2.2, 3.0)) for (k in listOf("A", "B")) {
            val out = Parts.build("guard", mapOf("x" to "10", "y" to "20", "k" to k, "r" to "$r"), "誘導員")!!
            val c = out.filterIsInstance<com.jpaver.trianglelist.dxf.DxfCircle>().single()
            val t = out.filterIsInstance<DxfText>().single()
            assertEquals(r, c.radius, 1e-9)
            assertEquals(2.5 * r / 2.2, t.height, 1e-9)
            assertEquals(k, t.text)
            assertTrue(Math.hypot(t.x - 10.0, t.y - 20.0) < r, "字は円の中 r=$r")
        }
        val d = Parts.build("guard", mapOf("x" to "0", "y" to "0"), "L")!!.filterIsInstance<com.jpaver.trianglelist.dxf.DxfCircle>().single()
        assertEquals(2.2, d.radius, 1e-9)
        for (bad in listOf("0", "-1")) assertFailsWith<IllegalArgumentException> { Parts.build("guard", mapOf("x" to "0", "y" to "0", "r" to bad), "L") }
    }

    @Test fun labelBoxGeneratesWhiteHatchAndSurvivesDxfRoundTrip() {
        reset()
        AgentLayers.claim("STATIONS", "a")
        val ents = Parts.build("label_box", mapOf("x" to "10", "y" to "20", "t" to "No.1 (W=3.25m)", "h" to "1.25", "rot" to "-48.5", "align" to "right"), "STATIONS")!!
        val hatch = ents.filterIsInstance<com.jpaver.trianglelist.dxf.DxfHatch>().single()
        // 2026-12-19 037be9e: CADWe'll で読めるよう札はクリーム色（ACI 51 / 0xFFFFDC）、字は左下基準（配置コードを書かない）
        assertEquals(0xFFFFDC, hatch.trueColor)
        assertEquals(51, hatch.color)
        assertEquals(4, hatch.vertices.size)
        val txt = ents.filterIsInstance<DxfText>().single()
        assertEquals(-48.5, txt.rotation, 1e-9)
        assertEquals(0, txt.alignH)
        assertEquals(0, txt.alignV)
        // 字の基準点は札の中にある（右寄せ指定でも札の外へ出ない）
        assertTrue(TextOverlap.overlaps(hatch.vertices, listOf(txt.x to txt.y, txt.x + 1e-9 to txt.y)))

        AgentLayers.add("STATIONS", ents)
        val merged = AgentLayers.merge(null)
        assertEquals(1, merged.hatches.size)
        val back = com.jpaver.trianglelist.dxf.DxfParser().parse(com.jpaver.trianglelist.agent.exportDxf(merged))
        assertEquals(1, back.hatches.size)
        assertEquals(0xFFFFDC, back.hatches.single().trueColor)
        assertEquals(4, back.hatches.single().vertices.size)
        assertEquals("No.1 (W=3.25m)", back.texts.single().text)
    }

    @Test fun stationCalloutAndSpanDimAlignAlongCrossSection() {
        // 斜め45度の道路上の測点・延長旗揚げ
        val st = Parts.build("station_callout", mapOf(
            "x1" to "10", "y1" to "0", "x2" to "0", "y2" to "10",
            "t" to "No.3+8.9 (W=3.25m)", "dn" to "2.2", "du" to "-0.6"
        ), "STATIONS")!!
        assertTrue(st.any { it is DxfLine })
        assertTrue(st.any { it is DxfLwPolyline && !it.isClosed }) // knee leader
        val stText = st.filterIsInstance<DxfText>().single()
        assertEquals(-45.0, stText.rotation, 1e-6)

        val dim = Parts.build("span_dim", mapOf(
            "x1" to "0", "y1" to "0", "x2" to "10", "y2" to "10",
            "t" to "L=14.1m 平均W=3.25m", "off" to "5.0", "side" to "-1", "perp" to "1"
        ), "DIM_WIDTH")!!
        assertEquals(6, dim.filterIsInstance<DxfLine>().size) // 2 ext + 1 dim + 2 ticks + 1 callout
        val dimText = dim.filterIsInstance<DxfText>().single()
        assertEquals(-45.0, dimText.rotation, 1e-6)
        assertEquals(0, dimText.alignH)
    }
}
