package com.wilin.asagent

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

    @Synchronized
    fun startSession(context: Context, title: String): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val id = System.currentTimeMillis().toString()
        val session = JSONObject().put("id", id).put("title", title.ifBlank { "助手任务" }).put("startedAt", System.currentTimeMillis()).put("log", "")
        val index = runCatching { JSONArray(prefs.getString(INDEX, "[]")) }.getOrElse { JSONArray() }
        index.put(session)
        while (index.length() > 80) index.remove(0)
        prefs.edit().putString(INDEX, index.toString()).putString(ACTIVE, id).commit()
        add(context, "任务开始：${title.ifBlank { "助手任务" }}")
        return id
    }

    @Synchronized
    fun add(context: Context, message: String) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (prefs.getString("last_message", null) == message && now - prefs.getLong("last_time", 0) < 1500) return
        val id = prefs.getString(ACTIVE, null) ?: startSession(context, message)
        val index = runCatching { JSONArray(prefs.getString(INDEX, "[]")) }.getOrElse { JSONArray() }
        val stamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date(now))
        for (i in index.length() - 1 downTo 0) {
            val item = index.optJSONObject(i) ?: continue
            if (item.optString("id") == id) {
                val lines = (item.optString("log").lines().filter(String::isNotBlank) + "$stamp  $message").takeLast(150)
                item.put("log", lines.joinToString("\n"))
                item.put("updatedAt", now)
                break
            }
        }
        prefs.edit().putString(INDEX, index.toString()).putString("last_message", message).putLong("last_time", now).commit()
    }

    fun sessions(context: Context): List<RunSession> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val index = runCatching { JSONArray(prefs.getString(INDEX, "[]")) }.getOrElse { JSONArray() }
        return (index.length() - 1 downTo 0).mapNotNull { i ->
            index.optJSONObject(i)?.let { RunSession(it.optString("id"), it.optString("title"), it.optLong("startedAt"), it.optString("log").ifBlank { "暂无日志" }) }
        }
    }

    fun read(context: Context): String = sessions(context).joinToString("\n\n") { "${it.title}\n${it.log}" }.ifBlank { "暂无日志" }

    fun clear(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(INDEX).remove(ACTIVE).apply()
    }
}
