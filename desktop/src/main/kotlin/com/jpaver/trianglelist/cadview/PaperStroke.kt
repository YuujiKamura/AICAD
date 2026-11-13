package com.jpaver.trianglelist.cadview

import java.awt.BasicStroke
import kotlin.math.roundToInt

/**
 * 紙の上の線幅・線種(SXF の番号)を Java2D の筆にする。PDF 出力([com.jpaver.trianglelist.pdf.DrawingPdfExporter])用。
 *
 * - 線幅: SXF 線幅番号 1..9 → 0.13 0.18 0.25 0.35 0.5 0.7 1.0 1.4 2.0 mm(DxfToSfc.SXF_WIDTH_MM と同じ表)。0(指定なし)は 1(0.13mm)。
 *   CADWe'll の PDF は線幅を 600dpi のドットに丸めている(0.13→0.36pt、0.18→0.48pt、0.25→0.72pt、1.4→3.96pt。
 *   2026-11-13、完成図面_横断図（1）.pdf の線幅の実測)。[dpi] を渡すと同じ丸めをする。
 * - 線種: SXF 既定義線種の番号 → 破線のパターン(紙 mm)。SXF 仕様は既定義線種のピッチを数値で定めていないので、
 *   JIS Z 8312 の線の形(破線・点線・一点鎖線・二点鎖線)に合わせた値を置く。番号が表に無ければ実線。
 */
object PaperStroke {
    val SXF_WIDTH_MM: List<Double> = listOf(0.13, 0.18, 0.25, 0.35, 0.5, 0.7, 1.0, 1.4, 2.0)

    /** SXF 線種番号 → [線, 空白, 線, 空白 ...] (紙 mm)。1 = 実線は無し */
    val SXF_DASH_MM: Map<Int, DoubleArray> = mapOf(
        2 to doubleArrayOf(3.0, 1.0),                           // dashed 破線
        3 to doubleArrayOf(3.0, 3.0),                           // dashed spaced 跳び破線
        4 to doubleArrayOf(10.0, 1.0, 0.5, 1.0),                // long dashed dotted 一点長鎖線
        5 to doubleArrayOf(10.0, 1.0, 0.5, 1.0, 0.5, 1.0),      // long dashed double-dotted 二点長鎖線
        6 to doubleArrayOf(10.0, 1.0, 0.5, 1.0, 0.5, 1.0, 0.5, 1.0), // long dashed triplicate-dotted 三点長鎖線
        7 to doubleArrayOf(0.5, 1.0),                           // dotted 点線
        8 to doubleArrayOf(6.8, 1.5, 0.5, 1.5),                 // chain 一点鎖線(CADWe'll の PDF の実測: 線 19.2pt 空白 4.2pt 点 1.44pt)
        9 to doubleArrayOf(6.0, 1.0, 0.5, 1.0, 0.5, 1.0),       // chain double dash 二点鎖線
        10 to doubleArrayOf(3.0, 1.0, 0.5, 1.0),                // dashed dotted 一点短鎖線
    )

    /** 線幅番号 → 紙 mm。[dpi] があればそのドットに丸める(最低 1 ドット) */
    fun widthMm(sxfWidth: Int, dpi: Int? = null): Double {
        val mm = SXF_WIDTH_MM[(if (sxfWidth in 1..9) sxfWidth else 1) - 1]
        if (dpi == null) return mm
        val dots = (mm / 25.4 * dpi).roundToInt().coerceAtLeast(1)
        return dots * 25.4 / dpi
    }

    /**
     * 筆。[unitsPerMm] = ワールド単位 / 紙 mm。
     * [lengthMm] (線分の紙の長さ)がパターン 1 周期より短い時は実線にする(CADWe'll の PDF で、一点鎖線の 10mm の線分「L=10.0」の縦線が実線)。
     */
    fun stroke(sxfLineType: Int, sxfWidth: Int, unitsPerMm: Double, dpi: Int? = null, lengthMm: Double? = null): BasicStroke {
        val w = (widthMm(sxfWidth, dpi) * unitsPerMm).toFloat()
        val pattern = SXF_DASH_MM[sxfLineType]?.takeIf { lengthMm == null || lengthMm >= it.sum() }
        val dash = pattern?.map { (it * unitsPerMm).toFloat() }?.toFloatArray()
        return if (dash == null) BasicStroke(w, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f)
        else BasicStroke(w, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, dash, 0f)
    }
}
