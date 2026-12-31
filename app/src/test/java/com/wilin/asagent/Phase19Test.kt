package com.wilin.asagent

import org.junit.Assert.*
import org.junit.Test

class Phase19Test {
    @Test fun endpointMustBelongToProvider() {
        for ((provider, url) in CloudProviders.endpoints) {
            assertTrue(url.startsWith("https://"))
            assertTrue(CloudProviders.accepts(provider, url))
            assertFalse(CloudProviders.accepts(provider, "$url/other"))
            assertFalse(CloudProviders.accepts("Muse", url))
        }
        assertFalse(CloudProviders.accepts("Gemini", CloudProviders.endpoints.getValue("Codex")))
    }

    @Test fun activeAndWaitingTasksExcludeBenchmarks() {
        for (phase in listOf(Phase.PARSING, Phase.DECIDING, Phase.CLARIFY, Phase.APPROVE,
            Phase.REPLANNING, Phase.READY, Phase.EXECUTING, Phase.CONFIRM, Phase.UNKNOWN, Phase.RECOVERED)) {
            assertFalse(phase.name, AgentState(phase = phase).canBenchmark)
        }
        val plan = AgentPlan(listOf("查询时间", "去机场"))
        assertFalse(AgentState(phase = Phase.PLAN, plan = plan).canBenchmark)
        assertTrue(AgentState(phase = Phase.HANDLED, plan = plan).canBenchmark)
        assertTrue(AgentState().canBenchmark)
    }
}
