package com.jpaver.trianglelist.agent

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DenshiNohinSfcCheckerTest {

    /** 最小の正しい SFC を組む。layers は定義順（番号1..）。 */
    private fun sfc(
        layers: List<String>,
        sheet: String = "'シート','1','1','841','594'",
        geometry: List<String> = listOf("line_feature('1','8','1','1','0','0','10','10')"),
        frame: Boolean = true,
    ): String {
        val sb = StringBuilder("ISO-10303-21;\nHEADER;\nENDSEC;\nDATA;\n")
        var id = 10
        fun ent(body: String) { sb.append("/*SXF\n#$id = $body\nSXF*/\n"); id += 10 }
        layers.forEach { ent("layer_feature(\\'$it\\','1')") }
        ent("drawing_sheet_feature($sheet)")
        geometry.forEach { ent(it) }
        if (frame) { // A1 の標準どおりの輪郭(余白20mm・線幅番号8=1.4mm)。1番目のレイヤに載せる
            val x0 = 20; val y0 = 20; val x1 = 821; val y1 = 574
            ent("line_feature('1','8','1','8','$x0','$y0','$x1','$y0')"); ent("line_feature('1','8','1','8','$x1','$y0','$x1','$y1')")
            ent("line_feature('1','8','1','8','$x1','$y1','$x0','$y1')"); ent("line_feature('1','8','1','8','$x0','$y1','$x0','$y0')")
        }
        sb.append("ENDSEC;\nEND-ISO-10303-21;\n")
        return sb.toString()
    }

    private val goodLayers = listOf("C-TTL", "C-TTL-FRAM", "C-BGD", "C-STR")

    private fun rules(findings: List<DenshiFinding>) = findings.map { it.ruleId }

    @Test
    fun `基準に合う図面は不合格なし`() {
        assertEquals(emptyList(), DenshiNohinSfcChecker.checkContent(sfc(goodLayers)))
    }

    // ---- E1 レイヤ名: 責任主体 × 図面オブジェクト × ユーザ定義 の全組合せ -----------------

    @Test
    fun `レイヤ名の形式を全組合せで判定する`() {
        val who = listOf("S", "D", "C", "M", "X", "c", "")
        val obj = listOf("TTL", "BGD", "BMK", "STR", "BYP", "MTR", "DCR", "DOC", "SUV", "ORD", "ABC", "ttl", "TT", "TTLL")
        val suffix = listOf("", "-FRAM", "-舗装", "-A1橋台", "-")
        for (w in who) for (o in obj) for (s in suffix) {
            val name = if (w.isEmpty()) "$o$s" else "$w-$o$s"
            val expectOk = w in listOf("S", "D", "C", "M") && Regex("[A-Z]{3}").matches(o) && s != "-"
            val parsed = DenshiNohinSfcChecker.parseLayerName(name)
            assertEquals(expectOk, parsed != null, "name=$name")
            if (expectOk) {
                assertEquals(w[0], parsed!!.first, name)
                assertEquals(o, parsed.second, name)
            }
        }
    }

    @Test
    fun `形式違いのレイヤは E1-LAYER-FORM になる`() {
        for (bad in listOf("通常", "FRAME", "TITLE_BLOCK", "V-nasSTD", "C--COL-TXT1", "X-TTL", "c-ttl")) {
            val f = DenshiNohinSfcChecker.checkContent(sfc(goodLayers + bad))
            assertTrue("E1-LAYER-FORM" in rules(f), "bad=$bad findings=$f")
        }
    }

    @Test
    fun `図面オブジェクトが表1-4に無ければ警告`() {
        val f = DenshiNohinSfcChecker.checkContent(sfc(goodLayers + "C-ZZZ"))
        assertEquals(listOf("E1-LAYER-SET", "E1-LAYER-OBJECT"), rules(f))
        assertTrue(f.all { it.severity == Severity.WARN })
    }

    @Test
    fun `ORD の責任主体は C 固定`() {
        for (w in listOf("S", "D", "C", "M")) {
            val f = DenshiNohinSfcChecker.checkContent(sfc(goodLayers + "$w-ORD"))
            assertEquals(w != "C", "E1-LAYER-ORD" in rules(f), "who=$w")
        }
    }

    @Test
    fun `レイヤ名は256文字以内`() {
        for (extra in listOf(0, 1)) {
            val name = "C-STR-" + "あ".repeat(256 - 6 + extra)
            val f = DenshiNohinSfcChecker.checkContent(sfc(goodLayers + name))
            assertEquals(extra == 1, "E1-LAYER-LEN" in rules(f), "extra=$extra")
        }
    }

    @Test
    fun `同名レイヤの重複はエラー`() {
        val f = DenshiNohinSfcChecker.checkContent(sfc(goodLayers + "C-BGD"))
        assertTrue("E1-LAYER-DUP" in rules(f))
    }

    @Test
    fun `レイヤ名に半角英数以外の文字があれば E1-LAYER-NONASCII の警告`() {
        val names = mapOf("C-BGD" to false, "C-BGD-ROAD" to false, "C-BGD-A1" to false, "C-BGD-道路" to true, "C-STR-舗装ハッチ" to true, "C-DOC-Ａ" to true)
        for ((n, bad) in names) {
            val f = DenshiNohinSfcChecker.checkContent(sfc(goodLayers + n))
            assertEquals(bad, "E1-LAYER-NONASCII" in rules(f), "name=$n $f")
        }
    }

    @Test
    fun `納品済みの4種以外のレイヤ名は E1-LAYER-SET の警告`() {
        val obj = listOf("BGD", "BMK", "STR", "TTL", "DOC", "DCR", "MTR")
        val suffix = listOf("", "FRAM", "TXT", "SRVR", "ROAD", "A1", "COL1", "道路")
        for (o in obj) for (sfx in suffix) {
            val name = if (sfx.isEmpty()) "C-$o" else "C-$o-$sfx"
            if (name in goodLayers) continue // 既存と同名は重複で別の指摘になるので対象外
            val f = DenshiNohinSfcChecker.checkContent(sfc(goodLayers + name))
            assertTrue("E1-LAYER-SET" in rules(f), "name=$name $f")
        }
        // 4種そのものは警告なし
        assertTrue("E1-LAYER-SET" !in rules(DenshiNohinSfcChecker.checkContent(sfc(goodLayers))))
        assertEquals(setOf("C-TTL", "C-TTL-FRAM", "C-BGD", "C-STR"), DenshiNohinRules.DELIVERED_LAYERS)
    }

    // ---- E2 必須レイヤ -----------------------------------------------------------------

    @Test
    fun `TTL と STR の有無を全組合せで判定する`() {
        val pool = listOf("C-TTL", "D-TTL", "C-STR", "D-STR", "C-BGD")
        for (mask in 0 until (1 shl pool.size)) {
            val layers = pool.filterIndexed { i, _ -> mask and (1 shl i) != 0 }
            if (layers.isEmpty()) continue
            val f = DenshiNohinSfcChecker.checkContent(sfc(layers))
            val hasTtl = layers.any { it.endsWith("TTL") }
            val hasStr = layers.any { it.endsWith("STR") }
            val e2 = f.filter { it.ruleId == "E2-LAYER-REQUIRED" }
            assertEquals((if (hasTtl) 0 else 1) + (if (hasStr) 0 else 1), e2.size, "layers=$layers")
            assertEquals(!hasTtl, e2.any { it.severity == Severity.ERROR }, "TTL欠落はERROR layers=$layers")
            assertEquals(!hasStr, e2.any { it.severity == Severity.WARN }, "STR欠落はWARN layers=$layers")
        }
    }

    // ---- E3 用紙 -------------------------------------------------------------------------

    @Test
    fun `用紙は A1横のみ合格`() {
        val sheets = mapOf(
            "'a','1','1','841','594'" to true,
            "'a','3','1','420','297'" to false,
            "'a','1','1','594','841'" to false,
            "'a','2','1','594','420'" to false,
            "'a','9','1','841','594'" to false,
        )
        for ((s, ok) in sheets) {
            val f = DenshiNohinSfcChecker.checkContent(sfc(goodLayers, sheet = s))
            assertEquals(!ok, "E3-SHEET-A1" in rules(f), "sheet=$s")
        }
    }

    // ---- E4 色・線種・線幅: 番号 × 図形種 ---------------------------------------------------

    @Test
    fun `色番号 1から16は可、17以上は警告`() {
        for (c in 1..20) {
            val f = DenshiNohinSfcChecker.checkContent(sfc(goodLayers, geometry = listOf("line_feature('1','$c','1','1','0','0','1','1')")))
            assertEquals(c > 16, "E4-COLOUR" in rules(f), "colour=$c")
        }
    }

    @Test
    fun `線種番号 1から15は可、16以上は警告`() {
        for (t in 1..18) {
            val f = DenshiNohinSfcChecker.checkContent(sfc(goodLayers, geometry = listOf("line_feature('1','8','$t','1','0','0','1','1')")))
            assertEquals(t > 15, "E4-LINETYPE" in rules(f), "linetype=$t")
        }
    }

    @Test
    fun `線幅番号 1から9は可、10以上は警告`() {
        for (w in 1..12) {
            val f = DenshiNohinSfcChecker.checkContent(sfc(goodLayers, geometry = listOf("line_feature('1','8','1','$w','0','0','1','1')")))
            assertEquals(w > 9, "E4-WIDTH" in rules(f), "width=$w")
        }
    }

    @Test
    fun `未定義レイヤ番号の参照はエラー`() {
        for (layer in listOf(0, 1, 4, 5, 9)) {
            val f = DenshiNohinSfcChecker.checkContent(sfc(goodLayers, geometry = listOf("line_feature('$layer','8','1','1','0','0','1','1')")))
            assertEquals(layer !in 1..4, "E4-LAYER-REF" in rules(f), "layer=$layer")
        }
    }

    @Test
    fun `定義系featureの先頭引数もレイヤ番号として扱わない`() {
        for (g in listOf("user_defined_colour_feature('190','190','190')", "width_feature('0.130000')", "text_font_feature(\'ＭＳ ゴシック\')", "pre_defined_font_feature(\'continuous\')")) {
            val f = DenshiNohinSfcChecker.checkContent(sfc(goodLayers, geometry = listOf(g)))
            assertEquals(emptyList(), f, "g=$g")
        }
    }

    @Test
    fun `composite_curve_org_feature の先頭引数はレイヤ番号として扱わない`() {
        for (first in listOf(1, 4, 7, 8, 99)) {
            val g = listOf("composite_curve_org_feature('$first','1','1')")
            assertEquals(emptyList(), DenshiNohinSfcChecker.checkContent(sfc(goodLayers, geometry = g)), "first=$first")
        }
    }

    // ---- E6/E7 輪郭: 用紙(A0..A3) × 線幅番号 × レイヤ × 余白 の全組合せ -----------------------------

    private fun frameSfc(code: Int, w: Int, h: Int, widthIdx: Int, layer: String, margin: Int): String {
        val lines = listOf(
            "line_feature('1','8','1','$widthIdx','$margin','$margin','${w - margin}','$margin')",
            "line_feature('1','8','1','$widthIdx','${w - margin}','$margin','${w - margin}','${h - margin}')",
            "line_feature('1','8','1','$widthIdx','${w - margin}','${h - margin}','$margin','${h - margin}')",
            "line_feature('1','8','1','$widthIdx','$margin','${h - margin}','$margin','$margin')",
        )
        return sfc(listOf(layer, "C-STR"), sheet = "'s','$code','1','$w','$h'", geometry = lines, frame = false)
    }

    @Test
    fun `輪郭の余白と線幅とレイヤを用紙ごとの標準で判定する`() {
        val sheets = mapOf(0 to (1189 to 841), 1 to (841 to 594), 2 to (594 to 420), 3 to (420 to 297))
        for ((code, wh) in sheets) {
            val spec = SheetFrame.SPECS.getValue(code)
            for (widthIdx in 1..9) for (layer in listOf("C-TTL", "C-BGD")) for (margin in listOf(5, 10, 14, 20, 28, 30)) {
                val f = DenshiNohinSfcChecker.checkContent(frameSfc(code, wh.first, wh.second, widthIdx, layer, margin))
                val ids = f.map { it.ruleId }
                val tag = "code=$code width=$widthIdx layer=$layer margin=$margin $f"
                assertEquals(margin < spec.marginMm, "E6-FRAME-MARGIN" in ids, tag)
                assertEquals(widthIdx != spec.lineWidthIdx, "E7-FRAME-WIDTH" in ids, tag)
                assertEquals(layer != "C-TTL", "E7-FRAME-LAYER" in ids, tag)
            }
        }
    }

    @Test
    fun `輪郭が無い図面は E6-FRAME-MISSING`() {
        val f = DenshiNohinSfcChecker.checkContent(sfc(goodLayers, frame = false))
        assertTrue("E6-FRAME-MISSING" in f.map { it.ruleId }, f.toString())
    }

    // ---- 構文 ---------------------------------------------------------------------------------

    @Test
    fun `引数分割は入れ子と日本語の文字列を壊さない`() {
        val a = DenshiNohinSfcChecker.splitArgs("'1','8',\\'日本語,カンマ\\',(1.0,2.0,3.0),'x'")
        assertEquals(listOf("1", "8", "日本語,カンマ", "(1.0,2.0,3.0)", "x"), a)
    }

    @Test
    fun `report は出典を含む`() {
        val f = DenshiNohinSfcChecker.checkContent(sfc(listOf("通常")))
        val text = DenshiNohinSfcChecker.report(f)
        assertTrue(text.contains("CAD製図基準 令和7年12月 1-5-7"), text)
    }

    // ---- 実ファイル（任意）: DENSHI_SAMPLE_PASS / DENSHI_SAMPLE_FAIL に SFC を置いたディレクトリ ---------

    @Test
    fun `提出済みSFCは合格 自作旧SFCは不合格 実ファイル`() {
        val pass = System.getenv("DENSHI_SAMPLE_PASS")?.let(::File)
        val fail = System.getenv("DENSHI_SAMPLE_FAIL")?.let(::File)
        if (pass == null || fail == null) return
        pass.walkTopDown().filter { it.extension.equals("sfc", true) }.forEach {
            val errs = DenshiNohinSfcChecker.checkFile(it).filter { f -> f.severity == Severity.ERROR }
            assertEquals(emptyList(), errs, "提出済みが不合格: ${it.name}")
        }
        fail.walkTopDown().filter { it.extension.equals("sfc", true) }.forEach {
            val errs = DenshiNohinSfcChecker.checkFile(it).filter { f -> f.severity == Severity.ERROR }
            assertTrue(errs.isNotEmpty(), "不合格のはずが合格: ${it.name}")
        }
    }
}
