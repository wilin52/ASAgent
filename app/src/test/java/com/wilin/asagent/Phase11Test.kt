package com.wilin.asagent

import org.junit.Assert.*
import org.junit.Test

class Phase11Test {
    @Test fun compareUnpluggedRounds() {
        val groups = requireNotNull(javaClass.getResourceAsStream("/phase11-battery.csv"))
            .bufferedReader().use { it.readLines() }.drop(1).map { it.split(",") }
            .groupBy({ it[1] to it[2].toBoolean() }) {
                BatteryPoint(it[3].toLong(), it[4].toInt(), it[5].toBoolean(), it[6].toInt(),
                    it[7].toInt(), it[8].toIntOrNull(), it[9].toIntOrNull(), it[10].toLongOrNull())
            }
        assertEquals(6, groups.size)
        val pairs = (1..3).map { i ->
            PowerPair(PowerWindow(groups.getValue("$i" to false), 0, ""),
                PowerWindow(groups.getValue("$i" to true), 76, ""))
        }
        assertEquals(3409.8, PowerComparison.median(pairs.map { it.deltaMw!! }), 0.1)
        assertEquals(452.7, PowerComparison.median(pairs.map { it.perBatchMj!! }), 0.1)
        val invalid = pairs.first().copy(loaded = pairs.first().loaded.copy(batches = 0))
        assertNull(invalid.deltaMw)
        assertTrue(PowerComparison.summary(listOf(pairs.first(), invalid)).contains("不足"))
    }

    @Test fun distinctDestinationsAndAmbiguity() {
        val places = mapOf("甲" to "地址甲", "旧称" to "地址甲", "乙" to "地址乙")
        fun score(rival: Double, text: String = "平时去的地方"): Double {
            val raw = mapOf("甲" to 0.62, "旧称" to 0.61, "地址甲" to 0.53,
                "乙" to rival, "地址乙" to 0.35)
            return ThresholdCalibration.combine(text, raw.mapValues { 0.0 }, raw, 0.725, places = places)
                .getValue("甲")
        }
        assertTrue(score(0.50) >= 0.65)
        assertEquals(0.0, score(0.61), 0.0)
        assertEquals(0.0, score(0.40, "地点甲"), 0.0)
        assertEquals(0.0, score(0.40, "旁边的地方"), 0.0)
    }
}
