package com.wilin.asagent

import androidx.core.content.edit
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class RunSession(val id: String, val title: String, val startedAt: Long, val log: String)

object AgentDebugLog {
    private const val PREFS = "agent_debug_log"
    private const val INDEX = "session_index"
    private const val ACTIVE = "active_session"

    private val formatter = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private const val LINES = "lines."

    @Synchronized
    fun startSession(context: Context, title: String, id: String = System.currentTimeMillis().toString()): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val session = JSONObject().put("id", id).put("title", title.ifBlank { "助手任务" }).put("startedAt", System.currentTimeMillis()).put("log", "")
        val index = runCatching { JSONArray(prefs.getString(INDEX, "[]")) }.getOrElse { JSONArray() }
        index.put(session)
        val message = "任务开始：${title.ifBlank { "助手任务" }}"
        val now = System.currentTimeMillis()
        prefs.edit {
            while (index.length() > 80) {
                val old = index.remove(0) as? JSONObject
                if (old != null) remove(LINES + old.optString("id"))
            }
            putString(INDEX, index.toString()).putString(ACTIVE, id)
                .putString(LINES + id, "${formatter.format(Date(now))}  $message")
                .putString("last_message", message).putLong("last_time", now)
        }
        return id
    }

    @Synchronized
    fun add(context: Context, message: String) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (prefs.getString("last_message", null) == message && now - prefs.getLong("last_time", 0) < 1500) return
        val id = prefs.getString(ACTIVE, null) ?: startSession(context, message)
        val existing = prefs.getString(LINES + id, null) ?: sessions(context)
            .firstOrNull { it.id == id }?.log.orEmpty()
        val lines = (existing.lines().filter(String::isNotBlank) + "${formatter.format(Date(now))}  $message").takeLast(150)
        prefs.edit {
            putString(LINES + id, lines.joinToString("\n"))
            putString("last_message", message)
            putLong("last_time", now)
        }
    }

    fun sessions(context: Context): List<RunSession> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val index = runCatching { JSONArray(prefs.getString(INDEX, "[]")) }.getOrElse { JSONArray() }
        return (index.length() - 1 downTo 0).mapNotNull { i ->
            index.optJSONObject(i)?.let { RunSession(it.optString("id"), it.optString("title"), it.optLong("startedAt"), (prefs.getString(LINES + it.optString("id"), null) ?: it.optString("log")).ifBlank { "暂无日志" }) }
        }
    }

    fun read(context: Context): String = sessions(context).joinToString("\n\n") { "${it.title}\n${it.log}" }.ifBlank { "暂无日志" }

    @Synchronized
    fun clear(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { clear() }
    }
}
