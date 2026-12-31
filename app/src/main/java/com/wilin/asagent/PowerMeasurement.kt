package com.wilin.asagent

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.*
import android.os.health.SystemHealthManager
import androidx.annotation.RequiresApi
import kotlinx.coroutines.*

internal data class RailReading(val time: Long, val energy: Long)

@RequiresApi(35)
private suspend fun readRails(app: Context): Map<String, RailReading> {
    val service = app.getSystemService(SystemHealthManager::class.java) ?: return emptyMap()
    val list = CompletableDeferred<List<PowerMonitor>>()
    service.getSupportedPowerMonitors(app.mainExecutor) { list.complete(it) }
    val rails = list.await().filter { it.type == PowerMonitor.POWER_MONITOR_TYPE_MEASUREMENT }
    if (rails.isEmpty()) return emptyMap()
    val response = CompletableDeferred<PowerMonitorReadings>()
    service.getPowerMonitorReadings(rails, app.mainExecutor,
        object : OutcomeReceiver<PowerMonitorReadings, RuntimeException> {
            override fun onResult(result: PowerMonitorReadings) { response.complete(result) }
            override fun onError(error: RuntimeException) { response.completeExceptionally(error) }
        })
    val snapshot = response.await()
    return rails.associate { it.name to RailReading(snapshot.getTimestampMillis(it), snapshot.getConsumedEnergy(it)) }
}

internal class PowerMeasurement(private val app: Context) {
    private val battery = app.getSystemService(BatteryManager::class.java)

    private suspend fun rails() = try {
        if (Build.VERSION.SDK_INT >= 35) withTimeoutOrNull(1500) { readRails(app) }.orEmpty()
        else emptyMap()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyMap()
    } catch (_: LinkageError) {
        emptyMap()
    }

    private fun sample(): BatteryPoint {
        val intent = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val current = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        return BatteryPoint(
            SystemClock.elapsedRealtime(),
            intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1) ?: -1,
            intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) == BatteryManager.BATTERY_STATUS_DISCHARGING,
            intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1,
            intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1,
            current?.takeUnless { it == Int.MIN_VALUE },
            battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER)?.takeIf { it > 0 },
            battery?.getLongProperty(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER)?.takeIf { it > 0 && it != Long.MAX_VALUE }
        )
    }

    suspend fun awaitDischarge(timeoutMs: Long = 150_000L) {
        withTimeout(timeoutMs) {
            var consecutive = 0
            while (consecutive < 10) {
                val point = sample()
                consecutive = if (point.plugged == 0 && point.discharging) consecutive + 1 else 0
                delay(500)
            }
        }
    }

    suspend fun window(record: (List<BatteryPoint>, Int) -> Unit = { _, _ -> }, targetMs: Long = 10000L, load: (suspend () -> Unit)? = null): PowerWindow = coroutineScope {
        val before = rails()
        val completed = java.util.concurrent.atomic.AtomicInteger()
        val start = sample().copy(completed = 0)
        val points = mutableListOf(start)
        val sampler = launch(Dispatchers.IO) {
            val interval = if (targetMs >= 20000L) 250L else 500L
            var next = start.ms + interval
            while (isActive) {
                delay((next - SystemClock.elapsedRealtime()).coerceAtLeast(1))
                val point = sample().copy(completed = completed.get())
                points.add(point)
                // Skip missed ticks instead of generating back-to-back samples.
                next += ((point.ms - next).coerceAtLeast(0) / interval + 1) * interval
            }
        }
        val cpu = Process.getElapsedCpuTime()
        try {
            if (load == null) delay(targetMs)
            else while (SystemClock.elapsedRealtime() - start.ms < targetMs) {
                ensureActive()
                load()
                completed.incrementAndGet()
            }
        } finally {
            sampler.cancelAndJoin()
        }
        val cpuMs = Process.getElapsedCpuTime() - cpu
        val batches = completed.get()
        points.add(sample().copy(completed = batches))
        val elapsed = points.last().ms - start.ms
        val after = rails()
        val railPower = before.mapNotNull { (name, a) ->
            val b = after[name] ?: return@mapNotNull null
            if (a.energy < 0 || b.energy < a.energy || b.time <= a.time) null
            else name to (b.energy - a.energy).toDouble() / (b.time - a.time)
        }.sortedByDescending { it.second }.take(4)
        val supply = when {
            points.any { it.plugged < 0 } -> "供电未知"
            points.any { it.plugged != points.first().plugged } -> "供电变化"
            points.first().plugged > 0 -> "外接供电"
            else -> "未插电"
        }
        record(points.toList(), batches)
        val valid = points.mapNotNull { it.mw }
        val net = if (valid.size >= 2) "%.1f mW".format(valid.average()) else "不可用"
        val temp = points.last().temp.takeIf { it >= 0 }?.let { "${it / 10.0}℃" } ?: "未知"
        val chargeDelta = start.chargeUah?.let { first -> points.last().chargeUah?.minus(first) }
        val counter = chargeDelta?.let { "电量计变化 $it μAh" } ?: "无电量计读数"
        val result = DischargeAnalysis.analyze(points, targetMs)
        val warning = buildString {
            append(result.reason)
            result.powerMw?.let { append(" · 幅值 %.1f mW".format(it)) }
            result.energyMwh?.let { append(" · 估计放电 %.3f mWh".format(it)) }
        }
        val details = railPower.joinToString { (name, mw) -> "$name %.1f mW".format(mw) }
        val description = "$elapsed ms · CPU $cpuMs ms · $batches 批 · $temp\n" +
            "$supply · 原始均值 $net（${valid.size}/${points.size}）\n" +
            "$counter · ${if (points.all { it.discharging }) "持续放电" else "非持续放电"}\n硬件电源轨 " + details.ifEmpty { "不可用" } + "\n$warning"
        PowerWindow(points.toList(), batches, description, targetMs)
    }
}
