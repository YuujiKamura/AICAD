package com.jpaver.trianglelist.cadview

import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal class DrawingCommands {
    @Volatile var label = ""
        private set

    fun handle(line: String, open: (File) -> Boolean): String {
        if (line == "label" || line.startsWith("label ")) {
            label = line.removePrefix("label").trim()
        } else {
            require(line.startsWith("open "))
            if (!open(File(line.removePrefix("open ").trim()))) return "error: file not found or unreadable"
            label = ""
        }
        return "ok"
    }
}

private val timestamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)

private fun number(value: Double) = value.toBigDecimal().stripTrailingZeros().toPlainString()

internal fun GhosttyScene.infoLine(scale: Double, viewportScales: List<Double>, zone: ZoneId): String =
    buildList {
        if (label.isNotBlank()) add(label)
        add(file?.let { listOfNotNull(it.parentFile?.name?.takeIf(String::isNotBlank), it.name).joinToString("/") }
            ?: "(ファイルなし)")
        if (file != null && modified > 0) add(timestamp.format(Instant.ofEpochMilli(modified).atZone(zone)))
        val index = layouts.indexOf(activeLayoutName)
        add(if (index < 0) activeLayoutName else "$activeLayoutName ${index + 1}/${layouts.size}")
        val w = layout?.width
        val h = layout?.height
        if (w != null && h != null && w > 0 && h > 0 && w.isFinite() && h.isFinite())
            add("${number(w)}×${number(h)} mm")
        val ratios = viewportScales.filter { it > 0 && it.isFinite() && (1 / it).isFinite() }
            .map { "1:" + number((1 / it).toBigDecimal().round(java.math.MathContext(6)).toDouble()) }.distinct()
        if (ratios.isNotEmpty()) add(ratios.joinToString(", "))
        add("scale " + String.format(Locale.ROOT, "%.6g", scale))
    }.joinToString("   |   ")
