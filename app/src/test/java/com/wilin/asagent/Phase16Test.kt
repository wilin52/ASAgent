package com.wilin.asagent

import org.junit.Assert.*
import org.junit.Test

class Phase16Test {
    @Test fun cyclesAcrossOtherActionsStopBeforeDispatch() {
        val b = ExecutionBudget()
        b.admit("公交前往 西站")
        b.admit("当前时间")
        assertThrows(PlanStop::class.java) { b.admit("公交前往西站！") }
        assertEquals(2, b.steps)
    }

    @Test fun independentLimits() {
        val b = ExecutionBudget()
        repeat(2) {
            b.admit("追问$it", true)
            b.replan()
        }
        assertThrows(PlanStop::class.java) { b.replan() }
        assertThrows(PlanStop::class.java) { b.admit("还缺什么", true) }
        repeat(5) { b.admit("操作$it") }
        assertThrows(PlanStop::class.java) { b.admit("多余操作") }
        assertEquals(5, b.steps)
    }

    @Test fun explicitEntryKeepsLegacyPlan() {
        assertFalse(AgentPlanner.dynamicPrefix.containsMatchIn("先现在几点，然后打开微信乘车码"))
        assertEquals(2, AgentPlanner.plan("先现在几点，然后打开微信乘车码")?.steps?.size)
        assertTrue(AgentPlanner.dynamicPrefix.containsMatchIn("请帮我智能规划，去西站"))
    }
}
