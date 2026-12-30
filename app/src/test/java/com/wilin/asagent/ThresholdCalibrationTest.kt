package com.wilin.asagent

import org.junit.Assert.*
import org.junit.Test

class ThresholdCalibrationTest {
    private val base = CalibrationScore(0.75, 8, 9, 1)

    @Test fun protectsNegativeBudgetAndTopOne() {
        val rows = listOf(base, CalibrationScore(0.55, 15, 18, 2),
            CalibrationScore(0.6, 7, 13, 0), CalibrationScore(0.65, 8, 12, 1))
        assertEquals(0.65, ThresholdCalibration.choose(rows).threshold, 0.0)
        assertEquals(base, ThresholdCalibration.choose(rows.dropLast(1)))
    }

    @Test fun shortOrLiteralNamesKeepDefaultFloor() {
        assertEquals(0.75, ThresholdCalibration.effective("火车站", 0.60), 0.0)
        assertEquals(0.75, ThresholdCalibration.effective("中心购物广场", 0.60), 0.0)
        assertEquals(0.60, ThresholdCalibration.effective("经常去的地方", 0.60), 0.0)
    }

    @Test fun lowerThresholdDoesNotBypassFinalRankFilter() {
        val raw = mapOf("a" to 0.59, "b" to 0.60, "c" to 0.64, "d" to 0.80)
        val scores = ThresholdCalibration.combine("经常去的地方", raw.mapValues { 0.0 }, raw, 0.60)
        assertEquals(0.0, scores.getValue("a"), 0.0)
        assertEquals(0.65, scores.getValue("b"), 0.0)
        assertTrue(scores.getValue("c") > scores.getValue("b"))
        assertEquals(0.80, scores.getValue("d"), 0.0)
    }

    @Test fun contextualEvidenceRequiresModelSupport() {
        fun score(query: String, raw: Double) = ThresholdCalibration.combine(
            query, mapOf("医院" to 0.0), mapOf("医院" to raw), 0.725
        ).getValue("医院")
        assertEquals(0.0, score("门诊", 0.6), 0.0)
        assertEquals(0.0, score("去看门诊的地方", 0.2), 0.0)
        assertTrue(score("去看门诊的地方", 0.6) >= 0.65)
        assertEquals(0.0, score("宠物门诊", 0.6), 0.0)
    }

    @Test fun differentFacilityDoesNotMatchGenericAlias() {
        val retriever = MemoryRetriever()
        val places = mapOf("医院" to "综合医院")
        assertTrue(retriever.rank("宠物医院", places, mapOf("医院" to 0.92)).isEmpty())
        assertEquals(1, retriever.rank("宠物医院", mapOf("医院" to "宠物医院"), emptyMap()).size)
    }
}
