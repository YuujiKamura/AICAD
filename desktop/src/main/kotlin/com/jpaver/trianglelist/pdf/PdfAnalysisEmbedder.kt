package com.jpaver.trianglelist.pdf

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.pdfbox.text.TextPosition
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStreamWriter
import java.io.Writer
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Base64
import kotlin.math.max
import kotlin.math.min

/**
 * PDF内に下処理済み解析メタデータを埋め込み・抽出するエンジン
 *
 * 設計思想 (pdf-analysis-embed スキル準拠):
 * 1. PDFのInfo辞書 (DocumentInformation) に Base64 エンコードした JSON を格納。
 * 2. 一般のPDFビューアでの閲覧に一切影響を与えない（標準互換）。
 * 3. 一度下処理されたPDFは、次回以降瞬時にメタデータを読み出せるため、再解析コスト（時間・CPU）をゼロにする。
 */
class PdfAnalysisEmbedder {

    companion object {
        const val METADATA_KEY = "AICAD_ANALYSIS_METADATA"
        private val gson: Gson = GsonBuilder().create()
    }

    /**
     * PDFファイルから埋め込みメタデータを読み出す
     * 埋め込まれていなければ null を返す
     */
    fun read(pdfFile: File): PdfAnalysisData? {
        if (!pdfFile.exists()) return null
        return try {
            Loader.loadPDF(pdfFile).use { doc ->
                readFromDoc(doc)
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * メモリ上の byte 配列から埋め込みメタデータを読み出す
     */
    fun read(pdfBytes: ByteArray): PdfAnalysisData? {
        return try {
            Loader.loadPDF(pdfBytes).use { doc ->
                readFromDoc(doc)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readFromDoc(doc: PDDocument): PdfAnalysisData? {
        val info = doc.documentInformation ?: return null
        val encoded = info.getCustomMetadataValue(METADATA_KEY) ?: return null
        if (encoded.isBlank()) return null
        return try {
            val jsonBytes = Base64.getDecoder().decode(encoded)
            val json = String(jsonBytes, StandardCharsets.UTF_8)
            gson.fromJson(json, PdfAnalysisData::class.java)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * PDFファイルにメタデータを埋め込んで保存する
     * @param outputFile 出力先。null の場合は同一ファイルに上書き保存
     */
    fun embed(pdfFile: File, data: PdfAnalysisData, outputFile: File? = null): File {
        val targetFile = outputFile ?: pdfFile
        val bytes = pdfFile.readBytes()
        val embeddedBytes = embed(bytes, data)
        targetFile.writeBytes(embeddedBytes)
        return targetFile
    }

    /**
     * メモリ上の PDF byte 配列にメタデータを埋め込んで新しい byte 配列を返す
     */
    fun embed(pdfBytes: ByteArray, data: PdfAnalysisData): ByteArray {
        val json = gson.toJson(data)
        val encoded = Base64.getEncoder().encodeToString(json.toByteArray(StandardCharsets.UTF_8))

        Loader.loadPDF(pdfBytes).use { doc ->
            val info = doc.documentInformation
            info.setCustomMetadataValue(METADATA_KEY, encoded)
            info.modificationDate = java.util.Calendar.getInstance()

            val bos = ByteArrayOutputStream()
            doc.save(bos)
            return bos.toByteArray()
        }
    }

    /**
     * PDFから下処理データ（テキスト、正規化座標、バウンディングボックス、寸法）を抽出する
     */
    fun extractRawAnalysis(pdfFile: File, drawingTitle: String = pdfFile.nameWithoutExtension): PdfAnalysisData {
        Loader.loadPDF(pdfFile).use { doc ->
            val page = doc.getPage(0)
            val mediaBox = page.mediaBox
            val pageWidth = mediaBox.width.toDouble()
            val pageHeight = mediaBox.height.toDouble()

            // 単語と座標の抽出
            val wordCollector = WordCoordinateStripper(pageWidth, pageHeight)
            wordCollector.getText(doc)
            val words = wordCollector.extractWords()

            // 重要キーワードの判定
            val standardKeywords = listOf(
                "平面図", "設計照査", "S=1:500", "S=1:100", "S=1:10",
                "262.4", "260.6", "1847.1", "1847.4", "512.8", "509.3",
                "2.20%", "6.84", "0.22", "3.24", "3.26",
                "標準断面図", "舗装構成図", "NO.25", "KBM.1", "KBM.3",
                "改質", "アスファルト", "乳剤", "切削", "オーバーレイ"
            )
            val allText = words.joinToString(" ") { it.text }
            val keywordsMap = standardKeywords.associateWith { allText.contains(it) }

            // セマンティック・グルーピング（トークン劇的削減＆高速化）
            val groupingEngine = SemanticGroupingEngine()
            val groups = groupingEngine.groupWords(words, pageWidth, pageHeight)

            val rawTokensEstimate = words.size * 25 // 1単語あたり座標JSONで約25トークン
            val groupedTokensEstimate = groups.sumOf { it.tokenEstimate }

            return PdfAnalysisData(
                version = "2.0",
                analyzedAt = Instant.now().toString(),
                drawingTitle = drawingTitle,
                pageWidthPt = pageWidth,
                pageHeightPt = pageHeight,
                scaleDenominator = 500f,
                words = words,
                groups = groups,
                keywords = keywordsMap,
                textSummary = allText.take(500),
                totalRawTokensEstimate = rawTokensEstimate,
                totalGroupedTokensEstimate = groupedTokensEstimate
            )
        }
    }

    /**
     * 既存の埋め込みメタデータを取得し、なければ新規解析してPDF自身に埋め込んで保存・返却する。
     * 既存データが旧バージョン（groups が空）の場合は、最新のセマンティックグルーピングを施して自動アップデートする。
     */
    fun getOrAnalyzeAndEmbed(pdfFile: File): PdfAnalysisData {
        val existing = read(pdfFile)
        if (existing != null && existing.groups.isNotEmpty()) {
            return existing
        }
        val analyzed = extractRawAnalysis(pdfFile)
        embed(pdfFile, analyzed)
        return analyzed
    }

    /**
     * PDFBox の文字位置から単語とバウンディングボックスを組み立てるストリッパー
     * 水平方向・垂直（回転）方向の文字をそれぞれ検出し、幾何学的近接性で頑健に単語化する。
     */
    private class WordCoordinateStripper(
        private val pageWidth: Double,
        private val pageHeight: Double
    ) : PDFTextStripper() {

        private val rawChars = mutableListOf<CharItem>()

        data class CharItem(
            val ch: String,
            val x: Double,
            val y: Double,
            val w: Double,
            val h: Double,
            val dir: Float
        )

        override fun processTextPosition(text: TextPosition) {
            val u = text.unicode
            if (u.isNotBlank()) {
                rawChars.add(
                    CharItem(
                        ch = u,
                        x = text.xDirAdj.toDouble(),
                        y = text.yDirAdj.toDouble(),
                        w = text.widthDirAdj.toDouble(),
                        h = text.heightDir.toDouble(),
                        dir = text.dir
                    )
                )
            }
        }

        fun extractWords(): List<PdfWordMeta> {
            if (rawChars.isEmpty()) return emptyList()

            val words = mutableListOf<PdfWordMeta>()

            // 向きごとに分割 (dir = 0, 90, 180, 270)
            val byDir = rawChars.groupBy { (it.dir.toInt() % 360 + 360) % 360 }

            for ((dir, chars) in byDir) {
                val isRotated = dir == 90 || dir == 270
                if (!isRotated) {
                    // 水平文字: Y 近接で行グループ化、X 昇順でソート
                    val rows = mutableListOf<MutableList<CharItem>>()
                    for (c in chars.sortedBy { it.y }) {
                        val row = rows.find { r -> kotlin.math.abs(r.first().y - c.y) < 3.0 }
                        if (row != null) row.add(c) else rows.add(mutableListOf(c))
                    }
                    for (row in rows) {
                        row.sortBy { it.x }
                        var curWord = StringBuilder()
                        var minX = Double.MAX_VALUE
                        var minY = Double.MAX_VALUE
                        var maxX = Double.MIN_VALUE
                        var maxY = Double.MIN_VALUE
                        var prevX2 = -1.0

                        for (c in row) {
                            val gap = if (prevX2 >= 0) c.x - prevX2 else 0.0
                            val maxGap = kotlin.math.max(c.w, 4.0)
                            if (prevX2 >= 0 && gap > maxGap) {
                                if (curWord.isNotEmpty()) {
                                    words.add(makeWord(curWord.toString(), minX, minY, maxX, maxY))
                                    curWord.clear()
                                    minX = Double.MAX_VALUE
                                    minY = Double.MAX_VALUE
                                    maxX = Double.MIN_VALUE
                                    maxY = Double.MIN_VALUE
                                }
                            }
                            curWord.append(c.ch)
                            minX = kotlin.math.min(minX, c.x)
                            minY = kotlin.math.min(minY, c.y)
                            maxX = kotlin.math.max(maxX, c.x + c.w)
                            maxY = kotlin.math.max(maxY, c.y + c.h)
                            prevX2 = c.x + c.w
                        }
                        if (curWord.isNotEmpty()) {
                            words.add(makeWord(curWord.toString(), minX, minY, maxX, maxY))
                        }
                    }
                } else {
                    // 垂直・回転文字: X 近接で列グループ化、Y 昇順でソート
                    val cols = mutableListOf<MutableList<CharItem>>()
                    for (c in chars.sortedBy { it.x }) {
                        val col = cols.find { cl -> kotlin.math.abs(cl.first().x - c.x) < 3.0 }
                        if (col != null) col.add(c) else cols.add(mutableListOf(c))
                    }
                    for (col in cols) {
                        col.sortBy { it.y }
                        var curWord = StringBuilder()
                        var minX = Double.MAX_VALUE
                        var minY = Double.MAX_VALUE
                        var maxX = Double.MIN_VALUE
                        var maxY = Double.MIN_VALUE
                        var prevY2 = -1.0

                        for (c in col) {
                            val gap = if (prevY2 >= 0) c.y - prevY2 else 0.0
                            val maxGap = kotlin.math.max(c.h, 4.0)
                            if (prevY2 >= 0 && gap > maxGap) {
                                if (curWord.isNotEmpty()) {
                                    words.add(makeWord(curWord.toString(), minX, minY, maxX, maxY))
                                    curWord.clear()
                                    minX = Double.MAX_VALUE
                                    minY = Double.MAX_VALUE
                                    maxX = Double.MIN_VALUE
                                    maxY = Double.MIN_VALUE
                                }
                            }
                            curWord.append(c.ch)
                            minX = kotlin.math.min(minX, c.x)
                            minY = kotlin.math.min(minY, c.y)
                            maxX = kotlin.math.max(maxX, c.x + c.w)
                            maxY = kotlin.math.max(maxY, c.y + c.h)
                            prevY2 = c.y + c.h
                        }
                        if (curWord.isNotEmpty()) {
                            words.add(makeWord(curWord.toString(), minX, minY, maxX, maxY))
                        }
                    }
                }
            }
            return words
        }

        private fun makeWord(text: String, minX: Double, minY: Double, maxX: Double, maxY: Double): PdfWordMeta {
            val cx = (minX + maxX) / 2.0
            val cy = (minY + maxY) / 2.0
            return PdfWordMeta(
                text = text.trim(),
                normX = cx / pageWidth,
                normY = cy / pageHeight,
                bboxPt = listOf(minX, minY, maxX, maxY)
            )
        }
    }
}
