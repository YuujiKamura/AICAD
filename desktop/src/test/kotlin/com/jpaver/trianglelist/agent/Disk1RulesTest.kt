package com.jpaver.trianglelist.agent

import com.google.gson.Gson
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 共通の検査例ファイル (delivery-rule-cases.json) を読み込み、
 * Disk1Rules の文字・桁数判定が全ケースで期待どおりであることを確かめる。
 */
class Disk1RulesTest {

    private data class RuleCasesFile(
        val schemaVersion: Int,
        val cases: List<RuleCase>
    )

    private data class RuleCase(
        val id: String,
        val field: String,
        val value: String,
        val allowed: Boolean
    )

    @Test
    fun `共通検査例ファイルの全ケースがDisk1Rulesの判定と一致する`() {
        val stream = Disk1RulesTest::class.java.getResourceAsStream("/disk1/delivery-rule-cases.json")
        assertNotNull(stream, "delivery-rule-cases.json が見つかりません")
        val file = stream.reader(Charsets.UTF_8).use { Gson().fromJson(it, RuleCasesFile::class.java) }
        assertTrue(file.cases.isNotEmpty(), "検査例が空です")

        val maxChars = Disk1Rules.config.photoFieldMaxChars
        for (c in file.cases) {
            val issues = Disk1Rules.checkXmlText("${c.id} [${c.field}]", c.value, maxChars)
            val actualAllowed = issues.isEmpty()
            assertEquals(
                c.allowed,
                actualAllowed,
                "case=${c.id} field=${c.field} value=\"${c.value}\" expected=${c.allowed} actual=$actualAllowed issues=$issues"
            )
        }
    }
}
