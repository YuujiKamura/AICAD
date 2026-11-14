package com.jpaver.trianglelist.dxf

import kotlin.test.Test
import kotlin.test.assertEquals

class SfcParserStrokeStyleTest {
    @Test
    fun preservesSxfLineTypeAndWidthForEveryStrokedShape() {
        val sfc = """
            #1 = line_feature('1','8','8','8','10','10','100','10')
            #2 = circle_feature('1','8','3','5','50','50','10')
            #3 = arc_feature('1','8','2','3','50','50','10','0','0','90')
            #4 = polyline_feature('1','8','7','9','3','(10,50,100)','(20,80,20)')
        """.trimIndent()

        val parsed = SfcParser().parse(sfc)
        assertEquals(8 to 8, parsed.lines.single().let { it.lineType to it.lineWidth })
        assertEquals(3 to 5, parsed.circles.single().let { it.lineType to it.lineWidth })
        assertEquals(2 to 3, parsed.arcs.single().let { it.lineType to it.lineWidth })
        assertEquals(7 to 9, parsed.lwPolylines.single().let { it.lineType to it.lineWidth })
    }
}
