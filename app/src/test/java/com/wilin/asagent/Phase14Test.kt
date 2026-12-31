package com.wilin.asagent

import org.junit.Assert.*
import org.junit.Test

class Phase14Test {
    @Test fun usesOnlyCompleteGaugeIntervals() {
        val pts = List(121) { i ->
            val drop = if (i < 12) 0 else 3000 + (i-12)/40 * 2000
            BatteryPoint(i*250L, 0, true, 330, 4000, 719999 + i%3, 2000000-drop, null)
        }
        fun measure(samples: List<BatteryPoint>) = ChannelAlignment.measure(PowerWindow(samples, 120, "", 30000L))
        val result = requireNotNull(measure(pts))
        assertEquals(20000L, result.spanMs)
        assertEquals(2880.0, result.gaugeMw, 0.001)
        assertEquals(result.gaugeMw, result.integratedMw, 0.01)
        assertNull(measure(pts.mapIndexed { i, p -> if (i >= 92) p.copy(chargeUah = 1995000) else p }))
        assertNull(measure(pts.filterIndexed { i, _ -> i !in 45..48 }))
    }

    @Test fun consensusRejectsAmbiguityAndCompetingBusinesses() {
        val places = mapOf("小提琴课" to "琴房", "合奏" to "艺术中心")
        fun scores(other: Double) = PlaceEvidence.consensus("想学小提琴", places,
            mapOf("小提琴课" to .55, "琴房" to .49, "合奏" to other, "艺术中心" to .35), emptyMap())
        assertTrue(scores(.4).isNotEmpty())
        assertTrue(scores(.54).isEmpty())
        assertTrue(PlaceEvidence.mismatchedService("鞋子保养店", "鞋子店", "步行街"))
        assertFalse(PlaceEvidence.mismatchedService("鞋子保养店", "鞋子店", "鞋子保养店"))
    }
}
