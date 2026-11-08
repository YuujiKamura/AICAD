package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.SfcFeatureArguments
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** CADWe'll での実表示(2026-11-08)で見つけた「図形が全部消える/ハッチが消える/丸数字が潰れる」不具合の再発防止。 */
class SfcInPlaceRegressionTest {
    private val eol = "\r\n"
    private fun block(body: String) = "/*SXF" + eol + body + eol + "SXF*/" + eol + eol
    private fun args(line: String) = SfcFeatureArguments.values(line.substringAfter('(').substringBeforeLast(')'))

    @Test
    fun `レイヤ表は原本と同じく 1 ブロック 1 定義で 空ブロックも名前の重複も作らない`() {
        val source = "DATA;" + eol +
            block("#10 = layer_feature(\\'ROAD\\','1')") + block("#20 = layer_feature(\\'BOUNDARY\\','1')") +
            block("#30 = layer_feature(\\'HIDDEN_X\\','0')") +
            block("#40 = line_feature('1','8','1','1','0','0','10','10')") + block("#50 = line_feature('2','8','1','1','0','0','10','10')") +
            block("#60 = line_feature('3','8','1','1','0','0','10','10')") + "ENDSEC;" + eol
        val rows = SfcInPlacePatch.apply(source).text.split(eol)
        for (i in 0 until rows.size - 1) assertTrue(!(rows[i].trim() == "/*SXF" && rows[i + 1].trim() == "SXF*/"), "empty block at $i")
        for (i in rows.indices) if ("layer_feature" in rows[i]) {
            assertEquals("/*SXF", rows[i - 1].trim()); assertEquals("SXF*/", rows[i + 1].trim())
        }
        val names = rows.filter { "layer_feature" in it }.map { args(it).first() }
        assertEquals(names.size, names.toSet().size, "layer names must be unique: $names")
    }

    @Test
    fun `width_feature の表は書き換えない`() {
        val source = "DATA;" + eol + "#10 = width_feature('0.130000');" + eol + "#20 = width_feature('0.180000');" + eol +
            "#30 = width_feature('2.000000');" + eol + "ENDSEC;" + eol
        val result = SfcInPlacePatch.apply(source)
        assertEquals(source, result.text)
        assertTrue(result.changes.none { it.kind == "line_width" })
    }

    @Test
    fun `文字数が変わる置き換えは文字列全体の幅も表示幅の比で変える`() {
        // ① (全角 1) → (1) (半角 3 = 1.5): 幅 5000 → 7500。幅を変えないと 3 文字が 1 文字分に詰まって潰れて見える
        val source = "#1 = text_string_feature('1','8','1','\\X2\\2460\\X0\\','0','0','5000.000000','5000.000000','0','0','0','1','1');" + eol
        val a = args(SfcInPlacePatch.apply(source).text)
        assertEquals(7500.0, a[7].toDouble(), 1e-6)
    }
}
