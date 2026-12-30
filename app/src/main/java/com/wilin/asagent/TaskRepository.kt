package com.wilin.asagent

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** A single unfinished task. A restored record is never directly executable. */
internal class TaskRepository(context: Context) {
    private val prefs = context.getSharedPreferences("agent_pending", Context.MODE_PRIVATE)

    fun save(task: AgentState) {
        if (task.plan?.containsDraft == true || parseWeChatMessage(task.input) != null ||
            task.intent is AgentIntent.Draft || task.intent is AgentIntent.OpenApp) {
            clear()
            return
        }
        val record = JSONObject().put("version", 1).put("time", System.currentTimeMillis())
            .put("id", task.id).put("input", task.input).put("phase", task.phase.name)
            .put("provider", task.provider).put("cloudOnly", task.cloudOnly)
        task.plan?.let {
            record.put("steps", org.json.JSONArray(it.steps)).put("index", it.index)
        }
        when (val intent = task.intent) {
            is AgentIntent.Reminder -> record.put("task", intent.task).put("minutes", intent.minutes)
            is AgentIntent.Navigate -> record.put("destination", intent.destination).put("mode", intent.mode.name)
            else -> Unit
        }
        prefs.edit().remove("dispatch").putString("pending", record.toString()).apply()
    }

    // Flush a dispatch marker before interacting with Android. If the process dies after
    // this point we cannot know whether the external activity accepted the request.
    suspend fun markDispatch(id: String): Boolean = withContext(Dispatchers.IO) {
        prefs.edit().putString("dispatch", id).commit()
    }

    fun clear() { prefs.edit().clear().apply() }

    fun restore(): AgentState {
        val raw = prefs.getString("pending", null) ?: return AgentState()
        return runCatching {
            val record = JSONObject(raw)
            require(record.getInt("version") == 1)
            require(System.currentTimeMillis() - record.getLong("time") in 0L until 86_400_000L)
            require(record.getString("phase") in setOf("PARSING", "CONFIRM", "READY", "FAILED", "PLAN", "CONFIG"))
            val id = record.getString("id")
            val plan = record.optJSONArray("steps")?.let { steps ->
                require(steps.length() in 2..5)
                AgentPlan(List(steps.length()) { steps.getString(it) }, record.getInt("index"))
            }
            val uncertain = prefs.getString("dispatch", null) == (plan?.let { "$id/${it.index}" } ?: id)
            val intent = when {
                record.has("minutes") -> AgentIntent.Reminder(record.getString("task"), record.getLong("minutes"))
                record.has("destination") -> AgentIntent.Navigate(record.getString("destination"),
                    TravelMode.valueOf(record.getString("mode")))
                else -> null
            }
            val input = record.getString("input").ifBlank {
                require(intent is AgentIntent.Reminder)
                "${intent.minutes} 分钟后提醒我${intent.task}"
            }
            AgentState(
                id = id, input = input, intent = intent, plan = plan,
                phase = if (uncertain) Phase.UNKNOWN else Phase.RECOVERED,
                provider = record.getString("provider"), cloudOnly = record.getBoolean("cloudOnly"),
                status = when {
                    uncertain -> "任务可能已交给外部应用，请先核对执行结果。不会自动重试。"
                    intent is AgentIntent.Reminder -> "已恢复提醒，确认后从现在开始计时"
                    intent is AgentIntent.Navigate -> "已恢复路线，请确认后打开高德"
                    else -> "已恢复未完成的指令，重新解析后可能调用云端并执行操作"
                }
            )
        }.getOrElse {
            clear()
            AgentState()
        }
    }
}
