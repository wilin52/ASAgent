package com.wilin.asagent

import kotlin.math.ceil

internal data class Latency(val count: Int, val total: Long, val p50: Long, val p95: Long, val max: Long) {
    companion object {
        fun of(values: List<Long>): Latency {
            val ordered = values.sorted()
            fun percentile(p: Double) = ordered.getOrNull(ceil(p * ordered.size).toInt() - 1) ?: 0L
            return Latency(values.size, values.sum(), percentile(0.5), percentile(0.95), ordered.lastOrNull() ?: 0)
        }
    }
}

internal data class TraceAnalysis(
    val completed: Int, val failed: Int, val processing: Latency, val elapsed: Latency,
    val waitUs: Long, val stages: List<Pair<String, Latency>>, val slowest: TaskTrace?
) {
    val largestStage get() = stages.firstOrNull()
    val tailStage get() = stages.maxByOrNull { it.second.p95 }
    val slowestSpan get() = slowest?.spans?.filterNot { it.waiting }?.maxByOrNull { it.durationUs }

    fun hint(stage: String) = when {
        "模型" in stage || "云端" in stage -> "对照本地推理统计和回退次数，检查加载或网络延迟"
        "向量" in stage -> "检查地点缓存命中、模型加载与候选规模"
        "快照" in stage || "持久化" in stage || "记录" in stage -> "检查存储写入及日志开销，保留派发前的同步确认"
        "情景" in stage -> "检查系统服务调用与位置缓存读取时间"
        "工具" in stage -> "区分前台调度与外部应用启动耗时"
        else -> "展开最慢任务，检查重复执行和阶段间切换"
    }

    companion object {
        fun of(history: List<TaskTrace>): TraceAnalysis {
            val tasks = history.filter { it.outcome in setOf("完成", "失败", "缺少配置", "规划失败") }
            val stages = tasks.flatMap { it.spans }.filterNot { it.waiting }.groupBy { it.stage }
                .map { (name, spans) -> name to Latency.of(spans.map { it.durationUs }) }
                .sortedByDescending { it.second.total }
            return TraceAnalysis(tasks.size, tasks.count { it.outcome != "完成" },
                Latency.of(tasks.map { it.elapsedUs - it.waitUs }), Latency.of(tasks.map { it.elapsedUs }),
                tasks.sumOf { it.waitUs }, stages, tasks.maxByOrNull { it.elapsedUs - it.waitUs })
        }
    }
}
