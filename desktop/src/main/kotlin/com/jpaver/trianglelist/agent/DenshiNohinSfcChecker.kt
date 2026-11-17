package com.jpaver.trianglelist.agent

import java.io.File
import java.nio.charset.Charset
import kotlin.math.abs

/**
 * 電子納品対象図面(SFC)の基準適合検査。
 *
 * 規則は [DenshiNohinRules] にデータとして持ち、検査結果に基準名・版・条番号を必ず付ける。
 * 基準が改訂されたら [DenshiNohinRules] の値と出典だけを差し替える（検査ロジックには版を埋め込まない）。
 *
 * 出力形式は DRC: `[規則ID] 対象 事実 (出典)`。感想・提案は出さない。
 */
object DenshiNohinRules {
    const val STANDARD = "国土交通省 CAD製図基準 令和7年12月"
    const val CITY_GUIDE = "熊本市電子納品運用ガイドライン(案)土木編 令和7年4月"

    /** 責任主体 S:測量 D:設計 C:施工 M:維持管理 */
    val RESPONSIBLE = setOf('S', 'D', 'C', 'M')
    const val LAYER_MAX_CHARS = 256

    /**
     * 表1-5: 全ファイル種別で描画必須の図面オブジェクトと、欠落時の重さ。
     * STR は基準上は必須だが、受理済みの過去提出図面(2025 上古閑 区画線展開図)に STR 無しがあるため WARN。
     */
    val REQUIRED_OBJECTS = mapOf("TTL" to Severity.ERROR, "STR" to Severity.WARN)

    /** 表1-4 の図面オブジェクト */
    val KNOWN_OBJECTS = setOf("TTL", "BGD", "BMK", "STR", "BYP", "MTR", "DCR", "DOC", "SUV", "ORD")

    /** 1-5-7: 発注用レイヤ(ORD)の責任主体は C 固定 */
    const val ORD_RESPONSIBLE = 'C'

    /** 1-5-9: 色は16色（SXF の定義済み色番号 1..16） */
    const val PREDEFINED_COLOURS = 16

    /** 1-5-10 表1-6: 線種は15種（定義済み線種番号 1..15） */
    const val PREDEFINED_LINE_TYPES = 15

    /** 1-5-10(3): 線幅 mm。SXF の定義済み線幅番号 1..9 に対応 */
    val LINE_WIDTHS_MM = listOf("0.13", "0.18", "0.25", "0.35", "0.5", "0.7", "1.0", "1.4", "2.0")

    /** 熊本市 2.6.3(7): 図面サイズは原則A1横（SXF 用紙コード 1 = A1, 841x594） */
    const val SHEET_CODE_A1 = "1"
    const val A1_W = 841.0
    const val A1_H = 594.0

    /** 納品済み図面のレイヤ(DenshiLayerMap.DELIVERED_LAYERS と同じ。検査側の定数) */
    val DELIVERED_LAYERS = setOf("C-TTL", "C-TTL-FRAM", "C-BGD", "C-STR")

    const val SRC_LAYER = "$STANDARD 1-5-7"
    const val SRC_LAYER_TABLE = "$STANDARD 1-5-8 表1-5"
    const val SRC_COLOUR = "$STANDARD 1-5-9"
    const val SRC_LINE = "$STANDARD 1-5-10"
    const val SRC_SHEET = "$CITY_GUIDE 2.6.3(7)"
}

enum class Severity { ERROR, WARN }

data class DenshiFinding(
    val ruleId: String,
    val severity: Severity,
    val subject: String,
    val fact: String,
    val source: String,
) {
    override fun toString() = "[$ruleId] ${severity.name} $subject $fact ($source)"
}

object DenshiNohinSfcChecker {

    /** SFC の1エンティティ行 `#id = name(args)` */
    private data class Ent(val id: Int, val name: String, val args: List<String>)

    private val entLine = Regex("""^#(\d+)\s*=\s*(\w+)\((.*)\)\s*$""")
    private val colourBearingGeometry = setOf(
        "point_marker_feature", "line_feature", "polyline_feature", "circle_feature", "arc_feature",
        "ellipse_feature", "ellipse_arc_feature", "text_string_feature", "spline_feature",
        "clothoid_feature", "linear_dim_feature", "curve_dim_feature", "angular_dim_feature",
        "radius_dim_feature", "diameter_dim_feature", "label_feature", "balloon_feature",
    )
    private val nonGeometry = setOf(
        "layer_feature", "pre_defined_colour_feature", "user_defined_colour_feature",
        "pre_defined_font_feature", "user_defined_font_feature", "width_feature",
        "text_font_feature", "drawing_sheet_feature", "drawing_attribute_feature",
        "sfig_org_feature", "sfig_locate_feature",
        // 先頭引数がレイヤ番号ではない図形
        "composite_curve_org_feature",
    )

    fun checkFile(file: File): List<DenshiFinding> {
        val text = file.readText(Charset.forName("MS932"))
        return checkContent(text)
    }

    fun checkSubmissionContent(content: String): List<DenshiFinding> {
        val ents = parse(content)
        val layers = ents.filter { it.name == "layer_feature" }.map { it.args.firstOrNull().orEmpty() }
        return mutableListOf<DenshiFinding>().also { checkSubmissionRules(ents, layers, it) }
    }

    fun checkContent(content: String): List<DenshiFinding> {
        val out = mutableListOf<DenshiFinding>()
        val integrity = SfcIntegrityValidator.validateContent(content)
        integrity.errors.forEach {
            out += DenshiFinding("E5-INTEGRITY", Severity.ERROR, "ファイル", it, "SfcIntegrityValidator")
        }
        val ents = parse(content)
        val layers = ents.filter { it.name == "layer_feature" }.map { it.args.firstOrNull().orEmpty() }

        checkLayerNames(layers, out)
        checkRequiredObjects(layers, out)
        checkSheet(ents, out)
        checkFrame(ents, layers, out)
        checkAttributes(ents, layers, out)
        checkSubmissionRules(ents, layers, out)
        checkTextAndDuplicates(ents, out)
        return out
    }

    fun report(findings: List<DenshiFinding>): String =
        if (findings.isEmpty()) "OK 電子納品検査 不合格なし" else findings.joinToString("\n")

    private fun checkSubmissionRules(ents: List<Ent>, layers: List<String>, out: MutableList<DenshiFinding>) {
        ents.filter { it.name in colourBearingGeometry }.forEach { e ->
            val layer = layers.getOrNull((e.args.firstOrNull()?.toIntOrNull() ?: 0) - 1) ?: return@forEach
            val colour = e.args.getOrNull(1)?.toIntOrNull() ?: return@forEach
            if (!SfcSubmissionRules.allowedColour(layer, colour)) out += DenshiFinding(
                "E11-LAYER-COLOUR", Severity.ERROR, "図形 #${e.id}",
                "画層 $layer の色として $colour を使用 (許可 ${SfcSubmissionRules.allowedColours[layer]})",
                "熊本市電子納品チェックソフト 2024.0.01.04 CADチェック"
            )
        }
        ents.filter { it.name == "text_string_feature" }.forEach { e ->
            val value = e.args.getOrNull(3).orEmpty()
            val bad = SfcSubmissionRules.invalidCharacters(value).distinct()
            if (bad.isNotEmpty()) out += DenshiFinding(
                "E10-TEXT-CHAR", Severity.ERROR, "文字 #${e.id}",
                "使用できない文字 ${bad.joinToString("")} を含む: $value",
                "CAD製図基準(案) H16.6 2-3-7(2)"
            )
        }
        // SXF stores a part's members immediately before its sfig_org_feature.
        val parts = mutableMapOf<String, List<Ent>>()
        val pending = mutableListOf<Ent>()
        for (e in ents) {
            if (e.name == "sfig_org_feature") {
                parts[e.args.firstOrNull().orEmpty()] = pending.toList()
                pending.clear()
            } else if (e.name in colourBearingGeometry) {
                pending += e
            }
        }
        for (locate in ents.filter { it.name == "sfig_locate_feature" }) {
            val owner = layers.getOrNull((locate.args.firstOrNull()?.toIntOrNull() ?: 0) - 1) ?: continue
            val members = parts[locate.args.getOrNull(1).orEmpty()] ?: continue
            for (member in members) {
                val colour = member.args.getOrNull(1)?.toIntOrNull() ?: continue
                if (!SfcSubmissionRules.allowedColour(owner, colour)) out += DenshiFinding(
                    "E11-PART-COLOUR", Severity.ERROR, "部品 #${locate.id} 内 #${member.id}",
                    "配置画層 $owner の色として ${colour} を使用 (許可 ${SfcSubmissionRules.allowedColours[owner]})",
                    "熊本市電子納品チェックソフト 2024.0.01.04 CADチェック"
                )
            }
        }
    }

    // ---- E1 レイヤ名 ----------------------------------------------------

    /** `[SDCM]-[A-Z]{3}` に任意の `-ユーザ定義` が続く形。戻り値は (責任主体, 図面オブジェクト) */
    internal fun parseLayerName(name: String): Pair<Char, String>? {
        val m = Regex("""^([SDCM])-([A-Z]{3})(-.+)?$""").find(name) ?: return null
        return m.groupValues[1][0] to m.groupValues[2]
    }

    private fun checkLayerNames(layers: List<String>, out: MutableList<DenshiFinding>) {
        val seen = HashSet<String>()
        for (name in layers) {
            if (!seen.add(name)) {
                out += DenshiFinding("E1-LAYER-DUP", Severity.ERROR, "レイヤ「$name」", "同一図面内でレイヤ名が重複", DenshiNohinRules.SRC_LAYER)
                continue
            }
            if (name.length > DenshiNohinRules.LAYER_MAX_CHARS) {
                out += DenshiFinding("E1-LAYER-LEN", Severity.ERROR, "レイヤ「${name.take(20)}…」", "${name.length}文字(上限${DenshiNohinRules.LAYER_MAX_CHARS})", DenshiNohinRules.SRC_LAYER)
            }
            if (name.any { it.code > 0x7E || it.code < 0x20 }) {
                out += DenshiFinding("E1-LAYER-NONASCII", Severity.WARN, "レイヤ「$name」", "半角英数以外の文字を含む（基準上は全角可だが、過去の提出図面は全て半角英数。使用文字規定・チェックソフトの扱いに依存）", DenshiNohinRules.SRC_LAYER)
            }
            if (name !in DenshiNohinRules.DELIVERED_LAYERS) {
                out += DenshiFinding("E1-LAYER-SET", Severity.WARN, "レイヤ「$name」", "納品済みの図面のレイヤは ${DenshiNohinRules.DELIVERED_LAYERS.sorted().joinToString(" / ")} の4種に収まる(赤=C-STR、他=C-BGD)。それ以外は付けない", DenshiNohinRules.SRC_LAYER)
            }
            val parsed = parseLayerName(name)
            if (parsed == null) {
                out += DenshiFinding("E1-LAYER-FORM", Severity.ERROR, "レイヤ「$name」", "『責任主体(S/D/C/M)-図面オブジェクト(英大文字3字)[-任意]』の形ではない", DenshiNohinRules.SRC_LAYER)
                continue
            }
            val (who, obj) = parsed
            if (obj !in DenshiNohinRules.KNOWN_OBJECTS) {
                out += DenshiFinding("E1-LAYER-OBJECT", Severity.WARN, "レイヤ「$name」", "図面オブジェクト「$obj」は表1-4に無い", DenshiNohinRules.SRC_LAYER_TABLE)
            }
            if (obj == "ORD" && who != DenshiNohinRules.ORD_RESPONSIBLE) {
                out += DenshiFinding("E1-LAYER-ORD", Severity.ERROR, "レイヤ「$name」", "発注用(ORD)の責任主体は C 固定", DenshiNohinRules.SRC_LAYER)
            }
        }
    }

    // ---- E2 必須レイヤ ----------------------------------------------------

    private fun checkRequiredObjects(layers: List<String>, out: MutableList<DenshiFinding>) {
        val objs = layers.mapNotNull { parseLayerName(it)?.second }.toSet()
        for ((req, sev) in DenshiNohinRules.REQUIRED_OBJECTS) {
            if (req !in objs) {
                out += DenshiFinding("E2-LAYER-REQUIRED", sev, "図面", "必須の図面オブジェクト $req のレイヤが無い", DenshiNohinRules.SRC_LAYER_TABLE)
            }
        }
    }

    // ---- E3 用紙 ----------------------------------------------------------

    private fun checkSheet(ents: List<Ent>, out: MutableList<DenshiFinding>) {
        val sheet = ents.firstOrNull { it.name == "drawing_sheet_feature" } ?: return
        // args: 名称, 用紙コード(0:A0 1:A1 ...9:自由), 縦横(1=横), 幅, 高さ
        val code = sheet.args.getOrNull(1).orEmpty()
        val w = sheet.args.getOrNull(3)?.toDoubleOrNull()
        val h = sheet.args.getOrNull(4)?.toDoubleOrNull()
        val isA1 = code == DenshiNohinRules.SHEET_CODE_A1 && w == DenshiNohinRules.A1_W && h == DenshiNohinRules.A1_H
        if (!isA1) {
            out += DenshiFinding("E3-SHEET-A1", Severity.WARN, "用紙", "A1横(841x594)ではない: コード=$code ${w}x$h", DenshiNohinRules.SRC_SHEET)
        }
    }

    // ---- E6/E7 輪郭(外枠): 余白・線の太さ・レイヤ ---------------------------------------------

    /** 輪郭の候補図形に付く属性 */
    private data class FrameAttr(val layer: String, val widthIdx: Int)

    private fun checkFrame(ents: List<Ent>, layers: List<String>, out: MutableList<DenshiFinding>) {
        val sheet = ents.firstOrNull { it.name == "drawing_sheet_feature" } ?: return
        val spec = SheetFrame.SPECS[sheet.args.getOrNull(1)?.toIntOrNull() ?: return] ?: return
        val w = sheet.args.getOrNull(3)?.toDoubleOrNull() ?: return
        val h = sheet.args.getOrNull(4)?.toDoubleOrNull() ?: return

        // 部分図(sfig)の配置を用紙座標へ。sfig_org の直前までの図形がその部分図に属する（SXF の並び）。
        val locate = HashMap<String, DoubleArray>()
        for (e in ents) if (e.name == "sfig_locate_feature") {
            val a = e.args
            if (a.size >= 7 && (a[4].toDoubleOrNull() ?: 1.0) == 0.0) {
                locate[a[1]] = doubleArrayOf(a[2].toDoubleOrNull() ?: 0.0, a[3].toDoubleOrNull() ?: 0.0, a[5].toDoubleOrNull() ?: 1.0, a[6].toDoubleOrNull() ?: 1.0)
            }
        }
        val segs = mutableListOf<SheetFrame.Seg>()
        val attrs = HashMap<Int, FrameAttr>()
        val extents = mutableListOf<Pair<Int, DoubleArray>>() // 線・折れ線の外接矩形(用紙座標)
        var pending = mutableListOf<Ent>()
        fun flush(tf: DoubleArray?) {
            if (tf == null) { pending = mutableListOf(); return }
            for (e in pending) {
                val layer = layers.getOrNull((e.args.getOrNull(0)?.toIntOrNull() ?: 0) - 1) ?: continue
                val wi = e.args.getOrNull(3)?.toIntOrNull() ?: 0
                fun X(v: Double) = v * tf[2] + tf[0]
                fun Y(v: Double) = v * tf[3] + tf[1]
                when (e.name) {
                    "line_feature" -> {
                        val v = e.args.drop(4).take(4).map { it.toDoubleOrNull() ?: return@flush }
                        val x0 = X(minOf(v[0], v[2])); val x1 = X(maxOf(v[0], v[2])); val y0 = Y(minOf(v[1], v[3])); val y1 = Y(maxOf(v[1], v[3]))
                        segs += SheetFrame.Seg(e.id, x0, y0, x1, y1); attrs[e.id] = FrameAttr(layer, wi)
                        extents += e.id to doubleArrayOf(x0, y0, x1, y1)
                    }
                    "polyline_feature" -> {
                        val xs = e.args.getOrNull(5)?.trim('(', ')')?.split(',')?.mapNotNull { it.toDoubleOrNull() } ?: continue
                        val ys = e.args.getOrNull(6)?.trim('(', ')')?.split(',')?.mapNotNull { it.toDoubleOrNull() } ?: continue
                        if (xs.isEmpty() || xs.size != ys.size) continue
                        extents += e.id to doubleArrayOf(X(xs.min()), Y(ys.min()), X(xs.max()), Y(ys.max()))
                        if (xs.size !in 4..6) continue
                        val x0 = xs.min(); val x1 = xs.max(); val y0 = ys.min(); val y1 = ys.max()
                        val eps = maxOf(x1 - x0, y1 - y0) * 1e-9
                        val isRect = xs.indices.all { (abs(xs[it] - x0) < eps || abs(xs[it] - x1) < eps) && (abs(ys[it] - y0) < eps || abs(ys[it] - y1) < eps) }
                        if (isRect) { segs += SheetFrame.Seg(e.id, X(x0), Y(y0), X(x1), Y(y1), isRect = true); attrs[e.id] = FrameAttr(layer, wi) }
                    }
                }
            }
            pending = mutableListOf()
        }
        for (e in ents) {
            when (e.name) {
                "sfig_org_feature" -> flush(locate[e.args.getOrNull(0).orEmpty()])
                "line_feature", "polyline_feature" -> pending += e
            }
        }
        flush(doubleArrayOf(0.0, 0.0, 1.0, 1.0)) // 部分図に属さない図形は用紙座標

        val frame = SheetFrame.find(segs, w, h)
        if (frame == null) {
            out += DenshiFinding("E6-FRAME-MISSING", Severity.WARN, "輪郭", "紙の端より内側に輪郭(外枠)が見つからない", SheetFrame.SRC)
            return
        }
        val m = frame.margins(w, h)
        if (m.any { it < spec.marginMm - 1e-6 }) {
            out += DenshiFinding("E6-FRAME-MARGIN", Severity.WARN, "輪郭", "輪郭外の余白(左,下,右,上)=${m.joinToString(",") { "%.1f".format(it) }}mm が ${spec.name} の標準 ${spec.marginMm.toInt()}mm 以上でない", SheetFrame.SRC)
        }
        // A納図は輪郭の外に 1 点でも出た図形があると「外枠 20mm 以上」を指摘する(C0PL004Z 表題欄の縦線 19.99997mm で確認、2026-11-04)
        val own = (frame.members + frame.paperEdge).toSet()
        val tol = 1e-6
        val outside = extents.filter { (id, b) -> id !in own && (b[0] < frame.left - tol || b[1] < frame.bottom - tol || b[2] > frame.right + tol || b[3] > frame.top + tol) }
        if (outside.isNotEmpty()) {
            out += DenshiFinding("E6-FRAME-OUTSIDE", Severity.WARN, "輪郭", "輪郭の外にはみ出した線・折れ線 ${outside.size}本 (#${outside.take(5).joinToString(",#") { it.first.toString() }})", SheetFrame.SRC)
        }
        val badWidth = frame.members.filter { attrs[it]?.widthIdx != spec.lineWidthIdx }
        if (badWidth.isNotEmpty()) {
            val got = badWidth.mapNotNull { attrs[it]?.widthIdx }.toSortedSet()
            out += DenshiFinding("E7-FRAME-WIDTH", Severity.WARN, "輪郭線", "線幅番号 $got が ${spec.name} の標準 ${spec.lineWidthMm}mm(番号${spec.lineWidthIdx})でない(${badWidth.size}本)", SheetFrame.SRC)
        }
        val badLayer = frame.members.filter { parseLayerName(attrs[it]?.layer.orEmpty())?.second != "TTL" }
        if (badLayer.isNotEmpty()) {
            val got = badLayer.mapNotNull { attrs[it]?.layer }.toSortedSet()
            out += DenshiFinding("E7-FRAME-LAYER", Severity.WARN, "輪郭線", "輪郭線のレイヤ $got が図面オブジェクト TTL(外枠・表題欄)でない", "${DenshiNohinRules.SRC_LAYER_TABLE} 表1-4")
        }
    }

    // ---- E4 色・線種・線幅 -----------------------------------------------

    private fun checkAttributes(ents: List<Ent>, layers: List<String>, out: MutableList<DenshiFinding>) {
        val badColour = sortedSetOf<Int>()
        val badLine = sortedSetOf<Int>()
        val badWidth = sortedSetOf<Int>()
        val badLayerRef = sortedSetOf<Int>()
        for (e in ents) {
            if (e.name in nonGeometry || !e.name.endsWith("_feature")) continue
            val layer = e.args.getOrNull(0)?.toIntOrNull()
            if (layer != null && (layer < 1 || layer > layers.size)) badLayerRef += layer
            val colour = e.args.getOrNull(1)?.toIntOrNull()
            if (colour != null && colour > DenshiNohinRules.PREDEFINED_COLOURS) badColour += colour
            if (e.name in setOf("line_feature", "polyline_feature", "arc_feature", "circle_feature", "ellipse_feature", "spline_feature")) {
                e.args.getOrNull(2)?.toIntOrNull()?.let { if (it > DenshiNohinRules.PREDEFINED_LINE_TYPES) badLine += it }
                e.args.getOrNull(3)?.toIntOrNull()?.let { if (it > DenshiNohinRules.LINE_WIDTHS_MM.size) badWidth += it }
            }
        }
        if (badColour.isNotEmpty()) {
            out += DenshiFinding("E4-COLOUR", Severity.WARN, "色", "基準の16色に無い色番号 $badColour を使用", DenshiNohinRules.SRC_COLOUR)
        }
        if (badLine.isNotEmpty()) {
            out += DenshiFinding("E4-LINETYPE", Severity.WARN, "線種", "基準の15種に無い線種番号 $badLine を使用", DenshiNohinRules.SRC_LINE)
        }
        if (badWidth.isNotEmpty()) {
            out += DenshiFinding("E4-WIDTH", Severity.WARN, "線幅", "標準線幅(${DenshiNohinRules.LINE_WIDTHS_MM.joinToString("/")}mm)に無い線幅番号 $badWidth を使用", DenshiNohinRules.SRC_LINE)
        }
        if (badLayerRef.isNotEmpty()) {
            out += DenshiFinding("E4-LAYER-REF", Severity.ERROR, "図形", "未定義のレイヤ番号 $badLayerRef を参照", DenshiNohinRules.SRC_LAYER)
        }
    }

    // ---- E8 文字高 / E9 重複図形 (A納図の図面チェックと同じ観点、2026-11-04) ---------------

    private fun checkTextAndDuplicates(ents: List<Ent>, out: MutableList<DenshiFinding>) {
        // 部分図の縮尺(sfig_locate)を掛けて紙の上の値にする。sfig_org の直前までの図形がその部分図に属する
        val locate = HashMap<String, DoubleArray>()
        for (e in ents) if (e.name == "sfig_locate_feature" && e.args.size >= 7) {
            locate[e.args[1]] = doubleArrayOf(e.args[2].toDoubleOrNull() ?: 0.0, e.args[3].toDoubleOrNull() ?: 0.0, e.args[5].toDoubleOrNull() ?: 1.0, e.args[6].toDoubleOrNull() ?: 1.0)
        }
        val badHeights = sortedSetOf<Double>()
        var badCount = 0
        val badChars = sortedSetOf<Char>(); var badCharTexts = 0
        val seen = HashSet<List<Any>>()
        val dups = mutableListOf<Int>()
        var pending = mutableListOf<Ent>()
        fun flush(tf: DoubleArray) {
            for (e in pending) when (e.name) {
                "text_string_feature" -> {
                    e.args.getOrNull(3)?.let { str -> if (DenshiTextChars.flagged(str)) { badCharTexts++; str.filter { c -> DenshiTextChars.flagged(c.toString()) }.forEach { badChars += it } } }
                    // A納図 5.52 は縦書きの文字範囲高から字間を引いて文字数で割った値を検査する。
                    val vertical = e.args.getOrNull(12) == "2"
                    val rangeHeight = e.args.getOrNull(6)?.toDoubleOrNull() ?: continue
                    val count = e.args.getOrNull(3)?.length ?: 0
                    val spacing = e.args.getOrNull(8)?.toDoubleOrNull() ?: 0.0
                    val h = (if (vertical && count > 0) (rangeHeight - spacing * (count - 1)) / count else rangeHeight) * tf[3]
                    if (DrawingNormalize.TEXT_HEIGHTS_MM.none { abs(it - h) < 1e-6 }) { badCount++; badHeights += Math.round(h * 1000) / 1000.0 }
                }
                "line_feature" -> {
                    val v = e.args.drop(4).take(4).mapNotNull { it.toDoubleOrNull() }
                    if (v.size < 4) continue
                    fun r(x: Double) = Math.round(x * 1e6)
                    val a = r(v[0] * tf[2] + tf[0]) to r(v[1] * tf[3] + tf[1]); val b = r(v[2] * tf[2] + tf[0]) to r(v[3] * tf[3] + tf[1])
                    val (p, q) = if (a.first < b.first || (a.first == b.first && a.second <= b.second)) a to b else b to a
                    if (!seen.add(listOf(e.args[0], p.first, p.second, q.first, q.second))) dups += e.id
                }
            }
            pending = mutableListOf()
        }
        for (e in ents) when (e.name) {
            "sfig_org_feature" -> { val tf = locate[e.args.getOrNull(0).orEmpty()]; if (tf != null) flush(tf) else pending = mutableListOf() }
            "text_string_feature", "line_feature" -> pending += e
        }
        flush(doubleArrayOf(0.0, 0.0, 1.0, 1.0))
        if (badCount > 0) {
            out += DenshiFinding("E8-TEXT-HEIGHT", Severity.WARN, "文字", "文字高(紙mm) ${badHeights.take(12)} が基準系列 ${DrawingNormalize.TEXT_HEIGHTS_MM} に無い(${badCount}個)", "A納図 図面チェック(使用文字高)")
        }
        if (badCharTexts > 0) {
            out += DenshiFinding("E10-TEXT-CHAR", Severity.WARN, "文字", "文字に使用できない文字 ${badChars.joinToString("")} を含む(${badCharTexts}個)。①→(1) Ⅱ→II(半角英字) ㎝→cm 半角カナ→全角 に直す(A納図の自動修正は Ⅱ→2 だが、型式名が変わるので AICAD は II)", "A納図 図面チェック(使用文字)、標本 20261107-110024-9937")
        }
        if (dups.isNotEmpty()) {
            out += DenshiFinding("E9-DUPLICATE", Severity.WARN, "線", "同じレイヤ・同じ両端の線が重複 ${dups.size}本 (#${dups.take(5).joinToString(",#")})", "A納図 図面チェック(重複図形)")
        }
    }

    // ---- 構文 ---------------------------------------------------------------

    private fun parse(content: String): List<Ent> {
        val ents = mutableListOf<Ent>()
        for (raw in content.lineSequence()) {
            val m = entLine.find(raw.trim()) ?: continue
            ents += Ent(m.groupValues[1].toInt(), m.groupValues[2], splitArgs(m.groupValues[3]))
        }
        return ents
    }

    /** `'a','b',(1,2),\'日本語\'` を最上位のカンマで分割し、引用符とエスケープを外す。 */
    internal fun splitArgs(s: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var depth = 0
        var inQuote = false
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length && s[i + 1] == '\'') {
                inQuote = !inQuote // 文字列の引用符 \'...\' は値に含めない
                i += 2
                continue
            }
            when {
                c == '\'' -> inQuote = !inQuote
                c == '(' && !inQuote -> depth++
                c == ')' && !inQuote -> depth--
                c == ',' && depth == 0 && !inQuote -> {
                    out += cur.toString().trim().trim('\'')
                    cur.clear()
                    i++
                    continue
                }
            }
            cur.append(c)
            i++
        }
        out += cur.toString().trim().trim('\'')
        return out
    }
}
