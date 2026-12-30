package com.wilin.asagent

import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal data class InferenceSample(
    val elapsedMs: Long,
    val loadMs: Long?,
    val firstMs: Long?,
    val cpuMs: Long,
    val pssKiB: Long,
    val thermalStatus: Int?,
    val success: Boolean
)

internal class PerformanceMonitor {
    private val history = MutableStateFlow<List<InferenceSample>>(emptyList())
    val samples = history.asStateFlow()

    fun record(sample: InferenceSample) {
        history.update { (it + sample).takeLast(50) }
    }

    fun clear() { history.value = emptyList() }

    // Called on the inference worker after acquiring the engine mutex.
    class Measurement {
        private val start = SystemClock.elapsedRealtime()
        private val cpu = Process.getElapsedCpuTime()
        private var load: Long? = null
        private var first: Long? = null

        fun loaded() { load = SystemClock.elapsedRealtime() - start }
        fun output() {
            if (first == null) first = SystemClock.elapsedRealtime() - start
        }

        fun finish(context: Context, success: Boolean): InferenceSample {
            val elapsed = SystemClock.elapsedRealtime() - start
            val cpuTime = Process.getElapsedCpuTime() - cpu
            val thermal = if (Build.VERSION.SDK_INT >= 29) {
                runCatching { context.getSystemService(PowerManager::class.java)?.currentThermalStatus }.getOrNull()
            } else null
            return InferenceSample(elapsed, load, first, cpuTime, Debug.getPss(), thermal, success)
        }
    }
}

internal fun List<InferenceSample>.summary(): String {
    if (isEmpty()) return "暂无本地推理样本"
    val times = map { it.elapsedMs }.sorted()
    val p95 = times[(95 * size - 1) / 100]
    val latest = last()
    val load = latest.loadMs?.let { "$it ms" } ?: "未记录"
    val first = latest.firstMs?.let { "$it ms" } ?: "无输出"
    return "共 $size 次 · 有输出 ${count { it.success }} 次 · 平均 ${times.average().toLong()} ms · P95 $p95 ms\n" +
        "最近一次  加载及提示词 $load · 首段 $first · 总计 ${latest.elapsedMs} ms\n" +
        "进程 CPU ${latest.cpuMs} ms · PSS ${latest.pssKiB / 1024} MiB · 热状态 ${latest.thermalStatus ?: "不可用"}"
}
