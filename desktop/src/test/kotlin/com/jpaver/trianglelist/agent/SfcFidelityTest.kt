package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfLine
import com.jpaver.trianglelist.dxf.DxfLwPolyline
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import com.jpaver.trianglelist.dxf.TfvDecoder
import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import testsupport.LocalData

/**
 * tfv と変換した SFC の件数突き合わせ([SfcFidelity])。
 * 実ファイルの軸: tfv {横断図(1), 横断図(2), 両方の GH 分離前, 第1号, 第4号, 第5号} × fixframe {なし, あり} を生成して全件。
 * 陰性対照: 各組 × SFC に在る図形種別ごとに 1 件削った SFC は NG。
 */
class SfcFidelityTest {
    private val ms932 = Charset.forName("MS932")
    private val dir = File(System.getenv("AICAD_FIDELITY_DIR")
        ?: LocalData.file("site-a", "１９実施数量/作成中").path)

    /** 名前 → (tfv の相対パス, GH 分離の状態) */
    private enum class Gh { SEPARATED, BEFORE, NONE }
    private val tfvs = listOf(
        Triple("横断図1", "完成図面_横断図（1）.tfv", Gh.SEPARATED),
        Triple("横断図2", "完成図面_横断図（2）.tfv", Gh.SEPARATED),
        Triple("横断図1_GH分離前", "テスト用/完成図面_横断図（1）_GH分離前.tfv", Gh.BEFORE),
        Triple("横断図2_GH分離前", "テスト用/完成図面_横断図（2）_GH分離前.tfv", Gh.BEFORE),
        Triple("第1号", "完成図面_第1号_平面図.tfv", Gh.NONE),
        Triple("第4号", "完成図面_第4号_舗装展開図.tfv", Gh.NONE),
        Triple("第5号", "完成図面_第5号_区画線平面図.tfv", Gh.NONE),
    )
    private val fixFrames = listOf(false, true)

    private data class Case(val name: String, val tfv: File, val gh: Gh, val fixFrame: Boolean)
    private fun cases(): Pair<List<Case>, Int> {
        val all = tfvs.flatMap { (n, rel, gh) -> fixFrames.map { Case(n, File(dir, rel), gh, it) } }
        val present = all.filter { it.tfv.isFile }
        return present to (all.size - present.size)
    }

    private val fillLine = Regex("""^#(\d+)\s*=\s*(fill_area_style_colour)_feature\(""", RegexOption.MULTILINE)
    private val shapeLine = Regex("""^#(\d+)\s*=\s*(line|circle|arc|polyline|text_string)_feature\(""", RegexOption.MULTILINE)

    private fun convert(c: Case, out: File): File {
        val o = DenshiPipeline.convert(c.tfv.path, out.path, c.fixFrame)
        assertTrue(out.isFile, "${c.name} fix=${c.fixFrame}: 変換失敗 ${o.lines}")
        return out
    }

    @Test
    fun `実ファイル 全組 期待と実SFCが一致し 表の合計が両側の独立集計と一致する`() {
        LocalData.require(dir)
        val (cs, skipped) = cases()
        println("SfcFidelity 実ファイル: ${cs.size} 組, skip=$skipped")
        val tmp = Files.createTempDirectory("fidelity").toFile()
        val ghHidden = mutableMapOf<String, List<String>>()
        val ghBeforeTexts = mutableMapOf<String, List<String>>()
        val fillCounts = mutableMapOf<String, Int>()
        for (c in cs) {
            val sfc = convert(c, File(tmp, "${c.name}_${c.fixFrame}.sfc"))
            val dec = TfvDecoder().decode(c.tfv)
            val sfcText = String(sfc.readBytes(), ms932)
            for (ff in listOf<Boolean?>(c.fixFrame, null)) {
                val r = SfcFidelity.compare(c.tfv, sfc, ff)
                val tag = "${c.name} fix=${c.fixFrame} 指定=$ff"
                // 同じ手順で作った SFC なので、説明のつかない差は 0
                assertEquals(0, r.missing, "$tag 欠落 ${r.lines.take(3)}")
                assertEquals(0, r.extra, "$tag 余分")
                assertEquals(emptyList(), r.missingTexts, tag)
                assertEquals(emptyList(), r.extraTexts, tag)
                assertTrue(r.lines.first().startsWith(r.status + " "), tag)
                // SFC 側: 表の実件数 = 正規表現で数えた図形 feature の行数(独立集計)
                assertEquals(shapeLine.findAll(sfcText).count(), r.actualByKey.filterKeys { it.kind != SfcFidelity.Kind.OTHER }.values.sum(), tag)
                assertEquals(r.actual, r.actualByKey.values.sum(), tag)
                // tfv 側: 非表示の件数はデコーダの数と一致し、デコード件数は読んだ図形の数と一致する
                assertEquals(dec.hidden, r.hiddenByLayer, tag)
                val p = dec.parse
                assertEquals(p.lines.size + p.circles.size + p.arcs.size + p.lwPolylines.size + p.texts.size + p.hatches.count { it.solid }, r.decoded, tag)
                // 流れの恒等式: デコード = 自動修正で除外 + 期待、期待 = 実(差が 0 なので)
                // (塗りの境界の複合曲線は tfv の図形ではなく、塗り 1 件につき 1 件期待に足したものなので除く)
                val composites = r.expectedByKey[SfcFidelity.otherKey("-", "composite_curve_org_feature")] ?: 0
                assertEquals(r.decoded, r.dropsByFate.values.sum() + r.expected - composites, tag)
                assertEquals(r.expected, r.actual, tag)
                when (c.gh) {
                    Gh.SEPARATED -> {
                        val n = dec.hidden["GH"] ?: 0
                        assertTrue(n > 0, "$tag GH が非表示で無い")
                        assertEquals(n, r.hiddenTexts.size, tag)
                        assertTrue(r.hiddenTexts.all { it.first == "GH" && it.second.startsWith("GH=") }, "$tag ${r.hiddenTexts}")
                        assertTrue(r.lines.any { it.startsWith("GH: $n 件") }, "$tag 非表示の行が無い")
                        assertTrue(r.status != "NG", "$tag ${r.lines.take(3)}")
                        ghHidden[c.name] = r.hiddenTexts.map { it.second }.sorted()
                    }
                    Gh.BEFORE -> {
                        assertEquals(emptyMap(), r.hiddenByLayer, tag)
                        val gh = SfcFidelity.readSfc(sfcText).shapes.mapNotNull { it.text }.filter { it.startsWith("GH=") }.sorted()
                        assertTrue(gh.isNotEmpty(), "$tag GH= の文字が SFC に無い")
                        assertTrue(r.lines.any { it.startsWith("なし(非表示レイヤの図形は 0 件") }, tag)
                        assertTrue(r.status != "NG", "$tag ${r.lines.take(3)}")
                        ghBeforeTexts[c.name.removeSuffix("_GH分離前")] = gh
                    }
                    Gh.NONE -> {}
                }
                // 2026-11-13 修正後: 全組で NG 0(第1・5号は用紙を輪郭線から決めるので輪郭・表題欄が落ちない)
                assertTrue(r.status != "NG", "$tag ${r.lines.take(3)}")
                assertTrue(r.lines.none { it.startsWith("NG: 輪郭・表題欄") }, tag)
                assertTrue(SfcFidelity.Fate.TRIM_OUTLIER !in r.dropsByFate, "$tag ${r.dropsByFate}")
                // 輪郭・表題欄(C-TTL*)の図形: tfv(デコード)の件数 = SFC の件数(落ちない)
                fun ttl(m: Map<SfcFidelity.Key, Int>) = m.filterKeys { it.layer.startsWith("C-TTL") && it.kind != SfcFidelity.Kind.OTHER }.values.sum()
                val ttlSrc = p.lines.count { DenshiLayerMap.standardLayer(it.layer)?.startsWith("C-TTL") == true } +
                    p.lwPolylines.count { DenshiLayerMap.standardLayer(it.layer)?.startsWith("C-TTL") == true } +
                    p.texts.count { DenshiLayerMap.standardLayer(it.layer)?.startsWith("C-TTL") == true && it.text.isNotEmpty() }
                assertTrue(ttl(r.actualByKey) >= ttlSrc, "$tag 輪郭・表題欄 tfv=$ttlSrc SFC=${ttl(r.actualByKey)}")
                // 幻の円弧 0、表に無いコード 0(線幅 0x08 を表に足した)
                assertTrue(r.lines.none { it.startsWith("デコーダの誤読") }, tag)
                assertTrue(dec.unknownCodes.isEmpty(), "$tag ${dec.unknownCodes}")
                // 塗り: tfv の塗りレコード = デコードした塗り = SFC の fill_area_style_colour = 複合曲線
                val fillRecs = SfcFidelity.census(c.tfv.readBytes()).shapes.count { it.kind == SfcFidelity.Kind.FILL && !it.hidden }
                assertEquals(fillRecs, p.hatches.count { it.solid }, tag)
                assertEquals(fillRecs, r.actualByKey.filterKeys { it.layer.endsWith("(fill_area_style_colour_feature)") }.values.sum(), tag)
                assertEquals(fillRecs, r.actualByKey[SfcFidelity.otherKey("-", "composite_curve_org_feature")] ?: 0, tag)
                fillCounts[c.name] = fillRecs
            }
        }
        // GH 分離の前後で、分離後に非表示になった GH= の文字は分離前の SFC に全て在る
        for ((n, hidden) in ghHidden) ghBeforeTexts[n]?.let { before -> assertEquals(hidden, before, n) }
        // 塗りの実測(2026-11-13): 横断図(1) 6 件(CADWe'll の SFC の塗り 6 件と一致)、横断図(2) 7 件、平面図類 0 件
        val want = mapOf("横断図1" to 6, "横断図1_GH分離前" to 6, "横断図2" to 7, "横断図2_GH分離前" to 7, "第1号" to 0, "第4号" to 0, "第5号" to 0)
        for ((n, k) in fillCounts) assertEquals(want[n], k, "塗り $n")
        println("SfcFidelity 塗り: $fillCounts")
    }

    @Test
    fun `陰性対照 実ファイル 全組 × 図形種別 1 件削った SFC は NG`() {
        LocalData.require(dir)
        val (cs, skipped) = cases()
        println("SfcFidelity 陰性対照: ${cs.size} 組, skip=$skipped")
        val tmp = Files.createTempDirectory("fidelity-neg").toFile()
        var n = 0; var nFill = 0
        for (c in cs) {
            val sfc = convert(c, File(tmp, "${c.name}_${c.fixFrame}.sfc"))
            val text = String(sfc.readBytes(), ms932)
            val firstOfKind = (shapeLine.findAll(text) + fillLine.findAll(text)).groupBy { it.groupValues[2] }.mapValues { it.value.first() }
            for ((kind, m) in firstOfKind) {
                val lineStart = m.range.first
                val lineEnd = text.indexOf("\r\n", lineStart).let { if (it < 0) text.length else it + 2 }
                val cut = File(tmp, "${c.name}_${c.fixFrame}_no_$kind.sfc")
                cut.writeBytes((text.substring(0, lineStart) + text.substring(lineEnd)).toByteArray(ms932))
                val r = SfcFidelity.compare(c.tfv, cut, c.fixFrame)
                val tag = "${c.name} fix=${c.fixFrame} 削除=$kind"
                assertEquals("NG", r.status, tag)
                assertEquals(1, r.missing, tag)
                assertEquals(0, r.extra, tag)
                assertEquals(if (kind == "text_string") 1 else 0, r.missingTexts.size, tag)
                assertTrue(r.lines.any { it.endsWith("欠落(原因不明)") }, tag)
                if (kind == "fill_area_style_colour") nFill++
                n++
            }
        }
        println("SfcFidelity 陰性対照: $n 件(うち塗りを削った $nFill 件)")
    }

    /** 案件フォルダの SFC(CADWe'll が書いたもの)と tfv。SFC が tfv より新しい組だけ、tfv の値そのままと一致すること(参考モード) */
    @Test
    fun `参考 CADWe'll の SFC は tfv のレコードの値と一致する(SFC が tfv 以後の組)`() {
        val pairs = listOf("完成図面_第1号_平面図", "完成図面_第4号_舗装展開図", "完成図面_第5号_区画線平面図", "完成図面_横断図（1）", "完成図面_横断図（2）")
        LocalData.require(dir)
        var run = 0; var skip = 0
        for (base in pairs) {
            val tfv = File(dir, "$base.tfv")
            val sfc = dir.listFiles()?.firstOrNull { it.name.equals("$base.sfc", ignoreCase = true) }
            if (!tfv.isFile || sfc == null || sfc.lastModified() < tfv.lastModified()) { skip++; continue }
            val r = SfcFidelity.compare(tfv, sfc)
            assertTrue(r.mode.startsWith("参考"), base)
            assertEquals(0, r.missing, "$base ${r.lines.take(3)}")
            assertEquals(0, r.extra, base)
            run++
        }
        println("SfcFidelity 参考(CADWe'll): run=$run skip=$skip")
    }

    // ---- 部品 ----------------------------------------------------------------------------------------

    @Test
    fun `args はトップレベルのカンマで分け 引用と括弧の中は分けない`() {
        val cases = listOf(
            """'1','8','1','1','0.0','1.0'""" to listOf("'1'", "'8'", "'1'", "'1'", "'0.0'", "'1.0'"),
            """'1','8','1',\'a,b(c)\','0'""" to listOf("'1'", "'8'", "'1'", """\'a,b(c)\'""", "'0'"),
            """'9','8','1','1','3','(1.0,2.0,3.0)','(4.0,5.0,6.0)'""" to listOf("'9'", "'8'", "'1'", "'1'", "'3'", "'(1.0,2.0,3.0)'", "'(4.0,5.0,6.0)'"),
            """'1',(2,3),'4'""" to listOf("'1'", "(2,3)", "'4'"),
        )
        for ((raw, want) in cases) assertEquals(want, SfcFidelity.args(raw), raw)
        for ((raw, want) in listOf("""\'あ\'""" to "あ", "'3'" to "3", "x" to "x", "''" to "", """\'\'""" to "")) assertEquals(want, SfcFidelity.unquote(raw), raw)
    }

    @Test
    fun `readSfc は図形種別×レイヤ×色×線種×線幅と文字と作成ソフトを読む`() {
        val src = DxfParseResult(
            lines = listOf(DxfLine(0.0, 0.0, 100.0, 0.0, 1, "D-STR", 2, 5), DxfLine(0.0, 10.0, 100.0, 10.0, 7, "D-BGD")),
            texts = listOf(DxfText(5.0, 5.0, "測点 NO.1", 2.0, 0.0, 7, 0, 1, "D-BGD")),
        )
        val sfc = DxfToSfc.convert(src, "t", "t.sfc").sfc
        val inv = SfcFidelity.readSfc(sfc)
        assertEquals("AICAD", inv.producer)
        assertTrue(inv.byAicad)
        val keys = inv.shapes.map { it.key }.toSet()
        assertTrue(SfcFidelity.Key(SfcFidelity.Kind.LINE, "C-STR", 2, 2, 5) in keys, "$keys")
        assertTrue(SfcFidelity.Key(SfcFidelity.Kind.LINE, "C-BGD", 8, 1, 1) in keys, "$keys")
        assertEquals(listOf("測点 NO.1"), inv.shapes.mapNotNull { it.text })
    }

    @Test
    fun `readSfc は CADWe'll の背景色の部分図だけ属性として分け 塗りの境界は分けない`() {
        fun f(id: Int, body: String) = "/*SXF\r\n#$id = $body\r\nSXF*/\r\n"
        val sfc = "ISO-10303-21;\r\nHEADER;\r\nFILE_NAME('a.sfc',\r\n'2026-11-12',\r\n(''),\r\n(''),\r\n'SCADEC_API_Ver3.30\$\$3.0',\r\n'CADWe''ll',\r\n'');\r\nENDSEC;\r\nDATA;\r\n" +
            f(10, "polyline_feature('2','8','1','1','4','(0,1,0,0)','(0,0,1,0)')") +
            f(20, "composite_curve_org_feature('8','1','1','1')") +
            f(30, "polyline_feature('1','8','1','1','5','(0,1,1,0,0)','(0,0,1,1,0)')") +
            f(40, "composite_curve_org_feature('8','1','1','0')") +
            f(50, "externally_defined_hatch_feature('1',\\'Area_control\\','8','0','()')") +
            f(60, "sfig_org_feature(\\'\$\$ATRU\$\$1\$\$背景色\\','3')") +
            f(70, "fill_area_style_colour_feature('2','8','1','0','()')") +
            f(80, "line_feature('2','8','1','1','0','0','1','1')") +
            f(90, "layer_feature(\\'V-nasSTD\\','1')") + f(100, "layer_feature(\\'D-BGD\\','1')") + "ENDSEC;\r\n"
        val inv = SfcFidelity.readSfc(sfc)
        assertTrue(!inv.byAicad)
        assertEquals(setOf(30, 40, 50), inv.shapes.filter { it.attribute }.map { it.id }.toSet())
        assertEquals("D-BGD", inv.shapes.first { it.id == 80 }.key.layer)
        assertEquals(SfcFidelity.otherKey("D-BGD", "fill_area_style_colour_feature"), inv.shapes.first { it.id == 70 }.key)
    }

    /** 自動修正の段 × 図形: 重複線 → DUPLICATE、空文字 → EMPTY、用紙枠が無い時の離れた図形 → TRIM_OUTLIER、それ以外 → EMITTED */
    @Test
    fun `replay は落ちた図形の段を 1 件ずつ決める`() {
        val body = (0 until 300).map { DxfLine(it * 10.0, 0.0, it * 10.0, 100.0, 7, "D-BGD") }
        val src = DxfParseResult(
            lines = body + DxfLine(0.0, 0.0, 0.0, 100.0, 7, "D-BGD") + DxfLine(1e6, 1e6, 1e6 + 10, 1e6, 7, "D-TTL-FRAM"),
            texts = listOf(DxfText(50.0, 50.0, "", 1.0, layer = "D-BGD"), DxfText(60.0, 50.0, "あ", 1.0, layer = "D-BGD")),
        )
        val r = SfcFidelity.replay(src, fixFrame = false)
        val byFate = r.fates.values.groupingBy { it }.eachCount()
        assertEquals(1, byFate[SfcFidelity.Fate.DUPLICATE], "$byFate")
        assertEquals(1, byFate[SfcFidelity.Fate.EMPTY], "$byFate")
        assertEquals(1, byFate[SfcFidelity.Fate.TRIM_OUTLIER], "$byFate")
        assertEquals(301, byFate[SfcFidelity.Fate.EMITTED], "$byFate")
        assertEquals(r.sources.size, r.fates.size)
        assertEquals(r.emitted.keys, r.fates.filterValues { it == SfcFidelity.Fate.EMITTED }.keys)
    }

    /** compare: 合成の tfv(デコード結果+レコード)と SFC で、非表示 → OK、表題欄の除外 → NG、図形 1 件欠落 → NG */
    @Test
    fun `compare の判定 OK WARN NG`() {
        val lines = (0 until 300).map { DxfLine(it * 10.0, 0.0, it * 10.0, 100.0, 7, "D-BGD") }
        val dec = TfvDecoder.Result(DxfParseResult(lines = lines), emptyList(), mapOf("GH" to 1), emptyMap())
        fun rec(k: SfcFidelity.Kind, layer: String, hidden: Boolean, text: String? = null) = SfcFidelity.TfvRecord(k, "t", 0, layer, hidden, 8, if (text == null) 1 else 0, if (text == null) 1 else 0, text)
        val census = SfcFidelity.TfvCensus(lines.map { rec(SfcFidelity.Kind.LINE, "D-BGD", false) } + rec(SfcFidelity.Kind.TEXT, "GH", true, "GH=1.0"), "test")
        val sfc = DxfToSfc.convert(dec.parse, "t", "t.sfc").sfc
        val ok = SfcFidelity.compare(dec, census, SfcFidelity.readSfc(sfc), false)
        assertEquals("OK", ok.status, ok.lines.take(4).toString())
        assertEquals(listOf("GH" to "GH=1.0"), ok.hiddenTexts)
        val cut = sfc.replaceFirst(Regex("""#\d+ = line_feature\([^\r\n]*\r\n"""), "")
        val ng = SfcFidelity.compare(dec, census, SfcFidelity.readSfc(cut), false)
        assertEquals("NG", ng.status); assertEquals(1, ng.missing)
        // 表題欄(D-TTL-FRAM)の離れた文字が外れ値として落ちる → NG
        val dec2 = TfvDecoder.Result(DxfParseResult(lines = lines, texts = listOf(DxfText(1e6, 1e6, "発注機関名", 1.0, layer = "D-TTL-FRAM"))), emptyList(), emptyMap(), emptyMap())
        val census2 = SfcFidelity.TfvCensus(lines.map { rec(SfcFidelity.Kind.LINE, "D-BGD", false) } + rec(SfcFidelity.Kind.TEXT, "D-TTL-FRAM", false, "発注機関名"), "test")
        val r2 = SfcFidelity.compare(dec2, census2, SfcFidelity.readSfc(DxfToSfc.convert(dec2.parse, "t", "t.sfc").sfc), false)
        assertEquals("NG", r2.status, r2.lines.take(4).toString())
        assertEquals(0, r2.missing)
        assertTrue(r2.lines.any { it.startsWith("NG: 輪郭・表題欄の図形 1 件") }, r2.lines.take(4).toString())
    }

    @Test
    fun `geomSig は小数 3 桁で丸める`() {
        assertEquals("1.000,2.000,3.000", SfcFidelity.geomSig(1.0, 2.0, 3.0))
        assertEquals("0.000,69218.758,192659.342", SfcFidelity.geomSig(0.0, 69218.75842, 192659.341625))
    }

    @Test
    fun `polyline の重複は DUPLICATE`() {
        val v = listOf(0.0 to 0.0, 10.0 to 0.0, 10.0 to 10.0)
        val body = (0 until 300).map { DxfLine(it * 10.0, 0.0, it * 10.0, 100.0, 7, "D-BGD") }
        val r = SfcFidelity.replay(DxfParseResult(lines = body, lwPolylines = listOf(DxfLwPolyline(v, layer = "D-BGD"), DxfLwPolyline(v, layer = "D-BGD"))), false)
        assertEquals(1, r.fates.values.count { it == SfcFidelity.Fate.DUPLICATE })
    }
}
