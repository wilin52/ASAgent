package com.wilin.asagent

import android.content.Context
import kotlinx.coroutines.delay

internal object ThreadComparison {
    // Rotate all three conditions across the three positions.
    fun order(index: Int) = when (index % 3) {
        0 -> listOf(0, 2, 1)
        1 -> listOf(1, 0, 2)
        else -> listOf(2, 1, 0)
    }

    fun report(comparison: String, similarity: Double, result: String): String =
        listOf(comparison, "向量最小余弦 %.6f".format(similarity), result).joinToString("\n")

    fun summarize(rounds: List<Map<Int, PowerWindow>>): String {
        val pairs = rounds.mapNotNull { row ->
            val idle = row.getValue(0)
            val one = PowerPair(idle, row.getValue(1))
            val two = PowerPair(idle, row.getValue(2))
            if (one.perBatchMj == null || two.perBatchMj == null) null else one to two
        }
        return buildString {
            append("有效三窗对照 ${pairs.size}/${rounds.size} · 整机估计，反向积分置信度低")
            if (pairs.size < 2) {
                append("\n有效轮次不足，不判断节能效果")
                for (threads in 1..2) {
                    val durations = rounds.map { it.getValue(threads) }
                        .filter { it.batches > 0 && it.durationMs in (it.targetMs - 500)..(it.targetMs + 2000) }
                        .map { it.durationMs.toDouble() / it.batches }
                    if (durations.isNotEmpty()) {
                        append("\n$threads 线程 · 仅计时 %.1f ms/批".format(PowerComparison.median(durations)))
                    }
                }
                return@buildString
            }
            for (threads in 1..2) {
                val group = pairs.map { if (threads == 1) it.first else it.second }
                val delta = PowerComparison.median(group.map { it.deltaMw!! })
                val cost = PowerComparison.median(group.map { it.perBatchMj!! })
                val latency = PowerComparison.median(group.map { it.loaded.durationMs.toDouble() / it.loaded.batches })
                append("\n${threads} 线程 · 增量 %.1f mW · %.1f mJ/批 · %.1f ms/批".format(delta, cost, latency))
            }
            val savings = pairs.mapNotNull { (one, two) ->
                val base = two.perBatchMj!!
                val optimized = one.perBatchMj!!
                if (base <= 0 || optimized <= 0) null else 100 * (base - optimized) / base
            }
            if (savings.size < pairs.size) {
                append("\n存在非正增量，空闲基线可能受干扰，不计算总体节能率")
            } else {
                append("\n逐轮节能率 " + savings.joinToString { "%.1f%%".format(it) })
                if (savings.min() < 0 && savings.max() > 0) append(" · 方向不一致")
                val secondary = pairs.mapNotNull { (one, two) ->
                    val a = one.crossCheckMj ?: return@mapNotNull null
                    val b = two.crossCheckMj ?: return@mapNotNull null
                    if (a > 0 && b > 0) 100 * (b - a) / b else null
                }
                append("\n主通道 · 单线程相对双线程每批节能率中位数 %.1f%%，负值表示增加".format(PowerComparison.median(savings)))
                if (secondary.size == pairs.size) {
                    append("\n电流积分复核 " + secondary.joinToString { "%.1f%%".format(it) })
                    if (savings.zip(secondary).any { (a, b) -> a * b <= 0 }) {
                        append("\n计量通道方向不一致，不能判定稳定节能")
                    }
                } else if (pairs.any { it.first.loaded.targetMs >= 20000L }) {
                    append("\n双通道复核不足，不能判定稳定节能")
                }
            }
        }
    }

    suspend fun run(app: Context, rounds: Int, record: (List<BatteryPoint>, Int) -> Unit,
                    progress: (String) -> Unit, infer: suspend (Int) -> Unit): String {
        require(rounds == 3)
        val meter = PowerMeasurement(app)
        val details = mutableListOf<String>()
        val results = List(rounds) { i ->
            order(i).associateWith { threads ->
                val label = "第${i + 1}轮 " + if (threads == 0) "空闲" else "$threads 线程"
                progress("$label · 请保持前台与断电状态")
                delay(2000)
                val window = if (threads == 0) meter.window(record, ChannelAlignment.WINDOW_MS) else meter.window(record, ChannelAlignment.WINDOW_MS) {
                    val policy = PowerOptimizer.policy(app)
                    check(!policy.hot && !policy.lowMemory) { "高热或内存紧张，停止测试" }
                    infer(threads)
                }
                details += "$label · ${window.details}"
                window
            }
        }
        return summarize(results) + "\n完整电量计区间复核（电荷差 / 积分）" +
            ChannelAlignment.summary(results) + "\n" + details.joinToString("\n")
    }
}
