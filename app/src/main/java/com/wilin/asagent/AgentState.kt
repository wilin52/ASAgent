package com.wilin.asagent

internal enum class Phase { IDLE, DECIDING, REPLANNING, CLARIFY, APPROVE, STOPPED, PLAN, RECOVERED, UNKNOWN, PARSING, CONFIRM, READY, EXECUTING, ANSWERED, HANDLED, FAILED, CONFIG, CANCELLED }

internal data class AgentState(
    val id: String = "",
    val input: String = "",
    val phase: Phase = Phase.IDLE,
    val status: String = "就绪",
    val intent: AgentIntent? = null,
    val source: RouteSource? = null,
    val result: ToolResult? = null,
    val provider: String = "",
    val plan: AgentPlan? = null,
    val dynamic: Boolean = false,
    val events: List<String> = emptyList(),
    val cloudOnly: Boolean = false
) {
    val dispatchKey get() = plan?.let { "$id/${it.index}" } ?: id
    val planning get() = plan != null && phase !in setOf(Phase.ANSWERED, Phase.HANDLED)
    val restored get() = phase == Phase.RECOVERED || phase == Phase.UNKNOWN
    val busy get() = when (phase) {
        Phase.DECIDING, Phase.REPLANNING, Phase.PARSING, Phase.READY, Phase.EXECUTING -> true
        else -> false
    }
    val canBenchmark get() = !busy && !planning && !restored && when (phase) {
        Phase.CLARIFY, Phase.APPROVE, Phase.CONFIRM -> false
        else -> true
    }
}
