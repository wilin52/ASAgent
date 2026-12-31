package com.wilin.asagent

import org.junit.Assert.*
import org.junit.Test

class Phase18Test {
    @Test fun staleTimerCannotReleaseNewGeneration() {
        val clock = IdleGeneration()
        val old = clock.arm(100, 30)
        assertFalse(clock.expired(old, 129))
        assertTrue(clock.expired(old, 130))
        clock.invalidate()
        val fresh = clock.arm(140, 30)
        assertFalse(clock.expired(old, 180))
        assertFalse(clock.expired(fresh, 169))
        assertTrue(clock.expired(fresh, 170))
        clock.invalidate()
        assertFalse(clock.expired(fresh, 200))
    }

    @Test fun conditionalTasksDoNotAdvanceAsLinearSequences() {
        assertNull(AgentPlanner.sequence("先去机场，然后如果地图不可用就打开乘车码"))
        assertEquals(5, AgentPlanner.sequence("先查时间，然后去机场，接着打开微信乘车码，然后去公园，最后去书店")?.steps?.size)
        assertThrows(PlanStop::class.java) { AgentPlanner.sequence("一；二；三；四；五；六") }
    }
}
