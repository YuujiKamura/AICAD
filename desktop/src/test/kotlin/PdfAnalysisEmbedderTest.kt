import com.jpaver.trianglelist.dxf.TfvDecoder
import com.jpaver.trianglelist.pdf.PdfAnalysisEmbedder
import com.jpaver.trianglelist.pdf.PdfCadAligner
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.common.PDRectangle
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PdfAnalysisEmbedderTest {

    private val realPdfFile = File("""I:\マイドライブ\〇一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\１０測量と設計照査\01 照査時_第1号_平面図.pdf""")
    private val realTfvFile = File("""I:\マイドライブ\〇一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\１０測量と設計照査\照査平面図\01＿平面図.tfv""")

    @Test
    fun `PDFメタデータの埋め込みと読み出しが完全な往復で動作する`() {
        val outDir = File("build/test-embed").apply { mkdirs() }
        val testPdf = File(outDir, "test_document.pdf")

        // 1. ダミーPDFを生成
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A3)
            doc.addPage(page)
            doc.save(testPdf)
        }
        assertTrue(testPdf.exists())

        val embedder = PdfAnalysisEmbedder()

        // 2. 初期状態ではメタデータなし
        val initialData = embedder.read(testPdf)
        assertEquals(null, initialData, "Initial PDF must have no embedded metadata")

        // 3. メタデータを抽出・作成して埋め込み
        val rawData = embedder.extractRawAnalysis(testPdf, drawingTitle = "テスト図面")
        val embeddedPdf = File(outDir, "test_document_embedded.pdf")
        embedder.embed(testPdf, rawData.copy(registrationOffsetDx = -46, registrationOffsetDy = 6), embeddedPdf)
        assertTrue(embeddedPdf.exists())

        // 4. 埋め込んだPDFからメタデータを再読み出し (Round-Trip)
        val readData = embedder.read(embeddedPdf)
        assertNotNull(readData, "Embedded metadata must be successfully read back")
        assertEquals("2.0", readData.version)
        assertEquals("テスト図面", readData.drawingTitle)
        assertEquals(-46, readData.registrationOffsetDx)
        assertEquals(6, readData.registrationOffsetDy)
        assertEquals(rawData.pageWidthPt, readData.pageWidthPt, 1e-3)
        assertEquals(rawData.pageHeightPt, readData.pageHeightPt, 1e-3)

        // 5. PDFが破損せず正常にPDFBoxで開けることを検証
        Loader.loadPDF(embeddedPdf).use { doc ->
            assertEquals(1, doc.numberOfPages)
            val info = doc.documentInformation
            assertNotNull(info.getCustomMetadataValue(PdfAnalysisEmbedder.METADATA_KEY))
        }
    }

    @Test
    fun `実現場PDFの解析結果を埋め込み_AICAD内部でCADとの突合が即座に実行できる`() {
        if (!realPdfFile.exists() || !realTfvFile.exists()) return

        val outDir = File("build/test-embed").apply { mkdirs() }
        val workPdf = File(outDir, "01＿平面図_with_metadata.pdf")

        val embedder = PdfAnalysisEmbedder()

        // 1. 下処理データを抽出して作業用PDFに埋め込み
        val analysis = embedder.extractRawAnalysis(realPdfFile)
        embedder.embed(realPdfFile, analysis, workPdf)
        assertTrue(workPdf.exists())

        // 2. 埋め込まれたメタデータを瞬時に読み出し
        val cachedAnalysis = embedder.read(workPdf)
        assertNotNull(cachedAnalysis)
        assertTrue(cachedAnalysis.words.size >= 50, "Extracted words count should be >= 50, was ${cachedAnalysis.words.size}")
        assertTrue(cachedAnalysis.keywords["平面図"] == true)
        assertTrue(cachedAnalysis.keywords["262.4"] == true)

        // セマンティック・グルーピングとトークン節約の検証
        println("=== 階層的セマンティック・グルーピング検証 ===")
        println("Total Words: ${cachedAnalysis.words.size}")
        println("Total Semantic Groups: ${cachedAnalysis.groups.size}")
        println("Raw Token Estimate: ${cachedAnalysis.totalRawTokensEstimate} tokens")
        println("Grouped Token Estimate: ${cachedAnalysis.totalGroupedTokensEstimate} tokens")
        println("Token Savings: ${"%.1f".format(cachedAnalysis.tokenSavingsPercent)}% 削減！")

        assertTrue(cachedAnalysis.groups.isNotEmpty(), "Semantic groups must be generated")
        assertTrue(cachedAnalysis.tokenSavingsPercent >= 80.0, "Token savings must be at least 80%")

        val titleGroup = cachedAnalysis.groups.find { it.groupType == com.jpaver.trianglelist.pdf.GroupType.TITLE_BLOCK }
        assertNotNull(titleGroup, "Title block group must be identified")
        println("TitleBlock Structured Data: ${titleGroup.structuredData}")

        val qtyGroup = cachedAnalysis.groups.find { it.groupType == com.jpaver.trianglelist.pdf.GroupType.QUANTITY_TABLE }
        assertNotNull(qtyGroup, "Quantity table group must be identified")
        println("Quantity Table Markdown:\n${qtyGroup.textContent}")

        val stationGroup = cachedAnalysis.groups.find { it.groupType == com.jpaver.trianglelist.pdf.GroupType.STATION_TRACK }
        assertNotNull(stationGroup, "Station track group must be identified")
        println("Station Track Sequence: ${stationGroup.structuredData["測点シーケンス"]}")

        val compactPrompt = cachedAnalysis.toCompactPromptContext()
        println("=== AIプロンプト向け凝縮コンテキスト (${compactPrompt.length} chars) ===\n$compactPrompt")

        // 3. TFVパース結果と突合 (PdfCadAligner)
        val parser = TfvDecoder()
        val cadResult = parser.decode(realTfvFile).parse

        val aligner = PdfCadAligner()
        val matchResult = aligner.verifyKeywords(cachedAnalysis, cadResult)
        println("Keyword Match Rate: ${matchResult.matchRatePercent}% (${matchResult.matchCount}/${matchResult.totalKeywords})")
        assertTrue(matchResult.matchRatePercent >= 95.0, "Keyword match rate must be >= 95%")

        // 4. 内部レンダリング＆差分証跡生成
        val auditResult = aligner.renderAndAudit(workPdf, cadResult, outDir, "01＿平面図_internal")
        println("Internal Visual Audit Result: dx=${auditResult.optimalDx}px, dy=${auditResult.optimalDy}px, inkMatch=${auditResult.matchInkPercent}%")
        val contactFile = File(auditResult.contactSheetPath)
        assertTrue(contactFile.exists() && contactFile.length() > 500000, "Contact sheet must be generated")
    }

    @Test
    fun `05_区画線平面図に対してもセマンティックグルーピングとメタデータ埋め込みが機能する`() {
        val pdf05 = File("""I:\マイドライブ\〇一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\１０測量と設計照査\01 照査時_第5号_区画線平面図.pdf""")
        val tfv05 = File("""I:\マイドライブ\〇一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\１０測量と設計照査\照査平面図\05＿区画線平面図.tfv""")
        if (!pdf05.exists() || !tfv05.exists()) return

        val outDir = File("build/test-embed").apply { mkdirs() }
        val workPdf = File(outDir, "05＿区画線平面図_with_metadata.pdf")

        val embedder = PdfAnalysisEmbedder()
        val analysis = embedder.extractRawAnalysis(pdf05, drawingTitle = "区画線平面図")
        if (analysis.words.isEmpty()) {
            // 照査時の第5号PDFは CADWe'll が A3縦へ回転印刷した際に文字を線で出力しており、
            // テキスト層が無い (PyMuPDF でも 0 語)。文字ベースのグルーピングは対象外。
            println("Skip: 05 PDF has no text layer (CADWe'll rotated print outputs glyphs as vectors)")
            return
        }
        embedder.embed(pdf05, analysis, workPdf)
        assertTrue(workPdf.exists())

        val cached = embedder.read(workPdf)
        assertNotNull(cached)
        assertTrue(cached.groups.isNotEmpty(), "05 drawing must have semantic groups")
        println("05_区画線平面図 Token Savings: ${"%.1f".format(cached.tokenSavingsPercent)}% (${cached.totalRawTokensEstimate} -> ${cached.totalGroupedTokensEstimate})")

        val parser = TfvDecoder()
        val tfvResult = parser.decode(tfv05).parse

        val aligner = PdfCadAligner()
        val customKeywords = listOf(
            "区画線", "平面図", "〃", "NO.25", "NO.21", "S=1:500", "設計照査"
        )
        val matchResult = aligner.verifyKeywords(cached, tfvResult, customKeywords)
        println("05_区画線平面図 Keyword Match Rate: ${matchResult.matchRatePercent}% (${matchResult.matchCount}/${matchResult.totalKeywords})")
        assertTrue(matchResult.matchRatePercent >= 70.0, "05 keyword match rate must be >= 70%")
    }
}
