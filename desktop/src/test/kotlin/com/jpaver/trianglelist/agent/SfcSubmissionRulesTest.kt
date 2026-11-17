package com.jpaver.trianglelist.agent

import com.jpaver.trianglelist.dxf.DxfLine
import com.jpaver.trianglelist.dxf.DxfParseResult
import com.jpaver.trianglelist.dxf.DxfText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertContains
import com.google.gson.JsonParser

class SfcSubmissionRulesTest {
    @Test fun sharedDeliveryRuleCases() {
        val stream = requireNotNull(javaClass.getResourceAsStream("/delivery-rule-cases.json"))
        val cases = stream.bufferedReader(Charsets.UTF_8).use { JsonParser.parseReader(it).asJsonObject }
        assertEquals(1, cases.get("schemaVersion").asInt)
        for (item in cases.getAsJsonArray("cases")) {
            val c = item.asJsonObject
            assertEquals(c.get("allowed").asBoolean, SfcSubmissionRules.xmlValueAllowed(c.get("field").asString, c.get("value").asString), c.get("id").asString)
        }
    }

    @Test fun characterClasses() {
        val cases = mapOf(
            "A09" to false, "漢字かなカナ" to false, "ｶﾅ" to true,
            "㈱" to true, "😀" to true,
        )
        cases.forEach { (s, invalid) -> assertEquals(invalid, SfcSubmissionRules.invalidCharacters(s).isNotEmpty(), s) }
    }

    @Test fun conversionStopsWithDrawingAndText() {
        val drawing = DxfParseResult(
            lines = listOf(DxfLine(0.0, 0.0, 100.0, 0.0, 7, "C-BGD")),
            texts = listOf(DxfText(0.0, 0.0, "舗装㈱", 2.5, layer = "C-BGD")),
        )
        val message = assertFailsWith<IllegalArgumentException> {
            DxfToSfc.convert(drawing, "架空", "fictional.sfc")
        }.message.orEmpty()
        assertContains(message, "fictional.sfc")
        assertContains(message, "舗装㈱")
    }

    @Test fun partLayerMemberLayerAndColourMatrix() {
        val layers = listOf("C-BGD", "C-STR", "C-TTL", "C-DOC")
        for (placement in layers) for (member in layers) for (colour in 1..16) {
            val sfc = buildString {
                appendLine("#1 = text_string_feature('1','$colour','1',\\'A\\','0','0','2.5','2.5','0','0','0','1','1')")
                appendLine("#2 = sfig_org_feature(\\'PART\\','3')")
                appendLine("#3 = sfig_locate_feature('2',\\'PART\\','0','0','0','1','1')")
                appendLine("#4 = layer_feature(\\'$member\\','1')")
                appendLine("#5 = layer_feature(\\'$placement\\','1')")
            }
            val errors = DenshiNohinSfcChecker.checkContent(sfc).filter { it.ruleId == "E11-PART-COLOUR" }
            assertEquals(placement == "C-BGD" && colour != 8, errors.isNotEmpty(), "$placement/$member/$colour")
        }
    }
}
