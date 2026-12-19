package com.jpaver.trianglelist.cadview

import java.io.File

internal object SurfaceRegistry {
    fun resolveCpPort(
        args: Array<String>,
        envPort: String? = System.getenv("AICAD_CP_PORT"),
        isGhosttyMode: Boolean
    ): Int {
        val argVal = args.firstOrNull { it.startsWith("--cp-port=") }?.substringAfter("=")
            ?: run {
                val idx = args.indexOf("--cp-port")
                if (idx >= 0) args.getOrNull(idx + 1)?.takeUnless { it.startsWith("--") } else null
            }
        parsePortSpec(argVal)?.let { return it }
        parsePortSpec(envPort)?.let { return it }
        return if (isGhosttyMode) 0 else 9876
    }

    private fun parsePortSpec(raw: String?): Int? {
        val s = raw?.trim()?.lowercase() ?: return null
        if (s == "auto" || s == "0") return 0
        return s.toIntOrNull()?.takeIf { it in 1..65535 }
    }

    fun sanitizeTabKey(tab: String): String {
        val stripped = tab.trim().removePrefix("id=")
        return stripped.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "default" }
    }

    fun extractSessionKey(pipe: String?): String? {
        val raw = pipe?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val leaf = raw.substringAfterLast('\\').substringAfterLast('/')
        val match = Regex("""(ghostty-\d+)""").find(leaf)
        val key = match?.groupValues?.get(1) ?: leaf
        return key.replace(Regex("[^A-Za-z0-9_-]"), "_").takeIf { it.isNotEmpty() }
    }

    fun surfaceFileName(tab: String, pipe: String?): String {
        val tabKey = sanitizeTabKey(tab)
        val sessionKey = extractSessionKey(pipe)
        return if (sessionKey != null) "${sessionKey}__${tabKey}.json" else "${tabKey}.json"
    }

    fun surfacesDir(homeDir: File = File(System.getProperty("user.home"))): File =
        File(File(homeDir, ".aicad"), "surfaces")

    fun registerSurface(
        tab: String,
        port: Int,
        pipe: String?,
        pid: Long = ProcessHandle.current().pid(),
        homeDir: File = File(System.getProperty("user.home"))
    ): File {
        val dir = surfacesDir(homeDir)
        dir.mkdirs()
        val file = File(dir, surfaceFileName(tab, pipe))
        val sessionKey = extractSessionKey(pipe)
        val escapedPipe = (pipe ?: "").replace("\\", "\\\\").replace("\"", "\\\"")
        val escapedTab = tab.replace("\\", "\\\\").replace("\"", "\\\"")
        val sessionField = if (sessionKey != null) ""","session":"$sessionKey"""" else ""
        val json = """{"tab":"$escapedTab","pid":$pid,"port":$port,"pipe":"$escapedPipe"$sessionField}"""
        file.writeText(json, Charsets.UTF_8)
        return file
    }

    fun unregisterSurface(file: File?, expectedPid: Long = ProcessHandle.current().pid()) {
        if (file == null || !file.isFile) return
        try {
            val content = file.readText(Charsets.UTF_8)
            if (content.contains(""""pid":$expectedPid""")) {
                file.delete()
            }
        } catch (e: Exception) {
            // 終了時の後片付け。消せなくても続けるが、残った登録が次の接続を迷わせるので記録は残す
            System.err.println("surface unregister failed: ${file.path}: ${e.message}")
        }
    }
}
