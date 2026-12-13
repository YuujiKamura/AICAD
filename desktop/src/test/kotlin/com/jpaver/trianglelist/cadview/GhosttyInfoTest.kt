package com.jpaver.trianglelist.cadview

import com.jpaver.trianglelist.dxf.DxfLayout
import java.io.File
import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test

class GhosttyInfoTest {
    private val base = GhosttyScene(null, null, null, null, null, null, 0, emptySet(), null, false)
    private val paper = DxfLayout("Layout3", null, 3, 420.0, 297.0)

    @Test fun combinations() {
        for (file in listOf(null, File("private/simple-out/case2-simple.dxf")))
            for (layout in listOf(null, paper))
                for (tag in listOf("", "case2 SIMPLE 0a2191c3")) {
                    val state = base.copy(file = file, layout = layout, label = tag,
                        layouts = listOf("Model", "Layout2", "Layout3"), activeLayoutName = layout?.name ?: "Model",
                        modified = 1000L)
                    val text = state.infoLine(0.015, if (layout == null) emptyList() else listOf(0.01), ZoneOffset.UTC)
                    assertFalse(text.contains("private"))
                    assertEquals(file != null, text.contains("simple-out/case2-simple.dxf"))
                    assertEquals(file != null, text.contains("1970-01-01 00:00:01"))
                    assertEquals(tag.isNotEmpty(), text.contains("case2 SIMPLE 0a2191c3"))
                    assertTrue(text.contains(if (layout == null) "Model 1/3" else "Layout3 3/3"))
                    assertEquals(layout != null, text.contains("420×297 mm"))
                    assertEquals(layout != null, text.contains("1:100"))
                    assertTrue(text.contains("scale 0.015"))
                }
    }

    @Test fun reservedStrip() {
        val canvas = GhosttyCanvas()
        for ((w,h,dpi) in listOf(Triple(2092,1956,1.5), Triple(1200,900,1.0))) {
            canvas.handleEvent("RESIZE|$w|$h|$dpi", {}, {})
            val frame = canvas.paint(base.copy(layout = paper, layouts = listOf("Model","Layout3"), activeLayoutName = paper.name))
            val top = h - canvas.infoHeight
            assertTrue(canvas.drawingHeight <= top)
            assertTrue(canvas.layoutTabRects.last().second.maxY < top)
            assertTrue((top until h).any { y -> (0 until w).any { frame.getRGB(it,y) != frame.getRGB(0,h-1) } })
        }
    }

    @Test fun labelUntilSuccessfulOpen() {
        val commands = DrawingCommands()
        commands.handle("label case2 SIMPLE 0a2191c3") { fail(); false }
        assertEquals("case2 SIMPLE 0a2191c3", commands.label)
        commands.handle("open missing") { false }
        assertTrue(commands.label.isNotEmpty())
        commands.handle("open same file.dxf") { it.path == "same file.dxf" }
        assertEquals("", commands.label)
    }

    @Test fun profileRowsAndToggle() {
        val dir = java.nio.file.Files.createTempDirectory("profile").toFile()
        val file = File(dir, "case.dxf")
        val json = File(dir, "case.dxf.profile.json")
        try {
            assertTrue(readProfile(file).isEmpty())
            json.writeText("""{"z":12,"段階":[{"time":1.5,"name":"A"}],"ok":true,"other":null}""")
            assertEquals(listOf("z" to "12", "段階[0].time" to "1.5", "段階[0].name" to "A",
                "ok" to "true", "other" to "null"), readProfile(file))
            val canvas = GhosttyCanvas()
            val state = base.copy(file = file)
            val frame = canvas.paint(state)
            val before = frame.getRGB(0,0,1200,900,null,0,1200)
            fun toggle() {
                assertTrue(canvas.handleEvent("KEY|down|113", {}, {}))
                canvas.paint(state)
            }
            toggle()
            assertFalse(before.contentEquals(frame.getRGB(0,0,1200,900,null,0,1200)))
            toggle()
            assertArrayEquals(before, frame.getRGB(0,0,1200,900,null,0,1200))
            json.writeText((1..200).joinToString(prefix = "[", postfix = "]"))
            toggle()
            val page = frame.getRGB(0,0,1200,900,null,0,1200)
            assertTrue(canvas.handleEvent("KEY|down|34", {}, {}))
            canvas.paint(state)
            assertFalse(page.contentEquals(frame.getRGB(0,0,1200,900,null,0,1200)))
            json.writeText("{")
            assertTrue(readProfile(file).isEmpty())
        } finally {
            json.delete()
            dir.delete()
        }
    }
}
