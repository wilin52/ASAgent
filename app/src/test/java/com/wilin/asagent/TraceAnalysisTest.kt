package com.wilin.asagent

import org.junit.Assert.assertEquals
import org.junit.Test

class TraceAnalysisTest {
    @Test fun filtersIncompleteAndExcludesUserWait() {
        val slow = TaskTrace("1", 0, listOf(TraceSpan(1, "模型", 100, false),
            TraceSpan(1, "确认", 900, true)), outcome = "完成", elapsedUs = 1000, waitUs = 900)
        val fast = TaskTrace("2", 0, listOf(TraceSpan(1, "规则", 20, false)), outcome = "失败", elapsedUs = 20)
        val report = TraceAnalysis.of(listOf(slow, fast, slow.copy(outcome = "已取消"), fast.copy(outcome = null)))
        assertEquals("模型", report.largestStage?.first)
        assertEquals("模型", report.tailStage?.first)
        assertEquals("模型", report.slowestSpan?.stage)
        assertEquals(2, report.completed)
        assertEquals(1, report.failed)
        assertEquals(20L, report.processing.p50)
        assertEquals(100L, report.processing.p95)
        assertEquals(1000L, report.elapsed.p95)
        assertEquals(listOf("模型", "规则"), report.stages.map { it.first })
    }

    @Test fun nearestRank() {
        assertEquals(19L, Latency.of((1L..20L).toList()).p95)
        assertEquals(0L, TraceAnalysis.of(emptyList()).processing.max)
    }
}
