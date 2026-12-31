package com.wilin.asagent

import androidx.core.content.edit
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class Feedback(
    val id: String,
    val input: String,
    val source: String,
    val original: String,
    val expected: AgentIntent,
    val corrected: Boolean,
    val included: Boolean
) {
    fun toCase() = EvaluationCase(id, input, expected)
}

internal fun AgentIntent.labelJson(): JSONObject = when (this) {
    is AgentIntent.Navigate -> JSONObject().put("action", "navigate")
        .put("destination", destination).put("mode", mode.name.lowercase())
    is AgentIntent.Reminder -> JSONObject().put("action", "reminder")
        .put("task", task).put("minutes", minutes)
    is AgentIntent.Answer -> JSONObject().put("action", "answer").put("text", "任意非空回答")
    else -> error("该意图无法作为模型评测标签")
}

internal fun AgentIntent.feedbackLabel(): String = when (this) {
    is AgentIntent.Navigate -> "导航 · $destination · ${mode.label()}"
    is AgentIntent.Reminder -> "提醒 · ${minutes} 分钟后 · $task"
    is AgentIntent.Answer -> "一般回答"
    else -> "未解析"
}

internal class FeedbackManager(context: Context) {
    private val prefs = context.getSharedPreferences("agent_feedback", Context.MODE_PRIVATE)
    private val current = MutableStateFlow(load())
    val entries = current.asStateFlow()

    fun save(input: String, source: RouteSource?, original: AgentIntent, expected: AgentIntent, included: Boolean) {
        require(input.isNotBlank() && input.length <= 512)
        val label = expected.labelJson()
        val corrected = original is AgentIntent.Invalid || original.labelJson().toString() != label.toString()
        val old = current.value.firstOrNull { it.input == input }
        val id = if (old?.expected?.labelJson()?.toString() == label.toString()) old.id
            else "user-" + UUID.randomUUID().toString().take(12)
        val item = Feedback(id, input, source?.label.orEmpty(), original.feedbackLabel(), expected, corrected, included)
        persist((listOf(item) + current.value.filterNot { it.input == input }).take(50))
    }

    fun include(id: String, value: Boolean) = persist(current.value.map {
        if (it.id == id) it.copy(included = value) else it
    })

    fun remove(id: String) = persist(current.value.filterNot { it.id == id })
    fun clear() = persist(emptyList())

    private fun persist(entries: List<Feedback>) {
        val array = JSONArray()
        entries.forEach {
            array.put(JSONObject().put("id", it.id).put("input", it.input).put("original", it.original)
                .put("source", it.source).put("expected", it.expected.labelJson())
                .put("corrected", it.corrected).put("included", it.included))
        }
        prefs.edit { putString("entries", array.toString()) }
        current.value = entries
    }

    private fun load(): List<Feedback> = runCatching {
        val rows = JSONArray(prefs.getString("entries", "[]"))
        (0 until rows.length()).mapNotNull { index ->
            val row = rows.getJSONObject(index)
            val expected = AgentIntentParser.fromModel(row.getJSONObject("expected").toString())
            if (expected is AgentIntent.Invalid) return@mapNotNull null
            Feedback(row.getString("id"), row.getString("input"), row.getString("source"),
                row.getString("original"), expected, row.getBoolean("corrected"), row.getBoolean("included"))
        }
    }.getOrDefault(emptyList())
}
