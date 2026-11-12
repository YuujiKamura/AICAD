package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import com.jpaver.trianglelist.dxf.SfcParser
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * CAD図面の空間構造解析エンジン (Spatial Layout Inspector)
 *
 * SFC図面を解析し、用紙サイズ、縮尺、外枠、標題欄(タイトル枠)、主図面名の
 * バウンディングボックスを用紙ミリ単位(Paper mm: A1 841x594mm)と作図座標単位で特定・抽象化する。
 * AIエージェントが「空間として図面を認識」できるようにするための基盤。
 */
object SpatialLayoutInspector {

    data class RectMm(val x0: Double, val y0: Double, val x1: Double, val y1: Double) {
        val width: Double get() = x1 - x0
        val height: Double get() = y1 - y0
        val centerX: Double get() = (x0 + x1) / 2.0
        val centerY: Double get() = (y0 + y1) / 2.0

        fun contains(x: Double, y: Double): Boolean = x in x0..x1 && y in y0..y1
    }

    data class AnchorPoint(
        val name: String,
        val description: String,
        val xMm: Double,
        val yMm: Double,
        val defaultHeightMm: Double = 5.0,
        val defaultAlignH: Int = 1 // 1=下中央, 0=下左, 2=下右
    )

    data class DrawingLayout(
        val paperSize: String,              // "A1", "A2", "A3", "A0"
        val paperWidthMm: Double,           // 841.0
        val paperHeightMm: Double,          // 594.0
        val scaleDenominator: Double,       // 500.0, 100.0, 1.0 など
        val sfcUnitMultiplier: Double,      // 作図座標への乗算係数 (1/500図面なら500.0, 用紙直描きなら1.0)
        val titleBoxMm: RectMm,             // 標題欄の外接矩形 (用紙mm)
        val mainTitleText: String?,         // 主図面名 ("平面図", "横断図（1）" など)
        val mainTitleBoundsMm: RectMm?,     // 主図面名の外接矩形 (用紙mm)
        val anchors: Map<String, AnchorPoint>
    )

    /**
     * 文字列中の文字種別幅比率 (全角=1.0, 半角=0.5)
     */
    fun stringWidthWeight(s: String): Double {
        return s.sumOf { c ->
            val code = c.code
            if (code in 0x20..0x7E || code in 0xFF61..0xFF9F) 0.5 else 1.0
        }
    }

    /**
     * SFCファイルまたはSFC文字列から図面空間レイアウトを解析する。
     */
    fun inspect(sfcContent: String): DrawingLayout {
        val parsed: DxfParseResult = SfcParser().parse(sfcContent)
        return inspectParsed(parsed, sfcContent)
    }

    fun inspect(sfcFile: File): DrawingLayout {
        val sfcContent = sfcFile.readText(java.nio.charset.Charset.forName("MS932"))
        return inspect(sfcContent)
    }

    private fun inspectParsed(parsed: DxfParseResult, rawSfcText: String): DrawingLayout {
        // 1. 用紙サイズの決定 (既定: A1 841 x 594)
        val paperWidthMm = 841.0
        val paperHeightMm = 594.0
        val paperSize = "A1"

        // 2. 作図スケールと raw SFC 座標系への乗数 (sfcUnitMultiplier) の導出
        // 生テキストの座標を正規表現で走査し、SfcParserが用紙mmへ縮小する前のスケールを推定
        val rawCoords = Regex("""text_string_feature\('[^']*','[^']*','[^']*',\\?'([^'\\]*)\\?',\s*'([^']*)',\s*'([^']*)',\s*'([^']*)'""")
            .findAll(rawSfcText)
            .mapNotNull { m ->
                val txt = m.groupValues[1]
                val rx = m.groupValues[2].toDoubleOrNull() ?: return@mapNotNull null
                val ry = m.groupValues[3].toDoubleOrNull() ?: return@mapNotNull null
                val rh = m.groupValues[4].toDoubleOrNull() ?: return@mapNotNull null
                Triple(txt, Pair(rx, ry), rh)
            }.toList()

        val declaredScale = parsed.drawingScaleDenominator?.toDouble() ?: 1.0

        // 標題欄テキスト（工事箇所、熊本空港線など）の生X座標を検査
        val rawTitleText = rawCoords.firstOrNull { it.first.contains("工事箇所") || it.first.contains("熊本空港線") || it.first.contains("舗装補修") }
        val sfcUnitMultiplier = if (rawTitleText != null && rawTitleText.second.first > 1000.0) {
            // 生座標が1000mm超（モデル空間単位）の場合、500などの縮尺係数
            if (declaredScale > 1.0) declaredScale else (rawTitleText.second.first / 733.04)
        } else {
            // 生座標が1000mm以内（用紙空間直描き）
            1.0
        }

        // 3. 標題欄 (Title Box) の検出 (用紙mm座標)
        // A1の標準標題欄(JIS/公図基準: 幅100mm, 高さ80mm, X:721..821, Y:20..100)の境界線を探索
        val titleLineRegex = Regex("""line_feature\('[^']*','[^']*','[^']*','[^']*',\s*'([^']*)',\s*'([^']*)',\s*'([^']*)',\s*'([^']*)'""")
        var detectedBox: RectMm? = null
        for (m in titleLineRegex.findAll(rawSfcText)) {
            val rx1 = m.groupValues[1].toDoubleOrNull()?.div(sfcUnitMultiplier) ?: continue
            val ry1 = m.groupValues[2].toDoubleOrNull()?.div(sfcUnitMultiplier) ?: continue
            val rx2 = m.groupValues[3].toDoubleOrNull()?.div(sfcUnitMultiplier) ?: continue
            val ry2 = m.groupValues[4].toDoubleOrNull()?.div(sfcUnitMultiplier) ?: continue
            if (kotlin.math.abs(ry1 - ry2) < 0.5 && ry1 in 95.0..105.0) {
                val minX = min(rx1, rx2)
                val maxX = max(rx1, rx2)
                if (minX in 710.0..730.0 && maxX in 810.0..830.0) {
                    detectedBox = RectMm(minX, 20.0, maxX, ry1)
                    break
                }
            }
        }

        val titleBoxTexts = parsed.texts.filter { t ->
            t.x in 650.0..835.0 && t.y in 10.0..120.0
        }

        val titleBoxMm: RectMm = detectedBox ?: if (titleBoxTexts.isNotEmpty()) {
            val minX = max(660.0, titleBoxTexts.minOf { it.x } - 15.0)
            val maxX = min(835.0, titleBoxTexts.maxOf { it.x + stringWidthWeight(it.text) * it.height } + 10.0)
            val minY = max(10.0, titleBoxTexts.minOf { it.y } - 8.0)
            val maxY = min(100.0, titleBoxTexts.maxOf { it.y + it.height } + 4.0)
            RectMm(minX, minY, maxX, maxY)
        } else {
            // 典型的なA1標準標題欄サイズ
            RectMm(721.0, 20.0, 821.0, 100.0)
        }

        // 4. 主図面名 (Main Title) の検出
        // 標題欄外で文字高 >= 6.0mm、または「平面図」「横断図」「舗装展開図」「区画線」を含む大文字
        val candidateTitles = parsed.texts.filter { t ->
            !titleBoxMm.contains(t.x, t.y) && t.height >= 5.0 &&
            (t.text.contains("平面図") || t.text.contains("横断図") || t.text.contains("展開図") || t.text.contains("区画線") || t.text.contains("図"))
        }

        val mainTitle = candidateTitles.maxByOrNull { it.height }
        val mainTitleBoundsMm: RectMm? = mainTitle?.let { t ->
            val w = stringWidthWeight(t.text) * t.height
            val left = when (t.alignH) {
                1 -> t.x - w / 2.0
                2 -> t.x - w
                else -> t.x
            }
            RectMm(left, t.y, left + w, t.y + t.height)
        }

        // 5. セマンティック・アンカーポイントの計算
        val anchors = mutableMapOf<String, AnchorPoint>()

        // (A) 標題欄の上部中央 (完成図面スタンプの標準位置)
        anchors["title-box-top"] = AnchorPoint(
            name = "title-box-top",
            description = "標題欄(タイトル枠)の外枠上端・中央 (余白3mm)",
            xMm = titleBoxMm.centerX,
            yMm = titleBoxMm.y1 + 3.0,
            defaultHeightMm = 5.0,
            defaultAlignH = 1 // 下中央揃え
        )

        // (B) 標題欄の上部左揃え
        anchors["title-box-top-left"] = AnchorPoint(
            name = "title-box-top-left",
            description = "標題欄(タイトル枠)の外枠上端・左揃え (余白3mm)",
            xMm = titleBoxMm.x0,
            yMm = titleBoxMm.y1 + 3.0,
            defaultHeightMm = 5.0,
            defaultAlignH = 0 // 下左揃え
        )

        // (C) 標題欄の上部右揃え
        anchors["title-box-top-right"] = AnchorPoint(
            name = "title-box-top-right",
            description = "標題欄(タイトル枠)の外枠上端・右揃え (余白3mm)",
            xMm = titleBoxMm.x1,
            yMm = titleBoxMm.y1 + 3.0,
            defaultHeightMm = 5.0,
            defaultAlignH = 2 // 下右揃え
        )

        // (D) 主図面名の右横 (「（設計照査）」等の配置用)
        if (mainTitleBoundsMm != null) {
            anchors["title-right"] = AnchorPoint(
                name = "title-right",
                description = "主図面名「${mainTitle.text}」の右横 (間隔5mm)",
                xMm = mainTitleBoundsMm.x1 + 5.0,
                yMm = mainTitleBoundsMm.y0,
                defaultHeightMm = mainTitle.height * 0.75,
                defaultAlignH = 0 // 下左揃え
            )
            anchors["title-left"] = AnchorPoint(
                name = "title-left",
                description = "主図面名「${mainTitle.text}」の左横 (間隔5mm)",
                xMm = mainTitleBoundsMm.x0 - 5.0,
                yMm = mainTitleBoundsMm.y0,
                defaultHeightMm = mainTitle.height * 0.75,
                defaultAlignH = 2 // 下右揃え
            )
        }

        return DrawingLayout(
            paperSize = paperSize,
            paperWidthMm = paperWidthMm,
            paperHeightMm = paperHeightMm,
            scaleDenominator = declaredScale,
            sfcUnitMultiplier = sfcUnitMultiplier,
            titleBoxMm = titleBoxMm,
            mainTitleText = mainTitle?.text,
            mainTitleBoundsMm = mainTitleBoundsMm,
            anchors = anchors
        )
    }
}
