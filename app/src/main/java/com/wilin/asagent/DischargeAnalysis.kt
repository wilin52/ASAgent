package com.wilin.asagent

import kotlin.math.abs

internal data class BatteryPoint(
    val ms: Long, val plugged: Int, val discharging: Boolean, val temp: Int,
    val voltageMv: Int, val currentUa: Int?, val chargeUah: Int?, val energyNwh: Long?,
    val completed: Int? = null
) {
    val mw: Double? get() = currentUa?.takeIf {
        it != 0 && it != Int.MIN_VALUE && voltageMv in 2000..10000
    }?.let { it.toDouble() * voltageMv / 1e6 }
}

internal data class Discharge(val reason: String, val powerMw: Double? = null, val energyMwh: Double? = null,
                       val crossCheckMw: Double? = null)

internal object DischargeAnalysis {
    fun analyze(points: List<BatteryPoint>, targetMs: Long = 10000L): Discharge {
        if (points.size < 2) return Discharge("采样不足")
        val duration = points.last().ms - points.first().ms
        val precise = targetMs >= 20000L
        val gapLimit = if (precise) 750L else 1500L
        if (duration !in (targetMs - 500)..(targetMs + 2000) ||
            (precise && points.size < 1 + targetMs * 9 / 2500) ||
            points.zipWithNext().any { (a,b) -> b.ms - a.ms !in 0..gapLimit })
            return Discharge("采样间隔异常，请保持前台重测")
        if (points.any { it.plugged != 0 || !it.discharging }) return Discharge("未持续断电放电")
        val charge = points.mapNotNull { it.chargeUah }
        val energy = points.mapNotNull { it.energyNwh }
        if (charge.zipWithNext().any { it.second > it.first } || energy.zipWithNext().any { it.second > it.first })
            return Discharge("剩余电量回升，数据不一致")

        // Require multiple independent counter updates before using a short-window delta.
        val hours = duration / 3600000.0
        val counter = when {
            energy.size == points.size && energy.distinct().size >= 3 ->
                Discharge("剩余能量差", energyMwh = (energy.first() - energy.last()) / 1e6)
            charge.size == points.size && charge.distinct().size >= 3 && points.all { it.voltageMv in 2000..10000 } ->
                Discharge("剩余电荷差", energyMwh = (charge.first() - charge.last()) * points.map { it.voltageMv }.average() / 1e6)
            else -> null
        }
        val valid = points.filter { it.mw != null }
        val changing = valid.map { it.currentUa }.distinct().size >= 3
        val consistent = valid.all { it.mw!! < 0 } || valid.all { it.mw!! > 0 }
        val usable = valid.size >= points.size * 0.8 && changing && consistent &&
            valid.first() == points.first() && valid.last() == points.last() &&
            valid.zipWithNext().all { (a,b) -> b.ms - a.ms <= gapLimit }
        val magnitude = if (usable) abs(valid.zipWithNext().sumOf { (a,b) ->
            (a.mw!! + b.mw!!) * 0.5 * (b.ms - a.ms)
        } / duration) else null
        if (precise && magnitude == null && (energy.size != points.size || energy.distinct().size < 3))
            return Discharge("长窗缺少稳定电流或独立能量计，拒绝估算")
        if (counter != null) {
            val mw = counter.energyMwh!! / hours
            if (magnitude != null && magnitude / mw !in 0.5..2.0) return Discharge("计量通道差异过大")
            return counter.copy(powerMw = mw, crossCheckMw = magnitude)
        }
        if (magnitude == null) return Discharge("电流缺失、冻结或方向不稳定，计量数据不足")
        if (valid.first().mw!! > 0) {
            // Some fuel gauges report positive discharging current. A single coarse drop
            // can confirm direction, but cannot provide a precise energy delta.
            val drop = if (charge.size == points.size) charge.first() - charge.last() else 0
            val integratedUah = valid.zipWithNext().sumOf { (a, b) ->
                (a.currentUa!!.toDouble() + b.currentUa!!) * 0.5 * (b.ms - a.ms)
            } / 3600000.0
            if (drop > 0 && integratedUah / drop in 0.5..2.0) {
                return Discharge("电量计下降，电流极性反向 · 低置信度积分", magnitude, magnitude * hours)
            }
            return Discharge("电流极性异常，仅供参考，不计算能耗", magnitude)
        }
        return Discharge("按时间积分", magnitude, magnitude * hours)
    }
}
