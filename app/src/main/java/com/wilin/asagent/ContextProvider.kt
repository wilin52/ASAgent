package com.wilin.asagent

import androidx.core.content.edit
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class NetworkState(val label: String) {
    OFFLINE("无默认网络"), UNKNOWN("网络未验证"), WIFI("Wi-Fi"),
    CELLULAR("移动网络"), OTHER("其他网络")
}

internal data class Situation(
    val time: String,
    val network: NetworkState,
    val metered: Boolean?,
    val battery: String,
    val power: PowerPolicy,
    val location: String,
    val motion: String
) {
    fun answer(text: String): String? = when (text.trimEnd('。', '？', '?', '！', '!')) {
        "现在几点", "现在几点了", "今天几号", "今天星期几" -> time
        "现在什么网络", "当前网络", "网络状态" -> network.label
        "还剩多少电", "电量还有多少", "当前电量" -> battery
        "我在哪里", "我现在在哪", "我现在在哪里", "当前位置" -> location
        "我在移动吗", "当前移动状态" -> motion
        else -> null
    }
}

internal class ContextProvider(private val app: Context) {
    private val settings = app.getSharedPreferences("context_options", Context.MODE_PRIVATE)
    var locationEnabled: Boolean
        get() = settings.getBoolean("coarse", false)
        set(value) { settings.edit { putBoolean("coarse", value) } }

    suspend fun capture(): Situation = withContext(Dispatchers.IO) {
        val power = PowerOptimizer.policy(app)
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val network = runCatching {
            val active = cm?.activeNetwork ?: return@runCatching NetworkState.OFFLINE
            val caps = cm.getNetworkCapabilities(active) ?: return@runCatching NetworkState.UNKNOWN
            when {
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> NetworkState.UNKNOWN
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkState.WIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkState.CELLULAR
                else -> NetworkState.OTHER
            }
        }.getOrDefault(NetworkState.UNKNOWN)
        val metered = if (network == NetworkState.OFFLINE) null else runCatching { cm?.isActiveNetworkMetered }.getOrNull()
        val battery = listOfNotNull(power.percent?.let { "电量 $it%" },
            power.charging?.let { if (it) "正在充电" else "未充电" }).joinToString(" · ").ifBlank { "电量未知" }
        val (location, motion) = lastFix()
        Situation(SimpleDateFormat("MM月dd日 EEEE HH:mm", Locale.CHINA).format(Date()),
            network, metered, battery, power, location, motion)
    }

    private fun lastFix(): Pair<String, String> {
        val unknown = "移动状态未知"
        if (!locationEnabled) return "粗略位置已关闭，可在情景感知中开启" to unknown
        if (app.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED)
            return "未授予粗略位置权限" to unknown
        val manager = app.getSystemService(LocationManager::class.java)
        val fix = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { runCatching { manager?.getLastKnownLocation(it) }.getOrNull() }
            .maxByOrNull { it.elapsedRealtimeNanos } ?: return "暂无位置缓存" to unknown
        val age = (SystemClock.elapsedRealtimeNanos() - fix.elapsedRealtimeNanos) / 1_000_000L
        if (age !in 0L..600_000L) return "位置缓存已过期" to unknown
        val motion = when {
            !fix.hasSpeed() || age > 60_000L -> unknown
            fix.speed >= 2f -> "近期位置显示设备可能在移动"
            else -> "近期位置未显示明显移动"
        }
        return String.format(Locale.CHINA, "粗略纬度、经度 (%.2f, %.2f) · %d 分钟前",
            fix.latitude, fix.longitude, age / 60_000L) to motion
    }
}
