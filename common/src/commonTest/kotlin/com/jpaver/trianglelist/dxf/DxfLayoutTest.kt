package com.jpaver.trianglelist.dxf

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DxfLayoutTest {
    @Test
    fun paperBlocksAndEntitiesAreAssignedByLayoutOwner() {
        fun line(owner: String, paperCode: String = "") =
            "0|LINE|102|{ACAD_REACTORS|330|BAD|102|}|330|$owner|100|AcDbEntity|$paperCode" +
                "100|AcDbLine|10|0|20|0|11|100|21|100"
        fun layout(name: String, owner: String, order: Int) =
            "0|LAYOUT|330|DICTIONARY|100|AcDbPlotSettings|1|plot settings|44|297|45|420|73|1|" +
                "100|AcDbLayout|1|$name|71|$order|330|$owner"
        fun viewport(owner: String, id: Int, status: Int = id) =
            "0|VIEWPORT|330|$owner|100|AcDbEntity|67|1|100|AcDbViewport|" +
                "10|210|20|215|40|386|41|106|68|$status|69|$id|12|77134|22|11979|45|31800|51|-24|331|A1|331|a2"

        val dxf = listOf(
            "0|SECTION|2|TABLES|0|TABLE|2|LAYER|0|LAYER|5|A1|2|Band1|0|LAYER|5|A2|2|Band2|0|ENDTAB|0|ENDSEC",
            "0|SECTION|2|BLOCKS|0|BLOCK|2|OrdinaryBlock", line("AB"),
            "0|ENDBLK|0|BLOCK|2|*Paper_Space0", line("CD"), viewport("CD", 2),
            "0|ENDBLK|0|ENDSEC|0|SECTION|2|ENTITIES",
            line("36"), line("32", "67|1|"), viewport("32", 1), viewport("32", 2), viewport("32", 3),
            viewport("32", 4, 0),
            "0|ENDSEC|0|SECTION|2|OBJECTS",
            layout("Layout2", "CD", 2), layout("Model", "36", 0), layout("Layout1", "32", 1),
            "0|ENDSEC|0|EOF"
        ).joinToString("|").replace('|', '\n')
        val drawing = DxfParser().parse(dxf)

        assertEquals(listOf("Layout1", "Layout2"), drawing.paperLayouts.map { it.name })
        val (layout1, layout2) = drawing.paperLayouts
        assertEquals(420.0, layout1.width)
        assertEquals(297.0, layout1.height)
        assertEquals("36", drawing.entitiesIn().lines.single().ownerHandle)
        assertFalse(drawing.entitiesIn().lines.single().paperSpace)
        assertEquals("32", drawing.entitiesIn(layout1).lines.single().ownerHandle)
        assertEquals("CD", drawing.entitiesIn(layout2).lines.single().ownerHandle)
        assertTrue(drawing.entitiesIn(layout2).lines.single().paperSpace)
        assertEquals(listOf(2), drawing.entitiesIn(layout2).viewports.map { it.id })
        val content = drawing.entitiesIn(layout1).viewports.filter { it.displaysModel }
        assertEquals(listOf(2, 3), content.map { it.id })
        assertEquals(DxfViewport(210.0, 215.0, 386.0, 106.0, 2, 2,
            77134.0, 11979.0, 31800.0, -24.0, true, "32", setOf("band1", "band2")), content.first())
        assertEquals(1.0 / 300, content.first().scale)
    }
}
