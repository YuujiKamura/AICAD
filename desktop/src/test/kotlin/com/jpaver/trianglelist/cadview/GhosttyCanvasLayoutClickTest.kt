package com.jpaver.trianglelist.cadview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Drives GhosttyCanvas.handleEvent with the same pipe messages Ghostty sends.
 * Ghostty sends PointerCaptureLost as PTR|cancel and releases capture before it queues
 * PTR|release, so a click can arrive as press, cancel, release.
 */
class GhosttyCanvasLayoutClickTest {
    private val width = 2092
    private val height = 1956

    private fun layouts(count: Int) = listOf("Model") + (1 until count).map { "Layout$it" }

    private fun scene(layouts: List<String>, active: String) = GhosttyScene(null, null, null, null, null, null, 0,
        emptySet(), null, false, layouts, active)

    private class Recorder {
        val selected = mutableListOf<String>()
        var picks = 0
    }

    private fun canvas(layouts: List<String>, active: String): GhosttyCanvas {
        val canvas = GhosttyCanvas()
        canvas.handleEvent("RESIZE|$width|$height|1.5", {}, {})
        canvas.paint(scene(layouts, active))
        return canvas
    }

    private fun GhosttyCanvas.send(line: String, recorder: Recorder) =
        handleEvent(line, { recorder.picks++ }, { recorder.selected += it })

    private fun ptr(kind: String, x: Double, y: Double, buttons: Int) =
        "PTR|$kind|%.5f|%.5f|0|$buttons".format(java.util.Locale.ROOT, x / width, y / height)

    private enum class Sequence(val cancelBeforeRelease: Boolean) { PLAIN(false), CANCEL_THEN_RELEASE(true) }

    private sealed interface Spot {
        data class Tab(val name: String) : Spot
        object Canvas : Spot
    }

    private fun GhosttyCanvas.point(spot: Spot): Pair<Double, Double> = when (spot) {
        is Spot.Tab -> layoutTabRects.first { it.first == spot.name }.second.let { it.centerX to it.centerY }
        Spot.Canvas -> width / 2.0 to height / 3.0
    }

    @Test fun clickCartesian() {
        val all = layouts(12)
        val spots = all.map { Spot.Tab(it) } + Spot.Canvas
        var cases = 0
        for (sequence in Sequence.values()) for (pressAt in spots) for (releaseAt in spots) {
            val canvas = canvas(all, "Layout7")
            val recorder = Recorder()
            val (px, py) = canvas.point(pressAt)
            val (rx, ry) = canvas.point(releaseAt)
            canvas.send(ptr("press", px, py, 1), recorder)
            if (sequence.cancelBeforeRelease) canvas.send("PTR|cancel|0.00000|0.00000|0|0", recorder)
            canvas.send(ptr("release", rx, ry, 0), recorder)
            val label = "$sequence press=$pressAt release=$releaseAt"
            val expectedSelection = if (pressAt is Spot.Tab && pressAt == releaseAt) listOf(pressAt.name) else emptyList()
            assertEquals(label, expectedSelection, recorder.selected)
            // A canvas press released on the canvas is a click (pick); releasing over a tab is not a tab click.
            val expectedPicks = if (pressAt == Spot.Canvas) 1 else 0
            assertEquals(label, expectedPicks, recorder.picks)
            cases++
        }
        assertEquals(2 * 13 * 13, cases)
    }

    @Test fun cancelWithoutReleaseDoesNotLeakIntoNextClick() {
        val all = layouts(12)
        for (first in all) for (second in all) {
            val canvas = canvas(all, "Model")
            val recorder = Recorder()
            val (fx, fy) = canvas.point(Spot.Tab(first))
            val (sx, sy) = canvas.point(Spot.Tab(second))
            canvas.send(ptr("press", fx, fy, 1), recorder)
            canvas.send("PTR|cancel|0.00000|0.00000|0|0", recorder)
            canvas.send(ptr("press", sx, sy, 1), recorder)
            canvas.send(ptr("release", sx, sy, 0), recorder)
            assertEquals("first=$first second=$second", listOf(second), recorder.selected)
        }
    }

    @Test fun rightButtonOnTabDoesNotSelect() {
        val all = layouts(12)
        for (sequence in Sequence.values()) for (name in all) {
            val canvas = canvas(all, "Model")
            val recorder = Recorder()
            val (x, y) = canvas.point(Spot.Tab(name))
            canvas.send(ptr("press", x, y, 2), recorder)
            if (sequence.cancelBeforeRelease) canvas.send("PTR|cancel|0.00000|0.00000|0|0", recorder)
            canvas.send(ptr("release", x, y, 0), recorder)
            assertEquals("$sequence $name", emptyList<String>(), recorder.selected)
        }
    }

    @Test fun keyCartesian() {
        val next = setOf(34, 39, 40) // PageDown, Right, Down
        val previous = setOf(33, 37, 38) // PageUp, Left, Up
        var cases = 0
        for (count in listOf(1, 2, 12)) {
            val all = layouts(count)
            for (vk in next + previous + setOf(36, 65)) for (active in all) for (action in listOf("down", "up")) {
                val canvas = canvas(all, active)
                val recorder = Recorder()
                val handled = canvas.send("KEY|$action|$vk|0", recorder)
                val index = all.indexOf(active)
                val expected = when {
                    action != "down" || count <= 1 -> null
                    vk in next -> all[(index + 1) % count]
                    vk in previous -> all[(index - 1 + count) % count]
                    else -> null
                }
                val label = "count=$count vk=$vk active=$active $action"
                assertEquals(label, listOfNotNull(expected), recorder.selected)
                assertEquals(label, expected != null, handled)
                cases++
            }
        }
        assertEquals((1 + 2 + 12) * 8 * 2, cases)
    }

    @Test fun layoutBarHitAreaMatchesLiveGeometry() {
        // Live AICAD (2026-12-13): 2092x1956 px at dpi 1.5, 12 layouts. The bar sits inside the frame.
        val canvas = canvas(layouts(12), "Layout7")
        assertEquals(12, canvas.layoutTabRects.size)
        for ((_, r) in canvas.layoutTabRects) {
            assertTrue(r.toString(), r.minX >= 0 && r.maxX <= width && r.minY >= 0 && r.maxY <= height)
        }
    }
}
