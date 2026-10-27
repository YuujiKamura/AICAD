import com.jpaver.trianglelist.dxf.TfvParser
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TfvParserTest {

    private val planTfvFile = File("""I:\マイドライブ\〇一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\１０測量と設計照査\照査平面図\01＿平面図.tfv""")
    private val linePlanTfvFile = File("""I:\マイドライブ\〇一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\１０測量と設計照査\照査平面図\05＿区画線平面図.tfv""")

    @Test
    fun `01_平面図_tfvから全ジオメトリ_ポリライン_円弧_テキスト_色が正しく抽出される`() {
        if (!planTfvFile.exists()) return

        val parser = TfvParser()
        val result = parser.parse(planTfvFile)

        // 1. テキスト件数検証 (200件以上)
        assertTrue(result.texts.size >= 200, "Text count should be >= 200, but was ${result.texts.size}")

        // 2. 朱書きキーワードの検証
        val redTexts = result.texts.filter { it.color == 1 && it.layer == "REDLINE" }
        assertTrue(redTexts.isNotEmpty(), "Redline texts must exist")

        val redKeywords = listOf("262.4", "1847.4", "512.9", "〃", "設計照査", "+9.50", "+11.9")
        for (kw in redKeywords) {
            val found = redTexts.any { it.text.contains(kw) }
            assertTrue(found, "Redline keyword '$kw' must be found in REDLINE texts")
        }

        // 3. 測点緑色テキストの検証
        val greenTexts = result.texts.filter { it.color == 3 && it.layer == "SURVEY" }
        assertTrue(greenTexts.isNotEmpty(), "Survey green texts must exist")
        assertTrue(greenTexts.any { it.text.contains("NO.21") }, "NO.21 must be green survey text")

        // 4. テキストのアライメント検証 (下中央・中央合わせが正しく反映されていること)
        val centerAlignedTexts = result.texts.filter { it.alignH == 1 || it.alignV == 1 || it.alignV == 2 }
        assertTrue(centerAlignedTexts.isNotEmpty(), "Texts with non-default alignment must exist")
        val bcTexts = result.texts.filter { it.alignH == 1 && it.alignV == 1 } // Bottom-Center
        assertTrue(bcTexts.isNotEmpty(), "Bottom-Center aligned texts must exist")

        // 5. 線分ジオメトリの検証 (3000本以上)
        assertTrue(result.lines.size >= 3000, "Total lines should be >= 3000, but was ${result.lines.size}")

        // ハッチング線 (80本以上)
        val hatchLines = result.lines.filter { it.layer == "HATCH" }
        assertTrue(hatchLines.size >= 80, "Hatch lines should be >= 80, but was ${hatchLines.size}")
        for (line in hatchLines) {
            assertEquals(1, line.color, "Hatch line must be red")
            assertTrue(line.x1 > 1000.0 && line.y1 > 1000.0, "Hatch point 1 must not jump to origin")
            assertTrue(line.x2 > 1000.0 && line.y2 > 1000.0, "Hatch point 2 must not jump to origin")
            val len = kotlin.math.hypot(line.x2 - line.x1, line.y2 - line.y1)
            assertTrue(len in 10.0..25000.0, "Hatch line length must be within road width (len=$len)")
        }

        // 6. ポリラインジオメトリの検証 (地籍外形線・境界線: 300本以上)
        assertTrue(result.lwPolylines.size >= 300, "Polyline count should be >= 300, but was ${result.lwPolylines.size}")
        // ポリラインの頂点数検証
        val polyWithManyVerts = result.lwPolylines.filter { it.vertices.size >= 10 }
        assertTrue(polyWithManyVerts.isNotEmpty(), "Polylines with 10+ vertices (boundary contours) must exist")

        // 7. 円弧ジオメトリの検証 (カーブ・交差点アール: 400個以上)
        assertTrue(result.arcs.size >= 400, "Arc count should be >= 400, but was ${result.arcs.size}")
        for (arc in result.arcs) {
            assertTrue(arc.radius in 1.0..100000.0, "Arc radius must be valid")
            assertTrue(arc.startAngle in 0.0..360.0, "Arc startAngle must be in 0..360")
            assertTrue(arc.endAngle in 0.0..360.0, "Arc endAngle must be in 0..360")
        }

        // 8. 円シンボルエンティティ (700個以上)
        assertTrue(result.circles.size >= 700, "Circle count should be >= 700, but was ${result.circles.size}")

        // 9. 多様な色の検証 (白・赤・緑・シアン等が存在すること)
        val allColors = (result.lines.map { it.color } + result.lwPolylines.map { it.color } + result.arcs.map { it.color } + result.texts.map { it.color }).toSet()
        assertTrue(allColors.contains(1), "Red color must be present")
        assertTrue(allColors.contains(3), "Green color must be present")
        assertTrue(allColors.contains(4), "Cyan color must be present")
        assertTrue(allColors.contains(7), "White color must be present")

        // 10. 縮尺の検証
        assertEquals(500f, result.drawingScaleDenominator, "Drawing scale denominator should be 500")
    }

    @Test
    fun `05_区画線平面図_tfvから全テキストと朱書きが正しく抽出される`() {
        if (!linePlanTfvFile.exists()) return

        val parser = TfvParser()
        val result = parser.parse(linePlanTfvFile)

        // テキスト件数検証 (200件以上)
        assertTrue(result.texts.size >= 200, "Text count should be >= 200, but was ${result.texts.size}")

        // 朱書きの「〃」(同上) が多数抽出されること
        val dittos = result.texts.filter { it.text == "〃" && it.color == 1 }
        assertTrue(dittos.size >= 10, "Ditto count should be >= 10 in line plan, but was ${dittos.size}")

        // 線分件数検証 (1000本以上)
        assertTrue(result.lines.size >= 1000, "Total lines should be >= 1000, but was ${result.lines.size}")

        // 円シンボルエンティティ (500個以上)
        assertTrue(result.circles.size >= 500, "Circle count should be >= 500, but was ${result.circles.size}")
    }

    @Test
    fun `01_平面図_tfvのオフスクリーン描画画像を出力して検証する`() {
        if (!planTfvFile.exists()) return

        val parser = TfvParser()
        val result = parser.parse(planTfvFile)

        val outDir = File("build/test-render").apply { mkdirs() }
        val panel = com.jpaver.trianglelist.cadview.AwtCadPanel()
        val w = 1682
        val h = 1188
        panel.setBounds(0, 0, w, h)
        panel.setParseResult(result.copy(texts = result.texts.filter { it.text.isNotEmpty() }))

        val bi = java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val g2d = bi.createGraphics()
        g2d.color = java.awt.Color.WHITE
        g2d.fillRect(0, 0, w, h)
        panel.paint(g2d)
        g2d.dispose()

        val outPng = File(outDir, "01＿平面図_tfv.png")
        javax.imageio.ImageIO.write(bi, "png", outPng)
        println("Rendered TFV: ${outPng.absolutePath} (${outPng.length()} bytes)")
        assertTrue(outPng.exists() && outPng.length() > 50000, "Rendered TFV PNG must be valid and substantial")
    }

    private val jisshiDir = File("""I:\マイドライブ\〇一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\１９実施数量""")

    @Test
    fun `実施_第1号_平面図_tfvの実施朱書きが赤で抽出される`() {
        val f = File(jisshiDir, "実施_第1号_平面図.tfv")
        if (!f.exists()) return
        val red = TfvParser().parse(f).texts.filter { it.color == 1 }.map { it.text }
        for (kw in listOf("施工延長　L=262.8m", "A=1850.7m2", "L=517.0m", "L=54.0m", "L=70.2m", "EP（NO.34  +12.25）", "KBM.3 H=48.016 (-69mm)")) {
            assertTrue(red.contains(kw), "red text '$kw' must exist: $red")
        }
        assertTrue(red.none { it.contains("262.4") || it.contains("1847.4m2") && it.startsWith("A=") || it.contains("+11.94") }, "照査値が残っていないこと")
    }

    @Test
    fun `実施_第5号_区画線平面図_tfvの実施朱書きが赤で抽出される`() {
        val f = File(jisshiDir, "実施_第5号_区画線平面図.tfv")
        if (!f.exists()) return
        val texts = TfvParser().parse(f).texts
        val red = texts.filter { it.color == 1 }.map { it.text }
        for (kw in listOf("L=256m+257m+1m+1.5m×2列=517.0m", "L=8.15m", "L=6.0m", "L=6.0m×8本=48.0m", "EP（NO.34+12.25）")) {
            assertTrue(red.contains(kw), "red text '$kw' must exist: $red")
        }
        assertTrue(texts.any { it.text == "実施" }, "表題欄上の実施表記")
        assertEquals(9, red.count { it == "〃" }, "変更のない項目は〃のまま")
    }
}
