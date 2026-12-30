package com.wilin.asagent

import org.junit.Assert.*
import org.junit.Test

class DischargeAnalysisTest {
    private val windows = requireNotNull(javaClass.getResourceAsStream("/phase10-battery.csv"))
        .bufferedReader().use { it.readLines() }.drop(1).map { it.split(",") }.groupBy({ it[0] }) {
            BatteryPoint(it[1].toLong(), it[2].toInt(), it[3].toBoolean(), it[4].toInt(), it[5].toInt(),
                it[6].toIntOrNull(), it[7].toIntOrNull(), it[8].toLongOrNull())
        }

    @Test fun replayUnpluggedPhone() {
        val idle = DischargeAnalysis.analyze(windows.getValue("0"))
        val busy = DischargeAnalysis.analyze(windows.getValue("1"))
        assertEquals(1364.9, idle.powerMw!!, 0.1)
        assertEquals(8197.9, busy.powerMw!!, 0.1)
        assertEquals(3.793, idle.energyMwh!!, 0.001)
        assertEquals(22.833, busy.energyMwh!!, 0.001)
    }

    @Test fun rejectInconsistentOrFrozenReadings() {
        val points = windows.getValue("0")
        for (bad in listOf(points.map { it.copy(chargeUah = null) },
            points.map { it.copy(plugged = 1) }, points.map { it.copy(discharging = false) },
            points.map { it.copy(currentUa = 123000) }, points.take(6),
            points.mapIndexed { i, p -> if (i == 3) p.copy(currentUa = -100000) else p })) {
            assertNull(DischargeAnalysis.analyze(bad).energyMwh)
        }
    }

    @Test fun signedAndCounterPaths() {
        val points = windows.getValue("0")
        val normal = points.map { it.copy(currentUa = -it.currentUa!!, chargeUah = null) }
        assertEquals(3.793, DischargeAnalysis.analyze(normal).energyMwh!!, 0.001)
        val energy = points.mapIndexed { i, p -> p.copy(energyNwh = 100000000L - i * 200000L) }
        assertEquals(4.0, DischargeAnalysis.analyze(energy).energyMwh!!, 0.001)
    }
}
