package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.SfcFeatureArguments
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SfcInPlacePatchTest {
    @Test
    fun `一つの原レイヤから色別の折りたたみ先を作り 非表示と参照番号を保持する`() {
        val source = """#1 = layer_feature('ROAD_BOUNDARY','0');
#2 = line_feature('1','2','1','2','0','0','10','10');
#3 = circle_feature('1','4','1','3','2','2','1');
"""
        val result = SfcInPlacePatch.apply(source)
        val layerRows = result.text.lineSequence().filter { "layer_feature" in it }.map { SfcFeatureArguments.values(it.substringAfter('(').substringBeforeLast(')')) }.toList()
        // 元レイヤ 1 つ(非表示)から色別に 2 つ(赤=C-STR / 他=C-BGD)。名前は元レイヤごとの接尾辞で一意、非表示は非表示のまま。
        assertEquals(setOf("C-STR-L001", "C-BGD-L001"), layerRows.map { it[0] }.toSet())
        assertEquals(listOf("0", "0"), layerRows.map { it[1] })
        val entities = result.text.lineSequence().filter { "line_feature" in it || "circle_feature" in it }
        for (line in entities) {
            val a = SfcFeatureArguments.values(line.substringAfter('(').substringBeforeLast(')'))
            val expected = if (a[1] == "2") "C-STR-L001" else "C-BGD-L001"
            assertEquals(expected, layerRows[a[0].toInt() - 1][0])
        }
        assertTrue(result.changes.any { it.kind == "layer_table_rewrite" })
    }

    @Test
    fun `機種依存文字のX2表現をエスケープ形式のまま正規化する`() {
        val source = "#1 = text_string_feature('1','8','1','\\X2\\2460\\X0\\','0','0','1000','500','0','0','1','1','1');\r\n"
        val result = SfcInPlacePatch.apply(source)
        assertTrue(result.text.contains("\\X2\\002800310029\\X0\\"), result.text)
        assertTrue(result.changes.any { it.kind == "text_character" })
    }

    @Test
    fun `native dimension 色 線幅 文字高と幅を部分図縮尺に合わせて直す`() {
        val a = MutableList(44) { "'0'" }
        a[0] = "'1'"; a[1] = "'4'"; a[2] = "'1'"; a[3] = "'2'"
        a[34] = "'①'"; a[35] = "'0'"; a[36] = "'0'"; a[37] = "'1000'"; a[38] = "'500'"
        val source = """#1 = linear_dim_feature(${a.joinToString(",")});
#2 = sfig_org_feature('detail','1');
#3 = sfig_locate_feature('0','detail','0','0','0','0.002','0.002');
#4 = layer_feature('DIMENSION','1');
#5 = width_feature('0.18');
"""
        val result = SfcInPlacePatch.apply(source)
        val line = result.text.lineSequence().first { "linear_dim_feature" in it }
        val values = SfcFeatureArguments.values(line.substringAfter('(').substringBeforeLast(')'))
        assertEquals("8", values[1])
        assertEquals("1", values[3])
        assertEquals("(1)", values[34])
        assertEquals(1.8, values[37].toDouble() * 0.002, 1e-9)
        assertEquals(0.9, values[38].toDouble() * 0.002, 1e-9)
    }

    @Test
    fun `複数行featureは変更せず未対応種別として件数を返す`() {
        val source = "#1 = text_string_feature('1','8',\n'1','①','0','0','1000','500');\r\n"
        val result = SfcInPlacePatch.apply(source)
        assertEquals(source, result.text)
        assertEquals(1, result.unsupported["unparsed_feature:text_string_feature"])
    }

    @Test
    fun `未変更行は Shift JIS 生バイトで一致し 変更行は行番号と前後値を記録する`() {
        val source = listOf(
            "ISO-10303-21;", "#1 = text_string_feature('2','8','1','①寸法','0','0','1957.5','1000','0','0','1','1','1');",
            "#2 = sfig_org_feature('drawing','1');", "#3 = sfig_locate_feature('0','drawing','0','0','0','0.002','0.002');",
            "#4 = layer_feature('ROAD','0');", "#5 = layer_feature('DIMENSION','1');", "#6 = width_feature('0.18');",
            "#7 = pre_defined_colour_feature(\\'red\\');", "#8 = text_font_feature(\\'ＭＳ ゴシック\\');", "#9 = drawing_sheet_feature('A1','9','1','841','594');", "END-ISO-10303-21;", ""
        ).joinToString("\r\n")
        val sjis = java.nio.charset.Charset.forName("MS932")
        val sourceBytes = source.toByteArray(sjis)
        val sourceText = String(sourceBytes, sjis)
        val result = SfcInPlacePatch.apply(sourceText)
        val outputBytes = result.text.toByteArray(sjis)
        val sourceLines = sourceBytes.toString(sjis).split(Regex("(?<=\\n)"))
        val outputLines = outputBytes.toString(sjis).split(Regex("(?<=\\n)"))
        val changedSourceLines = result.changes.map { it.line }.toSet()
        sourceLines.forEachIndexed { i, line ->
            if (i + 1 !in changedSourceLines && !line.contains("layer_feature")) {
                assertTrue(outputLines.any { it.toByteArray(sjis).contentEquals(line.toByteArray(sjis)) }, "unchanged source line ${i + 1}")
            }
        }
        assertTrue(result.changes.any { it.kind == "text_character" }, result.changes.toString())
        assertTrue(result.changes.any { it.kind == "text_height" })
        assertTrue(result.changes.any { it.kind == "sheet_size" })
        val normalizedText = SfcFeatureArguments.values(result.text.lineSequence().first { "text_string_feature" in it }.substringAfter('(').substringBeforeLast(')'))
        assertEquals(3.5, normalizedText[6].toDouble() * 0.002, 1e-9)
        assertTrue(result.changes.all { it.line > 0 && it.before != it.after }, result.changes.toString())
    }

    @Test
    fun `feature 色 線幅 文字寸法 表示 部分図入れ子の generator 全件`() {
        val types = listOf("line_feature", "circle_feature", "arc_feature", "polyline_feature", "ellipse_feature", "text_string_feature", "fill_area_style_hatching_feature")
        val cases = types.flatMap { type -> listOf(2, 4).flatMap { colour -> listOf(1, 3, 5).flatMap { width ->
            listOf(1.8, 2.5, 3.5).flatMap { height -> listOf("0", "1").flatMap { visible -> listOf(false, true).map { nested -> listOf(type, colour, width, height, visible, nested) } } }
        } } }
        assertEquals(504, cases.size)
        cases.forEachIndexed { i, case ->
            val type = case[0] as String; val color = case[1] as Int; val width = case[2] as Int
            val height = case[3] as Double
            val visible = case[4] as String; val nested = case[5] as Boolean
            val part = if (nested) "child" else "root"
            val feature = when (type) {
                "line_feature" -> "line_feature('1','$color','1','$width','0','0','1','1')"
                "circle_feature" -> "circle_feature('1','$color','1','$width','0','0','1')"
                "arc_feature" -> "arc_feature('1','$color','1','$width','0','0','1','0','0','90')"
                "polyline_feature" -> "polyline_feature('1','$color','1','$width','2','(0,1)','(0,1)')"
                "ellipse_feature" -> "ellipse_feature('1','$color','1','$width','0','0','1','0.5','0')"
                "text_string_feature" -> "text_string_feature('1','$color','1','text','0','0','${(height / 0.002) + 100.0}','1000','0','0','1','1','1')"
                else -> "fill_area_style_hatching_feature('1','8',($color,1,$width,0,0,2,0))"
            }
            val source = buildString {
                appendLine("#1 = $feature;")
                appendLine("#2 = sfig_org_feature('$part','1');")
                appendLine("#3 = sfig_locate_feature('0','$part','0','0','0','0.002','0.002');")
                appendLine("#4 = layer_feature('ROAD_BOUNDARY','$visible');")
                appendLine("#5 = width_feature('0.18');")
            }
            val result = SfcInPlacePatch.apply(source)
            val outputCount = result.text.lineSequence().count { Regex("#\\d+\\s*=\\s*${Regex.escape(type)}\\(").containsMatchIn(it) }
            assertEquals(1, outputCount, "case $i $case")
            val outputFeature = result.text.lineSequence().first { Regex("#\\d+\\s*=\\s*${Regex.escape(type)}\\(").containsMatchIn(it) }
            val a = SfcFeatureArguments.values(outputFeature.substringAfter('(').substringBeforeLast(')'))
            val effectiveColor: String
            val effectiveWidth: String
            when (type) {
                "text_string_feature" -> { effectiveColor = a[1]; effectiveWidth = "1" }
                "fill_area_style_hatching_feature" -> {
                    val tuple = SfcFeatureArguments.values(a[2].removePrefix("(").removeSuffix(")"))
                    effectiveColor = tuple[0]; effectiveWidth = tuple[2]
                }
                else -> { effectiveColor = a[1]; effectiveWidth = a[3] }
            }
            assertEquals(if (color == 2) "2" else "8", effectiveColor, "colour case $i")
            if (type != "text_string_feature") assertEquals(DenshiLayerMap.deliveredWidth(width).toString(), effectiveWidth, "width case $i")
            val layerNo = a[0].toInt()
            val outputLayer = result.text.lineSequence().filter { "layer_feature" in it }.map { SfcFeatureArguments.values(it.substringAfter('(').substringBeforeLast(')')) }.toList()[layerNo - 1]
            // 元レイヤの区分を残す: 標準名(赤=C-STR/他=C-BGD) + 元レイヤ番号の接尾辞。非表示は非表示のまま(名前は重複しない)
            assertEquals((if (color == 2) "C-STR" else "C-BGD") + "-L001", outputLayer[0], "layer fold case $i")
            assertEquals(visible, outputLayer[1], "layer visibility case $i")
            if (type == "text_string_feature") {
                val text = SfcFeatureArguments.values(outputFeature.substringAfter('(').substringBeforeLast(')'))
                assertEquals(DrawingNormalize.standardHeight((height + 0.2) * 1.0), text[6].toDouble() * 0.002, 1e-9, "paper height case $i")
            }
        }
    }
}
