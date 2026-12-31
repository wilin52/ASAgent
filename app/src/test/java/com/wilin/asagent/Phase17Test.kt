package com.wilin.asagent

import org.junit.Assert.assertEquals
import org.junit.Test

class Phase17Test {
    private val route = AgentIntent.Navigate("书店", TravelMode.WALK)
    private val expected = listOf(route, AgentIntent.RideCode)

    @Test fun requireOrderParametersAndTermination() {
        fun score(actions: List<AgentIntent.Action>, finish: Boolean = true) =
            PlannerScore.evaluate(expected, actions, finish, true)
        assertEquals(PlannerScore(1,1,2,2), score(expected))
        assertEquals(PlannerScore(0,1,2,2), score(expected, false))
        assertEquals(0, score(expected.reversed()).matched)
        assertEquals(1, score(listOf(route.copy(mode = TravelMode.BIKE), AgentIntent.RideCode)).matched)
        assertEquals(PlannerScore(0,1,0,2), score(emptyList()))
        assertEquals(PlannerScore(0,1,2,3), score(expected + route))
    }
}
