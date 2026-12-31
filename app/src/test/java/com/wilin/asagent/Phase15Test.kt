package com.wilin.asagent

import org.junit.Assert.*
import org.junit.Test

class Phase15Test {
    @Test fun alignmentUsesObservedProgressAndRejectsCounterResets() {
        val samples = List(181) { i ->
            BatteryPoint(i*250L, 0, true, 335, 4000, 720000+i%3,
                3000000 - ((i+20)/40)*2000, null, i + i/90)
        }
        fun read(rows: List<BatteryPoint>) = ChannelAlignment.measure(PowerWindow(rows, 182, "", 45000L))
        val aligned = requireNotNull(read(samples))
        assertEquals(160+2, aligned.completed)
        assertNull(read(samples.mapIndexed { i, s -> if (i == 80) s.copy(completed = 0) else s }))
        assertNull(read(samples.map { it.copy(completed = null) }))
    }

    @Test fun viewsMustAgreeAndEventsAreNotShops() {
        assertEquals("捏陶器", PlaceEvidence.focus("我想去捏陶器的地方"))
        assertNull(PlaceEvidence.focus("陶艺馆旁边的超市"))
        assertTrue(PlaceEvidence.eventConflict("陶艺作品展", "陶艺课", "手工教室"))
        assertFalse(PlaceEvidence.eventConflict("陶艺作品展", "陶艺作品展", "展览中心"))
        val places = mapOf("陶艺课" to "手工教室", "书店" to "旧书铺")
        val scores = mapOf("陶艺课" to .55, "手工教室" to .5, "书店" to .41, "旧书铺" to .38)
        fun rescue(view: Map<String, Double>) = PlaceEvidence.rerank(
            "想去捏陶器", places, scores, view, emptyMap())
        assertTrue(rescue(scores).containsKey("陶艺课"))
        assertTrue(rescue(scores + ("书店" to .62)).isEmpty())
    }
}
