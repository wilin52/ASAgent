package com.wilin.asagent

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assume.assumeTrue
import org.junit.Test

class Stage19DeviceTest {
    @Test fun walkthroughsUseOneApprovalPerSimulatedAction() = runBlocking {
        for (scenario in DemoScenario.entries) {
            val run = AgentDemo(scenario)
            val first = run.advance()
            check(!first.done && "西站" in first.message)
            val second = run.advance()
            if (scenario == DemoScenario.LOOP) {
                check(second.done && "重复" in second.message && second.events.size == 1)
            } else {
                check(!second.done && "乘车码" in second.message)
                val end = run.advance()
                check(end.done)
                if (scenario == DemoScenario.FALLBACK) {
                    check(end.events.size == 2 && "不可用" in end.events.first())
                } else check(end.events.size == 3 && "09:30" in end.events.first())
                check(run.advance() == end)
            }
        }
    }

    @Test fun draftNotInLogsOrRecoveryAndNewRunReplacesIt() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        assumeTrue(app.packageName.endsWith(".bench"))
        withContext(Dispatchers.Main) {
            val agent = AgentViewModel(app)
            val draft = AgentIntent.Draft("示例同学", "合成测试消息")
            try {
                agent.submit("给示例同学发合成测试消息", "")
                val task = withTimeout(3000) { agent.state.first { it.phase == Phase.READY } }
                check(task.intent == draft)
                val record = AgentDebugLog.sessions(app).first { it.id == task.id }
                check(listOf(draft.contact, draft.message).none { it in record.log || it in record.title })
                check(TaskRepository(app).restore().phase == Phase.IDLE)
                WeChatRun.start(draft)
                check(WeChatRun.current()?.draft == draft)
                WeChatRun.start(null)
                check(WeChatRun.current()?.draft == null)
            } finally { agent.clearTask() }
            check(WeChatRun.current() == null)
        }
    }
}
