package com.wilin.asagent

import org.junit.Assert.*
import org.junit.Test

class Phase12Test {
    @Test fun reportDoesNotReinterpretPercentages() {
        val report = ThreadComparison.report("节能 12.0%，负值表示增加", 1.0, "R@3 95.0%")
        assertTrue(report.contains("12.0%，"))
        assertTrue(report.endsWith("95.0%"))
    }

    @Test fun separatesTimingFromPower() {
        fun window(plugged: Int, batches: Int, current: Int) = PowerWindow(
            List(21) { i -> BatteryPoint(i * 500L, plugged, plugged == 0, 300, 4000,
                -current - i, null, null) }, batches, "")
        fun round(plugged: Int) = mapOf(0 to window(plugged, 0, 100000),
            1 to window(plugged, 10, 200000), 2 to window(plugged, 15, 300000))
        val connected = ThreadComparison.summarize(List(3) { round(1) })
        assertTrue(connected.contains("仅计时"))
        assertFalse(connected.contains("节能率"))
        val valid = ThreadComparison.summarize(listOf(round(0), round(1), round(0)))
        assertTrue(valid.contains("2/3"))
        assertTrue(valid.contains("节能率中位数 %.1f%%".format(25.0)))
    }

    @Test fun rotatesConditions() {
        val rows = List(3) { ThreadComparison.order(it) }
        for (i in 0..2) {
            assertEquals(setOf(0,1,2), rows[i].toSet())
            assertEquals(setOf(0,1,2), rows.map { it[i] }.toSet())
        }
    }

    @Test fun distinguishesLandmarkFromDestination() {
        assertTrue(PlaceEvidence.incompatible("球场隔壁的茶楼", "球场", "西山球场"))
        assertFalse(PlaceEvidence.incompatible("球场隔壁的茶楼", "茶楼", "球场隔壁的茶楼"))
        assertFalse(PlaceEvidence.incompatible("去球场附近", "球场", "西山球场"))
    }

    @Test fun distinctivePhraseRequiresClearLead() {
        val places = mapOf("画画班" to "艺术教室", "舞蹈班" to "艺校")
        fun result(second: Double) = PlaceEvidence.rescue("下班去画画", places, emptyMap(),
            mapOf("画画班" to 0.68, "艺术教室" to 0.54, "舞蹈班" to second, "艺校" to 0.42), 0.725)
        assertTrue(result(0.45).containsKey("画画班"))
        assertTrue(result(0.63).isEmpty())
    }

    @Test fun protectsKnownConcepts() {
        assertFalse(PlaceEvidence.incompatible("住所", "家", "阳光花园"))
        assertTrue(PlaceEvidence.incompatible("照相器材商城", "照相馆", "影楼"))
    }
}
