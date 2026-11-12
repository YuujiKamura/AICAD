package com.jpaver.trianglelist.agent

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SpatialLayoutInspectorTest {
    @Test
    fun `配置倍率と標題欄実線が一致する座標系を選ぶこと`() {
        val model = SpatialLayoutInspector.inspect(sheetWithBorder(500.0))
        assertEquals(500.0, model.sfcUnitMultiplier, 0.001)
        assertEquals(500.0, model.scaleDenominator, 0.001)
        assertEquals(721.0, model.titleBoxMm.x0, 0.001)
        assertEquals(821.0, model.titleBoxMm.x1, 0.001)

        val paper = SpatialLayoutInspector.inspect(sheetWithBorder(1.0))
        assertEquals(1.0, paper.sfcUnitMultiplier, 0.001)
        assertEquals(721.0, paper.titleBoxMm.x0, 0.001)
    }

    @Test
    fun `標題欄実線が無い場合は推測で配置しないこと`() {
        assertFailsWith<IllegalArgumentException> {
            SpatialLayoutInspector.inspect(sheetWithBorder(500.0).replace("360500.0", "350000.0"))
        }
    }

    private fun sheetWithBorder(multiplier: Double): String = """
        ISO-10303-21;
        DATA;
        #10 = line_feature('1','8','1','1','${721.0 * multiplier}','${100.0 * multiplier}','${821.0 * multiplier}','${100.0 * multiplier}')
        #20 = sfig_locate_feature('0',\'base\','0','0','0','0.002','0.002')
        #30 = drawing_sheet_feature(\'example\','1','1','841','594')
        ENDSEC;
        END-ISO-10303-21;
    """.trimIndent()
}
