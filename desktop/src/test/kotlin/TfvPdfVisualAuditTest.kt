import com.jpaver.trianglelist.cadview.AwtCadPanel
import com.jpaver.trianglelist.dxf.TfvParser
import org.apache.pdfbox.Loader
import org.apache.pdfbox.rendering.PDFRenderer
import org.apache.pdfbox.text.PDFTextStripper
import java.awt.Color
import java.awt.Font
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * TFVバイナリパース結果と提出原本PDFの視覚的・意味的突き合わせ検証テスト
 *
 * PDF（正解）とTFV（復元）を同一解像度でレンダリングし、
 * 1. テキスト・朱書き・数値の一致度
 * 2. 4面比較証跡画像 (PDF原本 / TFV復元 / 位置補正 / 差分ヒートマップ)
 * を自動生成・検証して改善サイクル（PDCA）を回す恒久的テスト。
 */
class TfvPdfVisualAuditTest {

    private val pdfFile = File("""I:\マイドライブ\〇一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\１０測量と設計照査\01 照査時_第1号_平面図.pdf""")
    private val tfvFile = File("""I:\マイドライブ\〇一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）\１０測量と設計照査\照査平面図\01＿平面図.tfv""")

    @Test
    fun `01_平面図_PDF原本とTFV復元の視覚的差分とテキスト一致度を突合検証する`() {
        if (!pdfFile.exists() || !tfvFile.exists()) {
            println("Skip: PDF or TFV file not found on disk")
            return
        }

        val outDir = File("build/test-render").apply { mkdirs() }
        val w = 1682
        val h = 1188

        // 1. PDF 原本レンダリング (PDFBox)
        val doc = Loader.loadPDF(pdfFile)
        val pdfRenderer = PDFRenderer(doc)
        val rawPdfImage = pdfRenderer.renderImageWithDPI(0, 102f) // 約1682x1188
        val pdfImage = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val gPdf = pdfImage.createGraphics()
        gPdf.drawImage(rawPdfImage, 0, 0, w, h, null)
        gPdf.dispose()

        val pdfPng = File(outDir, "01＿平面図_pdf_ground_truth.png")
        ImageIO.write(pdfImage, "png", pdfPng)

        // 2. PDF 内のテキスト抽出 (PDFTextStripper)
        val stripper = PDFTextStripper()
        val pdfTextContent = stripper.getText(doc)
        doc.close()

        // 3. TFV レンダリング (TfvParser + AwtCadPanel)
        val parser = TfvParser()
        val tfvResult = parser.parse(tfvFile)

        val panel = AwtCadPanel()
        panel.setBounds(0, 0, w, h)
        panel.setParseResult(tfvResult.copy(texts = tfvResult.texts.filter { it.text.isNotEmpty() }))

        val tfvImage = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val gTfv = tfvImage.createGraphics()
        gTfv.color = Color.WHITE
        gTfv.fillRect(0, 0, w, h)
        panel.paint(gTfv)
        gTfv.dispose()

        val tfvPng = File(outDir, "01＿平面図_tfv.png")
        ImageIO.write(tfvImage, "png", tfvPng)

        // 4. 重要キーワード・数値・朱書きの突合スコアリング
        val keywords = listOf(
            "平面図", "設計照査", "S=1:500", "S=1:100", "S=1:10",
            "262.4", "260.6", "1847.1", "1847.4", "512.8", "509.3",
            "2.20%", "6.84", "0.22", "3.24", "3.26",
            "標準断面図", "舗装構成図", "NO.25", "KBM.1", "KBM.3",
            "改質", "アスファルト", "乳剤", "切削", "オーバーレイ"
        )

        val aligner = com.jpaver.trianglelist.pdf.PdfCadAligner()
        val embedder = com.jpaver.trianglelist.pdf.PdfAnalysisEmbedder()
        val pdfAnalysis = embedder.extractRawAnalysis(pdfFile, "01＿平面図")
        val matchResult = aligner.verifyKeywords(pdfAnalysis, tfvResult, keywords)
        println("PDF vs TFV Keyword Match Rate: ${"%.1f".format(matchResult.matchRatePercent)}% (${matchResult.matchCount}/${keywords.size})")
        assertTrue(matchResult.matchRatePercent >= 95.0, "Keyword match rate between PDF and TFV must be >= 95%, was ${matchResult.matchRatePercent}%")

        // 5. 最適位置合わせ (Phase Alignment) と差分ヒートマップ生成
        // サンプリング探索による dx, dy 算出
        var bestScore = -1e18
        var bestDx = 0
        var bestDy = 0

        // 粗探索
        for (testDy in -60..60 step 8) {
            for (testDx in -80..20 step 8) {
                var score = 0.0
                for (y in 200 until h - 200 step 16) {
                    val sy = y - testDy
                    if (sy !in 0 until h) continue
                    for (x in 200 until w - 200 step 16) {
                        val sx = x - testDx
                        if (sx !in 0 until w) continue
                        val pInk = (pdfImage.getRGB(x, y) and 0xFF) < 200
                        val tInk = (tfvImage.getRGB(sx, sy) and 0xFF) < 200
                        if (pInk && tInk) score += 1.0
                    }
                }
                if (score > bestScore) {
                    bestScore = score
                    bestDx = testDx
                    bestDy = testDy
                }
            }
        }

        // 精密探索
        val coarseDx = bestDx
        val coarseDy = bestDy
        for (testDy in coarseDy - 6..coarseDy + 6 step 2) {
            for (testDx in coarseDx - 6..coarseDx + 6 step 2) {
                var score = 0.0
                for (y in 200 until h - 200 step 8) {
                    val sy = y - testDy
                    if (sy !in 0 until h) continue
                    for (x in 200 until w - 200 step 8) {
                        val sx = x - testDx
                        if (sx !in 0 until w) continue
                        val pInk = (pdfImage.getRGB(x, y) and 0xFF) < 200
                        val tInk = (tfvImage.getRGB(sx, sy) and 0xFF) < 200
                        if (pInk && tInk) score += 1.0
                    }
                }
                if (score > bestScore) {
                    bestScore = score
                    bestDx = testDx
                    bestDy = testDy
                }
            }
        }
        println("Optimal Registration Offset: dx=${bestDx}px, dy=${bestDy}px")

        // 6. 4面比較証跡画像 (Contact Sheet) 生成
        val headerH = 70
        val contactW = w * 2
        val contactH = (h + headerH) * 2

        val contactImg = BufferedImage(contactW, contactH, BufferedImage.TYPE_INT_RGB)
        val gC = contactImg.createGraphics()
        gC.color = Color(245, 245, 248)
        gC.fillRect(0, 0, contactW, contactH)

        val titleFont = Font("MS Gothic", Font.BOLD, 28)
        val subFont = Font("MS Gothic", Font.PLAIN, 18)

        // Panel 1: PDF Ground Truth (原本)
        gC.drawImage(pdfImage, 0, headerH, null)
        drawPanelHeader(gC, "1. PDF Ground Truth (原本)", "01 照査時_第1号_平面図.pdf (Vector Rasterized)", 0, 0, w, headerH, titleFont, subFont)

        // Panel 2: TFV Rendered (復元)
        gC.drawImage(tfvImage, w, headerH, null)
        drawPanelHeader(gC, "2. AICAD TFV Rendered (復元)", "01＿平面図.tfv (Binary Decompressed & AwtCadPanel)", 1, 0, w, headerH, titleFont, subFont)

        // Panel 3: Registered TFV (位置補正後)
        val alignedTfv = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val gA = alignedTfv.createGraphics()
        gA.color = Color.WHITE
        gA.fillRect(0, 0, w, h)
        gA.drawImage(tfvImage, bestDx, bestDy, null)
        gA.dispose()
        gC.drawImage(alignedTfv, 0, h + headerH * 2, null)
        drawPanelHeader(gC, "3. Registered TFV (位置補正後)", "Offset (dx=${bestDx}px, dy=${bestDy}px)", 0, 1, w, headerH, titleFont, subFont)

        // Panel 4: Aligned Diff Overlay (黒=一致 / 赤=TFV / 青=PDF)
        val diffImg = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        var matchInkCount = 0
        var totalInkCount = 0
        for (y in 0 until h) {
            for (x in 0 until w) {
                val pInk = (pdfImage.getRGB(x, y) and 0xFF) < 200
                val tInk = (alignedTfv.getRGB(x, y) and 0xFF) < 200
                val color = when {
                    pInk && tInk -> {
                        matchInkCount++
                        totalInkCount++
                        Color(40, 40, 40)
                    }
                    tInk && !pInk -> {
                        totalInkCount++
                        Color(240, 40, 40) // 赤: TFV のみ
                    }
                    pInk && !tInk -> {
                        totalInkCount++
                        Color(0, 140, 240) // 青: PDF のみ
                    }
                    else -> Color.WHITE
                }
                diffImg.setRGB(x, y, color.rgb)
            }
        }
        gC.drawImage(diffImg, w, h + headerH * 2, null)
        val matchPercent = if (totalInkCount > 0) (matchInkCount.toDouble() / totalInkCount) * 100.0 else 0.0
        drawPanelHeader(gC, "4. Aligned Diff (黒=完全一致 / 赤=TFV / 青=PDF)", "Match Ratio: ${"%.1f".format(matchPercent)}%", 1, 1, w, headerH, titleFont, subFont)

        // グリッド境界線
        gC.color = Color(180, 180, 180)
        gC.drawLine(w, 0, w, contactH)
        gC.drawLine(0, h + headerH, contactW, h + headerH)
        gC.dispose()

        val auditPng = File(outDir, "01＿平面図_aligned_visual_audit.png")
        ImageIO.write(contactImg, "png", auditPng)
        println("Generated Visual Audit Evidence: ${auditPng.absolutePath} (${auditPng.length()} bytes)")
        assertTrue(auditPng.exists() && auditPng.length() > 500000, "Visual audit contact sheet must be created")
    }

    private fun drawPanelHeader(
        g: java.awt.Graphics2D,
        title: String,
        subtitle: String,
        col: Int,
        row: Int,
        w: Int,
        headerH: Int,
        titleFont: Font,
        subFont: Font
    ) {
        val x0 = col * w
        val y0 = row * (1188 + headerH)
        g.font = titleFont
        g.color = Color(20, 20, 20)
        g.drawString(title, x0 + 20, y0 + 35)

        g.font = subFont
        g.color = Color(100, 100, 100)
        g.drawString(subtitle, x0 + 20, y0 + 60)

        g.color = Color(210, 210, 210)
        g.drawLine(x0, y0 + headerH, x0 + w, y0 + headerH)
    }
}
