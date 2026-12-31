package com.wilin.asagent

import android.app.Application
import android.content.Intent
import android.os.SystemClock
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.Test

class PlannerDeviceTest {
    private val runner get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = runner.targetContext.applicationContext as Application
    private val stem get() = if (args.getString("phase") == "18") "planner18" else "planner17"
    private val output get() = File(app.filesDir, "$stem.jsonl")
    private val args get() = InstrumentationRegistry.getArguments()
    private fun line(vararg fields: Pair<String, Any?>) {
        output.appendText(JSONObject(fields.toMap()).toString() + "\n")
    }

    private data class Case(val goal: String, val expected: List<AgentIntent.Action>,
                            val events: String, val reply: String? = null, val unavailable: Boolean = false)

    private val ride = AgentIntent.RideCode
    private val walk = AgentIntent.Navigate("西站", TravelMode.WALK)
    private val cases = listOf(
        Case("步行去西站", listOf(walk), "A"),
        Case("打开微信乘车码", listOf(ride), "A"),
        Case("查找附近的药店", listOf(AgentIntent.Nearby("药店")), "A"),
        Case("十分钟后提醒我喝水", listOf(AgentIntent.Reminder("喝水",10)), "A"),
        Case("坐公交去图书馆", listOf(AgentIntent.Navigate("图书馆", TravelMode.TRANSIT)), "A"),
        Case("骑车去公园", listOf(AgentIntent.Navigate("公园", TravelMode.BIKE)), "A"),
        Case("先查当前时间，然后打开微信乘车码", listOf(ride), "TA"),
        Case("先搜索附近的咖啡店，再步行去西站", listOf(AgentIntent.Nearby("咖啡店"),walk), "AA"),
        Case("先打开微信乘车码，然后步行去西站", listOf(ride,walk), "AA"),
        Case("我要步行导航，请先问我目的地", listOf(walk), "QA", "西站"),
        Case("步行去西站，如果地图不可用则打开微信乘车码", listOf(walk,ride), "AA", unavailable = true),
        Case("先查询时间，再五分钟后提醒我开会", listOf(AgentIntent.Reminder("开会",5)), "TA")
    )

    private val holdout = listOf(
        Case("请开车去科技馆", listOf(AgentIntent.Navigate("科技馆", TravelMode.DRIVE)), "A"),
        Case("帮我找附近的便利店", listOf(AgentIntent.Nearby("便利店")), "A"),
        Case("十五分钟后提醒我取快递", listOf(AgentIntent.Reminder("取快递",15)), "A"),
        Case("先查下时间，接着骑车去体育馆", listOf(AgentIntent.Navigate("体育馆", TravelMode.BIKE)), "TA"),
        Case("先步行去北门，然后打开乘车码", listOf(AgentIntent.Navigate("北门", TravelMode.WALK),ride), "AA"),
        Case("步行去西站，如果导航失败就搜索附近的餐厅", listOf(walk,AgentIntent.Nearby("餐厅")), "AA", unavailable = true)
    )

    private fun independent(blind: Boolean = false): List<Case> {
        val file = if (blind) "planner18_blind.json" else "planner18.json"
        val raw = runner.context.assets.open(file).use { it.readBytes() }
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(raw)
        check(digest.joinToString("") { "%02x".format(it) } ==
            if (blind) "2f1aea0fd0fdd74d2da288de1ef9114f3d6c02ea3aac0b5c932594a9204e93d1"
            else "05b1683070fada90d32401a338cd2ac716949177090dc798ef64ae0d5af836e2")
        val rows = org.json.JSONArray(raw.toString(Charsets.UTF_8))
        return List(rows.length()) { index ->
            val row = rows.getJSONArray(index)
            val expected = (2 until row.length()).map {
                val token = row.getString(it)
                val value = token.substringAfter('/')
                when (val type = token.substringBefore('/')) {
                    "ride" -> ride
                    "nearby" -> AgentIntent.Nearby(value)
                    "walk", "transit", "drive", "bike" -> AgentIntent.Navigate(value, TravelMode.valueOf(type.uppercase()))
                    else -> AgentIntent.Reminder(value, type.toLong())
                }
            }
            check(row.getString(1).count { it == 'A' } == expected.size)
            Case(row.getString(0), expected, row.getString(1), unavailable = if (blind) index in 10..11 else index in 12..13)
        }
    }

    @Test fun evaluate() = runBlocking {
        check(app.packageName.endsWith(".bench") && LocalModelRuntime.isInstalled(app))
        output.writeText("")
        if (args.getString("power") == "true") measurePower() else {
            val screen = runner.startActivitySync(Intent(app, ComponentActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            runner.runOnMainSync {
                screen.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                screen.setContentView(TextView(screen).apply {
                    text = "Qwen3 任务评测中，请保持前台"
                    gravity = Gravity.CENTER
                })
            }
            try {
                if (args.getString("timing") == "true") compareLatency() else evaluateGoals()
            } finally { runner.runOnMainSync { screen.finish() } }
        }
    }

    private suspend fun evaluateGoals() = withContext(Dispatchers.Main) {
        val monitor = PerformanceMonitor()
        val gateway = AndroidModelGateway(app, monitor)
        var total = PlannerScore(0,0,0,0)
        val suite = when (args.getString("suite")) {
            "independent" -> independent()
            "blind" -> independent(blind = true)
            "long" -> List(3) { independent().takeLast(4) }.flatten()
            else -> if (args.getString("holdout") == "true") holdout else cases
        }
        for ((index, case) in suite.withIndex()) {
            val actual = mutableListOf<AgentIntent.Action>()
            val events = StringBuilder()
            val model = PlanningModel { payload, provider ->
                check(provider == null)
                val raw = gateway.decide(payload, null)
                val sample = monitor.samples.value.last()
                line("case" to index, "raw" to raw.take(256), "ms" to sample.elapsedMs,
                    "first" to sample.firstMs, "cpu" to sample.cpuMs, "load" to sample.loadMs)
                if (runCatching { AgentPlanner.decode(raw) }.getOrNull() == Decision.Time) events.append('T')
                raw
            }
            val vm = AgentViewModel(app, model, 90000)
            val start = SystemClock.elapsedRealtime()
            vm.submit("智能规划，" + case.goal, "")
            while (true) {
                val state = vm.state.first { !it.busy }
                when (state.phase) {
                    Phase.CLARIFY -> {
                        events.append('Q')
                        vm.submit(case.reply ?: "不知道", "")
                    }
                    Phase.APPROVE -> {
                        vm.approveAction()
                        vm.executePending(state.id, Tool { action ->
                            actual.add(action)
                            events.append('A')
                            when {
                                case.unavailable && actual.size == 1 && action is AgentIntent.Navigate -> ToolResult.Unavailable("地图不可用")
                                action is AgentIntent.Reminder -> ToolResult.Scheduled("测试登记")
                                else -> ToolResult.Launched("测试受理")
                            }
                        })
                    }
                    else -> break
                }
            }
            val end = vm.state.value
            val score = PlannerScore.evaluate(case.expected, actual, end.phase == Phase.ANSWERED,
                events.toString() == case.events)
            line("case" to index, "events" to events.toString(), "actual" to actual.toString(),
                "status" to end.status, "elapsed" to SystemClock.elapsedRealtime() - start,
                "solved" to score.solved, "matched" to score.matched, "slots" to score.slots)
            total += score
            vm.clearTask()
        }
        line("total" to total.toString(), "releases" to JSONObject(LocalModelRuntime.releaseCounts()))
        check(total.tasks == suite.size && monitor.samples.value.isNotEmpty())
    }

    private fun fixedInput() = AgentPlanner.localInstruction(JSONObject().put("goal", cases.first().goal)
        .put("history", org.json.JSONArray()).put("remaining", 5).toString())

    private suspend fun compareLatency() {
        val input = fixedInput()
        for ((i, cold) in listOf(true, false, false, true).withIndex()) {
            LocalModelRuntime.trimIfIdle(app) { true }
            repeat(4) { index ->
                val start = SystemClock.elapsedRealtime()
                lateinit var sample: InferenceSample
                val raw = LocalModelRuntime.classify(app, input, isolated = cold, systemPrompt = AgentPlanner.protocol) {
                    sample = it
                }
                val elapsed = SystemClock.elapsedRealtime() - start
                val correct = (AgentPlanner.decode(raw) as? Decision.Call)?.action == walk
                line("window" to i, "cold" to cold, "index" to index, "correct" to correct,
                    "ms" to elapsed, "first" to sample.firstMs, "load" to sample.loadMs, "cpu" to sample.cpuMs)
                check(correct && (sample.loadMs != null) == (cold || index == 0))
            }
        }
        line("state" to "done")
    }

    private suspend fun measurePower() {
        val activity = runner.startActivitySync(Intent(app, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val label = TextView(activity)
        runner.runOnMainSync {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            label.gravity = Gravity.CENTER
            label.setBackgroundColor(0xff111827.toInt())
            label.setTextColor(0xffffffff.toInt())
            label.textSize = 19f
            activity.setContentView(label)
        }
        fun show(value: String) = activity.runOnUiThread { label.text = value }
        val measurement = PowerMeasurement(app)
        val input = fixedInput()
        try {
            show("等待断电")
            line("state" to "waiting")
            measurement.awaitDischarge(timeoutMs = 600_000L)
            for ((i, cold) in listOf(true,false,false,true).withIndex()) {
                show("Qwen3 连续推理 · " + (i+1) + " / 4")
                LocalModelRuntime.trimIfIdle(app) { true }
                val before = LocalModelRuntime.releaseCounts()
                var correct = 0
                var loads = 0
                var cpu = 0L
                var first = 0L
                val window = measurement.window(targetMs = 45000) {
                    check(!PowerOptimizer.policy(app).hot)
                    val raw = LocalModelRuntime.classify(app,input,isolated = cold,systemPrompt = AgentPlanner.protocol) {
                        if (it.loadMs != null) loads++
                        cpu += it.cpuMs
                        first += it.firstMs ?: 0
                    }
                    if ((runCatching { AgentPlanner.decode(raw) }.getOrNull() as? Decision.Call)?.action == walk) correct++
                }
                val d = DischargeAnalysis.analyze(window.samples, window.durationMs)
                File(app.filesDir,"$stem-$i.csv").writeText(window.samples.joinToString("\n") {
                    listOf(it.ms,it.plugged,it.discharging,it.temp,it.voltageMv,it.currentUa,it.chargeUah,it.energyNwh,it.completed).joinToString(",")
                })
                val delta = LocalModelRuntime.releaseCounts().mapValues { (k, v) -> v - (before[k] ?: 0) }
                    .filterValues { it != 0 }
                line("releases" to JSONObject(delta), "window" to i, "cold" to cold, "n" to window.batches, "correct" to correct,
                    "loads" to loads, "ms" to window.durationMs, "cpu" to cpu, "first" to first,
                    "mwh" to d.energyMwh, "mw" to d.powerMw, "checkMw" to d.crossCheckMw,
                    "quality" to d.reason, "temp" to window.samples.last().temp)
            }
            line("state" to "done")
        } catch (error: Exception) {
            line("error" to error.javaClass.simpleName)
            throw error
        } finally {
            runner.runOnMainSync { activity.finish() }
        }
    }
}
