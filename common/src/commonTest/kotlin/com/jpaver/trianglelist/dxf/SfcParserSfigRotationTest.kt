package com.jpaver.trianglelist.dxf

import kotlin.test.Test
import kotlin.test.assertEquals

class SfcParserSfigRotationTest {
    private enum class Feature { TEXT, ARC, DIMENSION }
    private enum class Placement { IDENTITY, NON_IDENTITY, SHEET_POINT }

    @Test
    fun addsOnlyActuallyAppliedSfigRotationToAngularFeatures() {
        val rotations = listOf(0.0, 90.0, 342.0, -18.0)
        val scales = listOf(1.0, 0.002)
        var cases = 0
        for (rotation in rotations) for (scale in scales) for (feature in Feature.values()) for (placement in Placement.values()) {
            val result = SfcParser().parse(syntheticSfc(rotation, scale, feature, placement))
            val actualRotation = when (feature) {
                Feature.TEXT, Feature.DIMENSION -> result.texts.single().rotation
                Feature.ARC -> result.arcs.single().startAngle
            }
            val applied = if (placement == Placement.NON_IDENTITY) rotation else 0.0
            assertEquals(normalize(23.0 + applied), actualRotation, 1e-7,
                "$feature rotation=$rotation scale=$scale placement=$placement")
            if (feature == Feature.ARC) {
                assertEquals(normalize(71.0 + applied), result.arcs.single().endAngle, 1e-7)
            }
            cases++
        }
        assertEquals(72, cases)
    }

    @Test
    fun clockwiseArcStillSwapsEndpointsAfterAddingPlacementRotation() {
        val sfc = syntheticSfc(90.0, 1.0, Feature.ARC, Placement.NON_IDENTITY)
            .replace("'0','23','71'", "'1','23','71'")
        val arc = SfcParser().parse(sfc).arcs.single()
        assertEquals(normalize(71.0 + 90.0), arc.startAngle, 1e-7)
        assertEquals(normalize(23.0 + 90.0), arc.endAngle, 1e-7)
    }

    @Test
    fun zeroRotationAndSheetPointDoNotChangeAngles() {
        for (feature in Feature.values()) {
            val identity = SfcParser().parse(syntheticSfc(0.0, 0.002, feature, Placement.NON_IDENTITY))
            val sheet = SfcParser().parse(syntheticSfc(342.0, 0.002, feature, Placement.SHEET_POINT))
            val identityAngle = if (feature == Feature.ARC) identity.arcs.single().startAngle else identity.texts.single().rotation
            val sheetAngle = if (feature == Feature.ARC) sheet.arcs.single().startAngle else sheet.texts.single().rotation
            assertEquals(23.0, identityAngle, 1e-7)
            assertEquals(23.0, sheetAngle, 1e-7)
        }
    }

    private fun syntheticSfc(rotation: Double, scale: Double, feature: Feature, placement: Placement): String {
        val (x, y) = when (placement) {
            Placement.IDENTITY -> 1200.0 to 1300.0
            Placement.NON_IDENTITY -> if (scale == 1.0) 10.0 to 20.0 else 5000.0 to 7000.0
            Placement.SHEET_POINT -> 100.0 to 150.0
        }
        val entries = mutableListOf("#1 = drawing_sheet_feature('sheet','1','1','841','594')")
        if (placement == Placement.NON_IDENTITY) {
            entries += "#2 = sfig_locate_feature('0',\\'part\\','400','300','$rotation','$scale','$scale')"
        }
        when (feature) {
            Feature.TEXT -> entries += "#3 = text_string_feature('1','7','1',\\'sample\\','$x','$y','5','5','0','23','0','2','1')"
            Feature.ARC -> entries += "#3 = arc_feature('1','7','1','1','$x','$y','5','0','23','71')"
            Feature.DIMENSION -> {
                val args = MutableList(43) { "0" }
                args[0] = "1"; args[1] = "7"; args[34] = "\\'sample\\'"; args[35] = x.toString(); args[36] = y.toString()
                args[37] = "5"; args[40] = "23"; args[42] = "2"
                entries += "#3 = linear_dim_feature(${args.joinToString(",")})"
            }
        }
        if (placement == Placement.NON_IDENTITY) entries += "#4 = sfig_org_feature(\\'part\\','2')"
        return entries.joinToString("\n")
    }

    private fun normalize(angle: Double): Double = ((angle % 360.0) + 360.0) % 360.0
}
