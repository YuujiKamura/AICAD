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
    fun `register and unregister surface by session, tab and pid`() {
        val tempHome = Files.createTempDirectory("aicad-surf-test").toFile()
        try {
            val file1 = SurfaceRegistry.registerSurface(
                tab = "id=t_001",
                port = 54321,
                pipe = """\\.\pipe\ghostty-winui3-ghostty-1000-1000""",
                pid = 99999L,
                homeDir = tempHome
            )
            val file2 = SurfaceRegistry.registerSurface(
                tab = "id=t_001",
                port = 54322,
                pipe = """\\.\pipe\ghostty-winui3-ghostty-2000-2000""",
                pid = 88888L,
                homeDir = tempHome
            )
            assertTrue(file1.isFile)
            assertTrue(file2.isFile)
            assertEquals("ghostty-1000__t_001.json", file1.name)
            assertEquals("ghostty-2000__t_001.json", file2.name)
            val text = file1.readText()
            assertTrue(text.contains(""""port":54321"""))
            assertTrue(text.contains(""""pid":99999"""))
            assertTrue(text.contains(""""session":"ghostty-1000""""))

            // Different PID must not delete another process's registration
            SurfaceRegistry.unregisterSurface(file1, expectedPid = 11111L)
            assertTrue(file1.isFile)

            // Matching PID deletes it without touching other window's t_001
            SurfaceRegistry.unregisterSurface(file1, expectedPid = 99999L)
            assertFalse(file1.isFile)
            assertTrue(file2.isFile)
        } finally {
            tempHome.deleteRecursively()
        }
    }
}
