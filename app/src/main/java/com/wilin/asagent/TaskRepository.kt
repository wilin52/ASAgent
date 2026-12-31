package com.wilin.asagent

import androidx.core.content.edit
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** A single unfinished task. A restored record is never directly executable. */
internal class TaskRepository(context: Context) {
    private val prefs = context.getSharedPreferences("agent_pending", Context.MODE_PRIVATE)

    // Only fields consumed by restore(). PLAN, PARSING and READY all recover
    // to the same confirmation screen when their payloads are identical.
    private data class Payload(
        val id: String, val input: String, val provider: String, val cloudOnly: Boolean,
        val plan: AgentPlan?, val restoredIntent: AgentIntent?
    )
    private data class Saved(val payload: Payload, val encoded: String, val time: Long)
    private var saved: Saved? = null

    fun save(task: AgentState) {
        if (task.dynamic || task.plan?.containsDraft == true || parseWeChatMessage(task.input) != null ||
            task.intent is AgentIntent.Draft || task.intent is AgentIntent.OpenApp) {
            clear()
            return
        }
        val now = System.currentTimeMillis()
        val payload = Payload(task.id, task.input, task.provider, task.cloudOnly, task.plan,
            task.intent.takeIf { it is AgentIntent.Navigate || it is AgentIntent.Reminder })
        val previous = saved
        if (previous != null && previous.payload == payload && now - previous.time in 0L..30000L &&
            !prefs.contains("dispatch") && prefs.getString("pending", null) == previous.encoded) return

        val record = JSONObject().put("version", 1).put("time", now)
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
        val encoded = record.toString()
        prefs.edit { remove("dispatch").putString("pending", encoded) }
        saved = Saved(payload, encoded, now)
    }

    // Flush a dispatch marker before interacting with Android. If the process dies after
    // this point we cannot know whether the external activity accepted the request.
    // KTX edit(commit = true) returns Unit. Dispatch requires the Boolean result.
    suspend fun markDispatch(id: String): Boolean = withContext(Dispatchers.IO) {
        prefs.edit().putString("dispatch", id).commit()
    }

    fun clear() {
        saved = null
        prefs.edit { clear() }
    }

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
