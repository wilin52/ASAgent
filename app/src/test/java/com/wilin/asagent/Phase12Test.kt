package com.wilin.asagent

import org.junit.Assert.*
import org.junit.Test

class Phase12Test {
    @Test fun reportDoesNotReinterpretPercentages() {
        val report = ThreadComparison.report("节能 12.0%，负值表示增加", 1.0, "R@3 95.0%")
        assertTrue(report.contains("12.0%，"))
        assertTrue(report.endsWith("95.0%"))
    }

    @Test fun rotatesConditions() {
        val rows = List(3) { ThreadComparison.order(it) }
        for (i in 0..2) {
            assertEquals(setOf(0,1,2), rows[i].toSet())
            assertEquals(setOf(0,1,2), rows.map { it[i] }.toSet())
        }
    }

    @Test fun protectsKnownConcepts() {
        assertFalse(PlaceEvidence.incompatible("住所", "家", "阳光花园"))
        assertTrue(PlaceEvidence.incompatible("照相器材商城", "照相馆", "影楼"))
    }
}
