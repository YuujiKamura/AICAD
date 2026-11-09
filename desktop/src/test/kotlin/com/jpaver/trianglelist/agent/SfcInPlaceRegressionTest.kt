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

    @Test
    fun `入れ子の部品は縮尺を掛け合わせて紙の文字高を求める 内側が 1_0 でも外側の縮尺を掛ける`() {
        // 文字 350 は child(1.0) → parent(0.01) → 紙 3.5mm = 基準系列の値なので変えない。内側の 1.0 だけで見ると 350mm と誤り 20 に直して帯になった
        val source = listOf(
            "#1 = text_string_feature('1','8','1','abc','0','0','350.000000','525.000000','0','0','0','1','1');",
            "#2 = sfig_org_feature('child','1');",
            "#3 = sfig_locate_feature('0','child','0','0','0','1.0','1.0');",
            "#4 = sfig_org_feature('parent','1');",
            "#5 = sfig_locate_feature('0','parent','0','0','0','0.01','0.01');",
        ).joinToString(eol) + eol
        val result = SfcInPlacePatch.apply(source)
        assertTrue(result.changes.none { it.kind == "text_height" }, result.changes.toString())
        assertEquals(setOf<String>(), result.unsupported.keys.filter { it.startsWith("text_height") }.toSet())
    }

    @Test
    fun `高さを直しても幅は高さの比で変えない`() {
        // 幅も縮めた版は CADWe'll で文字が帯になり、高さだけを変えた版は正常だった
        val source = listOf(
            "#1 = text_string_feature('1','8','1','abc','0','0','391.500000','7203.600000','0','0','0','1','1');",
            "#2 = sfig_org_feature('root','1');",
            "#3 = sfig_locate_feature('0','root','0','0','0','0.01','0.01');",
        ).joinToString(eol) + eol
        val a = args(SfcInPlacePatch.apply(source).text.lineSequence().first())
        assertEquals(350.0, a[6].toDouble(), 1e-6)
        assertEquals(7203.6, a[7].toDouble(), 1e-6)
    }

    @Test
    fun `寸法値が空の寸法は文字高の欄がダミーなので触らない`() {
        val a = MutableList(44) { "'1.000000'" }
        a[0] = "'1'"; a[1] = "'8'"; a[34] = "\\'\\'"
        val source = "#1 = linear_dim_feature(" + a.joinToString(",") + ");" + eol +
            "#2 = sfig_locate_feature('0','root','0','0','0','0.002','0.002');" + eol
        val result = SfcInPlacePatch.apply(source)
        assertTrue(result.changes.none { it.kind == "text_height" }, result.changes.toString())
    }

    @Test
    fun `簡素化は標準レイヤだけに畳み 非表示レイヤの図形を消し 配置のレイヤ番号も付け替える`() {
        val source = "DATA;" + eol +
            block("#10 = layer_feature(\'ROAD\','1')") + block("#20 = layer_feature(\'GROUND\','1')") + block("#30 = layer_feature(\'HIDDEN_X\','0')") +
            block("#40 = line_feature('1','2','1','1','0','0','10','10')") + block("#50 = line_feature('2','4','1','1','0','0','10','10')") +
            block("#60 = line_feature('3','4','1','1','0','0','10','10')") +
            block("#70 = sfig_locate_feature('2','part','0','0','0','1.0','1.0')") + block("#80 = sfig_locate_feature('3','part','0','0','0','1.0','1.0')") + "ENDSEC;" + eol
        val result = SfcInPlacePatch.apply(source, simplify = true)
        val rows = result.text.split(eol)
        val names = rows.filter { "layer_feature" in it }.map { args(it).first() }
        assertEquals(names.size, names.toSet().size, "unique: $names")
        assertTrue(names.all { it in setOf("C-STR", "C-BGD", "C-TTL", "C-TTL-FRAM", "C-DOC") }, "standard only: $names")
        assertTrue(rows.none { "#60 " in it }, "hidden-layer line is removed")
        assertTrue(rows.none { "#80 " in it }, "hidden-layer placement is removed")
        for (i in 0 until rows.size - 1) assertTrue(!(rows[i].trim() == "/*SXF" && rows[i + 1].trim() == "SXF*/"), "empty block at $i")
        val placement = args(rows.first { "#70 " in it })
        assertTrue(placement[0].toInt() in 1..names.size, "placement layer in range: ${placement[0]} of ${names.size}")
    }

    @Test
    fun `縦書きの文字は A納図の自動修正と同じ値に直す 2000_350_14 は 2051 359 14_36 ではなく高さと字間が 359_067 と 14_363`() {
        // 当初発注図 5 枚の A納図の自動修正結果(縦書き 48 個すべて、縦書き以外は 0 個)から求めた。縦書き(方向=2)は A納図が高さを 1.7545mm と読み 1.8mm に直す。
        val source = listOf(
            "#1 = text_string_feature('1','8','2','abc','0','0','2000.000000','350.000000','14.000000','0.00000000000000','0.00000000000000','2','2');",
            "#2 = sfig_org_feature('part','1');",
            "#3 = sfig_locate_feature('0','part','0','0','0','0.01','0.01');",
        ).joinToString(eol) + eol
        val a = args(SfcInPlacePatch.apply(source).text.lineSequence().first())
        assertEquals(359.067358, a[7].toDouble(), 2e-3)
        assertEquals(14.362694, a[8].toDouble(), 2e-3)
    }

    @Test
    fun `横書きの文字は縦書きの規則の対象にならない`() {
        val source = listOf(
            "#1 = text_string_feature('1','8','2','abc','0','0','350.000000','2000.000000','14.000000','0.00000000000000','0.00000000000000','2','1');",
            "#2 = sfig_org_feature('part','1');",
            "#3 = sfig_locate_feature('0','part','0','0','0','0.01','0.01');",
        ).joinToString(eol) + eol
        val a = args(SfcInPlacePatch.apply(source).text.lineSequence().first())
        assertEquals(350.0, a[6].toDouble(), 1e-6)
        assertEquals(14.0, a[8].toDouble(), 1e-6)
    }
}
