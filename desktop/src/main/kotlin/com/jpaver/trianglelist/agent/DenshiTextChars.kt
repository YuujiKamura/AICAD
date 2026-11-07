package com.jpaver.trianglelist.agent

import java.text.Normalizer

/**
 * A納図の図面チェックが「文字に ○ が使用されています」と指摘する文字と、自動修正が置き換える先。
 * 2026-11-07、変更図面 6 枚(別 PC の A納図 5.52、熊本市 令和7年4月の基準)の自動修正の前後の差分で確認:
 *   ①〜⑯ → (1)〜(16) / Ⅱ → 2 / ㎝ → cm / 半角カナ ｷﾞｬｯﾌﾟ → ギャップ。全角の英数・記号(Ａｓ ＝ （ ）)は変えない。
 * 観測していない文字(⑰以降の丸数字・Ⅰ,Ⅲ〜Ⅹ・㎜ ㎞ ㎡ ㎥)は、同じ種類として同じ規則で置き換える(丸数字は (n)、ローマ数字は算用数字、単位記号は NFKC)。
 * 標本: denshi-check-corpus/pairs/20261107_20261107-110024-9937_C0PL0011.SFC, C0PL0041.SFC, C0PL0061.SFC
 */
object DenshiTextChars {
    private const val ROMAN = "ⅠⅡⅢⅣⅤⅥⅦⅧⅨⅩ"
    private const val UNITS = "㎜㎝㎞㎡㎥"

    private fun circled(c: Char): Int? = if (c in '①'..'⑳') c - '①' + 1 else null
    private fun halfKana(c: Char) = c in 'ｦ'..'ﾟ'

    /** 指摘される文字を含むか */
    fun flagged(s: String): Boolean = s.any { circled(it) != null || ROMAN.indexOf(it) >= 0 || UNITS.indexOf(it) >= 0 || halfKana(it) }

    /** 指摘される文字を置き換えた文字列(それ以外は変えない) */
    fun normalize(s: String): String {
        if (!flagged(s)) return s
        // 半角カナは濁点・半濁点を前の字とまとめて全角にする(ｷﾞ → ギ)ので、連続した範囲ごとに NFKC をかける
        val sb = StringBuilder(); var i = 0
        while (i < s.length) {
            val c = s[i]
            val n = circled(c)
            when {
                n != null -> { sb.append('(').append(n).append(')'); i++ }
                ROMAN.indexOf(c) >= 0 -> { sb.append(ROMAN.indexOf(c) + 1); i++ }
                UNITS.indexOf(c) >= 0 -> { sb.append(Normalizer.normalize(c.toString(), Normalizer.Form.NFKC)); i++ }
                halfKana(c) -> { var j = i; while (j < s.length && halfKana(s[j])) j++; sb.append(Normalizer.normalize(s.substring(i, j), Normalizer.Form.NFKC)); i = j }
                else -> { sb.append(c); i++ }
            }
        }
        return sb.toString()
    }
}
