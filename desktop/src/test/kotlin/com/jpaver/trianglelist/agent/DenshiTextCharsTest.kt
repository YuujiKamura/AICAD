package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfLine
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A納図の自動修正の前後で確認した置き換え(2026-11-07 変更図面 6 枚、別 PC の A納図 5.52)。標本は denshi-check-corpus の pairs/20261107_20261107-110024-9937_* */
class DenshiTextCharsTest {
    /** 実際の自動修正の前 → 後(位置を合わせて取り出した全 36 件のうち文字の種類ごとの実例)。ローマ数字だけは A納図(Ⅱ→2)と違い II にする(2026-11-14) */
    private val observed = listOf(
        "切削オーバレー工（密粒度ｷﾞｬｯﾌﾟＡｓ（13）改質Ⅱ型ｔ＝5cm)  A=1847.4m2" to "切削オーバレー工（密粒度ギャップＡｓ（13）改質II型ｔ＝5cm)  A=1847.4m2",
        "密粒度ギャップ改質Ⅱ型(13)t=5cm" to "密粒度ギャップ改質II型(13)t=5cm",
        "破線（車道境界線）（白）W＝15㎝ L=5.0×4本＝20.0m" to "破線（車道境界線）（白）W＝15cm L=5.0×4本＝20.0m",
        "②" to "(2)", "⑨" to "(9)", "⑩" to "(10)", "⑯" to "(16)", "①" to "(1)",
    )

    @Test
    fun `A納図の自動修正の実例と同じに置き換わる`() {
        for ((before, after) in observed) {
            assertTrue(DenshiTextChars.flagged(before), before)
            assertEquals(after, DenshiTextChars.normalize(before), before)
            assertFalse(DenshiTextChars.flagged(after), "後は指摘されない: $after")
        }
    }

    @Test
    fun `全角の英数記号と ふつうの文字は変えない`() {
        for (s in listOf("Ａｓ（13）＝", "舗装展開図", "A=1847.4m2", "S=1:500", "ｔ＝5cm", "")) {
            assertEquals(s, DenshiTextChars.normalize(s), s)
        }
    }

    /** 文字の種類 × 文字列の中の位置(先頭・途中・末尾・単独)の全組合せ */
    @Test
    fun `文字の種類と位置の全組合せで 置き換え後は指摘が残らない`() {
        val kinds = buildList {
            for (n in 1..20) add(('①' + (n - 1)).toString() to "($n)")
            roman.forEach { add(it) }
            for ((c, e) in listOf("㎜" to "mm", "㎝" to "cm", "㎞" to "km", "㎡" to "m2", "㎥" to "m3")) add(c to e)
            add("ｷﾞｬｯﾌﾟ" to "ギャップ"); add("ﾊﾟｰﾄ" to "パート"); add("ｱ" to "ア")
        }
        val positions = listOf("%s", "前%s", "%s後", "前%s後")
        var n = 0
        for ((k, e) in kinds) for (pos in positions) {
            val before = pos.format(k); val after = pos.format(e)
            assertTrue(DenshiTextChars.flagged(before), before)
            assertEquals(after, DenshiTextChars.normalize(before), before)
            assertFalse(DenshiTextChars.flagged(DenshiTextChars.normalize(before)), before)
            n++
        }
        assertEquals(kinds.size * positions.size, n)
    }

    private val roman = "ⅠⅡⅢⅣⅤⅥⅦⅧⅨⅩ".toList().zip(listOf("I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X")).map { (c, e) -> c.toString() to e } +
        "ⅰⅱⅲⅳⅴⅵⅶⅷⅸⅹ".toList().zip(listOf("i", "ii", "iii", "iv", "v", "vi", "vii", "viii", "ix", "x")).map { (c, e) -> c.toString() to e }

    /**
     * ローマ数字は半角英字の見た目にする(Ⅱ → II)。軸: ローマ数字 {Ⅰ〜Ⅹ, ⅰ〜ⅹ} × 位置 {先頭, 途中, 末尾} × 文字の向き {横, 縦}。
     * tfv から読んだ形(縦は字の幅・間隔付き)→ DrawingNormalize → DxfToSfc で、SFC の文字が置き換わり、向き(direct)が保たれ、
     * 置き換え後は検査 E10 に出ない(置き換え前は出る)。
     */
    @Test
    fun `ローマ数字 位置 向きの全組合せで 半角英字になり 向きが保たれ E10 に出ない`() {
        val positions = listOf("%s型", "改質%s型", "改質%s")
        var n = 0
        for ((c, e) in roman) for (pos in positions) for (vertical in listOf(false, true)) {
            val before = pos.format(c); val after = pos.format(e)
            val tag = "$before vertical=$vertical"
            assertEquals(after, DenshiTextChars.normalize(before), tag)
            val t = DxfText(1000.0, 50.0, before, 1250.0, layer = "C-BGD", charWidth = if (vertical) 1250.0 else null, charSpacing = if (vertical) 50.0 else 0.0, vertical = vertical)
            val p = DxfParseResult(lines = listOf(DxfLine(0.0, 0.0, 100000.0, 0.0, 7, "C-BGD")), texts = listOf(t))
            val raw = DxfToSfc.convert(p, "t", "t.sfc").sfc
            assertTrue(DenshiNohinSfcChecker.checkContent(raw).any { it.ruleId == "E10-TEXT-CHAR" }, "前 $tag")
            val fixed = DrawingNormalize.apply(p)
            assertEquals(1, fixed.textChars, tag)
            val sfc = DxfToSfc.convert(fixed.fixed, "t", "t.sfc").sfc
            val line = sfc.lineSequence().single { it.contains("text_string_feature") }
            val a = SfcFidelity.args(line.substringAfter("text_string_feature(").substringBeforeLast(")")).map(SfcFidelity::unquote)
            assertEquals(after, a[3], tag)
            assertEquals(if (vertical) "2" else "1", a[12], "$tag direct")
            assertFalse(DenshiNohinSfcChecker.checkContent(sfc).any { it.ruleId == "E10-TEXT-CHAR" }, "後 $tag")
            n++
        }
        assertEquals(roman.size * positions.size * 2, n)
    }

    private fun src(vararg texts: String) = DxfParseResult(
        lines = listOf(DxfLine(0.0, 0.0, 100000.0, 0.0, 7, "C-BGD")),
        texts = texts.mapIndexed { i, t -> DxfText(1000.0 + i * 5000.0, 50.0, t, 1250.0, 0.0, 7, 0, 0, "C-BGD") },
    )

    @Test
    fun `DrawingNormalize は文字を置き換えて 数を返す`() {
        val r = DrawingNormalize.apply(src("①", "舗装", "改質Ⅱ型", "15㎝"))
        assertEquals(listOf("(1)", "舗装", "改質II型", "15cm"), r.fixed.texts.map { it.text })
        assertEquals(3, r.textChars)
    }

    @Test
    fun `検査 E10 は 指摘される文字が SFC にあれば出て 置き換えた後は出ない`() {
        fun has(p: DxfParseResult) = DenshiNohinSfcChecker.checkContent(DxfToSfc.convert(p, "t", "t.sfc").sfc).any { it.ruleId == "E10-TEXT-CHAR" }
        for (t in listOf("①", "改質Ⅱ型", "改質ⅱ型", "15㎝", "ｷﾞｬｯﾌﾟ")) {
            val p = src(t)
            assertTrue(has(p), "前 $t")
            assertFalse(has(DrawingNormalize.apply(p).fixed), "後 $t")
        }
        assertFalse(has(src("舗装展開図")))
    }
}
