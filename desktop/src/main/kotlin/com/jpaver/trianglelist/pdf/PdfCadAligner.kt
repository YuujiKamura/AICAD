package com.jpaver.trianglelist.pdf

import com.jpaver.trianglelist.cadview.AwtCadPanel
import com.jpaver.trianglelist.dxf.DxfParseResult
import org.apache.pdfbox.Loader
import org.apache.pdfbox.rendering.PDFRenderer
import java.awt.Color
import java.awt.Font
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * PDFの下処理メタデータとCADデータを突合・位置合わせ・差分検証する内部エンジン
 */
class PdfCadAligner {

    companion object {
        const val DEFAULT_CANVAS_WIDTH = 1682
        const val DEFAULT_CANVAS_HEIGHT = 1188
    }

    /**
     * PDFのメタデータとCADテキストの重要キーワード一致度を検証する
     */
    fun verifyKeywords(
        pdfData: PdfAnalysisData,
        cadData: DxfParseResult,
        customKeywords: List<String>? = null
    ): KeywordMatchResult {
        val keywords = customKeywords ?: listOf(
            "平面図", "設計照査", "S=1:500", "S=1:100", "S=1:10",
            "262.4", "260.6", "1847.1", "1847.4", "512.8", "509.3",
            "2.20%", "6.84", "0.22", "3.24", "3.26",
            "標準断面図", "舗装構成図", "NO.25", "KBM.1", "KBM.3",
            "改質", "アスファルト", "乳剤", "切削", "オーバーレイ"
        )

        val pdfText = pdfData.words.joinToString(" ") { it.text } + " " + pdfData.textSummary
        val cadAllTexts = cadData.texts.map { it.text }

        var matchCount = 0
        val details = mutableMapOf<String, KeywordStatus>()

        for (kw in keywords) {
            val inPdf = pdfData.keywords[kw] ?: pdfText.contains(kw)
            val inCad = cadAllTexts.any { it.contains(kw) }

            val status = when {
                inPdf && inCad -> {
                    matchCount++
                    KeywordStatus.MATCH
                }
                inPdf && !inCad -> KeywordStatus.MISSING_IN_CAD
                else -> KeywordStatus.MISSING_IN_PDF
            }
            details[kw] = status
        }

        val rate = if (keywords.isNotEmpty()) (matchCount.toDouble() / keywords.size) * 100.0 else 0.0
        return KeywordMatchResult(
            matchCount = matchCount,
            totalKeywords = keywords.size,
            matchRatePercent = rate,
            details = details
        )
    }

    /**
     * PDF原本とCADデータをレンダリングし、自動位置合わせ（Registration）と4面差分証跡画像を生成する
     */
    fun renderAndAudit(
        pdfFile: File,
        cadData: DxfParseResult,
        outDir: File,
        drawingName: String = "drawing",
        w: Int = DEFAULT_CANVAS_WIDTH,
        h: Int = DEFAULT_CANVAS_HEIGHT
    ): VisualDiffResult {
        outDir.mkdirs()

        // 1. PDF 原本レンダリング
        val pdfImage = renderPdf(pdfFile, w, h)
        val pdfPng = File(outDir, "${drawingName}_pdf_ground_truth.png")
        ImageIO.write(pdfImage, "png", pdfPng)

        // 2. CAD データオフスクリーンレンダリング (AwtCadPanel)
        val cadImage = renderCad(cadData, w, h)
        val cadPng = File(outDir, "${drawingName}_cad_rendered.png")
        ImageIO.write(cadImage, "png", cadPng)

        // 3. 自動最適位置合わせ (Registration Offset dx, dy)
        val (bestDx, bestDy) = findOptimalOffset(pdfImage, cadImage, w, h)

        // 4. 位置補正後 CAD 画像
        val alignedCad = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val gA = alignedCad.createGraphics()
        gA.color = Color.WHITE
        gA.fillRect(0, 0, w, h)
        gA.drawImage(cadImage, bestDx, bestDy, null)
        gA.dispose()

        // 5. 差分ヒートマップ生成
        val diffImg = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        var matchInkCount = 0
        var totalInkCount = 0

        for (y in 0 until h) {
            for (x in 0 until w) {
                val pInk = (pdfImage.getRGB(x, y) and 0xFF) < 200
                val cInk = (alignedCad.getRGB(x, y) and 0xFF) < 200

                val color = when {
                    pInk && cInk -> {
                        matchInkCount++
                        totalInkCount++
                        Color(40, 40, 40) // 一致: 黒
                    }
                    cInk && !pInk -> {
                        totalInkCount++
                        Color(240, 40, 40) // CAD のみ: 赤
                    }
                    pInk && !cInk -> {
                        totalInkCount++
                        Color(0, 140, 240) // PDF のみ: 青
                    }
                    else -> Color.WHITE
                }
                diffImg.setRGB(x, y, color.rgb)
            }
        }
        val matchPercent = if (totalInkCount > 0) (matchInkCount.toDouble() / totalInkCount) * 100.0 else 0.0

        // 6. 4面比較証跡画像 (Contact Sheet) 作成
        val headerH = 70
        val contactW = w * 2
        val contactH = (h + headerH) * 2

        val contactImg = BufferedImage(contactW, contactH, BufferedImage.TYPE_INT_RGB)
        val gC = contactImg.createGraphics()
        gC.color = Color(245, 245, 248)
        gC.fillRect(0, 0, contactW, contactH)

        val titleFont = Font("MS Gothic", Font.BOLD, 26)
        val subFont = Font("MS Gothic", Font.PLAIN, 16)

        // Panel 1: PDF Ground Truth (原本)
        gC.drawImage(pdfImage, 0, headerH, null)
        drawHeader(gC, "1. PDF Ground Truth (原本)", pdfFile.name, 0, 0, w, headerH, titleFont, subFont)

        // Panel 2: CAD Rendered (復元)
        gC.drawImage(cadImage, w, headerH, null)
        drawHeader(gC, "2. CAD Rendered (復元)", "Lines: ${cadData.lines.size}, Polylines: ${cadData.lwPolylines.size}, Arcs: ${cadData.arcs.size}", 1, 0, w, headerH, titleFont, subFont)

        // Panel 3: Registered CAD (位置補正後)
        gC.drawImage(alignedCad, 0, h + headerH * 2, null)
        drawHeader(gC, "3. Registered CAD (位置補正後)", "Offset (dx=${bestDx}px, dy=${bestDy}px)", 0, 1, w, headerH, titleFont, subFont)

        // Panel 4: Aligned Diff Overlay (黒=一致 / 赤=CAD / 青=PDF)
        gC.drawImage(diffImg, w, h + headerH * 2, null)
        drawHeader(gC, "4. Aligned Diff (黒=完全一致 / 赤=CAD / 青=PDF)", "Match Ink Ratio: ${"%.1f".format(matchPercent)}%", 1, 1, w, headerH, titleFont, subFont)

        // グリッド境界線
        gC.color = Color(180, 180, 180)
        gC.drawLine(w, 0, w, contactH)
        gC.drawLine(0, h + headerH, contactW, h + headerH)
        gC.dispose()

        val contactPng = File(outDir, "${drawingName}_aligned_visual_audit.png")
        ImageIO.write(contactImg, "png", contactPng)

        return VisualDiffResult(
            optimalDx = bestDx,
            optimalDy = bestDy,
            matchInkPercent = matchPercent,
            contactSheetPath = contactPng.absolutePath,
            pdfTruthPngPath = pdfPng.absolutePath,
            cadRenderPngPath = cadPng.absolutePath
        )
    }

    private fun renderPdf(pdfFile: File, w: Int, h: Int): BufferedImage {
        Loader.loadPDF(pdfFile).use { doc ->
            val pdfRenderer = PDFRenderer(doc)
            val raw = pdfRenderer.renderImageWithDPI(0, 102f)
            val result = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
            val g = result.createGraphics()
            g.drawImage(raw, 0, 0, w, h, null)
            g.dispose()
            return result
        }
    }

    private fun renderCad(cadData: DxfParseResult, w: Int, h: Int): BufferedImage {
        val panel = AwtCadPanel()
        panel.setBounds(0, 0, w, h)
        panel.setParseResult(cadData.copy(texts = cadData.texts.filter { it.text.isNotEmpty() }))

        val result = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g = result.createGraphics()
        g.color = Color.WHITE
        g.fillRect(0, 0, w, h)
        panel.paint(g)
        g.dispose()
        return result
    }

    private fun findOptimalOffset(pdfImage: BufferedImage, cadImage: BufferedImage, w: Int, h: Int): Pair<Int, Int> {
        var bestScore = -1e18
        var bestDx = 0
        var bestDy = 0

        // 粗探索 (step=8)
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
                        val cInk = (cadImage.getRGB(sx, sy) and 0xFF) < 200
                        if (pInk && cInk) score += 1.0
                    }
                }
                if (score > bestScore) {
                    bestScore = score
                    bestDx = testDx
                    bestDy = testDy
                }
            }
        }

        // 精密探索 (step=2)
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
                        val cInk = (cadImage.getRGB(sx, sy) and 0xFF) < 200
                        if (pInk && cInk) score += 1.0
                    }
                }
                if (score > bestScore) {
                    bestScore = score
                    bestDx = testDx
                    bestDy = testDy
                }
            }
        }
        return Pair(bestDx, bestDy)
    }

    private fun drawHeader(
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
        val y0 = row * (DEFAULT_CANVAS_HEIGHT + headerH)
        g.font = titleFont
        g.color = Color(20, 20, 20)
        g.drawString(title, x0 + 20, y0 + 35)

        g.font = subFont
        g.color = Color(100, 100, 100)
        g.drawString(subtitle, x0 + 20, y0 + 58)

        g.color = Color(210, 210, 210)
        g.drawLine(x0, y0 + headerH, x0 + w, y0 + headerH)
    }
}
