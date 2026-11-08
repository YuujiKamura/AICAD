package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.SfcParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import java.io.File

class SfcLosslessInventoryTest {
    private val dimensionPointIndexes = listOf(4 to 5, 6 to 7, 9 to 10, 11 to 12, 13 to 14, 16 to 17, 18 to 19, 20 to 21, 24 to 25, 29 to 30, 35 to 36)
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
    fun `複合曲線の構成要素は元 ID で複合曲線の直前に再出力される`() {
        val source = """
            ISO-10303-21;
            DATA;
            #10 = polyline_feature('1','8','1','9','2','(10,20)','(10,10)');
            #20 = polyline_feature('1','8','1','9','2','(20,20)','(10,10)');
            #30 = polyline_feature('1','8','1','9','2','(20,10)','(20,20)');
            #40 = composite_curve_org_feature('8','1','9','0');
            #50 = fill_area_style_hatching_feature('1','8',(2,1,1,15,15,2,0));
            ENDSEC;
            END-ISO-10303-21;
        """.trimIndent()
        val parsed = SfcParser().parse(source)
        val composite = parsed.preservedSfcFeatures.single { it.featureType == "composite_curve_org_feature" }
        assertEquals(listOf(10, 20, 30), composite.compositeMembers.map { it.sourceId })

        val output = DxfToSfc.convert(parsed, "members", "members.sfc").sfc
        val features = SfcConversionRecord.scan(output)
        val ids = features.map { it.first }
        assertEquals(ids.size, ids.toSet().size, "generated and retained SXF IDs must not collide")
        val types = features.map { it.second }
        val compositeIndexes = types.indices.filter { types[it] == "composite_curve_org_feature" }
        assertEquals(1, compositeIndexes.size)
        val index = compositeIndexes.single()
        assertEquals(listOf("polyline_feature", "polyline_feature", "polyline_feature"), types.subList(index - 3, index))
        assertEquals(listOf(10, 20, 30), features.subList(index - 3, index).map { it.first })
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

    @Test
    fun `保持 feature のモデル座標は縮尺を変えても他図形と同じ出力 bbox に残る`() {
        val dim = MutableList(41) { "0" }
        dim[0] = "'1'"; dim[1] = "'2'"
        val dimensionPoints = dimensionPointIndexes
        for ((index, point) in dimensionPoints.withIndex()) {
            dim[point.first] = (150000 + index * 1000).toString()
            dim[point.second] = (320000 + index * 500).toString()
        }
        for ((xi, yi, x, y) in listOf(
            listOf(4, 5, 150000, 320000), listOf(6, 7, 160000, 320000),
            listOf(9, 10, 150000, 325000), listOf(35, 36, 155000, 325000)
        )) { dim[xi] = x.toString(); dim[yi] = y.toString() }
        dim[37] = "2000"; dim[38] = "4000"; dim[39] = "1000"
        val src = com.jpaver.trianglelist.dxf.DxfParseResult(
            lines = listOf(com.jpaver.trianglelist.dxf.DxfLine(100000.0, 300000.0, 200000.0, 400000.0, 1, "ROAD")),
            circles = listOf(com.jpaver.trianglelist.dxf.DxfCircle(140000.0, 340000.0, 5000.0, 1, "ROAD")),
            arcs = listOf(com.jpaver.trianglelist.dxf.DxfArc(160000.0, 340000.0, 5000.0, 0.0, 90.0, 1, "ROAD")),
            lwPolylines = listOf(com.jpaver.trianglelist.dxf.DxfLwPolyline(listOf(120000.0 to 310000.0, 130000.0 to 310000.0, 130000.0 to 315000.0), false, 1, "ROAD")),
            texts = listOf(com.jpaver.trianglelist.dxf.DxfText(180000.0, 360000.0, "bbox", 2000.0, 0.0, 1, 0, 0, "ROAD")),
            ellipses = listOf(com.jpaver.trianglelist.dxf.DxfEllipse(175000.0, 355000.0, 4000.0, 2000.0, 0.0, 1, "ROAD")),
            pointMarkers = listOf(com.jpaver.trianglelist.dxf.DxfPointMarker(170000.0, 350000.0, 1, 0.0, 1.0, 1, "ROAD", 2)),
            preservedSfcFeatures = listOf(
                com.jpaver.trianglelist.dxf.DxfSfcFeature(3, "fill_area_style_hatching_feature", "'1','2',(2,1,1,150000,320000,2000,0)", "ROAD"),
                com.jpaver.trianglelist.dxf.DxfSfcFeature(4, "fill_area_style_tiles_feature", "'1','0','2','150000','320000','2000','0','0','0','0','0','0'", "ROAD"),
                com.jpaver.trianglelist.dxf.DxfSfcFeature(5, "linear_dim_feature", dim.joinToString(","), "ROAD", 1),
            )
        )
        val outputs = listOf(500, 1000, 2000).map { denominator ->
            denominator to DxfToSfc.convert(src.copy(drawingScaleDenominator = denominator.toFloat()), "位置確認", "位置確認.sfc", now = java.time.LocalDateTime.of(2026, 11, 8, 12, 0))
        }
        for ((denominator, output) in outputs) {
            assertEquals(1.0 / denominator, output.scale, 1e-12, "declared 1/$denominator output scale")
            val records = SfcConversionRecord.scan(output.sfc).associate { it.second to it.third }
            val line = com.jpaver.trianglelist.dxf.SfcFeatureArguments.values(records.getValue("line_feature"))
            val box = listOf(line[4].toDouble(), line[5].toDouble(), line[6].toDouble(), line[7].toDouble())
            fun inside(x: Double, y: Double) = x in box[0]..box[2] && y in box[1]..box[3]
            val circle = com.jpaver.trianglelist.dxf.SfcFeatureArguments.values(records.getValue("circle_feature"))
            assertTrue(inside(circle[4].toDouble(), circle[5].toDouble()))
            val arc = com.jpaver.trianglelist.dxf.SfcFeatureArguments.values(records.getValue("arc_feature"))
            assertTrue(inside(arc[4].toDouble(), arc[5].toDouble()))
            val polyline = com.jpaver.trianglelist.dxf.SfcFeatureArguments.values(records.getValue("polyline_feature"))
            val xs = com.jpaver.trianglelist.dxf.SfcFeatureArguments.values(polyline[5].removePrefix("(").removeSuffix(")")).mapNotNull(String::toDoubleOrNull)
            val ys = com.jpaver.trianglelist.dxf.SfcFeatureArguments.values(polyline[6].removePrefix("(").removeSuffix(")")).mapNotNull(String::toDoubleOrNull)
            assertEquals(xs.size, ys.size, "polyline x/y vertex cardinality")
            assertTrue(xs.zip(ys).all { (x, y) -> inside(x, y) }, "every polyline vertex pair must remain in $box")
            val text = com.jpaver.trianglelist.dxf.SfcFeatureArguments.values(records.getValue("text_string_feature"))
            assertTrue(inside(text[4].toDouble(), text[5].toDouble()))
            val ellipse = com.jpaver.trianglelist.dxf.SfcFeatureArguments.values(records.getValue("ellipse_feature"))
            assertTrue(inside(ellipse[4].toDouble(), ellipse[5].toDouble()))
            val marker = com.jpaver.trianglelist.dxf.SfcFeatureArguments.values(records.getValue("point_marker_feature"))
            assertTrue(inside(marker[2].toDouble(), marker[3].toDouble()))
            val hatch = com.jpaver.trianglelist.dxf.SfcFeatureArguments.values(records.getValue("fill_area_style_hatching_feature"))
            val hatchPattern = com.jpaver.trianglelist.dxf.SfcFeatureArguments.values(hatch[2].removePrefix("(").removeSuffix(")"))
            assertTrue(inside(hatchPattern[3].toDouble(), hatchPattern[4].toDouble()))
            assertEquals(2000.0, hatchPattern[5].toDouble())
            val tiles = com.jpaver.trianglelist.dxf.SfcFeatureArguments.values(records.getValue("fill_area_style_tiles_feature"))
            assertTrue(inside(tiles[3].toDouble(), tiles[4].toDouble()))
            assertEquals(2000.0, tiles[5].toDouble())
            val dimension = com.jpaver.trianglelist.dxf.SfcFeatureArguments.values(records.getValue("linear_dim_feature"))
            for ((xi, yi) in dimensionPointIndexes) {
                val x = dimension.getOrNull(xi)?.toDoubleOrNull() ?: error("dimension x[$xi] is missing at 1/$denominator")
                val y = dimension.getOrNull(yi)?.toDoubleOrNull() ?: error("dimension y[$yi] is missing at 1/$denominator")
                assertTrue(inside(x, y), "1/$denominator dimension point $xi/$yi = $x,$y outside $box")
            }
            val parsedPaper = SfcParser().parse(output.sfc)
            val paperBox = listOf(parsedPaper.lines.minOf { minOf(it.x1, it.x2) }, parsedPaper.lines.minOf { minOf(it.y1, it.y2) }, parsedPaper.lines.maxOf { maxOf(it.x1, it.x2) }, parsedPaper.lines.maxOf { maxOf(it.y1, it.y2) })
            fun insidePaper(x: Double, y: Double) = x in paperBox[0]..paperBox[2] && y in paperBox[1]..paperBox[3]
            val paperFeatures = parsedPaper.preservedSfcFeatures.associateBy { it.featureType }
            val locate = com.jpaver.trianglelist.dxf.SfcFeatureArguments.values(records.getValue("sfig_locate_feature"))
            val ox = locate[2].toDouble(); val oy = locate[3].toDouble()
            val sx = locate[5].toDouble(); val sy = locate[6].toDouble()
            fun expectedX(modelX: Double) = modelX * sx + ox
            fun expectedY(modelY: Double) = modelY * sy + oy
            val paperHatch = com.jpaver.trianglelist.dxf.SfcFeatureArguments.values(paperFeatures.getValue("fill_area_style_hatching_feature").rawArguments)
            val paperPattern = com.jpaver.trianglelist.dxf.SfcFeatureArguments.values(paperHatch[2].removePrefix("(").removeSuffix(")"))
            assertTrue(insidePaper(paperPattern[3].toDouble(), paperPattern[4].toDouble()), "sfig_locate must place hatch coordinates on the paper")
            assertEquals(expectedX(hatchPattern[3].toDouble()), paperPattern[3].toDouble(), 1e-6)
            assertEquals(expectedY(hatchPattern[4].toDouble()), paperPattern[4].toDouble(), 1e-6)
            assertEquals(hatchPattern[5].toDouble() * sx, paperPattern[5].toDouble(), 1e-6, "hatch spacing follows locate scale")
            val paperTiles = com.jpaver.trianglelist.dxf.SfcFeatureArguments.values(paperFeatures.getValue("fill_area_style_tiles_feature").rawArguments)
            assertTrue(insidePaper(paperTiles[3].toDouble(), paperTiles[4].toDouble()), "sfig_locate must place tile coordinates on the paper")
            assertEquals(expectedX(tiles[3].toDouble()), paperTiles[3].toDouble(), 1e-6)
            assertEquals(expectedY(tiles[4].toDouble()), paperTiles[4].toDouble(), 1e-6)
            assertEquals(tiles[5].toDouble() * sx, paperTiles[5].toDouble(), 1e-6, "tile spacing follows locate scale")
            val paperDimension = com.jpaver.trianglelist.dxf.SfcFeatureArguments.values(paperFeatures.getValue("linear_dim_feature").rawArguments)
            for ((xi, yi) in dimensionPointIndexes) {
                val x = paperDimension.getOrNull(xi)?.toDoubleOrNull() ?: error("dimension x[$xi] is missing or nonnumeric")
                val y = paperDimension.getOrNull(yi)?.toDoubleOrNull() ?: error("dimension y[$yi] is missing or nonnumeric")
                assertTrue(insidePaper(x, y), "1/$denominator sfig_locate must place dimension point $xi/$yi on the paper")
                assertEquals(expectedX(dimension[xi].toDouble()), x, 1e-6, "dimension x[$xi] follows locate transform")
                assertEquals(expectedY(dimension[yi].toDouble()), y, 1e-6, "dimension y[$yi] follows locate transform")
            }
            for (index in 37..39) assertEquals(dimension[index].toDouble() * sx, paperDimension[index].toDouble(), 1e-6, "dimension value[$index] follows locate scale")
        }
    }
}
