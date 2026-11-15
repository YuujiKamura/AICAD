package com.jpaver.trianglelist.agent

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class JisshiInPlaceStationTest {
    @Test fun defaultRulesDoNotRelabelStationsInPlace() {
        for (rule in listOf(JisshiInPlace.defaultPlan1Rule(), JisshiInPlace.defaultMarking5Rule())) {
            assertFalse(rule.replacements.containsKey("NO.21+10.50"))
            assertFalse(rule.replacements.containsKey("EP（NO.34+11.06）"))
        }
    }

    @Test fun unsafeStationReplacementIsRejected() {
        assertFailsWith<IllegalArgumentException> {
            JisshiInPlace.applySfc("", JisshiInPlace.Rule(replacements = mapOf("NO.21+10.50" to "NO.21+9.50")))
        }
    }
}
