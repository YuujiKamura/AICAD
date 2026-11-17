package com.jpaver.trianglelist.agent

import java.nio.charset.Charset

/** Rules shared by SFC writing and checking. Unlisted layer colours require a project-specific table. */
object SfcSubmissionRules {
    private val jis0208 = Charset.forName("ISO-2022-JP")

    fun invalidCharacters(value: String): List<Char> = value.filter { c ->
        c !in ' '..'~' && (c in '｡'..'ﾟ' || !jis0208.newEncoder().canEncode(c))
    }.toList()

    /** Confirmed by Kumamoto CAD check 2024.0.01.04 for C-BGD in the supplied drawing. */
    val allowedColours = mapOf("C-BGD" to setOf(8))

    fun allowedColour(layer: String, colour: Int): Boolean =
        allowedColours[layer]?.contains(colour) ?: true
}
