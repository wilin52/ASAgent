package com.wilin.asagent

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class Stage16DeviceTest {
    private val app get() = (InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application)
        .also { assumeTrue(it.packageName.endsWith(".bench")) }

    private suspend fun AgentViewModel.awaitPhase(phase: Phase) = withTimeout(5000) {
        state.first { it.phase == phase }
    }

    @Test fun observeClarifyReplanAndContinue() = runBlocking {
        withContext(Dispatchers.Main) {
            val requests = mutableListOf<String>()
            val outputs = listOf(
                """{"action":"time"}""",
                """{"action":"ask","text":"去哪里？"}""",
                """{"action":"navigate","destination":"西站","mode":"walk"}""",
                """{"action":"ride_code"}""",
                """{"action":"finish","text":"请核对乘车码"}""",
                """{"action":"finish","text":"西站"}"""
            )
            val vm = AgentViewModel(app, PlanningModel { payload, provider ->
                check(provider == null)
                requests.add(payload)
                outputs[requests.lastIndex]
            })
            var calls = 0
            val tool = Tool {
                calls++
                if (it is AgentIntent.Navigate) ToolResult.Unavailable("未安装")
                else ToolResult.Launched("已打开")
            }
            vm.submit("智能规划，查时间再步行导航，失败就打开乘车码", "")
            val id = vm.awaitPhase(Phase.CLARIFY).id
            check("当前时间" in requests[1])
            vm.submit("西站", "")
            vm.awaitPhase(Phase.APPROVE)
            check("西站" in requests[2])
            vm.executePending(id, tool)
            check(calls == 0)
            vm.approveAction()
            vm.executePending(id, tool)
            check(vm.awaitPhase(Phase.APPROVE).intent == AgentIntent.RideCode)
            check("unavailable" in requests[3])
            vm.approveAction()
            vm.executePending(id, tool)
            vm.awaitPhase(Phase.ANSWERED)
            vm.executePending(id, tool)
            check(calls == 2 && "launched" in requests[4])
            check(vm.trace.history.value.first().spans.any { it.stage == "自动重规划" })
            check(TaskRepository(app).restore().phase == Phase.IDLE)
            vm.submit("继续规划，刚才去哪", "")
            vm.awaitPhase(Phase.ANSWERED)
            check("prior" in requests.last() && "西站" in requests.last())
            vm.clearTask()
            vm.submit("继续规划，刚才去哪", "")
            check(requests.size == 6 && "没有可用" in vm.state.value.status)
        }
    }

    @Test fun cloudIsolationAndUnresolvedFailure() = runBlocking {
        var count = 0
        val session = ReactSession("乘车码", "test", PlanningModel { payload, provider ->
            check(provider == "test" && "private" !in payload && "prior" !in payload)
            if (++count == 1) """{"action":"ride_code"}""" else """{"action":"finish","text":"成功"}"""
        }, prior = "private")
        val call = session.next({ "" }) {} as Decision.Call
        session.accept(call.action, ToolResult.Unavailable("private"))
        check(runCatching { session.next({ "" }) {} }.exceptionOrNull() is PlanStop)
        check(count == 2)
    }

    @Test fun boundedLocalFormatsAndBranchSelection() {
        fun action(raw: String) = (AgentPlanner.decode(raw) as Decision.Call).action
        assertEquals(AgentIntent.Navigate("北门", TravelMode.TRANSIT),
            action("""{"action":"navigate","mode":"bus","destination":"北门"}"""))
        assertEquals(AgentIntent.Navigate("北门", TravelMode.BIKE),
            action("""{"action":"bike","destination":"北门"}"""))
        assertEquals(AgentIntent.Reminder("出发", 15),
            action("""{"action":"reminder","minutes":15,"task":"十五分钟后提醒我出发"}"""))
        assertTrue(AgentPlanner.decode("finish") is Decision.Finish)
        val goal = "去车站，如果地图不可用则打开乘车码"
        fun prompt(observation: String) = AgentPlanner.localInstruction(
            """{"goal":"$goal","history":[{"observation":"$observation"}]}""")
        assertTrue("当前要求：打开微信乘车码" in prompt("unavailable"))
        assertFalse("当前要求：打开微信乘车码" in prompt("launched"))
        assertTrue(runCatching { action("""{"action":"bike","destination":"北门","extra":1}""") }.isFailure)
    }

    @Test fun invalidAndRepeatedActionsStop() = runBlocking {
        listOf("""{"action":"shell"}""", """{"action":"time"} {}""",
            """{"action":"reminder","minutes":0,"task":"出发"}""",
            """{"action":"navigate","mode":"fly","destination":"西站"}""").forEach {
            assertTrue(runCatching { AgentPlanner.decode(it) }.exceptionOrNull() is PlanStop)
        }
        val session = ReactSession("时间", null, PlanningModel { _, _ -> """{"action":"time"}""" })
        var reads = 0
        val error = runCatching { session.next({ reads++; "12:00" }) {} }.exceptionOrNull()
        check(error is PlanStop && reads == 1)
    }

    @Test fun cancellationAndTimeout() = runBlocking {
        withContext(Dispatchers.Main) {
            val model = PlanningModel { _, _ -> delay(200); """{"action":"ride_code"}""" }
            val vm = AgentViewModel(app, model, 80)
            vm.submit("智能规划 打开乘车码", "")
            vm.awaitPhase(Phase.STOPPED)
            vm.submit("智能规划 打开乘车码", "")
            vm.clearTask()
            delay(250)
            check(vm.state.value.phase == Phase.CANCELLED)
            val run = ReactSession("test", null, model, 10)
            check(runCatching { run.next({ "" }) {} }.exceptionOrNull() is TimeoutCancellationException)
        }
    }

    @Test fun noRetryForAmbiguousOrPermissionFailures() = runBlocking {
        withContext(Dispatchers.Main) {
            for (failure in listOf(ToolResult.NeedsPermission("无权限"), ToolResult.Failed("未知"))) {
                var requests = 0
                val vm = AgentViewModel(app, PlanningModel { _, _ ->
                    requests++
                    """{"action":"ride_code"}"""
                })
                vm.submit("智能规划 打开乘车码", "")
                val task = vm.awaitPhase(Phase.APPROVE)
                vm.approveAction()
                vm.executePending(task.id, Tool { failure })
                check(vm.awaitPhase(Phase.STOPPED).status == failure.message)
                check(requests == 1)
            }
        }
    }
}
