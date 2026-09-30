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
    fun `01_平面図_tfvから全テキストと朱書きが正しく抽出される`() {
        if (!planTfvFile.exists()) return

        val parser = TfvParser()
        val result = parser.parse(planTfvFile)

        // 1. テキスト件数検証 (200件以上)
        assertTrue(result.texts.size >= 200, "Text count should be >= 200, but was ${result.texts.size}")

        // 2. 朱書きキーワードの検証
        val redTexts = result.texts.filter { it.color == 1 && it.layer == "REDLINE" }
        assertTrue(redTexts.isNotEmpty(), "Redline texts must exist")

        val redKeywords = listOf("262.4", "1847.1", "512.8", "〃", "設計照査", "+9.50", "+11.9")
        for (kw in redKeywords) {
            val found = redTexts.any { it.text.contains(kw) }
            assertTrue(found, "Redline keyword '$kw' must be found in REDLINE texts")
        }

        // 3. 測点緑色テキストの検証
        val greenTexts = result.texts.filter { it.color == 3 && it.layer == "SURVEY" }
        assertTrue(greenTexts.isNotEmpty(), "Survey green texts must exist")
        assertTrue(greenTexts.any { it.text.contains("NO.21") }, "NO.21 must be green survey text")

        // 4. 線分ジオメトリの検証 (1500本以上)
        assertTrue(result.lines.size >= 1500, "Total lines should be >= 1500, but was ${result.lines.size}")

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

        // 道路線分 (ROAD: 1000本以上)
        val roadLines = result.lines.filter { it.layer == "ROAD" }
        assertTrue(roadLines.size >= 1000, "Road lines should be >= 1000, but was ${roadLines.size}")

        // 5. 円シンボルエンティティ (500個以上)
        assertTrue(result.circles.size >= 500, "Circle count should be >= 500, but was ${result.circles.size}")

        // 6. 縮尺の検証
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
}
