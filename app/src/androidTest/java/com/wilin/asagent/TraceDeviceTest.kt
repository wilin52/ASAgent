package com.wilin.asagent

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.json.JSONObject
import org.json.JSONArray
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assume.assumeTrue
import org.junit.Test

class TraceDeviceTest {
    @Test fun stagedTasks() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        assumeTrue(app.packageName.endsWith(".bench"))
        val output = File(app.filesDir, "trace.json")
        output.writeText(JSONObject().put("status", "running").toString())
        val hosted = InstrumentationRegistry.getArguments().getString("profile") == "hosted"
        if (hosted) {
            check(android.os.Build.VERSION.SDK_INT == 36 && "x86_64" in android.os.Build.SUPPORTED_ABIS)
            runRound(app) // Exclude the first round on the newly installed APK.
        }
        val baseline = InstrumentationRegistry.getInstrumentation().context.assets
            .open(if (hosted) "trace-hosted.json" else "trace-baseline.json").bufferedReader().use { JSONObject(it.readText()) }
        val count = baseline.optInt("rounds", 3)
        require(count in 3..9 && count % 2 == 1)
        val rounds = List(count) { runRound(app) }
        val results = JSONObject()
        val violations = JSONArray()
        val metrics = baseline.getJSONObject("metricsUs")
        val tolerance = baseline.getDouble("tolerance")
        for (name in metrics.keys()) {
            val samples = rounds.map { it.getLong(name) }
            val median = samples.sorted()[count / 2]
            val reference = metrics.getLong(name)
            val limit = (reference * (1 + tolerance)).toLong()
            if (median > limit) violations.put(name)
            results.put(name, JSONObject().put("samplesUs", JSONArray(samples)).put("medianUs", median)
                .put("baselineUs", reference).put("limitUs", limit))
        }
        val report = JSONObject().put("scenario", baseline.getString("scenario"))
            .put("device", android.os.Build.MODEL).put("sdk", android.os.Build.VERSION.SDK_INT)
            .put("status", if (violations.length() == 0) "pass" else "fail")
            .put("violations", violations).put("metrics", results)
        output.writeText(report.toString(2))
        File(app.filesDir, "trace.txt").writeText(report.toString())
        check(violations.length() == 0) { "Trace regression: $violations" }
    }

    private suspend fun runRound(app: Application) =
        withContext(Dispatchers.Main) {
            withTimeout(30000) {
                TaskRepository(app).clear()
                AgentDebugLog.clear(app)
                val vm = AgentViewModel(app)
                repeat(20) {
                    vm.submit("先现在几点，然后打开微信乘车码", "")
                    check(vm.state.value.phase == Phase.PLAN) { vm.state.value.phase.name }
                    delay(30)
                    vm.continuePlan()
                    vm.state.first { it.phase == Phase.PLAN && it.plan?.index == 1 }
                    delay(30)
                    vm.continuePlan()
                    val ready = vm.state.first { it.phase == Phase.READY }
                    vm.executePending(ready.id, Tool { ToolResult.Launched("模拟派发") })
                }
                val logs = AgentDebugLog.sessions(app)
                check(logs.size == 20 && logs.all { "任务开始" in it.log && "工具返回" in it.log })
                val stats = vm.trace.analyze()
                check(stats.completed == 20 && stats.failed == 0)
                check(vm.trace.history.value.all { t ->
                    t.waitUs >= 50000 && t.spans.any { it.step == 2 && it.stage == "工具调用" }
                })
                JSONObject()
                    .put("elapsedP95", stats.elapsed.p95)
                    .put("processingP95", stats.processing.p95)
                    .put("processingP50", stats.processing.p50)
                    .put("snapshotP95", stats.stages.single { it.first == "任务快照" }.second.p95)
                    .put("dispatchP95", stats.stages.single { it.first == "执行前持久化" }.second.p95)
                    .put("contextP95", stats.stages.single { it.first == "情景采集" }.second.p95)
            }
        }
}
