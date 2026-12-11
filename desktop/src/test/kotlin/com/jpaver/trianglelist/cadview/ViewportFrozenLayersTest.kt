package com.jpaver.trianglelist.cadview

import com.jpaver.trianglelist.dxf.DxfParser
import com.jpaver.trianglelist.dxf.entitiesIn
import com.jpaver.trianglelist.dxf.paperLayouts
import java.awt.Color
import java.io.File
import javax.imageio.ImageIO
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals

class ViewportFrozenLayersTest {
    @Test
    fun captureOmitsFrozenModelLayersOnlyInTheReferencingViewport() {
        val dxf = buildString {
            fun record(vararg fields: Pair<Int, Any>) {
                for ((code, value) in fields) appendLine(code).appendLine(value)
            }
            fun line(layer: String, color: Int, y: Int) {
                record(0 to "LINE", 8 to layer, 62 to color, 10 to -20, 20 to y, 11 to 20, 21 to y)
            }
            fun viewport(id: Int, x: Int, vararg frozenHandles: String) {
                record(0 to "VIEWPORT", 330 to "2F", 67 to 1, 100 to "AcDbViewport",
                    10 to x, 20 to 40, 40 to 60, 41 to 60, 45 to 60, 68 to 1, 69 to id)
                for (handle in frozenHandles) record(331 to handle)
            }
            record(0 to "SECTION", 2 to "TABLES", 0 to "TABLE", 2 to "LAYER")
            record(0 to "LAYER", 5 to "AB", 2 to "X", 0 to "LAYER", 5 to "AC", 2 to "Y")
            record(0 to "ENDTAB", 0 to "ENDSEC", 0 to "SECTION", 2 to "ENTITIES")
            line("x", 1, 10)
            line("Y", 5, 0)
            line("0", 3, -10)
            viewport(2, 40, "ab", "AC", "AB", "FF")
            viewport(3, 110)
            record(0 to "LINE", 330 to "2F", 67 to 1, 8 to "X", 62 to 1,
                10 to 20, 20 to 20, 11 to 60, 21 to 20)
            record(0 to "ENDSEC", 0 to "SECTION", 2 to "OBJECTS")
            record(0 to "LAYOUT", 100 to "AcDbPlotSettings", 44 to 150, 45 to 80,
                100 to "AcDbLayout", 1 to "Freeze Test", 71 to 1, 330 to "2F")
            record(0 to "ENDSEC", 0 to "EOF")
        }
        val drawing = DxfParser().parse(dxf)
        val layout = drawing.paperLayouts.single()
        val (left, right) = drawing.entitiesIn(layout).viewports
        assertEquals(setOf("X", "Y"), left.frozenLayers)
        assertEquals(emptySet(), right.frozenLayers)
        assertEquals(listOf("x", "Y", "0"), drawing.entitiesIn().lines.map { it.layer })

        val canvas = GhosttyCanvas()
        val scene = GhosttyScene(drawing, layout, null, 5f, 50f, 500f, 0, emptySet(), null, false)
        SwingUtilities.invokeAndWait { canvas.renderFrame(scene) }
        val image = checkNotNull(canvas.capture())
        val output = File("build/viewport-frozen-layers").apply { mkdirs() }
        File(output, "viewport-frozen-layers.dxf").writeText(dxf)
        ImageIO.write(image, "png", File(output, "viewport-frozen-layers.png"))

        fun pixel(x: Int, y: Int): Int = image.getRGB(50 + 5 * x, 500 - 5 * y)
        assertEquals(Color.WHITE.rgb, pixel(40, 50))
        assertEquals(Color.WHITE.rgb, pixel(40, 40))
        assertEquals(Color.RED.rgb, pixel(110, 50))
        assertEquals(Color.BLUE.rgb, pixel(110, 40))
        assertEquals(pixel(110, 30), pixel(40, 30))
        assertEquals(Color.GREEN.rgb, pixel(110, 30))
        assertEquals(Color.RED.rgb, pixel(40, 20))
    }
}
