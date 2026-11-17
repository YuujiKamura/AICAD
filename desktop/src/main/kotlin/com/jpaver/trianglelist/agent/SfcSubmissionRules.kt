package com.jpaver.trianglelist.agent

import com.google.gson.JsonParser
import java.io.File
import java.nio.charset.Charset

/** Rules shared by SFC writing and checking. Unlisted layer colours require a project-specific table. */
object SfcSubmissionRules {
    private val jis0208 = Charset.forName("ISO-2022-JP")
    private val cp932 = Charset.forName("MS932")

    private val policy by lazy {
        val path = System.getenv("DENSHIAI_RULES")?.takeIf { it.isNotBlank() }
        val stream = if (path == null) {
            SfcSubmissionRules::class.java.getResourceAsStream("/delivery-rules.json")
                ?: error("DENSHIAI delivery-rules.json is missing from AICAD resources")
        } else {
            require(File(path).isFile) { "DENSHIAI_RULES file not found: $path" }
            File(path).inputStream()
        }
        val root = stream.bufferedReader(Charsets.UTF_8).use { JsonParser.parseReader(it).asJsonObject }
        require(root.get("schemaVersion")?.asInt == 1) { "DENSHIAI delivery-rules.json schemaVersion mismatch: expected 1" }
        requireNotNull(root.getAsJsonObject("xmlCharPolicy")) { "DENSHIAI xmlCharPolicy missing" } to root.get("photoFieldMaxChars").asInt
    }

    private fun invalid(value: String, cad: Boolean): List<Char> = value.filter { c ->
        val p = policy.first
        when {
            c in ' '..'~' -> !p.get("allowAsciiPrintable").asBoolean
            c in '｡'..'ﾟ' -> !p.get("allowHalfWidthKatakana").asBoolean
            c in '０'..'９' || c in 'Ａ'..'Ｚ' || c in 'ａ'..'ｚ' -> !(cad || p.get("allowFullWidthAlphanumeric").asBoolean)
            c == '〜' -> true
            c == '～' -> false // CP932 tilde is accepted by the shared examples.
            !jis0208.newEncoder().canEncode(c) -> !(p.get("allowCp932NecOrIbmExtensions").asBoolean && cp932.newEncoder().canEncode(c))
            else -> false
        }
    }.toList()

    fun xmlValueAllowed(field: String, value: String): Boolean =
        (field != "写真タイトル" || value.length <= policy.second) && invalid(value, false).isEmpty()

    /** CAD製図基準 H16.6 2-3-7(2) permits JIS X 0208 fullwidth letters and digits. */
    fun invalidCharacters(value: String): List<Char> = invalid(value, true)

    /** Confirmed by Kumamoto CAD check 2024.0.01.04 for C-BGD in the supplied drawing. */
    val allowedColours = mapOf("C-BGD" to setOf(8))

    fun allowedColour(layer: String, colour: Int): Boolean =
        allowedColours[layer]?.contains(colour) ?: true
}
