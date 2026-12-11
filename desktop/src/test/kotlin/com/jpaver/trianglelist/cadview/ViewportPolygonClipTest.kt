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
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ViewportPolygonClipTest {
    private val dxf = checkNotNull(javaClass.getResource("/viewport-polygon-clip.dxf"))
        .readText().replace("\r\n", "\n")

    @Test
    fun captureClipsRotatedModelLinesToTheConcavePaperBoundary() {
        val drawing = DxfParser().parse(dxf)
        val layout = drawing.paperLayouts.single()
        val paper = drawing.entitiesIn(layout)
        val viewport = paper.viewports.single()
        assertTrue(viewport.hasNonRectangularClip)
        assertEquals("2a", viewport.clipBoundaryHandle)
        assertEquals(6, viewport.clipPolygon?.size)
        // The boundary polyline is the viewport's edge: it clips, but is not drawn as content.
        assertTrue(paper.lwPolylines.isEmpty())
        val unclipped = DxfParser().parse(dxf.replace("90\n98304", "90\n32768"))
        assertEquals(unclipped.entitiesIn(layout).lwPolylines.single().vertices, viewport.clipPolygon)

        val output = File("build/viewport-polygon-clip").apply { mkdirs() }
        for ((input, filename) in listOf(
            dxf to "polygon.png",
            dxf.replace("90\n98304", "90\n32768") to "rectangle.png"
        )) {
            val parsed = DxfParser().parse(input)
            val canvas = GhosttyCanvas()
            val scene = GhosttyScene(parsed, layout, null, 7f, 250f, 800f, 0, emptySet(), null, false)
            SwingUtilities.invokeAndWait { canvas.renderFrame(scene) }
            val image = checkNotNull(canvas.capture())
            ImageIO.write(image, "png", File(output, filename))
            fun pixel(x: Int, y: Int): Int = image.getRGB(250 + 7 * x, 800 - 7 * y)
            assertEquals(Color.RED.rgb, pixel(25, 70))
            assertEquals(Color.RED.rgb, pixel(70, 30))
            assertEquals(Color.WHITE.rgb, pixel(95, 30))
            if (filename == "polygon.png") {
                assertEquals(Color.WHITE.rgb, pixel(70, 70))
            } else {
                assertNull(parsed.viewports.single().clipPolygon)
                assertEquals(Color.RED.rgb, pixel(70, 70))
            }
        }
    }
}
