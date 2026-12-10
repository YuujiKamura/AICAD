package com.jpaver.trianglelist.cadview

import com.jpaver.trianglelist.agent.AgentEdit
import com.jpaver.trianglelist.dxf.DxfLayout
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.entitiesIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.io.File
import javax.swing.SwingUtilities
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sin

internal data class GhosttyOptions(val pipe: String, val tab: String) {
    companion object {
        fun from(args: Array<String>): GhosttyOptions? {
            fun argument(flag: String): String? {
                val index = args.indexOf(flag)
                if (index < 0) return null
                return requireNotNull(args.getOrNull(index + 1)?.takeUnless { it.startsWith("--") }) {
                    "$flag requires a value"
                }
            }
            val pipe = argument("--ghostty-pipe")
            val tab = argument("--ghostty-tab")
            require(pipe != null || tab == null) { "--ghostty-tab requires --ghostty-pipe" }
            if (pipe == null) return null
            require(pipe.startsWith("""\\.\pipe\""", ignoreCase = true) && pipe.length > 9) {
                "--ghostty-pipe requires a local Windows named pipe"
            }
            require(tab == null || (tab.isNotBlank() && tab.none { it in "|\r\n" })) {
                "Invalid Ghostty tab selector"
            }
            return GhosttyOptions(pipe, tab ?: "0")
        }
    }
}

internal object GhosttyNative {
    fun load() {
        val dll = File(System.getProperty("aicad.ghostty.dll", "desktop/build/native/aicad-ghostty-surface.dll"))
        check(dll.isFile) { "Build the Ghostty bridge with :desktop:buildGhosttySurface ($dll)" }
        System.load(dll.absolutePath)
    }

    external fun create(pipe: String, tab: String): Long
    external fun drain(handle: Long): String
    external fun publish(handle: Long, width: Int, height: Int, premultipliedArgb: IntArray): Boolean
    external fun destroy(handle: Long)
}

internal data class CadPanelView(val scale: Double, val x: Double, val y: Double)

internal data class GhosttyScene(
    val drawing: DxfParseResult?,
    val layout: DxfLayout?,
    val file: File?,
    val requestedScale: Float?,
    val requestedX: Float?,
    val requestedY: Float?,
    val fitRequest: Int,
    val selection: Set<Int>,
    val raster: RasterUnderlay?,
    val showLabelBoxes: Boolean
)

/** Java's premultiplied ARGB ints have BGRA byte order on Windows x64. */
internal class GhosttyCanvas {
    private val panel = AwtCadPanel().apply { showGuides = false }
    private var scene: GhosttyScene? = null
    private var model: DxfParseResult? = null
    private var entities: DxfParseResult? = null
    private var fileModelMarker: Pair<Double, Double>? = null
    private var width = 1200
    private var height = 900
    private var dpi = 1.0
    private var image: BufferedImage? = null
    private var press: Pair<Double, Double>? = null
    private var last: Pair<Double, Double>? = null
    private var primary = false
    private var dragged = false
    private var manuallyPositioned = false

    suspend fun run(
        options: GhosttyOptions,
        getScene: () -> GhosttyScene,
        onView: (CadPanelView) -> Unit,
        onPick: (Int?) -> Unit
    ) {
        var handle = 0L
        try {
            withContext(Dispatchers.IO) {
                GhosttyNative.load()
                handle = GhosttyNative.create(options.pipe, options.tab)
            }
            var dirty = true
            var attached = false
            while (true) {
                dirty = update(getScene()) || dirty
                for (line in GhosttyNative.drain(handle).lineSequence().filter { it.isNotEmpty() }) {
                    dirty = handleEvent(line, onPick) || dirty
                }
                if (dirty) {
                    val pixels = paint(getScene())
                    onView(panel.view)
                    dirty = !withContext(Dispatchers.IO) {
                        GhosttyNative.publish(handle, pixels.width, pixels.height,
                            (pixels.raster.dataBuffer as DataBufferInt).data)
                    }
                    if (!dirty && !attached) {
                        attached = true
                        println("Ghostty surface attached to " + options.pipe + ", tab " + options.tab)
                    }
                }
                delay(16)
            }
        } finally {
            if (handle != 0L) withContext(NonCancellable + Dispatchers.IO) { GhosttyNative.destroy(handle) }
        }
    }

    // The CP thread asks for a copy while the EDT owns the reusable drawing buffer.
    fun capture(): BufferedImage? {
        var copy: BufferedImage? = null
        SwingUtilities.invokeAndWait {
            image?.let { frame -> copy = BufferedImage(frame.colorModel, frame.copyData(null), true, null) }
        }
        return copy
    }

    private fun update(next: GhosttyScene): Boolean {
        val previous = scene
        if (previous == next) return false
        val changedSpace = previous?.layout != next.layout || previous?.file != next.file
        if (previous?.drawing !== next.drawing || changedSpace) {
            model = next.drawing?.entitiesIn()
            entities = next.layout?.let { next.drawing?.entitiesIn(it) } ?: model
            panel.setParseResult(entities, next.layout, model.takeIf { next.layout != null })
        }
        if (changedSpace || previous?.fitRequest != next.fitRequest) {
            panel.resetView()
            manuallyPositioned = false
            press = null
        }
        if (changedSpace || next.selection.isNotEmpty()) {
            fileModelMarker = null
            panel.paperMarker = null
        }
        if (previous?.requestedScale != next.requestedScale || previous?.requestedX != next.requestedX ||
            previous?.requestedY != next.requestedY || changedSpace) {
            val scale = next.requestedScale
            val x = next.requestedX
            val y = next.requestedY
            if (scale != null && scale.isFinite() && scale > 0 && x != null && x.isFinite() && y != null && y.isFinite()) {
                panel.setView(scale.toDouble(), x.toDouble(), y.toDouble())
                manuallyPositioned = true
            }
        }
        panel.setRasterUnderlay(next.raster.takeIf { next.layout == null })
        panel.showLabelBoxes = next.showLabelBoxes
        scene = next
        return true
    }

    private fun paint(state: GhosttyScene): BufferedImage {
        update(state)
        panel.modelMarkers = state.selection.mapNotNull(AgentEdit::anchorOf) + listOfNotNull(fileModelMarker)
        panel.setBounds(0, 0, width, height)
        val frame = image?.takeIf { it.width == width && it.height == height }
            ?: BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB_PRE)
        val graphics = frame.createGraphics()
        try { panel.paint(graphics) } finally { graphics.dispose() }
        image = frame
        return frame
    }

    private fun handleEvent(line: String, onPick: (Int?) -> Unit): Boolean {
        val args = line.split('|')
        if (args.first() == "RESIZE" && args.size == 4) {
            val w = args[1].toIntOrNull()?.takeIf { it > 0 }?.coerceAtMost(4096) ?: return false
            val h = args[2].toIntOrNull()?.takeIf { it > 0 }?.coerceAtMost(4096) ?: return false
            dpi = args[3].toDoubleOrNull()?.takeIf { it in 0.25..8.0 } ?: dpi
            if (width == w && height == h) return false
            if (manuallyPositioned) panel.panBy((w - width) / 2.0, (h - height) / 2.0)
            else panel.resetView()
            width = w
            height = h
            press = null
            return true
        }

        if (args.first() != "PTR" || args.size != 6) return false
        val x = args[2].toDoubleOrNull()?.takeIf { it.isFinite() }?.times(width) ?: return false
        val y = args[3].toDoubleOrNull()?.takeIf { it.isFinite() }?.times(height) ?: return false
        val buttons = args[5].toIntOrNull() ?: return false
        when (args[1]) {
            "wheel" -> {
                val delta = args[4].toIntOrNull()?.coerceIn(-2400, 2400) ?: return false
                if (delta == 0) return false
                panel.zoomAt(x, y, 1.2.pow(delta / 120.0))
                manuallyPositioned = true
                return true
            }
            "press" -> {
                press = x to y
                last = press
                primary = buttons and 1 != 0
                dragged = false
            }
            "move" -> {
                val origin = press ?: return false
                if (buttons and 7 == 0) {
                    press = null
                    return false
                }
                if (!dragged && hypot(x - origin.first, y - origin.second) < 3 * dpi) return false
                val (lastX, lastY) = last ?: origin
                panel.panBy(x - lastX, y - lastY)
                last = x to y
                dragged = true
                manuallyPositioned = true
                return true
            }
            "release" -> {
                val clicked = press != null && primary && !dragged
                press = null
                if (clicked) pick(x, y, onPick)
                return clicked
            }
            "cancel" -> press = null
        }
        return false
    }

    private fun pick(x: Double, y: Double, onPick: (Int?) -> Unit) {
        val view = panel.view
        val paperX = (x - view.x) / view.scale
        val screenY = (y - view.y) / view.scale
        val tolerance = 6 * dpi / view.scale
        panel.paperMarker = null
        fileModelMarker = null
        var modelX = paperX
        var modelY = -screenY
        var modelTolerance = tolerance

        if (scene?.layout != null) {
            val viewport = entities?.viewports?.lastOrNull {
                it.displaysModel && abs(paperX - it.centerX) <= it.width / 2 &&
                    abs(screenY + it.centerY) <= it.height / 2
            }
            panel.paperMarker = entities?.hitAnchor(paperX, -screenY, tolerance)
            if (panel.paperMarker != null || viewport == null) {
                onPick(null)
                return
            }
            val dx = (paperX - viewport.screenX) / viewport.scale
            val dy = (screenY - viewport.screenY) / viewport.scale
            val angle = Math.toRadians(viewport.viewTwist)
            modelX = dx * cos(angle) - dy * sin(angle)
            modelY = -(dx * sin(angle) + dy * cos(angle))
            modelTolerance /= viewport.scale
        }

        val agent = AgentEdit.hitTest(modelX, modelY, modelTolerance)
        if (agent == null) fileModelMarker = model?.hitAnchor(modelX, modelY, modelTolerance)
        onPick(agent)
    }

    private fun DxfParseResult.hitAnchor(x: Double, y: Double, tolerance: Double): Pair<Double, Double>? {
        var distance = tolerance
        var anchor: Pair<Double, Double>? = null
        fun consider(entity: Any, anchorX: Double, anchorY: Double) {
            val candidate = AgentEdit.distanceTo(entity, x, y)
            if (candidate <= distance) {
                distance = candidate
                anchor = anchorX to anchorY
            }
        }
        for (line in lines) consider(line, (line.x1 + line.x2) / 2, (line.y1 + line.y2) / 2)
        for (circle in circles) consider(circle, circle.centerX, circle.centerY)
        for (polyline in lwPolylines) {
            if (polyline.vertices.isNotEmpty()) consider(polyline,
                polyline.vertices.map { it.first }.average(), polyline.vertices.map { it.second }.average())
        }
        for (text in texts) consider(text, text.x, text.y)
        return anchor
    }
}
