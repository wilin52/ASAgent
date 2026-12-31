package com.wilin.asagent

import kotlin.math.abs

/** Compare only complete fuel-gauge intervals inside a stable load window. */
internal object ChannelAlignment {
    const val WINDOW_MS = 45000L
    data class Reading(val gaugeMw: Double, val integratedMw: Double, val spanMs: Long, val completed: Int?) {
        val error get() = abs(integratedMw / gaugeMw - 1)
    }

    fun measure(window: PowerWindow): Reading? {
        val points = window.samples
        if (window.reading.energyMwh == null || points.any { it.chargeUah == null ||
                it.mw == null || it.discharging.not() || it.plugged != 0 }) return null
        if (points.any { (it.currentUa!! > 0) != (points.first().currentUa!! > 0) }) return null
        val edges = (1 until points.size).filter { points[it].chargeUah!! < points[it - 1].chargeUah!! }
        val precise = window.targetMs == WINDOW_MS
        if (edges.size < (if (precise) 4 else 3)) return null
        if (precise && (points.first().completed != 0 || points.last().completed != window.batches ||
            points.zipWithNext().any { (a, b) -> a.completed == null || b.completed == null ||
                b.completed < a.completed })) return null
        val segment = points.subList(edges.first(), edges.last() + 1)
        val span = segment.last().ms - segment.first().ms
        if (span < window.targetMs / 2) return null
        val drop = segment.first().chargeUah!! - segment.last().chargeUah!!
        val volts = segment.zipWithNext().sumOf { (a, b) ->
            (a.voltageMv + b.voltageMv) * 0.5 * (b.ms - a.ms)
        } / span
        val integral = segment.zipWithNext().sumOf { (a, b) ->
            (a.mw!! + b.mw!!) * 0.5 * (b.ms - a.ms)
        } / span
        val completed = if (precise) segment.last().completed!! - segment.first().completed!! else null
        if (window.batches > 0 && completed == 0) return null
        return Reading(drop * volts * 3.6 / span, abs(integral), span, completed)
    }

    fun summary(rounds: List<Map<Int, PowerWindow>>): String = buildString {
        val agreement = mutableListOf<Int>()
        val errors = mutableListOf<Double>()
        var complete = 0
        rounds.forEachIndexed { i, row ->
            val readings = row.mapValues { measure(it.value) }
            if (readings.values.any { it == null }) {
                append("\n第${i+1}轮 · 计量更新不足或采样异常")
                return@forEachIndexed
            }
            val data = readings.mapValues { requireNotNull(it.value) }
            errors += data.values.map { it.error }
            val maxError = data.values.maxOf { it.error }
            fun saving(power: (Reading) -> Double): Double? {
                fun cost(t: Int): Double {
                    val w = row.getValue(t)
                    if (w.batches <= 0) return Double.NaN
                    val reading = data.getValue(t)
                    val msPerBatch = if (reading.completed != null) reading.spanMs.toDouble() / reading.completed
                        else w.durationMs.toDouble() / w.batches
                    return (power(reading) - power(data.getValue(0))) * msPerBatch
                }
                val a = cost(1)
                val b = cost(2)
                return if (a > 0 && b > 0) 100 * (1 - a / b) else null
            }
            val gauge = saving { it.gaugeMw }
            val current = saving { it.integratedMw }
            if (data.getValue(1).completed != null) {
                append("\n单/双线程区间批数 ${data.getValue(1).completed}/${data.getValue(2).completed}")
            }
            append("\n第${i+1}轮 · 最大偏差 %.1f%%".format(maxError * 100))
            if (gauge != null && current != null) {
                complete++
                append(" · 对齐节能率 %.1f%% / %.1f%%".format(gauge, current))
                if (maxError <= 0.20 && gauge * current > 0) agreement += if (gauge > 0) 1 else -1
            } else append(" · 非正增量，不计算")
        }
        if (errors.isNotEmpty()) append("\n对齐偏差中位数 %.1f%%".format(100 * PowerComparison.median(errors)))
        append("\n可比 $complete/${rounds.size} · 同向且偏差≤20% ${agreement.size}/${rounds.size}")
        if (agreement.size < 2 || agreement.distinct().size != 1 || agreement.size != rounds.size)
            append(" · 不判定稳定节能")
    }
}
