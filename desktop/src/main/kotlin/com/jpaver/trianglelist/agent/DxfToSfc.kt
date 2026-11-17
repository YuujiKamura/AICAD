package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.datamanager.sjisByteLength
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import java.time.LocalDateTime
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * 内部形式(DxfParseResult: DXF / SFC / tfv の読み込み結果)を、CAD製図基準のレイヤ名で
 * SXF(SFC, Ver.2 レベル2 feature_mode) に書き出す。
 *
 * 出力は [DenshiNohinSfcChecker] を通す前提。レイヤ対応・線幅は [DenshiLayerMap] のデータで決め、
 * 対応表に無い元レイヤは [Result.unmapped] に必ず返す（黙って握りつぶさない）。
 */
object DenshiLayerMap {
    /** 元レイヤ名 → 基準レイヤ名。国交省 CAD製図基準 令和7年12月 1-5-7 / 表1-4 */
    val DEFAULT: Map<String, String> = mapOf(
        // 外枠・表題欄（過去の提出図面と同じ C-TTL-FRAM / C-TTL）
        "FRAME" to "C-TTL-FRAM",
        "TITLE_BLOCK" to "C-TTL",
        // 現況・基準（道路境界、測点、測量点）
        "ROAD_BOUNDARY" to "C-BGD",
        "ROAD" to "C-BGD",
        "BOUNDARY" to "C-BGD",
        "SURVEY" to "C-BGD",
        "SURVEY_POINT" to "C-BMK",
        "STATION_LINE" to "C-BMK",
        // 当該図面で表す構造物（舗装）
        "PAVEMENT_BORDER" to "C-STR",
        "PAVEMENT_HATCH" to "C-STR",
        "STRUCTURE" to "C-STR",
        "SUBROAD" to "C-STR",
        "HATCH" to "C-STR",
        "REDLINE" to "C-STR",
        // 数量・寸法・記号・文章
        "AREA_TABLE" to "C-MTR",
        "DIMENSION" to "C-DCR",
        "SYMBOL" to "C-DCR",
        "TEXT" to "C-DOC",
        "0" to "C-DOC",
    )
    // レイヤ名は半角英数のみ。日本語(全角)は基準上は可だが使用文字規定・チェックソフトの扱いに依存するため入れない
    // (過去の提出図面 16 本は全て半角英数。ユーザー指示 2026-11-03)。

    /**
     * 実図面(tfv など)のレイヤ名 → 基準レイヤ。設計者提供の名前(`D-STR-SLN1`、`C-COL-TXT1-測点等` など)を整える。
     * 上から順に最初に合った規則を使う。どれにも合わなければ null(呼び出し側が C-DOC に落として報告する)。
     */
    private val NAME_RULES: List<Pair<Regex, String>> = listOf(
        Regex("^[SDCM]-TTL-FRAM.*") to "C-TTL-FRAM",
        Regex("^[SDCM]-TTL.*") to "C-TTL",
        Regex("^[SDCM]-BGD.*") to "C-BGD",
        Regex("^[SDCM]-BMK.*") to "C-BMK",
        Regex("^[SDCM]-STR.*") to "C-STR",
        Regex("^[SDCM]-BYP.*") to "C-BYP",
        Regex("^[SDCM]-MTR.*") to "C-MTR",
        Regex("^[SDCM]-DCR.*") to "C-DCR",
        Regex("^[SDCM]-DOC.*") to "C-DOC",
        Regex("^[SDCM]-SUV.*") to "C-SUV",
        // CADWe'll の既定に近い名前(設計者提供図面に残っている)
        Regex("^C-+COL-TXT1.*測点.*") to "C-BMK",
        Regex("^C-+COL-TXT1.*") to "C-DOC",
        Regex("^C-+COL-COL1-OL.*") to "C-STR",
        Regex("^C-+COL-COL.*") to "C-STR",
        Regex("^V-nas.*") to "C-BGD",
        Regex("^舗装施工範囲.*") to "C-STR",
        Regex("^新規旗揚げ.*") to "C-DCR",
        Regex("^通常$") to "C-DOC",
    )

    /**
     * 納品済みの図面(熊本市 2021-2025、電子納品支援ソフト DNS2 に登録された図面と中身が一致した 15 本 + 1 本)の実測:
     * 図形が入るレイヤは 4 種だけ。輪郭=C-TTL、表題欄・枠=C-TTL-FRAM、**赤い図形=C-STR、それ以外=C-BGD**。
     * (STR の赤の件数 = 赤い図形の件数と一致。赤が無い図面は STR 自体が無い。例外は旧 2 本の C-BMK-*、別の旧 2 本の C-COL-COL1 のみ)
     * ユーザー指示 2026-11-03「正解名のやつ以外はなくさないと提出用と同一にならない」。
     */
    val DELIVERED_LAYERS: Set<String> = setOf("C-TTL", "C-TTL-FRAM", "C-BGD", "C-STR")

    /** 名前規則で決まった基準レイヤ [std] を、図形の色(SXF 番号 2=赤)で納品済みの 4 種に畳む。 */
    /**
     * 納品の色: 赤(C-STR)だけ色を残し、それ以外のレイヤの図形は白(8 = 紙では黒)。
     * A納図の図面チェックが C0PL004Z の C-BGD の青(線 106・円 31・文字 131)と C-TTL の赤文字を全部白に直した(2026-11-04、279 件の差分)。
     */
    fun colourFor(layer: String, sxfColour: Int): Int = if (layer.startsWith("C-STR")) sxfColour else 8

    /** 納品の線幅番号: 1/3/5/8 へ切り捨て(A納図の自動修正と同じ) */
    fun deliveredWidth(w: Int): Int = listOf(1, 3, 5, 8).lastOrNull { it <= w } ?: 1

    fun fold(std: String, sxfColour: Int): String = when {
        std == "C-TTL" || std == "C-TTL-FRAM" -> std
        sxfColour == 2 -> "C-STR"
        else -> "C-BGD"
    }

    /** 元レイヤ名 → 基準レイヤ。完全一致の表([DEFAULT])、次に名前規則。合わなければ null */
    fun standardLayer(src: String): String? =
        DEFAULT[src] ?: DEFAULT[src.uppercase()] ?: NAME_RULES.firstOrNull { it.first.matches(src) }?.second

    /**
     * 基準レイヤ → 線幅番号(1..9 = 0.13 0.18 0.25 0.35 0.5 0.7 1.0 1.4 2.0)。
     * 過去の提出図面の使い分け(構造物 0.5 / 他 0.13)に合わせた暫定値。表題欄は 0.25、枠は 0.5。
     */
    fun widthIndexFor(layer: String): Int = when {
        layer == "C-TTL" -> 3          // 表題欄の罫線。全部 1.4 にすると内側の罫線まで太くなる(CADWe'll で確認)
        layer.startsWith("C-TTL") -> 5 // 枠
        layer.startsWith("C-STR") -> 5
        else -> 1
    }
}

object DxfToSfc {

    data class Result(
        val sfc: String,
        /** 対応表に無く既定レイヤ(C-DOC)に落とした元レイヤ名 */
        val unmapped: Set<String>,
        /** 出力に使った基準レイヤ（定義順） */
        val layers: List<String>,
        /** 紙(mm) / モデル の縮尺。紙座標 = モデル座標 × scale + offset */
        val scale: Double,
        val skipped: Map<String, Int>,
        /** 検出した輪郭の余白(左,下,右,上 mm)。輪郭が見つからなければ null */
        val frameMargins: List<Double>? = null,
        /** 紙外・密集範囲の外として除外した輪郭・表題欄(C-TTL / C-TTL-FRAM)の図形(レイヤ → 件数)。空でなければ図面として成り立たない */
        val droppedTitle: Map<String, Int> = emptyMap(),
    )

    private val STANDARD_DENOMINATORS = listOf(1, 2, 5, 10, 20, 25, 30, 40, 50, 100, 150, 200, 250, 300, 500, 1000, 2000, 2500, 5000)
    private const val SHEET_W = 841.0
    private const val SHEET_H = 594.0
    private const val MARGIN = 0.0 // 枠が紙いっぱい(841x594)の図面を 1/N で収めるため余白は取らない
    private const val MIN_ITEMS_FOR_TRIM = 200
    /** [Result.skipped] の鍵の頭。後ろに (基準レイヤ) が付く */
    const val PAPER_OUTSIDE_PREFIX = "紙外の図形を除外"
    const val TRIM_PREFIX = "用紙枠が無く密集範囲の外として除外"
    private const val TRIM = 0.005
    /** SXF 定義済み色番号 → 名前(pre_defined_colour_feature で宣言する。番号は固定、宣言順は無関係)。1〜8 と 15 は CADWe'll の出力で確認済み */
    internal val SXF_COLOUR_NAMES: Map<Int, String> = mapOf(1 to "black", 2 to "red", 3 to "green", 4 to "blue", 5 to "yellow", 6 to "magenta", 7 to "cyan", 8 to "white", 15 to "lightgray")

    /** SXF 線種番号 → 名前。1,2,7,8 は CADWe'll の出力で確認済み。他は連続線(1)に落とす */
    internal val SXF_LINETYPE_NAMES: Map<Int, String> = mapOf(1 to "continuous", 2 to "dashed", 7 to "dotted", 8 to "chain")

    /** SXF 線幅番号 1..9 → mm */
    internal val SXF_WIDTH_MM: List<String> = listOf("0.130000", "0.180000", "0.250000", "0.350000", "0.500000", "0.700000", "1.000000", "1.400000", "2.000000")
    private const val DEFAULT_LAYER = "C-DOC"

    /** DXF の ACI 色 → SXF の定義済み色番号。9(明灰)→15。表に無い色は白(8)。 */
    internal fun aciToSxf(aci: Int): Int = when (aci) {
        1 -> 2   // 赤
        2 -> 5   // 黄
        3 -> 3   // 緑
        4 -> 7   // シアン
        5 -> 4   // 青
        6 -> 6   // マジェンタ
        9 -> 15  // 明灰
        else -> 8 // 白(紙では黒)
    }

    private fun sxfLineType(lt: Int): Int = if (lt in SXF_LINETYPE_NAMES) lt else 1

    /**
     * 用紙枠の矩形 [x0,y0,x1,y1] を探す。条件: 頂点4〜5点の閉じた折れ線で、全頂点が外接矩形の四隅にあり、
     * 縦横比が A 判(√2)の ±1% 以内。複数あれば最大面積。無ければ null。
     */
    internal fun findSheetRect(src: DxfParseResult): DoubleArray? {
        val ratio = Math.sqrt(2.0)
        var best: DoubleArray? = null
        var bestArea = 0.0
        for (p in src.lwPolylines) {
            if (p.vertices.size !in 4..6) continue
            val xs = p.vertices.map { it.first }; val ys = p.vertices.map { it.second }
            val x0 = xs.min(); val x1 = xs.max(); val y0 = ys.min(); val y1 = ys.max()
            val w = x1 - x0; val h = y1 - y0
            if (w <= 0.0 || h <= 0.0) continue
            val eps = max(w, h) * 1e-6
            val corners = p.vertices.all { (x, y) -> (Math.abs(x - x0) < eps || Math.abs(x - x1) < eps) && (Math.abs(y - y0) < eps || Math.abs(y - y1) < eps) }
            if (!corners) continue
            val r = w / h
            if (Math.abs(r - ratio) / ratio > 0.01) continue
            if (w * h > bestArea) { bestArea = w * h; best = doubleArrayOf(x0, y0, x1, y1) }
        }
        return best
    }

    /** 土木 CAD 製図基準 表1-2 の A1 の輪郭(外枠)の余白 */
    const val FRAME_MARGIN_MM = 20.0

    /**
     * 用紙の外形線(紙の端の矩形)が無い図面の用紙矩形を、輪郭線(外枠)から求める(H の PDF 出力 2026-11-13 と同じ考え方)。
     * 輪郭線 = 軸に平行な矩形(4 本の線、または頂点 4〜6 の折れ線)で、縦横比が A1 の輪郭 (841-40):(594-40) の ±0.5%。
     * 最大のものを取り、余白 20mm を外へ足す。完成図面_第1号_平面図.tfv: 輪郭 400500×277000 → 1/500(CADWe'll の SFC の sfig 尺度 0.002 と一致)。
     *
     * なぜ要るか: AICAD の SFC 変換は紙の端の矩形を「用紙の端の線/矩形を除去」で消す。その SFC を CADWe'll で開いて tfv に保存し直すと
     * (2026-11-12 の 完成図面_第1・5号)、tfv に紙の端の矩形が無くなり、[findSheetRect] が null → 密集範囲の外れ値除外で輪郭・表題欄が消えていた。
     */
    internal fun innerFrameSheet(p: DxfParseResult): DoubleArray? {
        val iw = SHEET_W - 2 * FRAME_MARGIN_MM; val ih = SHEET_H - 2 * FRAME_MARGIN_MM
        val rects = mutableListOf<DoubleArray>()
        for (pl in p.lwPolylines) {
            if (pl.vertices.size !in 4..6) continue
            val x0 = pl.vertices.minOf { it.first }; val x1 = pl.vertices.maxOf { it.first }
            val y0 = pl.vertices.minOf { it.second }; val y1 = pl.vertices.maxOf { it.second }
            val eps = maxOf(x1 - x0, y1 - y0) * 1e-6
            if (pl.vertices.all { (x, y) -> (Math.abs(x - x0) < eps || Math.abs(x - x1) < eps) && (Math.abs(y - y0) < eps || Math.abs(y - y1) < eps) }) rects += doubleArrayOf(x0, y0, x1, y1)
        }
        val hs = p.lines.filter { it.y1 == it.y2 && it.x1 != it.x2 }.map { doubleArrayOf(minOf(it.x1, it.x2), maxOf(it.x1, it.x2), it.y1) }
        val vs = p.lines.filter { it.x1 == it.x2 && it.y1 != it.y2 }.map { doubleArrayOf(minOf(it.y1, it.y2), maxOf(it.y1, it.y2), it.x1) }
        fun near(a: Double, b: Double, eps: Double) = Math.abs(a - b) < eps
        for ((x0, x1, ya) in hs) for ((bx0, bx1, yb) in hs) {
            if (yb <= ya) continue
            val eps = (x1 - x0) * 1e-6
            if (!near(x0, bx0, eps) || !near(x1, bx1, eps)) continue
            fun side(x: Double) = vs.any { (v0, v1, vx) -> near(vx, x, eps) && near(v0, ya, eps) && near(v1, yb, eps) }
            if (side(x0) && side(x1)) rects += doubleArrayOf(x0, ya, x1, yb)
        }
        val best = rects.filter { r -> val w = r[2] - r[0]; val h = r[3] - r[1]; h > 0 && Math.abs(w / h - iw / ih) / (iw / ih) < 0.005 }
            .maxByOrNull { (it[2] - it[0]) * (it[3] - it[1]) } ?: return null
        val k = (best[2] - best[0]) / iw
        val m = FRAME_MARGIN_MM * k
        return doubleArrayOf(best[0] - m, best[1] - m, best[2] + m, best[3] + m)
    }

    /** 用紙矩形: 紙の端の矩形([findSheetRect])、無ければ輪郭線から([innerFrameSheet])。どちらも無ければ null */
    fun findSheet(src: DxfParseResult): DoubleArray? = findSheetRect(src) ?: innerFrameSheet(src)

    /** 折れ線が軸平行な矩形(頂点4〜6、重複・閉じ点を許す)なら 2、他は 0 */
    private fun rectKind(v: List<Pair<Double, Double>>): Int {
        if (v.size !in 4..6) return 0
        val x0 = v.minOf { it.first }; val x1 = v.maxOf { it.first }; val y0 = v.minOf { it.second }; val y1 = v.maxOf { it.second }
        val eps = max(x1 - x0, y1 - y0) * 1e-9
        return if (v.all { (x, y) -> (Math.abs(x - x0) < eps || Math.abs(x - x1) < eps) && (Math.abs(y - y0) < eps || Math.abs(y - y1) < eps) }) 2 else 0
    }

    /** DxfText の(水平0..2, 垂直0..3) → SXF の配置番号 1..9（テンキー配置、7-8-9 が上段）。 */
    internal fun tenkey(alignH: Int, alignV: Int): Int {
        val row = when (alignV) { 2 -> 1; 3 -> 2; else -> 0 }
        return 1 + alignH.coerceIn(0, 2) + 3 * row
    }

    /** text_string_feature の 文字範囲高・文字範囲幅・文字間隔・文字書出し方向 */
    internal data class TextBox(val height: Double, val width: Double, val spacing: Double, val direct: Int)

    /** 等幅 CAD 文字の送り比(全角 1、ASCII・半角カナ 0.5)。AwtCadPanel.cadCharWeight と同じ */
    internal fun charWeight(c: Char): Double = if (c.code in 0x20..0x7E || c.code in 0xFF61..0xFF9F) 0.5 else 1.0

    /**
     * SXF の文字範囲(文字列全体の外形の矩形。配置基点はこの矩形の 9 点)。
     * SXF 技術者リファレンスブック 2016 年度版 3.3(8) 文字(p.3-27/3-28): 「文字範囲高・文字範囲幅 = 文字列全体の高さと幅」「文字書出し方向 横書き 1 / 縦書き 2」。
     *   http://www.ocf.or.jp/sxf/pdf/referencebook/2016/reference_book_03_20160620.pdf
     * - 横書き(direct=1): 高さ = 文字高、幅 = Σ(字幅 × 全角/半角の比) + 字間 × (字数−1)。字幅が無い時だけ従来の推定値を使う。
     * - 縦書き(direct=2): 高さ = 列の長さ = Σ(全角 字の幅 / 半角 その半分) + 文字間隔 ×(字数 − 1)、幅 = 字の幅(無ければ文字高)、文字間隔 = tfv の値。
     *   CADWe'll の SFC と一致: 「白線(実線）」 height 1995 = 全角 5 × 350 + 半角 175 + 間隔 14 × 5、width 350(完成図面_横断図（1）)。
     */
    internal fun textBox(t: DxfText, monospaceAdvance: Double?): TextBox {
        if (!t.vertical) {
            val cw = t.charWidth?.takeIf { it > 0.0 }
            val width = if (cw != null) t.text.sumOf { charWeight(it) * cw } + t.charSpacing * (t.text.length - 1).coerceAtLeast(0)
                else sjisByteLength(t.text) * t.height * (monospaceAdvance?.div(2.0) ?: 0.5)
            return TextBox(t.height, width, if (cw != null) t.charSpacing else 0.0, 1)
        }
        val cw = t.charWidth?.takeIf { it > 0.0 } ?: t.height
        val length = t.text.sumOf { charWeight(it) * cw } + t.charSpacing * (t.text.length - 1).coerceAtLeast(0)
        return TextBox(length, cw, t.charSpacing, 2)
    }

    /** SFC の文字列は非 ASCII を \X2\UTF16HEX\X0\ で書く（FILE_NAME 用）。 */
    internal fun x2(s: String): String {
        val sb = StringBuilder()
        var inWide = false
        for (c in s) {
            if (c.code in 0x20..0x7E && c != '\'' && c != '\\') {
                if (inWide) { sb.append("\\X0\\"); inWide = false }
                sb.append(c)
            } else {
                if (!inWide) { sb.append("\\X2\\"); inWide = true }
                sb.append(String.format(Locale.ROOT, "%04X", c.code))
            }
        }
        if (inWide) sb.append("\\X0\\")
        return sb.toString()
    }

    private fun fmt(v: Double): String = String.format(Locale.ROOT, "%.6f", v)

    fun convert(
        src: DxfParseResult,
        title: String,
        fileName: String,
        layerMap: Map<String, String> = DenshiLayerMap.DEFAULT,
        now: LocalDateTime = LocalDateTime.now(),
    ): Result {
        src.texts.forEach { t ->
            val invalid = SfcSubmissionRules.invalidCharacters(t.text)
            require(invalid.isEmpty()) {
                "SFC使用不可文字: 図面=$fileName 文字=${t.text} 文字ID=${t.sourceId} 禁止=${invalid.distinct().joinToString("")}"
            }
        }
        src.preservedSfcFeatures.filter { it.featureType == "text_string_feature" }.forEach { f ->
            val value = DenshiNohinSfcChecker.splitArgs(f.rawArguments).getOrNull(3).orEmpty()
            val invalid = SfcSubmissionRules.invalidCharacters(value)
            require(invalid.isEmpty()) {
                "SFC使用不可文字: 図面=$fileName 文字=$value 文字ID=${f.sourceId} 禁止=${invalid.distinct().joinToString("")}"
            }
        }
        val unmapped = sortedSetOf<String>()
        fun std(layer: String): String = layerMap[layer] ?: layerMap[layer.uppercase()] ?: DenshiLayerMap.standardLayer(layer) ?: run {
            unmapped += layer
            DEFAULT_LAYER
        }

        // ---- 1. 図形を基準レイヤ付きに正規化し、範囲を測る -------------------------------
        val skipped = mutableMapOf<String, Int>()
        val used = linkedSetOf("C-TTL", "C-TTL-FRAM") // 先頭固定。実際に使われなかったものは後で外す

        // 描画は「紙座標への写像 (s, ox, oy) とレイヤ番号表」が決まってから文字列化する
        class Item(
            var layer: String, val x0: Double, val y0: Double, val x1: Double, val y1: Double, val kind: Int,
            val colour: Int, val lineType: Int, widthOverride: Int, val sourceId: Int? = null,
            /** 単色の塗り。build は使わず、境界の複合曲線と一緒に最後に書く */
            val fill: com.jpaver.trianglelist.dxf.DxfHatch? = null,
            /** 元の折れ線(塗りの輪郭と同じ頂点なら、単独では書かず塗りの複合曲線の構成要素として書く) */
            val poly: com.jpaver.trianglelist.dxf.DxfLwPolyline? = null,
            val build: (idx: Int, wi: Int) -> String,
        ) {
            /** 図形自身の線幅があればそれ、無ければレイヤごとの既定 */
            // 表題欄・輪郭(C-TTL)は 1.4mm 固定: A納図の図面チェックが C0PL004Z の C-TTL の線を全部 1.4mm に直した(2026-11-04)
            var width: Int = if (layer == "C-TTL") 8 else if (widthOverride in 1..9) widthOverride else DenshiLayerMap.widthIndexFor(layer)
        }
        val items = mutableListOf<Item>()

        for (l in src.lines) {
            val col = aciToSxf(l.color); val lt = sxfLineType(l.lineType)
            val layer = DenshiLayerMap.fold(std(l.layer), col); used += layer; val dc = DenshiLayerMap.colourFor(layer, col)
            items += Item(layer, min(l.x1, l.x2), min(l.y1, l.y2), max(l.x1, l.x2), max(l.y1, l.y2), 1, col, lt, l.lineWidth, sourceId = l.sourceId) { idx, wi ->
                "line_feature('$idx','$dc','$lt','$wi','${fmt(l.x1)}','${fmt(l.y1)}','${fmt(l.x2)}','${fmt(l.y2)}')"
            }
        }
        for (c in src.circles) {
            val col = aciToSxf(c.color); val lt = sxfLineType(c.lineType)
            val layer = DenshiLayerMap.fold(std(c.layer), col); used += layer; val dc = DenshiLayerMap.colourFor(layer, col)
            items += Item(layer, c.centerX - c.radius, c.centerY - c.radius, c.centerX + c.radius, c.centerY + c.radius, 0, col, lt, c.lineWidth, sourceId = c.sourceId) { idx, wi ->
                "circle_feature('$idx','$dc','$lt','$wi','${fmt(c.centerX)}','${fmt(c.centerY)}','${fmt(c.radius)}')"
            }
        }
        for (a in src.arcs) {
            val col = aciToSxf(a.color); val lt = sxfLineType(a.lineType)
            val layer = DenshiLayerMap.fold(std(a.layer), col); used += layer; val dc = DenshiLayerMap.colourFor(layer, col)
            // 向きの印: 0 = 反時計回り(始角→終角)、1 = 時計回り。CADWe'll の出力で確認(2026-11-03)
            items += Item(layer, a.centerX - a.radius, a.centerY - a.radius, a.centerX + a.radius, a.centerY + a.radius, 0, col, lt, a.lineWidth, sourceId = a.sourceId) { idx, wi ->
                "arc_feature('$idx','$dc','$lt','$wi','${fmt(a.centerX)}','${fmt(a.centerY)}','${fmt(a.radius)}','0','${fmt(a.startAngle)}','${fmt(a.endAngle)}')"
            }
        }
        for (p in src.lwPolylines) {
            if (p.vertices.size < 2) { skipped.merge("polyline<2点", 1, Int::plus); continue }
            val col = aciToSxf(p.color); val lt = sxfLineType(p.lineType)
            val layer = DenshiLayerMap.fold(std(p.layer), col); used += layer; val dc = DenshiLayerMap.colourFor(layer, col)
            val pts = if (p.isClosed && p.vertices.first() != p.vertices.last()) p.vertices + p.vertices.first() else p.vertices
            items += Item(layer, p.vertices.minOf { it.first }, p.vertices.minOf { it.second }, p.vertices.maxOf { it.first }, p.vertices.maxOf { it.second }, rectKind(p.vertices), col, lt, p.lineWidth, sourceId = p.sourceId, poly = p) { idx, wi ->
                val xs = pts.joinToString(",") { fmt(it.first) }
                val ys = pts.joinToString(",") { fmt(it.second) }
                "polyline_feature('$idx','$dc','$lt','$wi','${pts.size}','($xs)','($ys)')"
            }
        }
        for (h in src.hatches) {
            if (h.displayOnly) continue // SFC の塗りを描くための写し。元の feature は preserved で書く
            if (h.vertices.size < 3) { skipped.merge("hatch<3点", 1, Int::plus); continue }
            if (h.solid) { // 単色の塗り: 境界の複合曲線 + fill_area_style_colour_feature(書くのは最後)
                val col = aciToSxf(h.color); val lt = sxfLineType(h.lineType)
                val layer = DenshiLayerMap.fold(std(h.layer), col); used += layer
                items += Item(layer, h.vertices.minOf { it.first }, h.vertices.minOf { it.second }, h.vertices.maxOf { it.first }, h.vertices.maxOf { it.second }, 0, col, lt, h.lineWidth, sourceId = h.sourceId, fill = h) { _, _ -> "" }
                continue
            }
            // それ以外(DXF の HATCH など。模様が分からない)は輪郭線として出す。件数を skipped に残す
            skipped.merge("hatch塗り(輪郭のみ出力)", 1, Int::plus)
            val col = aciToSxf(h.color)
            val layer = DenshiLayerMap.fold(std(h.layer), col); used += layer; val dc = DenshiLayerMap.colourFor(layer, col)
            val pts = if (h.vertices.first() != h.vertices.last()) h.vertices + h.vertices.first() else h.vertices
            items += Item(layer, h.vertices.minOf { it.first }, h.vertices.minOf { it.second }, h.vertices.maxOf { it.first }, h.vertices.maxOf { it.second }, 0, col, 1, 0) { idx, wi ->
                val xs = pts.joinToString(",") { fmt(it.first) }
                val ys = pts.joinToString(",") { fmt(it.second) }
                "polyline_feature('$idx','$dc','1','$wi','${pts.size}','($xs)','($ys)')"
            }
        }
        for (m in src.pointMarkers) {
            val col = aciToSxf(m.color)
            val layer = DenshiLayerMap.fold(std(m.layer), col); used += layer; val dc = DenshiLayerMap.colourFor(layer, col)
            items += Item(layer, m.x, m.y, m.x, m.y, 0, col, 1, 0, sourceId = m.sourceId) { idx, _ ->
                "point_marker_feature('$idx','$dc','${fmt(m.x)}','${fmt(m.y)}','${m.markerCode}','${fmt(m.rotation)}','${fmt(m.scale)}')"
            }
        }
        for (e in src.ellipses) {
            val col = aciToSxf(e.color); val lt = sxfLineType(e.lineType)
            val layer = DenshiLayerMap.fold(std(e.layer), col); used += layer; val dc = DenshiLayerMap.colourFor(layer, col)
            val angle = Math.toRadians(e.rotation)
            val bx = kotlin.math.sqrt(e.radiusX * e.radiusX * kotlin.math.cos(angle) * kotlin.math.cos(angle) + e.radiusY * e.radiusY * kotlin.math.sin(angle) * kotlin.math.sin(angle))
            val by = kotlin.math.sqrt(e.radiusX * e.radiusX * kotlin.math.sin(angle) * kotlin.math.sin(angle) + e.radiusY * e.radiusY * kotlin.math.cos(angle) * kotlin.math.cos(angle))
            items += Item(layer, e.centerX - bx, e.centerY - by, e.centerX + bx, e.centerY + by, 0, col, lt, e.lineWidth, sourceId = e.sourceId) { idx, wi ->
                "ellipse_feature('$idx','$dc','$lt','$wi','${fmt(e.centerX)}','${fmt(e.centerY)}','${fmt(e.radiusX)}','${fmt(e.radiusY)}','${fmt(e.rotation)}')"
            }
        }

        val preservedDimensionIds = src.preservedSfcFeatures.filter { it.featureType == "linear_dim_feature" }.map { it.sourceId }.toSet()
        for (t in src.texts) {
            if (t.text.isEmpty() || t.sourceId in preservedDimensionIds) continue
            val col = aciToSxf(t.color)
            val layer = DenshiLayerMap.fold(std(t.layer), col); used += layer; val dc = DenshiLayerMap.colourFor(layer, col)
            items += Item(layer, t.x, t.y, t.x, t.y, 0, col, 1, 0, sourceId = t.sourceId) { idx, _ ->
                val b = textBox(t, src.monospaceAdvance)
                val rot = if (t.rotation < 0) 360 + t.rotation else t.rotation
                val sp = fmt(b.spacing)
                "text_string_feature('$idx','$dc','1',\\'${t.text}\\','${fmt(t.x)}','${fmt(t.y)}','${fmt(b.height)}','${fmt(b.width)}','$sp','${fmt(rot)}','0.00','${tenkey(t.alignH, t.alignV)}','${b.direct}')"
            }
        }

        val preserved = src.preservedSfcFeatures
        val rawLayers = mutableMapOf<Int, String>()
        val compositeMemberLayers = mutableMapOf<Int, String>()
        for (feature in preserved) {
            val sourceLayer = feature.layer
            if (sourceLayer != null) {
                val colour = feature.color?.let(::aciToSxf) ?: 8
                val layer = DenshiLayerMap.fold(std(sourceLayer), colour)
                used += layer
                rawLayers[feature.sourceId] = layer
            }
            for (member in feature.compositeMembers) {
                val sourceLayer = member.layer ?: continue
                val colour = member.color?.let(::aciToSxf) ?: 8
                val layer = DenshiLayerMap.fold(std(sourceLayer), colour)
                used += layer
                compositeMemberLayers[member.sourceId] = layer
            }
        }
        if (items.isEmpty() && preserved.isEmpty()) {
            return Result("", unmapped, emptyList(), 1.0, skipped)
        }

        // ---- 2. 範囲・縮尺・原点 --------------------------------------------------------------------
        // 用紙枠は「A 判の比率(√2)の軸平行な閉じた矩形」で探す（レイヤ名は当てにならない: tfv の FRAME は表題欄の線だけ）。
        // 見つかれば紙外(枠の外)の図形を除外して件数を報告。見つからなければ図形の密集範囲を主領域とし、
        // 離れた図形を除外する（図形が少ない・除外が5%超なら除外しない）。
        var kept: List<Item> = items
        if (items.isEmpty()) return Result("", unmapped, emptyList(), 1.0, skipped + ("no-bounds-for-preserved-features" to preserved.size))
        val sheetRect = findSheet(src)
        var fx0: Double; var fy0: Double; var fx1: Double; var fy1: Double
        if (sheetRect != null) {
            fx0 = sheetRect[0]; fy0 = sheetRect[1]; fx1 = sheetRect[2]; fy1 = sheetRect[3]
            val tx = (fx1 - fx0) * 0.01; val ty = (fy1 - fy0) * 0.01
            val inside = items.filter { it.x1 >= fx0 - tx && it.x0 <= fx1 + tx && it.y1 >= fy0 - ty && it.y0 <= fy1 + ty }
            kept = inside
            items.filter { it !in inside }.groupingBy { it.layer }.eachCount().forEach { (l, n) -> skipped["$PAPER_OUTSIDE_PREFIX($l)"] = n }
        } else {
            if (items.size >= MIN_ITEMS_FOR_TRIM) {
                fun q(sorted: List<Double>, p: Double) = sorted[((sorted.size - 1) * p).toInt()]
                val lowX = q(items.map { it.x0 }.sorted(), TRIM); val highX = q(items.map { it.x1 }.sorted(), 1 - TRIM)
                val lowY = q(items.map { it.y0 }.sorted(), TRIM); val highY = q(items.map { it.y1 }.sorted(), 1 - TRIM)
                val tx = (highX - lowX) * 0.02; val ty = (highY - lowY) * 0.02
                val inside = items.filter { it.x1 >= lowX - tx && it.x0 <= highX + tx && it.y1 >= lowY - ty && it.y0 <= highY + ty }
                val dropped = items.size - inside.size
                if (dropped * 20 <= items.size) {
                    kept = inside
                    items.filter { it !in inside }.groupingBy { it.layer }.eachCount().forEach { (l, n) -> skipped["$TRIM_PREFIX($l)"] = n }
                }
            }
            fx0 = kept.minOf { it.x0 }; fy0 = kept.minOf { it.y0 }; fx1 = kept.maxOf { it.x1 }; fy1 = kept.maxOf { it.y1 }
        }
        val w = fx1 - fx0; val h = fy1 - fy0
        val fit = min((SHEET_W - 2 * MARGIN) / max(w, 1e-9), (SHEET_H - 2 * MARGIN) / max(h, 1e-9))
        val declared = src.drawingScaleDenominator?.toDouble()?.takeIf { it > 0 }
        val scale = if (declared != null && 1.0 / declared <= fit * 1.0001) 1.0 / declared
        else (STANDARD_DENOMINATORS.map { 1.0 / it }.firstOrNull { it <= fit * 1.0001 } ?: fit)
        val ox = SHEET_W / 2 - (fx0 + fx1) / 2 * scale
        val oy = SHEET_H / 2 - (fy0 + fy1) / 2 * scale

        // ---- 2b. 輪郭(外枠)の整理: 表1-2 に合わせて C-TTL・標準線幅にし、紙の端の線/矩形は出力しない ----------------
        val sheetBoxW = SHEET_W; val sheetBoxH = SHEET_H
        val segs = kept.withIndex().mapNotNull { (i, it) ->
            val X0 = it.x0 * scale + ox; val X1 = it.x1 * scale + ox; val Y0 = it.y0 * scale + oy; val Y1 = it.y1 * scale + oy
            when (it.kind) { 1 -> SheetFrame.Seg(i, X0, Y0, X1, Y1); 2 -> SheetFrame.Seg(i, X0, Y0, X1, Y1, isRect = true); else -> null }
        }
        val frame = SheetFrame.find(segs, sheetBoxW, sheetBoxH)
        var frameMargins: List<Double>? = null
        if (frame != null) {
            frameMargins = frame.margins(sheetBoxW, sheetBoxH)
            val spec = SheetFrame.SPECS.getValue(1) // 用紙は A1 固定
            frame.members.forEach { i -> kept[i].layer = "C-TTL"; kept[i].width = spec.lineWidthIdx; used += "C-TTL" }
            if (frame.paperEdge.isNotEmpty()) skipped["用紙の端の線/矩形を除去"] = frame.paperEdge.size
            val drop = frame.paperEdge.toSet()
            kept = kept.filterIndexed { i, _ -> i !in drop }
        }

        val droppedTitle = skipped.entries.mapNotNull { (k, n) ->
            val layer = listOf(PAPER_OUTSIDE_PREFIX, TRIM_PREFIX).firstNotNullOfOrNull { pre -> k.takeIf { it.startsWith("$pre(") }?.removePrefix("$pre(")?.removeSuffix(")") }
            if (layer != null && layer.startsWith("C-TTL")) layer to n else null
        }.groupBy({ it.first }, { it.second }).mapValues { it.value.sum() }

        // ---- 2c. 単色の塗り: 同じレイヤ・同じ頂点の折れ線(tfv では塗りの直後の輪郭)を境界の複合曲線の構成要素にする ----------
        // CADWe'll の SFC(横断図(1) 2026-11-12)と同じ形: polyline_feature(閉じた境界) → composite_curve_org_feature → fill_area_style_colour_feature。
        // 輪郭の折れ線がある塗りは複合曲線を表示(印 1)、無ければ非表示(印 0)。
        val fillItems = kept.filter { it.fill != null }
        val boundaryOf = mutableMapOf<Item, Item>()
        run {
            val free = kept.filter { it.poly != null }.groupBy { it.layer to it.poly!!.vertices }.mapValues { it.value.toMutableList() }
            for (f in fillItems) free[f.layer to f.fill!!.vertices]?.removeFirstOrNull()?.let { boundaryOf[f] = it }
        }
        val boundaryItems = boundaryOf.values.toSet()

        // ---- 3. レイヤ表（使った物だけ。TTL・TTL-FRAM は枠が無くても先頭に確保しない） -----------
        val usedByItems = kept.map { it.layer }.toSet() + rawLayers.values + compositeMemberLayers.values
        val layers = used.filter { it in usedByItems }
        val layerIdx = layers.withIndex().associate { it.value to it.index + 1 }

        fun replaceTopLevelArgument(raw: String, index: Int, value: String): String {
            val ranges = mutableListOf<IntRange>()
            var start = 0; var depth = 0; var quoted = false; var i = 0
            while (i < raw.length) {
                val c = raw[i]
                if (c == '\\' && i + 1 < raw.length && raw[i + 1] == '\'') { quoted = !quoted; i += 2; continue }
                if (c == '\'') quoted = !quoted
                else if (!quoted) when (c) { '(' -> depth++; ')' -> depth--; ',' -> if (depth == 0) { ranges += start until i; start = i + 1 } }
                i++
            }
            ranges += start until raw.length
            val range = ranges.getOrNull(index) ?: return raw
            return raw.substring(0, range.first) + value + raw.substring(range.last + 1)
        }
        fun preservedBody(feature: com.jpaver.trianglelist.dxf.DxfSfcFeature, layerIdx: Map<String, Int>): String {
            var args = feature.rawArguments
            if (feature.featureType == "fill_area_style_hatching_feature") {
                args = com.jpaver.trianglelist.dxf.SfcFeatureArguments.mapHatchPatterns(args) { color, lineType, lineWidth, x, y, spacing, angle ->
                    val layerColor = rawLayers[feature.sourceId]?.let { DenshiLayerMap.colourFor(it, color) } ?: if (color == 2) 2 else 8
                    listOf(layerColor.toDouble(), lineType.toDouble(), DenshiLayerMap.deliveredWidth(lineWidth).toDouble(), x, y, spacing, angle)
                }
            }
            // Kept features and preserved features both store model coordinates. The emitted
            // sfig_locate_feature applies the output scale and paper offset once to every type.
            val layer = rawLayers[feature.sourceId]
            if (layer != null) args = replaceTopLevelArgument(args, 0, "'${layerIdx.getValue(layer)}'")
            feature.color?.let { rawColor ->
                val color = layer?.let { DenshiLayerMap.colourFor(it, aciToSxf(rawColor)) } ?: if (rawColor == 1) 2 else 8
                val colorIndex = when (feature.featureType) {
                    "composite_curve_org_feature" -> 0
                    "fill_area_style_tiles_feature" -> 2
                    else -> 1
                }
                args = replaceTopLevelArgument(args, colorIndex, "'$color'")
            }
            return "${feature.featureType}($args)"
        }
        // ---- 4. 文字列化 ---------------------------------------------------------------------------
        val sb = StringBuilder()
        fun apnd(s: String) { sb.append(s).append("\r\n") }
        val compositeMembers = preserved.flatMap { it.compositeMembers }
        val compositeMemberIds = compositeMembers.map { it.sourceId }.toSet()
        require(compositeMemberIds.size == compositeMembers.size) { "composite curve member feature ID is reused" }
        val emittedSourceIds = kept.mapNotNull { it.sourceId }.filterNot { it in compositeMemberIds } +
            preserved.map { it.sourceId } + compositeMembers.map { it.sourceId }
        require(emittedSourceIds.size == emittedSourceIds.toSet().size) { "SFC feature ID collides between retained entities and composite curves" }
        val reservedIds = (kept.mapNotNull { it.sourceId } + preserved.map { it.sourceId } + compositeMemberIds).toSet()
        val emittedIds = mutableSetOf<Int>()
        var id = 10
        var composites = 0 // fill_area_style_colour_feature の外形の番号 = ファイル中の composite_curve_org_feature の通し番号(1 から)
        fun ent(body: String, preferredId: Int? = null) {
            val actual = preferredId ?: run { while (id in reservedIds || id in emittedIds) id += 10; id }
            require(emittedIds.add(actual)) { "duplicate SFC feature id: $actual" }
            if (body.startsWith("composite_curve_org_feature(")) composites++
            sb.append("/*SXF\r\n#").append(actual).append(" = ").append(body).append("\r\nSXF*/\r\n")
            if (actual == id) id += 10
        }

        apnd("ISO-10303-21;")
        apnd("HEADER;")
        apnd("FILE_DESCRIPTION(('SCADEC level2 feature_mode'),")
        apnd("'2;1');")
        apnd("FILE_NAME('${x2(fileName)}',")
        apnd("'${now.year}-${now.monthValue}-${now.dayOfMonth}T${now.hour}:${now.minute}:${now.second}',")
        apnd("(''),")
        apnd("(''),")
        apnd("'SCADEC_API_Ver3.30\$\$2.0',")
        apnd("'AICAD',")
        apnd("'');")
        apnd("FILE_SCHEMA(('ASSOCIATIVE_DRAUGHTING'));")
        apnd("ENDSEC;")
        apnd("DATA;")
        // 使う色・線種・線幅は全て宣言する。宣言の無い色番号は CADWe'll が描かない(水色の線と文字が消えた実例 2026-11-03)。
        // 番号は SXF の固定番号。宣言は名前/値の宣言で、順序は無関係(CADWe'll の出力も使用順)。
        val usedColours = (kept.map { it.colour } + 8 + 2).toSortedSet()
        for (c in usedColours) ent("pre_defined_colour_feature(\\'" + SXF_COLOUR_NAMES.getValue(c) + "\\')")
        val usedLt = (kept.map { it.lineType } + 1).toSortedSet()
        for (t in usedLt) ent("pre_defined_font_feature(\\'" + SXF_LINETYPE_NAMES.getValue(t) + "\\')")
        for (wi in kept.map { it.width }.toSortedSet()) ent("width_feature('" + SXF_WIDTH_MM[wi - 1] + "')")
        ent("text_font_feature(\\'ＭＳ ゴシック\\')")
        // Preserve source IDs so SXF fill features continue to reference the corresponding curve definitions.
        data class Emission(val sourceId: Int, val body: () -> String, val preferredId: Int, val members: List<com.jpaver.trianglelist.dxf.DxfSfcFeatureMember> = emptyList())
        val emissions = mutableListOf<Emission>()
        for (item in kept) if (item.sourceId != null && item.sourceId !in compositeMemberIds && item.fill == null && item !in boundaryItems) emissions += Emission(item.sourceId!!, { item.build(layerIdx.getValue(item.layer), DenshiLayerMap.deliveredWidth(item.width)) }, item.sourceId!!)
        for (feature in preserved) emissions += Emission(feature.sourceId, { preservedBody(feature, layerIdx) }, feature.sourceId, feature.compositeMembers)
        fun emitOne(emission: Emission) {
            for (member in emission.members) {
                var memberArgs = member.rawArguments
                val layer = compositeMemberLayers[member.sourceId]
                if (layer != null) {
                    memberArgs = replaceTopLevelArgument(memberArgs, 0, "'${layerIdx.getValue(layer)}'")
                    val color = member.color?.let(::aciToSxf) ?: 8
                    memberArgs = replaceTopLevelArgument(memberArgs, 1, "'${DenshiLayerMap.colourFor(layer, color)}'")
                }
                ent("${member.featureType}($memberArgs)", member.sourceId)
            }
            ent(emission.body(), emission.preferredId)
        }
        // 元 SFC の複合曲線も先頭に置き、既存の塗りが参照する通し番号を保つ。
        val existingCurves = emissions.filter { it.body().startsWith("composite_curve_org_feature(") }.sortedBy { it.sourceId }
        existingCurves.forEach(::emitOne)
        // SXF の複合曲線は直前の構成要素を取り込む。通常図形より先に境界と曲線を並べる。
        // 塗り自体は CADWe'll と同じく通常図形の後で、曲線の通し番号を参照する。
        val fillCurves = mutableListOf<Int>()
        for (f in fillItems) {
            val h = f.fill!!
            val b = boundaryOf[f]
            val li = layerIdx.getValue(f.layer)
            val bw = DenshiLayerMap.deliveredWidth(b?.width ?: f.width); val blt = b?.lineType ?: f.lineType
            val bdc = DenshiLayerMap.colourFor(f.layer, b?.colour ?: f.colour)
            val pts = if (h.vertices.first() != h.vertices.last()) h.vertices + h.vertices.first() else h.vertices
            ent("polyline_feature('$li','$bdc','$blt','$bw','${pts.size}','(${pts.joinToString(",") { fmt(it.first) }})','(${pts.joinToString(",") { fmt(it.second) }})')", b?.sourceId)
            ent("composite_curve_org_feature('$bdc','$blt','$bw','${if (b != null) 1 else 0}')")
            fillCurves += composites
        }
        emissions.filterNot { it in existingCurves }.sortedBy { it.sourceId }.forEach(::emitOne)
        for (item in kept) if (item.sourceId == null && item.fill == null && item !in boundaryItems) ent(item.build(layerIdx.getValue(item.layer), DenshiLayerMap.deliveredWidth(item.width)))
        // 塗りは境界曲線の番号を参照して通常図形の後に書く。
        for ((i, f) in fillItems.withIndex()) {
            val li = layerIdx.getValue(f.layer)
            val dc = DenshiLayerMap.colourFor(f.layer, f.colour)
            ent("fill_area_style_colour_feature('$li','$dc','${fillCurves[i]}','0','()')", f.sourceId)
        }
        ent("sfig_org_feature(\\'ﾍﾞｰｽ\\','2')")
        ent("sfig_locate_feature('0',\\'ﾍﾞｰｽ\\','${fmt(ox)}','${fmt(oy)}','0.00000000000000','${"%.14f".format(Locale.ROOT, scale)}','${"%.14f".format(Locale.ROOT, scale)}')")
        ent("drawing_sheet_feature(\\'${title}\\','1','1','841','594')")
        for (l in layers) ent("layer_feature(\\'$l\\','1')")
        apnd("ENDSEC;")
        apnd("END-ISO-10303-21;")

        val submissionErrors = DenshiNohinSfcChecker.checkSubmissionContent(sb.toString()).filter {
            it.severity == Severity.ERROR && it.ruleId in setOf("E10-TEXT-CHAR", "E11-LAYER-COLOUR", "E11-PART-COLOUR")
        }
        require(submissionErrors.isEmpty()) { "SFC変換失敗: 図面=$fileName ${submissionErrors.joinToString("; ")}" }
        return Result(sb.toString(), unmapped, layers, scale, skipped, frameMargins, droppedTitle)
    }
}
