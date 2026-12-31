package com.wilin.asagent

/** A strict step match includes parameters and order. Extra and missing calls cost one each. */
internal data class PlannerScore(val solved: Int, val tasks: Int, val matched: Int, val slots: Int) {
    operator fun plus(other: PlannerScore) = PlannerScore(solved + other.solved, tasks + other.tasks,
        matched + other.matched, slots + other.slots)

    companion object {
        fun evaluate(expected: List<AgentIntent.Action>, actual: List<AgentIntent.Action>,
                     finished: Boolean, dialogueMatches: Boolean): PlannerScore {
            val matched = expected.zip(actual).count { it.first == it.second }
            val slots = maxOf(expected.size, actual.size)
            return PlannerScore(if (finished && dialogueMatches && matched == slots) 1 else 0, 1, matched, slots)
        }
    }
}
