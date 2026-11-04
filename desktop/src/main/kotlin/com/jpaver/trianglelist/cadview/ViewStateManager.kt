package com.jpaver.trianglelist.cadview

import androidx.compose.ui.geometry.Offset
import java.io.File
import java.util.Properties

data class ViewState(
    val scale: Float,
    val offsetX: Float,
    val offsetY: Float
)

data class WindowBounds(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int
)

class ViewStateManager(
    storeFileOverride: File? = null
) {
    private val storeFile: File
    private val properties = Properties()

    init {
        if (storeFileOverride != null) {
            storeFileOverride.parentFile?.mkdirs()
            storeFile = storeFileOverride
        } else {
            // ユーザーホームの .cadviewer ディレクトリに保存
            val homeDir = System.getProperty("user.home")
            val configDir = File(homeDir, ".cadviewer")
            if (!configDir.exists()) {
                configDir.mkdirs()
            }
            storeFile = File(configDir, "view_states.properties")
        }
        loadProperties()
    }

    @Synchronized
    private fun loadProperties() {
        try {
            if (storeFile.exists()) {
                storeFile.inputStream().use { properties.load(it) }
            }
        } catch (e: Exception) {
            println("Failed to load view state store: ${e.message}")
        }
    }

    @Synchronized
    private fun saveProperties() {
        try {
            storeFile.outputStream().use {
                properties.store(it, "CAD Viewer State")
            }
        } catch (e: Exception) {
            println("Failed to save view state store: ${e.message}")
        }
    }

    @Synchronized
    fun saveWindowBounds(x: Int, y: Int, width: Int, height: Int) {
        if (width < 200 || height < 200) return
        loadProperties()
        properties.setProperty("windowBounds", "$x,$y,$width,$height")
        saveProperties()
    }

    @Synchronized
    fun loadWindowBounds(): WindowBounds? {
        loadProperties()
        val value = properties.getProperty("windowBounds") ?: return null
        return try {
            val parts = value.split(",")
            if (parts.size == 4) {
                val x = parts[0].trim().toInt()
                val y = parts[1].trim().toInt()
                val width = parts[2].trim().toInt()
                val height = parts[3].trim().toInt()
                if (width >= 200 && height >= 200) WindowBounds(x, y, width, height) else null
            } else {
                null
            }
        } catch (e: Exception) {
            println("Failed to parse window bounds: ${e.message}")
            null
        }
    }

    @Synchronized
    fun saveViewState(filePath: String, scale: Float, offset: Offset) {
        loadProperties()
        val normalizedPath = File(filePath).absolutePath
        // Base64エンコードでパスをキーに（特殊文字対策）
        val key = java.util.Base64.getEncoder().encodeToString(normalizedPath.toByteArray())
        val value = "${scale},${offset.x},${offset.y}"
        properties.setProperty(key, value)
        properties.setProperty("lastViewState", value)
        saveProperties()
        println("View state saved for: $normalizedPath (scale=$scale, offset=$offset)")
    }

    @Synchronized
    fun loadViewState(filePath: String): Pair<Float, Offset>? {
        loadProperties()
        val normalizedPath = File(filePath).absolutePath
        val key = java.util.Base64.getEncoder().encodeToString(normalizedPath.toByteArray())
        val value = properties.getProperty(key) ?: return null.also {
            println("No saved view state for: $normalizedPath")
        }

        return try {
            val parts = value.split(",")
            if (parts.size == 3) {
                val scale = parts[0].toFloat()
                val offsetX = parts[1].toFloat()
                val offsetY = parts[2].toFloat()
                println("View state loaded for: $normalizedPath (scale=$scale, offset=($offsetX, $offsetY))")
                Pair(scale, Offset(offsetX, offsetY))
            } else {
                null
            }
        } catch (e: Exception) {
            println("Failed to parse view state: ${e.message}")
            null
        }
    }

    @Synchronized
    fun hasViewState(filePath: String): Boolean {
        loadProperties()
        val normalizedPath = File(filePath).absolutePath
        val key = java.util.Base64.getEncoder().encodeToString(normalizedPath.toByteArray())
        return properties.containsKey(key)
    }

    /**
     * 最後に開いたファイルパスを保存
     */
    @Synchronized
    fun saveLastOpenedFile(filePath: String) {
        loadProperties()
        properties.setProperty("lastOpenedFile", filePath)
        saveProperties()
        println("Last opened file saved: $filePath")
    }

    /**
     * 最後に開いたファイルパスを取得
     */
    @Synchronized
    fun getLastOpenedFile(): String? {
        loadProperties()
        return properties.getProperty("lastOpenedFile")?.also {
            println("Last opened file: $it")
        }
    }
}
