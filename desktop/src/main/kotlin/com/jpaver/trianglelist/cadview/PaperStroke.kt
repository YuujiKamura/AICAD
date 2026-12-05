package com.jpaver.trianglelist.cadview

import java.awt.BasicStroke
import kotlin.math.roundToInt

/**
 * 紙の上の線幅・線種(SXF の番号)を Java2D の筆にする。PDF 出力([com.jpaver.trianglelist.pdf.DrawingPdfExporter])用。
 *
 * - 線幅: SXF 線幅番号 1..9 → 0.13 0.18 0.25 0.35 0.5 0.7 1.0 1.4 2.0 mm(DxfToSfc.SXF_WIDTH_MM と同じ表)。0(指定なし)は 1(0.13mm)。
 *   CADWe'll の PDF は線幅を 600dpi のドットに丸めている(0.13→0.36pt、0.18→0.48pt、0.25→0.72pt、1.4→3.96pt。
 *   2026-11-13、完成図面_横断図（1）.pdf の線幅の実測)。[dpi] を渡すと同じ丸めをする。
 * - 線端: 角端(CAP_SQUARE)。CADWe'll の PDF は全線が線端 2(projecting square、線幅の半分だけ端から伸びる)、2026-11-16 golden 5 枚の全線で実測。
 * - 線種: SXF 既定義線種の番号 → 破線のパターン(紙 mm)。SXF 仕様は既定義線種のピッチを数値で定めていないので、
 *   JIS Z 8312 の線の形(破線・点線・一点鎖線・二点鎖線)に合わせた値を置く。番号が表に無ければ実線。
 */
object PaperStroke {
    val SXF_WIDTH_MM: List<Double> = listOf(0.13, 0.18, 0.25, 0.35, 0.5, 0.7, 1.0, 1.4, 2.0)

    /** SXF 線種番号 → [線, 空白, 線, 空白 ...] (紙 mm)。1 = 実線は無し */
    val SXF_DASH_MM: Map<Int, DoubleArray> = mapOf(
        2 to doubleArrayOf(6.0, 1.5),                           // dashed 破線(CADWe'll の PDF の実測: 内側の線 17.0pt 空白 4.25pt、golden 5 枚 40 本)
        3 to doubleArrayOf(3.0, 3.0),                           // dashed spaced 跳び破線
        4 to doubleArrayOf(10.0, 1.0, 0.5, 1.0),                // long dashed dotted 一点長鎖線
        5 to doubleArrayOf(10.0, 1.0, 0.5, 1.0, 0.5, 1.0),      // long dashed double-dotted 二点長鎖線
        6 to doubleArrayOf(10.0, 1.0, 0.5, 1.0, 0.5, 1.0, 0.5, 1.0), // long dashed triplicate-dotted 三点長鎖線
        7 to doubleArrayOf(0.25, 1.5),                          // dotted 点線(CADWe'll の PDF の実測: 点 0.72pt 空白 4.2pt)
        8 to doubleArrayOf(12.0, 1.5, 3.5, 1.5),                // chain 一点鎖線(CADWe'll の PDF の実測: 内側の長線 34.0pt 空白 4.25pt 短線 9.96pt。
                                                                // 端の線は長さが変わる([pieces])。以前の 6.8/0.5 は端の線と、重なった別の図形を読んでいた)
        9 to doubleArrayOf(6.0, 1.0, 0.5, 1.0, 0.5, 1.0),       // chain double dash 二点鎖線
        10 to doubleArrayOf(3.0, 1.0, 0.5, 1.0),                // dashed dotted 一点短鎖線
    )

    /** 縮尺の無い図面を画面に描く時の線の太さ(px)。紙 mm ÷ 0.25（0.5mm→2px、1.0mm→4px、2.0mm→8px）、最低 1px。0(指定なし)は 1px */
    fun screenPx(sxfWidth: Int): Double =
        if (sxfWidth !in 1..9) 1.0 else maxOf(1.0, Math.round(SXF_WIDTH_MM[sxfWidth - 1] / 0.25).toDouble())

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
        return if (dash == null) BasicStroke(w, BasicStroke.CAP_SQUARE, BasicStroke.JOIN_MITER, 10f)
        else BasicStroke(w, BasicStroke.CAP_SQUARE, BasicStroke.JOIN_MITER, 10f, dash, 0f)
    }

    /** 線種のパターン(紙 mm)。[dpi] があれば各長さをそのドットに丸める(最低 1 ドット)。表に無ければ null(実線) */
    fun patternMm(sxfLineType: Int, dpi: Int? = null): DoubleArray? {
        val p = SXF_DASH_MM[sxfLineType] ?: return null
        if (dpi == null) return p
        return DoubleArray(p.size) { (p[it] / 25.4 * dpi).roundToInt().coerceAtLeast(1) * 25.4 / dpi }
    }

    /**
     * 直線 1 本を破線・鎖線にした時の、線を引く区間 [始点からの距離, 終点からの距離](紙 mm)の並び。null = 実線で 1 本引く。
     *
     * CADWe'll の PDF の描き方(2026-11-16、golden 5 枚の破線・点線・一点鎖線 80 本で実測):
     * 線は必ず線(パターンの先頭 d0)で始まり線で終わる。内側はパターンどおりの長さ、**両端の線が余りを等分に受け持つ**。
     * 並びは 端 | g0 d1 g1 … gn | (d0 g0 d1 … gn) × k | 端。端の長さ e = (長さ − (P − d0) − k·P) / 2(P = 1 周期)。
     * k は e ≥ d0 / 2 となる最大の数。k = 0 でも e < d0 / 2(= 長さ < P)なら実線。
     * 例: 破線(6/1.5)の 47.5pt の線 = 端 10.95 | 1.5mm | 17.0 | 1.5mm | 端 10.97(pt)。
     */
    fun pieces(lengthMm: Double, pattern: DoubleArray): List<DoubleArray>? {
        if (pattern.size < 2) return null
        val period = pattern.sum()
        val d0 = pattern[0]
        val inner = period - d0
        if (lengthMm < period) return null
        val k = Math.floor((lengthMm - inner - d0) / period).toInt().coerceAtLeast(0)
        val e = (lengthMm - inner - k * period) / 2.0
        val out = mutableListOf(doubleArrayOf(0.0, e))
        var t = e
        // 端の後の g0 d1 g1 … gn、そのあと (d0 g0 d1 … gn) × k
        val seq = ArrayList<Double>()
        for (i in 1 until pattern.size) seq += pattern[i]
        repeat(k) { for (i in pattern.indices) seq += if (i == 0) pattern[0] else pattern[i] }
        // seq の並び: g0, d1, g1, …, gn, [d0, g0, d1, …, gn] × k。インデックスの偶奇でなくパターン上の位置で線/空白を判定
        var pos = 1
        for (len in seq) {
            if (pos % 2 == 0) out += doubleArrayOf(t, t + len)
            t += len
            pos = (pos + 1) % pattern.size
        }
        out += doubleArrayOf(lengthMm - e, lengthMm)
        return out
    }
}
