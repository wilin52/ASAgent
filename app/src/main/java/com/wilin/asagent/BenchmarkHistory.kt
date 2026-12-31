package com.wilin.asagent

import androidx.core.content.edit
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal data class BenchmarkRun(
    val time: Long,
    val model: String,
    val dataset: String,
    val protocol: String,
    val passed: Map<String, Boolean>,
    val valid: Int,
    val actions: Int,
    val latency: List<Long>
) {
    val score get() = passed.values.count { it }
    val p95 get() = latency.sorted().getOrNull((95 * latency.size - 1) / 100)
    fun comparable(other: BenchmarkRun) = protocol == other.protocol && passed.keys == other.passed.keys

    fun comparison(base: BenchmarkRun): String {
        require(comparable(base))
        val fixed = passed.keys.filter { passed[it] == true && base.passed[it] == false }
        val lost = passed.keys.filter { passed[it] == false && base.passed[it] == true }
        val timing = if (latency.size == passed.size && base.latency.size == base.passed.size) {
            "平均耗时 ${base.latency.average().toLong()} → ${latency.average().toLong()} ms · P95 ${base.p95} → $p95 ms"
        } else "缺少完整的输出耗时，跳过性能对比"
        return "有效输出 ${base.valid} → $valid · 动作正确 ${base.actions} → $actions\n" +
            "通过 ${base.score}/${passed.size} → $score/${passed.size}\n$timing\n" +
            "改善 ${fixed.joinToString().ifBlank { "无" }} · 退步 ${lost.joinToString().ifBlank { "无" }}"
    }
}

internal class BenchmarkHistory(context: Context) {
    private val prefs = context.getSharedPreferences("benchmark_history", Context.MODE_PRIVATE)
    fun read(): List<BenchmarkRun> = runCatching {
        val array = JSONArray(prefs.getString("runs", "[]"))
        List(array.length()) { index ->
            val row = array.getJSONObject(index)
            val passed = row.getJSONObject("passed")
            val times = row.getJSONArray("latency")
            BenchmarkRun(row.getLong("time"), row.getString("model"), row.getString("dataset"),
                row.getString("protocol"), passed.keys().asSequence().associateWith { passed.getBoolean(it) },
                row.getInt("valid"), row.getInt("actions"), List(times.length()) { times.getLong(it) })
        }
    }.getOrDefault(emptyList())

    fun save(runs: List<BenchmarkRun>) {
        val data = JSONArray()
        runs.forEach { run ->
            data.put(JSONObject().put("time", run.time).put("model", run.model)
                .put("dataset", run.dataset).put("protocol", run.protocol)
                .put("passed", JSONObject(run.passed)).put("valid", run.valid)
                .put("actions", run.actions).put("latency", JSONArray(run.latency)))
        }
        prefs.edit { putString("runs", data.toString()) }
    }
}
