package com.wilin.asagent

import android.os.SystemClock

internal data class TaskContext(
    val preferences: Preferences = Preferences(),
    val recent: AgentIntent.Navigate? = null,
    val powerSave: Boolean = false,
    val hot: Boolean = false,
    val adaptiveCloud: Boolean = false,
    val lowMemory: Boolean = false,
    val situation: Situation? = null
) {
    val memory get() = preferences.takeIf { it.enabled }

    fun followUp(text: String): AgentIntent? {
        val command = text.trimEnd('。', '！', '？', '?', '!')
        val mode = when (command) {
            "改成步行", "改为步行", "改成走路" -> TravelMode.WALK
            "改成公交", "改坐地铁", "改坐公交", "改为公交" -> TravelMode.TRANSIT
            "改成骑行", "改为骑行" -> TravelMode.BIKE
            "改成驾车", "改为驾车", "改成开车" -> TravelMode.DRIVE
            "再去那里", "重新导航" -> null
            else -> return null
        }
        val last = recent?.takeIf { memory != null }
            ?: return AgentIntent.Invalid("没有可用的近期路线，请说出目的地")
        return last.copy(mode = mode ?: last.mode)
    }

    fun personalize(route: AgentIntent.Navigate, text: String): AgentIntent.Navigate =
        route.copy(mode = parseExplicitTravelMode(text) ?: memory?.mode ?: route.mode)
}

internal class ContextEngine {
    private var lastPlan: String? = null
    private var planAt = 0L

    fun rememberPlan(summary: String) {
        lastPlan = summary.takeLast(200)
        planAt = SystemClock.elapsedRealtime()
    }

    fun priorPlan(): String? = lastPlan?.takeIf { SystemClock.elapsedRealtime() - planAt < 600_000L }

    fun clearPlan() { lastPlan = null }

    private var previous: AgentIntent.Navigate? = null
    private var launchedAt = 0L

    fun snapshot(preferences: Preferences, adaptiveCloud: Boolean, situation: Situation): TaskContext {
        if (!preferences.enabled) forget()
        else if (SystemClock.elapsedRealtime() - launchedAt >= 600_000L) previous = null
        val policy = situation.power
        return TaskContext(preferences, previous, policy.save, policy.hot, adaptiveCloud, policy.lowMemory, situation)
    }

    fun launched(route: AgentIntent.Navigate) {
        previous = route
        launchedAt = SystemClock.elapsedRealtime()
    }

    fun forget() {
        previous = null
        clearPlan()
    }
}
