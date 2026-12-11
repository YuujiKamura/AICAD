package com.jpaver.trianglelist.cadview

import com.jpaver.trianglelist.dxf.DxfParser
import com.jpaver.trianglelist.dxf.paperLayouts
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals

class GhosttyLayoutTabTapTest {
    private val dxf = checkNotNull(javaClass.getResource("/viewport-polygon-clip.dxf"))
        .readText().replace("\r\n", "\n")

    /** Ghostty sends PTR cancel between press and release on a tap (seen 2026-12-11); the tab must still switch. */
    @Test
    fun tapOnLayoutTabSelectsItEvenWhenGhosttySendsCancelInBetween() {
        val drawing = DxfParser().parse(dxf)
        val layout = drawing.paperLayouts.single()
        val canvas = GhosttyCanvas()
        val scene = GhosttyScene(drawing, null, null, 7f, 250f, 800f, 0, emptySet(), null, false,
            listOf("Model", layout.name), "Model")
        SwingUtilities.invokeAndWait { canvas.renderFrame(scene) }
        // The bar sits at the bottom-left; the second tab starts after "Model". Find it by scanning.
        val selected = mutableListOf<String>()
        val y = (900 - 12 - 15) / 900.0
        for (px in 20..400 step 4) {
            val x = px / 1200.0
            canvas.handleEvent("PTR|press|$x|$y|0|1", {}, { selected += it })
            canvas.handleEvent("PTR|cancel|0|0|0|0", {}, { selected += it })
            canvas.handleEvent("PTR|release|$x|$y|0|0", {}, { selected += it })
            if (layout.name in selected) break
        }
        assertEquals(layout.name, selected.last())
    }
}
