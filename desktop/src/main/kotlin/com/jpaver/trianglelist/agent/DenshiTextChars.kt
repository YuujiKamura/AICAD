package com.jpaver.trianglelist.agent

import java.text.Normalizer

/**
 * A納図の図面チェックが「文字に ○ が使用されています」と指摘する文字と、自動修正が置き換える先。
 * 2026-11-07、変更図面 6 枚(別 PC の A納図 5.52、熊本市 令和7年4月の基準)の自動修正の前後の差分で確認:
 *   ①〜⑯ → (1)〜(16) / Ⅱ → 2(AICAD は II にする、下記) / ㎝ → cm / 半角カナ ｷﾞｬｯﾌﾟ → ギャップ。全角の英数・記号(Ａｓ ＝ （ ）)は変えない。
 * 観測していない文字(⑰以降の丸数字・㎜ ㎞ ㎡ ㎥)は、同じ種類として同じ規則で置き換える(丸数字は (n)、単位記号は NFKC)。
 * 標本: denshi-check-corpus/pairs/20261107_20261107-110024-9937_C0PL0011.SFC, C0PL0041.SFC, C0PL0061.SFC
 *
 * ローマ数字だけは A納図の自動修正(Ⅱ → 2)に合わせず、半角英字の見た目にする(Ⅱ → II、ⅱ → ii。2026-11-14 から)。
 * 「Ⅱ型」が「2型」になると別の物を指してしまうため。根拠: CAD製図基準(案)の解説「特定機種固有の文字は使用せず、製図に用いる文字に
 * 類似した文字を適用する」。Ⅰ〜Ⅹ・ⅰ〜ⅹ は JIS X 0208 に無い(機種依存)が、半角英字 I V X i v x は使える。
 * (国総研資料 第403号 7.1(2) CAD製図基準(案)、7.6(1) 表7-1 機種依存文字 https://www.nilim.go.jp/lab/bcg/siryou/tnn/tnn0403pdf/ks0403013.pdf)
 * デキスパートの取り込みに揃える書類名(Dns2Register.docName)のローマ数字 → 算用数字は別の規則で、ここでは変えない。
 */
object DenshiTextChars {
    private const val ROMAN = "ⅠⅡⅢⅣⅤⅥⅦⅧⅨⅩ"
    private const val ROMAN_SMALL = "ⅰⅱⅲⅳⅴⅵⅶⅷⅸⅹ"
    private val ROMAN_LETTERS = listOf("I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X")

    /** ローマ数字 1 字 → 半角英字(大文字は大文字、小文字は小文字)。ローマ数字でなければ null */
    fun romanLetters(c: Char): String? {
        ROMAN.indexOf(c).takeIf { it >= 0 }?.let { return ROMAN_LETTERS[it] }
        ROMAN_SMALL.indexOf(c).takeIf { it >= 0 }?.let { return ROMAN_LETTERS[it].lowercase() }
        return null
    }
    private const val UNITS = "㎜㎝㎞㎡㎥"

    private fun circled(c: Char): Int? = if (c in '①'..'⑳') c - '①' + 1 else null
    private fun halfKana(c: Char) = c in 'ｦ'..'ﾟ'

    /** 指摘される文字を含むか */
    fun flagged(s: String): Boolean = s.any { circled(it) != null || romanLetters(it) != null || UNITS.indexOf(it) >= 0 || halfKana(it) }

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
                romanLetters(c) != null -> { sb.append(romanLetters(c)); i++ }
                UNITS.indexOf(c) >= 0 -> { sb.append(Normalizer.normalize(c.toString(), Normalizer.Form.NFKC)); i++ }
                halfKana(c) -> { var j = i; while (j < s.length && halfKana(s[j])) j++; sb.append(Normalizer.normalize(s.substring(i, j), Normalizer.Form.NFKC)); i = j }
                else -> { sb.append(c); i++ }
            }
        }
        return sb.toString()
    }
}
