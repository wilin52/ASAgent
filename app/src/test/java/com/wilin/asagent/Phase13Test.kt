package com.wilin.asagent

import org.junit.Assert.*
import org.junit.Test

class Phase13Test {
    @Test fun preciseSamplingRejectsGapsAndFrozenCurrent() {
        val samples = List(81) { i -> BatteryPoint(250L * i, 0, true, 320, 4000,
            719999 + i % 3, 2000000 - 1000 * (i / 20), null) }
        fun energy(points: List<BatteryPoint>) = DischargeAnalysis.analyze(points, 20000L).energyMwh
        assertEquals(16.0, energy(samples)!!, 0.001)
        assertNull(energy(samples.filterIndexed { i, _ -> i !in 10..13 }))
        assertNull(energy(samples.map { it.copy(currentUa = 720000) }))
        assertNull(energy(samples.take(41)))
        assertNull(DischargeAnalysis.analyze(samples).energyMwh)
        assertNull(energy(samples.map { it.copy(plugged = 1) }))
    }

    @Test fun actionNeedsADistinctWinner() {
        val places = mapOf("木工坊" to "手工教室", "画室" to "美术中心")
        fun result(other: Double) = PlaceEvidence.actionRescue("想学木工", places,
            mapOf("木工坊" to 0.57, "手工教室" to 0.41, "画室" to other, "美术中心" to 0.45), emptyMap())
        assertTrue(result(0.55).isEmpty())
        assertTrue(result(0.47).containsKey("木工坊"))
        assertTrue(PlaceEvidence.competing("木工设备店", "木工坊", "手工教室"))
        assertFalse(PlaceEvidence.competing("木工设备店", "木工设备店", "工业园"))
    }

    @Test fun noisyIdleDoesNotProduceSavings() {
        fun window(load: Int, batches: Int) = PowerWindow(List(81) { i ->
            BatteryPoint(i * 250L, 0, true, 310, 4000, -load - i, null, null)
        }, batches, "", 20000L)
        val noisy = mapOf(0 to window(800000, 0), 1 to window(700000, 120), 2 to window(900000, 140))
        val report = ThreadComparison.summarize(List(3) { noisy })
        assertTrue(report.contains("非正增量"))
        assertFalse(report.contains("节能率中位数"))
    }

    @Test fun counterAndCurrentCanDisagreeAfterIdleSubtraction() {
        fun window(drop: Int, current: Int, batches: Int) = PowerWindow(List(81) { i ->
            BatteryPoint(i * 250L, 0, true, 320, 4000, current + i % 3,
                3000000 - i / 40 * (drop / 2), null)
        }, batches, "", 20000L)
        val row = mapOf(0 to window(2000, 360000, 0), 1 to window(5000, 720000, 125),
            2 to window(5000, 990000, 150))
        val report = ThreadComparison.summarize(List(3) { row })
        assertTrue(report.contains("计量通道方向不一致"))
    }
}
