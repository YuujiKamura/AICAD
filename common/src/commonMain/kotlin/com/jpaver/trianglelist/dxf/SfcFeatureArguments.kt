package com.jpaver.trianglelist.dxf

/** Quote- and nesting-aware edits for the argument text of an SXF feature. */
object SfcFeatureArguments {
    fun values(raw: String): List<String> = ranges(raw).map { plain(raw.substring(it.first, it.last + 1)) }

    fun replace(raw: String, updates: Map<Int, String>): String {
        var result = raw
        for ((index, value) in updates.toSortedMap(compareByDescending { it })) {
            val range = ranges(result).getOrNull(index) ?: continue
            val before = result.substring(range.first, range.last + 1)
            val trimmed = before.trim()
            val wrapped = when {
                trimmed.startsWith("\\'") && trimmed.endsWith("\\'") -> "\\'$value\\'"
                trimmed.startsWith("'") && trimmed.endsWith("'") -> "'$value'"
                else -> value
            }
            result = result.substring(0, range.first) + wrapped + result.substring(range.last + 1)
        }
        return result
    }

    /** Applies exact SXF hatch pattern record operations: colour, line type, width, X, Y, spacing, angle. */
    fun mapHatchPatterns(raw: String, transform: (colour: Int, lineType: Int, lineWidth: Int, x: Double, y: Double, spacing: Double, angle: Double) -> List<Double>): String {
        val ranges = ranges(raw)
        val range = ranges.getOrNull(2) ?: return raw
        val token = raw.substring(range.first, range.last + 1)
        val open = token.indexOf('('); val close = token.lastIndexOf(')')
        if (open < 0 || close <= open) return raw
        val fields = token.substring(open + 1, close).split(',').map { it.trim() }.toMutableList()
        if (fields.size % 7 != 0) return raw
        var offset = 0
        while (offset < fields.size) {
            val color = fields[offset].toIntOrNull() ?: return raw
            val lineType = fields[offset + 1].toIntOrNull() ?: return raw
            val lineWidth = fields[offset + 2].toIntOrNull() ?: return raw
            val x = fields[offset + 3].toDoubleOrNull() ?: return raw
            val y = fields[offset + 4].toDoubleOrNull() ?: return raw
            val spacing = fields[offset + 5].toDoubleOrNull() ?: return raw
            val angle = fields[offset + 6].toDoubleOrNull() ?: return raw
            val mapped = transform(color, lineType, lineWidth, x, y, spacing, angle)
            if (mapped.size != 7) return raw
            for (i in 0..2) fields[offset + i] = mapped[i].toInt().toString()
            for (i in 3..6) fields[offset + i] = mapped[i].toString()
            offset += 7
        }
        val updatedToken = token.substring(0, open + 1) + fields.joinToString(",") + token.substring(close)
        return raw.substring(0, range.first) + updatedToken + raw.substring(range.last + 1)
    }

    private fun ranges(raw: String): List<IntRange> {
        val out = mutableListOf<IntRange>()
        var start = 0; var depth = 0; var quoted = false; var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '\\' && i + 1 < raw.length && raw[i + 1] == '\'') { quoted = !quoted; i += 2; continue }
            if (c == '\'') quoted = !quoted
            else if (!quoted) when (c) {
                '(' -> depth++
                ')' -> depth--
                ',' -> if (depth == 0) { out += start until i; start = i + 1 }
            }
            i++
        }
        out += start until raw.length
        return out
    }

    private fun plain(token: String): String {
        val value = token.trim()
        return when {
            value.startsWith("\\'") && value.endsWith("\\'") && value.length >= 4 -> value.substring(2, value.length - 2)
            value.startsWith("'") && value.endsWith("'") && value.length >= 2 -> value.substring(1, value.length - 1)
            else -> value
        }
    }
}
