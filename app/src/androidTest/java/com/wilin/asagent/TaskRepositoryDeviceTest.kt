package com.wilin.asagent

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class TaskRepositoryDeviceTest {
    @Test fun recoveryBoundary() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(app.packageName.endsWith(".bench"))
        val prefs = app.getSharedPreferences("agent_pending", Context.MODE_PRIVATE)
        val repo = TaskRepository(app)
        fun restored() = TaskRepository(app).restore()
        val plan = AgentPlan(listOf("现在几点", "打开微信乘车码"))
        val base = AgentState("test", "先现在几点，然后打开微信乘车码", Phase.PLAN, plan = plan)
        try {
            repo.clear()
            repo.save(base)
            val first = prefs.getString("pending", null)
            assertNotNull(first)
            repo.save(base.copy(phase = Phase.PARSING))
            assertEquals(first, prefs.getString("pending", null))
            val next = base.copy(plan = plan.next())
            repo.save(next)
            val second = prefs.getString("pending", null)
            assertNotEquals(first, second)
            repo.save(next.copy(phase = Phase.PARSING))
            repo.save(next.copy(phase = Phase.READY, intent = AgentIntent.RideCode))
            assertEquals(second, prefs.getString("pending", null))
            assertEquals(Phase.RECOVERED, restored().phase)
            assertTrue(repo.markDispatch(next.dispatchKey))
            assertEquals(Phase.UNKNOWN, restored().phase)
            assertEquals(1, restored().plan?.index)
            repo.save(next.copy(phase = Phase.FAILED))
            assertEquals(Phase.RECOVERED, restored().phase)
            val route = AgentIntent.Navigate("图书馆", TravelMode.TRANSIT)
            repo.save(next.copy(phase = Phase.READY, intent = route))
            assertEquals(route, restored().intent)
            val reminder = AgentIntent.Reminder("开会", 5)
            repo.save(next.copy(phase = Phase.CONFIRM, intent = reminder))
            assertEquals(reminder, restored().intent)
            repo.save(next.copy(intent = AgentIntent.Draft("朋友", "内容")))
            assertEquals(Phase.IDLE, restored().phase)
            repo.save(next)
            TaskRepository(app).clear()
            repo.save(next)
            assertEquals(Phase.RECOVERED, restored().phase)
        } finally {
            repo.clear()
        }
    }
}
