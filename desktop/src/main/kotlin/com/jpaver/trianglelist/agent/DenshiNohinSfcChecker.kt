package com.jpaver.trianglelist.agent

import java.io.File
import java.nio.charset.Charset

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
        checkAttributes(ents, layers, out)
        return out
    }

    fun report(findings: List<DenshiFinding>): String =
        if (findings.isEmpty()) "OK 電子納品検査 不合格なし" else findings.joinToString("\n")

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
