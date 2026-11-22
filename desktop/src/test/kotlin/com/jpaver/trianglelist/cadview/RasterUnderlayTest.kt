package com.jpaver.trianglelist.cadview

import com.jpaver.trianglelist.dxf.DxfLine
import com.jpaver.trianglelist.dxf.DxfParseResult
import org.junit.Assert.*
import org.junit.Test
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

class RasterUnderlayTest {
    @Test fun oppositeCornersKeepModelCoordinatesAndOpacity() {
        assertEquals(RasterPlacement(10.0, 20.0, 40.0, 60.0, 0.6f),
            RasterPlacement.fromCorners(50.0, 80.0, 10.0, 20.0, 0.6f))
    }

    @Test fun invalidPlacementIsRejected() {
        for (p in listOf(
            { RasterPlacement(0.0, 0.0, 0.0, 10.0, 1f) },
            { RasterPlacement(Double.NaN, 0.0, 10.0, 10.0, 1f) },
            { RasterPlacement(0.0, 0.0, 10.0, 10.0, 1.1f) }
        )) {
            try { p(); fail("invalid placement was accepted") } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun imageRendersBehindGeometryWithCadYAxisUp() {
        val file = File.createTempFile("aicad-underlay-", ".png")
        try {
            val image = BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB)
            for (y in 0..3) for (x in 0..3) image.setRGB(x, y, if (y < 2) Color.RED.rgb else Color.BLUE.rgb)
            ImageIO.write(image, "png", file)
            val raster = RasterUnderlay.load(file, RasterPlacement(10.0, 20.0, 40.0, 40.0, 1f))
            val panel = AwtCadPanel().apply {
                setBounds(0, 0, 100, 100)
                showGuides = false
                setParseResult(DxfParseResult(lines = listOf(DxfLine(10.0, 40.0, 50.0, 40.0))))
                setRasterUnderlay(raster)
                setView(1.0, 0.0, 100.0)
            }
            val rendered = BufferedImage(100, 100, BufferedImage.TYPE_INT_RGB)
            val g = rendered.createGraphics()
            try { panel.paint(g) } finally { g.dispose() }
            assertEquals(Color.RED.rgb, rendered.getRGB(20, 45))
            assertEquals(Color.BLUE.rgb, rendered.getRGB(20, 75))
            val onLine = Color(rendered.getRGB(30, 60))
            assertTrue("CAD line must be visible above image", onLine.red < 80 && onLine.green < 80 && onLine.blue < 80)
            assertEquals(Color.WHITE.rgb, rendered.getRGB(5, 45))
        } finally { file.delete() }
    }

    @Test fun invalidImageIsReported() {
        val file = File.createTempFile("aicad-not-image-", ".txt")
        try {
            file.writeText("not an image")
            try { RasterUnderlay.load(file, RasterPlacement(0.0, 0.0, 1.0, 1.0, 1f)); fail("bad image accepted") }
            catch (_: IllegalStateException) { }
        } finally { file.delete() }
    }
}
