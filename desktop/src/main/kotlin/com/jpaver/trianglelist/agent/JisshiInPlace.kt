package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.SfcFeatureArguments
import java.io.File
import java.nio.charset.Charset

/**
 * 実施図面（完成図面）インプレース変換エンジン。
 *
 * 照査図面から不要な朱書き（赤字注釈・照査KBM・施工範囲外注記・二段書き朱書き等）を削除し、
 * 設計原数値を元の文字色・レイヤのまま実施値へ直接書き換える（インプレース置換）。
 */
object JisshiInPlace {

    data class Rule(
        val replacements: Map<String, String> = emptyMap(),
        val deleteContains: List<String> = emptyList(),
        val deleteRedExact: List<String> = emptyList(),
        val dropAllRedText: Boolean = true // 赤色テキスト（色番号 '2', '3'）を原則すべて削除
    )

    private val linePattern = Regex("^(\\s*#\\d+\\s*=\\s*)(\\w+)(\\()(.*)(\\)\\s*;?\\s*(?:\\r?\\n)?)$")
    private val MS932 = Charset.forName("MS932")

    /**
     * SFC テキストに対して実施ルールを適用する。
     */
    fun applySfc(sourceText: String, rule: Rule): String {
        val stationLabels = listOf("NO.21+10.50", "EP（NO.34+11.06）")
        require(rule.replacements.keys.none { key -> stationLabels.any { key.contains(it) } }) {
            "Station labels require a geometry-aware move to the new station; text-only replacement is unsafe"
        }
        val lines = sourceText.split(Regex("(?<=\\n)")).toMutableList()
        val outLines = mutableListOf<String>()

        for (line in lines) {
            val m = linePattern.matchEntire(line)
            if (m == null) {
                outLines.add(line)
                continue
            }

            val prefix = m.groupValues[1]
            val featureName = m.groupValues[2]
            val argsStr = m.groupValues[4]
            val suffix = m.groupValues[5]

            if (featureName == "text_string_feature") {
                val args = SfcFeatureArguments.values(argsStr)
                if (args.size >= 4) {
                    val colorNo = args[1]
                    var textVal = args[3]

                    // 1. 赤色朱書きテキストの削除判定
                    val isRedText = colorNo == "2" || colorNo == "3"
                    if (isRedText && rule.dropAllRedText) {
                        // 朱書きはすべて消去
                        continue
                    }

                    // 2. 特定文字列を含むテキストの削除
                    if (rule.deleteContains.any { textVal.contains(it) }) {
                        continue
                    }

                    // 3. 原数値（黒/白/シアンなど）の実施値への直接書き換え（インプレース置換）
                    var replaced = false
                    for ((target, replacement) in rule.replacements) {
                        if (textVal.contains(target)) {
                            textVal = textVal.replace(target, replacement)
                            replaced = true
                        }
                    }

                    if (replaced) {
                        val newArgs = args.toMutableList()
                        newArgs[3] = textVal
                        val formattedArgs = formatArgs(newArgs)
                        outLines.add("$prefix$featureName($formattedArgs)$suffix")
                        continue
                    }
                }
            }

            outLines.add(line)
        }

        return outLines.joinToString("")
    }

    /**
     * SFC 引数の再構築。文字列は \'...\' でクォートする。
     */
    private fun formatArgs(args: List<String>): String {
        return args.mapIndexed { idx, arg ->
            if (idx == 3) {
                val escaped = arg.replace("'", "''")
                "\\'$escaped\\'"
            } else {
                "'$arg'"
            }
        }.joinToString(",")
    }

    /**
     * 第1号 平面図の標準実施ルール
     */
    fun defaultPlan1Rule(): Rule {
        return Rule(
            replacements = mapOf(
                "設計照査" to "実施",
                "施工延長　L=260.6ｍ" to "施工延長　L=262.8m",
                "A=1847.4m2" to "A=1850.3m2",
                "L=509.3m" to "L=517.0m",
                "L=52.1m" to "L=54.0m",
                "L=66.2m" to "L=70.2m",
                // 標準断面図の直接書き換え（6.84->6.80, 0.22->0.18, ▽48.59->▽48.525, ▽47.74->▽48.712）
                "6.84" to "6.80",
                "0.22" to "0.18",
                "▽48.59" to "▽48.525",
                "▽47.74" to "▽48.712"
            ),
            deleteContains = listOf(
                "施工範囲外",
                "H=48.016",
                "(-69mm)"
            ),
            dropAllRedText = true
        )
    }

    /**
     * 第5号 区画線平面図の標準実施ルール
     */
    fun defaultMarking5Rule(): Rule {
        return Rule(
            replacements = mapOf(
                "設計照査" to "実施",
                "L=254.7m×2本=509.4m" to "L=256m+257m+1m+1.5m×2列=517.0m",
                "L=0.6m×5本=3.0m" to "L=1.2m×5本=6.0m",
                "L=5.8m×8本=46.4m" to "L=6.0m×8本=48.0m",
                "L=7.91m" to "L=8.15m",
            ),
            deleteContains = listOf(
                "H=48.016",
                "(-69mm)"
            ),
            dropAllRedText = true
        )
    }
}
