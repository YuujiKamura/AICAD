package com.jpaver.trianglelist.cadview

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfLayout

/**
 * AWT Graphics2D ベースの DXF ビューワー (Compose SwingPanel ラッパー)
 */
@Composable
fun CADViewAwt(
    parseResult: DxfParseResult?,
    modifier: Modifier = Modifier,
    rasterUnderlay: RasterUnderlay? = null,
    layout: DxfLayout? = null,
    model: DxfParseResult? = null,
    fitRequest: Int = 0
) = androidx.compose.runtime.key(fitRequest) {
    SwingPanel(
        modifier = modifier,
        factory = { AwtCadPanel().apply { setParseResult(parseResult, layout, model.takeIf { layout != null }) } },
        update = { panel ->
            panel.setRasterUnderlay(rasterUnderlay)
            panel.setParseResult(parseResult, layout, model.takeIf { layout != null })
            panel.repaint()
        }
    )
}
