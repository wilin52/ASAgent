package com.wilin.asagent

import android.app.ActivityManager
import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class PowerPolicy(
    val reason: String, val threads: Int, val idleMs: Long,
    val save: Boolean, val hot: Boolean, val lowMemory: Boolean,
    val percent: Int?, val charging: Boolean?
)

// The engine and its idle timer share the process lifetime. No polling or wake lock.
internal object PowerOptimizer {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val status = MutableStateFlow("尚未启动日常推理")
    val state = status.asStateFlow()
    @Volatile private var timer: Job? = null

    fun policy(context: Context): PowerPolicy {
        val power = context.getSystemService(PowerManager::class.java)
        val battery = context.getSystemService(BatteryManager::class.java)
        val percent = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val charging = battery?.isCharging
        val low = percent in 0..20 && charging == false
        val hot = Build.VERSION.SDK_INT >= 29 && (power?.currentThermalStatus ?: 0) >= PowerManager.THERMAL_STATUS_SEVERE
        val memory = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(memory)
        val save = power?.isPowerSaveMode == true || low
        val reason = when {
            memory.lowMemory -> "系统内存紧张"
            hot -> "高热"
            low -> "低电量"
            save -> "系统省电"
            else -> "常规"
        }
        val threads = when {
            hot || memory.lowMemory -> 1
            save -> 2
            else -> (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 4)
        }
        val idle = when {
            hot || memory.lowMemory -> 0L
            save -> 15_000L
            else -> 120_000L
        }
        if (memory.lowMemory || hot) trim(context)
        return PowerPolicy(reason, threads, idle, save, hot, memory.lowMemory, percent.takeIf { it in 0..100 }, charging)
    }

    // Both timer changes and cleanUp are serialized by LocalModelRuntime.engineMutex.
    fun begin(policy: PowerPolicy?) {
        timer?.cancel()
        timer = null
        status.value = if (policy == null) "独立评测中" else "${policy.reason} · ${policy.threads} 线程推理中"
    }

    fun idle(policy: PowerPolicy, release: suspend () -> Unit) {
        status.value = "${policy.reason} · ${policy.threads} 线程 · 空闲 ${policy.idleMs / 1000} 秒后卸载"
        timer = scope.launch {
            delay(policy.idleMs)
            release()
        }
    }

    fun trim(context: Context) {
        val pending = timer ?: return
        scope.launch {
            LocalModelRuntime.trimIfIdle(context.applicationContext) {
                if (timer !== pending) false else {
                    pending.cancel()
                    true
                }
            }
        }
    }

    fun unloaded() {
        timer = null
        status.value = "本地模型已释放"
    }
}
