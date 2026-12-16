package com.jpaver.trianglelist.cadview

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SurfaceRegistryTest {
    @Test
    fun `resolveCpPort uses 0 in ghostty mode when unspecified`() {
        assertEquals(0, SurfaceRegistry.resolveCpPort(emptyArray(), envPort = null, isGhosttyMode = true))
        assertEquals(9876, SurfaceRegistry.resolveCpPort(emptyArray(), envPort = null, isGhosttyMode = false))
    }

    @Test
    fun `resolveCpPort honors cli arg and env override`() {
        assertEquals(19876, SurfaceRegistry.resolveCpPort(arrayOf("--cp-port=19876"), envPort = "9999", isGhosttyMode = true))
        assertEquals(19877, SurfaceRegistry.resolveCpPort(arrayOf("--cp-port", "19877"), envPort = null, isGhosttyMode = false))
        assertEquals(0, SurfaceRegistry.resolveCpPort(arrayOf("--cp-port", "auto"), envPort = "9999", isGhosttyMode = false))
        assertEquals(12345, SurfaceRegistry.resolveCpPort(emptyArray(), envPort = "12345", isGhosttyMode = true))
    }

    @Test
    fun `register and unregister surface by tab and pid`() {
        val tempHome = Files.createTempDirectory("aicad-surf-test").toFile()
        try {
            val file = SurfaceRegistry.registerSurface(
                tab = "id=t_002",
                port = 54321,
                pipe = """\\.\pipe\ghostty-test""",
                pid = 99999L,
                homeDir = tempHome
            )
            assertTrue(file.isFile)
            assertEquals("t_002.json", file.name)
            val text = file.readText()
            assertTrue(text.contains(""""port":54321"""))
            assertTrue(text.contains(""""pid":99999"""))

            // Different PID must not delete another process's registration
            SurfaceRegistry.unregisterSurface(file, expectedPid = 11111L)
            assertTrue(file.isFile)

            // Matching PID deletes it
            SurfaceRegistry.unregisterSurface(file, expectedPid = 99999L)
            assertFalse(file.isFile)
        } finally {
            tempHome.deleteRecursively()
        }
    }
}
