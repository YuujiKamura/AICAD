package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import com.jpaver.trianglelist.dxf.SfcParser
import com.jpaver.trianglelist.dxf.SfcFeatureArguments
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

        // 2. 標題欄上辺の実図形と部分図の配置倍率から座標系を確定する。
        // 文字座標を既知の位置で割る推測は、縮尺表示の無い舗装展開図で誤判定した。
        val locateRegex = Regex("""sfig_locate_feature\((.*)\)""")
        val multipliers = buildSet {
            add(1.0)
            for (m in locateRegex.findAll(rawSfcText)) {
                val a = SfcFeatureArguments.values(m.groupValues[1])
                val sx = a.getOrNull(5)?.toDoubleOrNull() ?: continue
                val sy = a.getOrNull(6)?.toDoubleOrNull() ?: continue
                if (sx > 0.0 && kotlin.math.abs(sx - sy) < 1e-9) add(1.0 / sx)
            }
        }

        // 3. A1標題欄の上辺を実線から見つける。候補が一意でなければ書き込みを止める。
        val titleLineRegex = Regex("""line_feature\('[^']*','[^']*','[^']*','[^']*',\s*'([^']*)',\s*'([^']*)',\s*'([^']*)',\s*'([^']*)'""")
        val borders = multipliers.flatMap { multiplier ->
            titleLineRegex.findAll(rawSfcText).mapNotNull { m ->
                val x1 = m.groupValues[1].toDoubleOrNull()?.div(multiplier) ?: return@mapNotNull null
                val y1 = m.groupValues[2].toDoubleOrNull()?.div(multiplier) ?: return@mapNotNull null
                val x2 = m.groupValues[3].toDoubleOrNull()?.div(multiplier) ?: return@mapNotNull null
                val y2 = m.groupValues[4].toDoubleOrNull()?.div(multiplier) ?: return@mapNotNull null
                if (kotlin.math.abs(y1 - y2) < 0.5 && y1 in 95.0..105.0 && min(x1, x2) in 710.0..730.0 && max(x1, x2) in 810.0..830.0)
                    multiplier to RectMm(min(x1, x2), 20.0, max(x1, x2), y1)
                else null
            }.toList()
        }
        val uniqueBorders = borders.distinctBy { (multiplier, box) ->
            listOf(kotlin.math.round(multiplier * 1e6), kotlin.math.round(box.x0 * 10),
                kotlin.math.round(box.x1 * 10), kotlin.math.round(box.y1 * 10))
        }
        require(uniqueBorders.size == 1) { "標題欄上辺と座標倍率を一意に特定できません (候補 ${uniqueBorders.size} 件)" }
        val (sfcUnitMultiplier, titleBoxMm) = uniqueBorders.single()
        val declaredScale = parsed.drawingScaleDenominator?.toDouble()?.takeIf { it > 1.0 } ?: sfcUnitMultiplier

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
