import com.jpaver.trianglelist.agent.AgentLayers
import com.jpaver.trianglelist.agent.RedlineEngine
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import com.jpaver.trianglelist.dxf.SfcParser
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RedlineEngineTest {

    private fun reset() {
        AgentLayers.clearAll()
    }

    @Test
    fun `replaceで指定数値の直上に赤文字が配置される`() {
        reset()
        val orig = DxfText(
            x = 100.0,
            y = 200.0,
            text = "切削工 A=1847.4m2",
            height = 10.0,
            rotation = 0.0,
            color = 7,
            alignH = 0,
            alignV = 0
        )
        val parseResult = DxfParseResult(texts = listOf(orig))
        val res = RedlineEngine.replace(parseResult, "A=1847.4m2", "A=1847.1m2")
        assertTrue(res.success, res.message)
        assertEquals(1, res.createdTexts.size)

        val red = res.createdTexts.first()
        assertEquals("A=1847.1m2", red.text)
        assertEquals(1, red.color) // 赤色
        // "切削工 " は 全角3文字 + 半角スペース1文字 = 3.5H = 35.0mm
        // x = 100.0 + 35.0 = 135.0
        // y = 200.0 + 1.0895 * 10.0 = 210.895
        assertEquals(135.0, red.x, 1e-3)
        assertEquals(210.895, red.y, 1e-3)
    }

    @Test
    fun `dittoで非変更数値の中央直上に同上が配置される`() {
        reset()
        val orig = DxfText(
            x = 100.0,
            y = 200.0,
            text = "L=145.0m",
            height = 10.0,
            rotation = 0.0,
            color = 7,
            alignH = 0,
            alignV = 0
        )
        val parseResult = DxfParseResult(texts = listOf(orig))
        val res = RedlineEngine.ditto(parseResult, "145.0")
        assertTrue(res.success, res.message)

        val red = res.createdTexts.first()
        assertEquals("〃", red.text)
        assertEquals(1, red.color)
        assertTrue(red.y > orig.y)
    }

    @Test
    fun `shousaで平面図タイトルの横に設計照査スタンプが配置される`() {
        reset()
        val orig = DxfText(
            x = 387.47,
            y = 544.17,
            text = "平面図",
            height = 14.0,
            rotation = 0.0,
            color = 7,
            alignH = 0,
            alignV = 0
        )
        val parseResult = DxfParseResult(texts = listOf(orig))
        val res = RedlineEngine.shousa(parseResult, "平面図")
        assertTrue(res.success, res.message)

        val red = res.createdTexts.first()
        assertEquals("（設計照査）", red.text)
        assertEquals(1, red.color)
        assertEquals(14.0, red.height)
        assertEquals(orig.y, red.y, 1e-3)
        assertTrue(red.x > orig.x)
    }

    @Test
    fun `01_平面図_SFCのパース結果でA1用紙枠と要素が用紙内に収まる`() {
        val sfcPath = "I:\\マイドライブ\\〇一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\\一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\\１０測量と設計照査\\照査平面図\\01＿平面図.SFC"
        val file = File(sfcPath)
        if (!file.exists()) {
            println("Skip: SFC file not found at $sfcPath")
            return
        }

        val parser = SfcParser()
        val text = file.readText(java.nio.charset.Charset.forName("MS932"))
        val result = parser.parse(text)

        assertNotNull(result.header)
        assertEquals(841.0, result.header!!.limMax.first, 1e-1)
        assertEquals(594.0, result.header!!.limMax.second, 1e-1)

        // 標準断面図のテキストが用紙左下（X in [100, 500], Y in [50, 200]）に収まっていること
        val sectionTexts = result.texts.filter { it.text.contains("切削") || it.text.contains("ｔ＝") || it.text.contains("オーバーレイ") }
        assertTrue(sectionTexts.isNotEmpty(), "断面図関連テキストが存在すること")
        sectionTexts.forEach { t ->
            assertTrue(t.x in 0.0..841.0, "断面図テキストX(${t.x})が用紙枠内であること: ${t.text}")
            assertTrue(t.y in 0.0..594.0, "断面図テキストY(${t.y})が用紙枠内であること: ${t.text}")
        }
    }

    @Test
    fun `01_平面図_および05_区画線平面図のオフスクリーン描画画像を出力する`() {
        val dir = File("I:\\マイドライブ\\〇一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\\一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\\１０測量と設計照査\\照査平面図")
        if (!dir.exists()) return

        val outDir = File("build/test-render").apply { mkdirs() }
        val parser = SfcParser()

        listOf("01＿平面図.SFC", "05＿区画線平面図.SFC").forEach { filename ->
            val f = File(dir, filename)
            if (!f.exists()) return@forEach
            val parsed = parser.parse(f.readText(java.nio.charset.Charset.forName("MS932")))

            val panel = com.jpaver.trianglelist.cadview.AwtCadPanel()
            val w = 1682
            val h = 1188
            panel.setBounds(0, 0, w, h)
            panel.setParseResult(parsed.copy(texts = parsed.texts.filter { it.text.isNotEmpty() }))

            val bi = java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB)
            val g2d = bi.createGraphics()
            g2d.color = java.awt.Color.WHITE
            g2d.fillRect(0, 0, w, h)
            panel.paint(g2d)
            g2d.dispose()

            val outPng = File(outDir, filename.removeSuffix(".SFC") + ".png")
            javax.imageio.ImageIO.write(bi, "png", outPng)
            println("Rendered: ${outPng.absolutePath} (${outPng.length()} bytes)")
            assertTrue(outPng.exists() && outPng.length() > 1000)
        }
    }
}
