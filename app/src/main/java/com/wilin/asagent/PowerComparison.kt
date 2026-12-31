package com.wilin.asagent

internal data class PowerWindow(
    val samples: List<BatteryPoint>, val batches: Int, val details: String, val targetMs: Long = 10000L
) {
    val reading = DischargeAnalysis.analyze(samples, targetMs)
    val durationMs = samples.last().ms - samples.first().ms
}

internal data class PowerPair(val idle: PowerWindow, val loaded: PowerWindow) {
    val deltaMw: Double? get() {
        if (idle.reading.energyMwh == null || loaded.reading.energyMwh == null || loaded.batches <= 0) return null
        return requireNotNull(loaded.reading.powerMw) - requireNotNull(idle.reading.powerMw)
    }
    val crossCheckMj: Double? get() {
        val idleMw = idle.reading.crossCheckMw ?: return null
        val loadMw = loaded.reading.crossCheckMw ?: return null
        if (loaded.batches <= 0) return null
        return (loadMw - idleMw) * loaded.durationMs / (1000.0 * loaded.batches)
    }
    val perBatchMj get() = deltaMw?.let { it * loaded.durationMs / (1000.0 * loaded.batches) }
}

internal object PowerComparison {
    fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        return (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2
    }

    fun summary(rounds: List<PowerPair>): String {
        val valid = rounds.filter { it.deltaMw != null }
        val header = "有效配对 ${valid.size}/${rounds.size}"
        if (valid.size < 2) return "$header · 有效轮次不足，不汇总差值"
        val diffs = valid.map { requireNotNull(it.deltaMw) }
        val costs = valid.map { requireNotNull(it.perBatchMj) }
        return "$header · 整机估计值，含后台负载，反向积分置信度低\n" +
            "配对功率差中位数 %.1f mW · 范围 %.1f 至 %.1f mW\n".format(median(diffs), diffs.min(), diffs.max()) +
            "每批增量中位数 %.1f mJ（45 条文本）".format(median(costs))
    }
}
