package com.jpaver.trianglelist.pdf

/**
 * PDF内に埋め込まれる下処理・解析済みメタデータ
 *
 * PDFビューアの見た目や標準構造に影響を与えず、PDFのDocumentInformation辞書にBase64/JSONとして永続化される。
 * これにより、AICADは毎回重いPDF解析や文字位置探索、CAD座標系との突合をゼロからやり直す必要がなくなる。
 */
data class PdfAnalysisData(
    val version: String = "2.0",
    val analyzedAt: String = "",
    val drawingTitle: String = "",
    val pageWidthPt: Double = 0.0,
    val pageHeightPt: Double = 0.0,
    val scaleDenominator: Float? = null,
    val registrationOffsetDx: Int = 0,
    val registrationOffsetDy: Int = 0,
    val words: List<PdfWordMeta> = emptyList(),
    val groups: List<SemanticGroup> = emptyList(),
    val keywords: Map<String, Boolean> = emptyMap(),
    val textSummary: String = "",
    val totalRawTokensEstimate: Int = 0,
    val totalGroupedTokensEstimate: Int = 0
) {
    /**
     * AI/LLMプロンプト用に極限までトークンを節約した凝縮コンテキスト表現を出力する
     * フラットな単語列（数万トークン）ではなく、意味単位のグループ（数百トークン）のみを注入する。
     */
    fun toCompactPromptContext(filterTypes: Set<GroupType>? = null): String {
        val targetGroups = if (filterTypes != null) {
            groups.filter { it.groupType in filterTypes }
        } else {
            groups
        }
        if (targetGroups.isEmpty()) return textSummary

        val sb = StringBuilder()
        sb.appendLine("## 図面解析サマリー [${drawingTitle.ifBlank { "図面" }}] (縮尺 1:${scaleDenominator?.toInt() ?: 500})")
        for (g in targetGroups) {
            sb.appendLine("### [${g.groupType.label}] ${g.title}")
            if (g.structuredData.isNotEmpty()) {
                g.structuredData.forEach { (k, v) ->
                    sb.appendLine("- **$k**: $v")
                }
            }
            if (g.textContent.isNotBlank()) {
                sb.appendLine(g.textContent.trim())
            }
            sb.appendLine()
        }
        return sb.toString().trim()
    }

    /**
     * トークン削減率（パーセント）を計算する
     */
    val tokenSavingsPercent: Double
        get() = if (totalRawTokensEstimate > 0) {
            ((totalRawTokensEstimate - totalGroupedTokensEstimate).toDouble() / totalRawTokensEstimate) * 100.0
        } else 0.0
}

/**
 * 空間的・意味的に束ねられたセマンティック・グループ
 */
data class SemanticGroup(
    val id: String,
    val groupType: GroupType,
    val title: String,
    val bboxNorm: List<Double> = emptyList(), // [x0, y0, x1, y1] (0.0..1.0)
    val textContent: String = "",
    val structuredData: Map<String, String> = emptyMap(),
    val tokenEstimate: Int = 0
)

/**
 * 図面要素の機能的グループ分類
 */
enum class GroupType(val label: String) {
    TITLE_BLOCK("表題欄・管理情報"),
    QUANTITY_TABLE("工種・数量・照査表"),
    STATION_TRACK("道路中心線・測点ライン"),
    STRUCTURE_SECTION("標準断面・舗装構成"),
    BENCHMARK("基準点・水準点(KBM)"),
    CALLOUT_CARD("特記仕様・引出注記"),
    GENERAL_MISC("一般地番・付帯記号")
}

/**
 * PDF内の各単語の正規化座標およびバウンディングボックス
 */
data class PdfWordMeta(
    val text: String,
    val normX: Double, // 0.0..1.0 (ページ幅に対する中心相対X)
    val normY: Double, // 0.0..1.0 (ページ高さに対する中心相対Y)
    val bboxPt: List<Double> = emptyList() // [x0, y0, x1, y1] (pt単位)
)

/**
 * CADとPDFのキーワード・数値突合結果
 */
data class KeywordMatchResult(
    val matchCount: Int,
    val totalKeywords: Int,
    val matchRatePercent: Double,
    val details: Map<String, KeywordStatus>
)

enum class KeywordStatus {
    MATCH,
    MISSING_IN_CAD,
    MISSING_IN_PDF
}

/**
 * 視覚的差分・位置合わせ結果
 */
data class VisualDiffResult(
    val optimalDx: Int,
    val optimalDy: Int,
    val matchInkPercent: Double,
    val contactSheetPath: String,
    val pdfTruthPngPath: String,
    val cadRenderPngPath: String
)
