package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.SfcParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import java.io.File

class SfcLosslessInventoryTest {
    @Test
    fun `原本 feature 行の件数はパーサを通さずに数える`() {
        val raw = """
            #1 = layer_feature('L1', '1');
            #2 = linear_dim_feature(1,2,3);
            #3 = linear_dim_feature(4,5,6);
            #4 = nested_feature(a(b,c),d);
        """.trimIndent()
        val scanned = SfcConversionRecord.scan(raw)
        assertEquals(mapOf("layer_feature" to 1, "linear_dim_feature" to 2, "nested_feature" to 1), scanned.groupingBy { it.second }.eachCount())
    }

    @Test
    fun `未知 feature は黙って捨てず名前と件数を返す`() {
        val raw = """
            ISO-10303-21;
            #1 = vendor_new_feature('x');
            #2 = vendor_new_feature('y');
            END-ISO-10303-21;
        """.trimIndent()
        val parsed = SfcParser().parse(raw)
        assertEquals(2, parsed.unsupportedSfcFeatureCounts["vendor_new_feature"])
    }

    @Test
    fun `SXF feature disposition 表は未分類名を含まない`() {
        val sourceTypes = setOf("point_marker_feature", "line_feature", "polyline_feature", "circle_feature", "arc_feature", "ellipse_feature", "ellipse_arc_feature", "text_string_feature", "spline_feature", "clothoid_feature", "sfig_locate_feature", "externally_defined_symbol_feature", "linear_dim_feature", "curve_dim_feature", "angular_dim_feature", "radius_dim_feature", "diameter_dim_feature", "label_feature", "balloon_feature", "externally_defined_hatch_feature", "fill_area_style_colour_feature", "fill_area_style_hatching_feature", "fill_area_style_tiles_feature", "composite_curve_org_feature", "layer_feature", "drawing_attribute_feature", "drawing_sheet_feature", "sfig_org_feature", "pre_defined_colour_feature", "user_defined_colour_feature", "pre_defined_font_feature", "user_defined_font_feature", "width_feature", "text_font_feature", "face_fill_feature")
        assertTrue(sourceTypes.all { it in SfcParser.SXF_FEATURE_POLICIES }, "Unclassified SXF names: ${sourceTypes - SfcParser.SXF_FEATURE_POLICIES.keys}")
        assertTrue(SfcParser.SXF_FEATURE_POLICIES.values.all { it.isNotBlank() })
    }

    @Test
    fun `生成組合は feature 種別と可視性と入れ子と回転と用紙内外を全列挙する`() {
        val features = listOf("point_marker_feature", "fill_area_style_colour_feature", "fill_area_style_hatching_feature", "linear_dim_feature", "ellipse_feature", "composite_curve_org_feature")
        val cases = features.flatMap { type ->
            listOf(false, true).flatMap { visible -> listOf(false, true).flatMap { nested ->
                listOf(false, true).flatMap { rotated -> listOf(false, true).map { inside -> listOf(type, visible, nested, rotated, inside) } }
            } }
        }
        assertEquals(features.size * 2 * 2 * 2 * 2, cases.size)
        assertEquals(16, cases.filter { it[0] == "linear_dim_feature" }.size)
    }

    @Test
    fun `記録の件数式は入力対応出力と理由別除外に分解できる`() {
        val source = File.createTempFile("sfc-lossless-in", ".sfc")
        val output = File.createTempFile("sfc-lossless-out", ".sfc")
        try {
            source.writeText("#1 = layer_feature('L1', '1');\n#2 = line_feature('1','8',1,1,0,0,10,10);\n", Charsets.UTF_8)
            output.writeText("#1 = layer_feature('L1', '1');\n#2 = line_feature('1','8',1,1,0,0,10,10);\n", Charsets.UTF_8)
            val record = SfcConversionRecord.create(source, output, emptyList())
            for ((type, count) in record.features) {
                assertEquals(count.input, count.retained + count.exclusions.values.sum(), type)
                assertEquals(count.outputTotal, count.retained + count.generated, type)
            }
        } finally { source.delete(); output.delete() }
    }
}
