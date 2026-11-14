package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfLine
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import com.jpaver.trianglelist.dxf.SfcParser
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 横書きの文字の字幅・字間が SFC を往復しても変わらないこと(2026-11-14: SFC の文字範囲幅が推定値で、
 * 表題欄の行が枠から出ていた。縮尺を掛ける所で字幅・字間を掛け忘れ、読む側は前後の空白を落としていた)。
 */
class SfcHorizontalTextTest {
    private val quote = "\\'"

    private fun weight(c: Char) = if (c.code in 0x20..0x7E || c.code in 0xFF61..0xFF9F) 0.5 else 1.0

    private fun textArgs(sfc: String): List<List<String>> = sfc.lineSequence().filter { "text_string_feature(" in it }.map { line ->
        val body = line.substringAfter("text_string_feature(").substringBeforeLast(")")
        val i = body.indexOf(quote)
        val j = body.lastIndexOf(quote)
        listOf(body.substring(i + 2, j)) + body.substring(j + 2).split(",").map { it.trim().trim('\'') }.filter { it.isNotEmpty() }
    }.toList()

    private fun close(a: Double, b: Double, tol: Double = 1e-4) = abs(a - b) <= tol * maxOf(1.0, abs(a), abs(b))

    private val strings = mapOf(
        "半角のみ" to "NO.22+12.5",
        "全角のみ" to "一般県道熊本空港線",
        "混在" to "切削オーバーレイ t=50mm(2工区)",
    )
    private val paddings = mapOf(
        "空白なし" to ("" to ""),
        "前に半角空白" to (" " to ""),
        "後に半角空白" to ("" to " "),
        "前に全角と半角" to ("\u3000 " to ""),
        "前後に空白" to (" " to "  "),
    )
    private val widthRatios = mapOf("正方" to 1.0, "縦長" to 0.8, "横長" to 1.25)
    private val spacingRatios = mapOf("字間0" to 0.0, "字間あり" to 0.04, "均等割付" to 1.5)

    /** 文字種 × 前後の空白 × 字幅比 × 字間 の全組合せ: SFC の文字範囲幅・字間が式どおりで、読み戻すと同じ文字列・字幅・字間 */
    @Test
    fun `横書きの字幅と字間は SFC を往復しても変わらない`() {
        val h = 1750.0
        for ((sn, core) in strings) for ((pn, pad) in paddings) for ((wn, wr) in widthRatios) for ((gn, gr) in spacingRatios) {
            val tag = "$sn/$pn/$wn/$gn"
            val s = pad.first + core + pad.second
            val cw = h * wr
            val sp = h * gr
            val p = DxfParseResult(
                lines = listOf(DxfLine(0.0, 0.0, 100000.0, 0.0), DxfLine(0.0, 0.0, 0.0, 50000.0)),
                texts = listOf(DxfText(1000.0, 2000.0, s, height = h, charWidth = cw, charSpacing = sp)),
            )
            val box = DxfToSfc.textBox(p.texts.single(), null)
            val expected = s.sumOf { weight(it) * cw } + sp * (s.length - 1)
            assertTrue(close(expected, box.width), "$tag 文字範囲幅 ${box.width} (式 $expected)")
            assertTrue(close(sp, box.spacing), "$tag 字間 ${box.spacing}")

            val sfc = DxfToSfc.convert(p, "t", "t.sfc").sfc
            val a = textArgs(sfc).single()
            assertEquals(s, a[0], "$tag SFC の文字列(前後の空白を含む)")
            val k = a[3].toDouble() / h // 書き出しの単位の比(文字高で決める)
            assertTrue(close(expected * k, a[4].toDouble()), "$tag SFC の文字範囲幅 ${a[4]} (式 ${expected * k})")
            assertTrue(close(sp * k, a[5].toDouble()), "$tag SFC の字間 ${a[5]} (式 ${sp * k})")
            assertEquals("1", a[9], "$tag direct")

            val back = SfcParser().parse(sfc).texts.single()
            assertEquals(s, back.text, "$tag 読み戻しの文字列")
            val r = back.height / h
            assertTrue(close(cw * r, back.charWidth ?: Double.NaN), "$tag 読み戻しの字幅 ${back.charWidth} (元 ${cw * r})")
            assertTrue(close(sp * r, back.charSpacing, 1e-3), "$tag 読み戻しの字間 ${back.charSpacing} (元 ${sp * r})")
        }
    }

    /** SFC を読んで縮尺を掛け直す所で、文字の大きさの項目が全部同じ倍率になること(掛け忘れの再現) */
    @Test
    fun `縮尺を掛け直すと字幅と字間も同じ倍率になる`() {
        for (den in listOf(100f, 250f, 500f)) for (vertical in listOf(false, true)) {
            val t = DxfText(10.0, 20.0, "路線名", height = 3.5, charWidth = 3.0, charSpacing = 1.2, vertical = vertical)
            val q = DenshiPipeline.toModelSpace(DxfParseResult(texts = listOf(t), drawingScaleDenominator = den)).texts.single()
            val d = den.toDouble()
            assertEquals(listOf(10.0 * d, 20.0 * d, 3.5 * d, 3.0 * d, 1.2 * d), listOf(q.x, q.y, q.height, q.charWidth, q.charSpacing), "1/$den 縦書き=$vertical")
        }
    }

    /** 実ファイル: tfv の文字と、変換した SFC を読み戻した文字で、文字列・字幅・字間の比が一致する */
    @Test
    fun `実ファイル 5 枚で tfv と SFC の字幅 字間が一致する`() {
        val dir = File("I:/マイドライブ/〇一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）/一般県道　熊本空港線（戸島西工区）舗装補修工事（２工区）/１９実施数量/作成中")
        val files = dir.listFiles { f -> f.name.startsWith("完成図面_") && f.name.endsWith(".tfv") }?.sortedBy { it.name } ?: return
        if (files.isEmpty()) return
        assertEquals(5, files.size, "完成図面の tfv の枚数")
        for (f in files) {
            val src = DenshiPipeline.load(f)!!.texts.filter { it.charWidth != null }
            val out = File(java.nio.file.Files.createTempDirectory("htext").toFile(), f.nameWithoutExtension + ".sfc")
            try {
                val r = DenshiPipeline.convert(f.path, out.path, false)
                assertTrue(r.ok, "${f.name} ${r.lines}")
                val back = DenshiPipeline.load(out)!!.texts
                val byText = back.groupBy { it.text }
                var compared = 0
                for (t in src) {
                    val normalized = DenshiTextChars.normalize(t.text)
                    if (normalized != t.text) continue // 文字を置き換えたものは字数が変わる
                    // 同じ文字列が複数ある時(表題の「平面図」と表題欄の「平面図」)は、文字高の順位が同じもの同士を比べる
                    val same = src.filter { it.text == t.text && it.vertical == t.vertical }.sortedBy { it.height }
                    val cands = byText[t.text]?.filter { it.vertical == t.vertical }?.sortedBy { it.height } ?: continue
                    if (cands.size != same.size) continue
                    val b = cands[same.indexOfFirst { it === t }]
                    compared++
                    assertTrue(close((t.charWidth!! / t.height), (b.charWidth ?: Double.NaN) / b.height, 0.01), "${f.name} 「${t.text}」字幅/文字高")
                    assertTrue(abs(t.charSpacing / t.height - b.charSpacing / b.height) <= 0.01, "${f.name} 「${t.text}」字間/文字高")
                }
                assertTrue(compared > src.size * 0.9, "${f.name}: 比べられた文字 $compared / ${src.size} (読み戻し ${back.size}、見本 ${back.take(3).map { it.text }} / ${src.take(3).map { it.text }})")
            } finally {
                out.delete()
            }
        }
    }
}
