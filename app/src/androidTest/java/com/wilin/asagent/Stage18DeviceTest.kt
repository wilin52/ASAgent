package com.wilin.asagent

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test

class Stage18DeviceTest {
    @Test fun oneCorrectionDoesNotReplayCompletedActions() = runBlocking {
        val seen = mutableListOf<JSONObject>()
        val outputs = listOf("""{"action":"query_time"}""", "finish", """{"action":"ride_code"}""",
            """{"action":"nearby","keyword":"酒店"}""")
        val run = ReactSession("先看时间，然后打开乘车码，最后搜索附近酒店", null, PlanningModel { payload, _ ->
            seen += JSONObject(payload)
            outputs[seen.lastIndex]
        })
        var reads = 0
        val trace = mutableListOf<String>()
        suspend fun next() = run.next({ reads++; "12:00" }) { trace.add(it) }
        val first = next() as Decision.Call
        check(first.action == AgentIntent.RideCode && reads == 1)
        run.accept(first.action, ToolResult.Launched("test"))
        val second = next() as Decision.Call
        check(second.action == AgentIntent.Nearby("酒店"))
        run.accept(second.action, ToolResult.Launched("test"))
        check(next() is Decision.Finish)
        check(run.step == 3 && seen.size == 4 && seen[2].getBoolean("repair") && !seen[3].has("repair"))
        check(seen[1].getString("clause") == seen[2].getString("clause"))
    }

    @Test fun correctOnlyEchoedRoute() {
        val raw = AgentPlanner.decode("""{"action":"navigate","destination":"坐地铁去车站","mode":"drive"}""")
        val corrected = AgentPlanner.ground(raw, "坐地铁去车站") as Decision.Call
        check(corrected.action == AgentIntent.Navigate("车站", TravelMode.TRANSIT))
        check(AgentPlanner.ground(raw, "步行去公园") == raw)
    }

    @Test fun boundedRepairAndStrictToolSchema() = runBlocking {
        var count = 0
        val run = ReactSession("先看时间，然后打开乘车码", null, PlanningModel { _, _ -> count++; "finish" })
        check(runCatching { run.next({ "" }) {} }.exceptionOrNull() is PlanStop)
        check(count == 2 && run.step == 0)
        check(runCatching { AgentPlanner.decode("""{"action":"get_time","path":"x"}""") }.exceptionOrNull() is PlanStop)
    }
}
