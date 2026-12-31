package com.wilin.asagent

import android.content.Context
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal object CloudProviders {
    val endpoints = mapOf(
        "Codex" to "https://api.openai.com/v1/chat/completions",
        "Gemini" to "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions",
        "DeepSeek" to "https://api.deepseek.com/chat/completions",
        "MiniMax" to "https://api.minimax.io/v1/chat/completions"
    )

    fun accepts(provider: String, endpoint: String) = endpoints[provider] == endpoint
}

internal interface ModelGateway {
    fun hasLocal(): Boolean = true
    suspend fun local(text: String): String?
    suspend fun cloud(text: String, provider: String): String
}

internal class MissingConfig(val provider: String) : Exception()

internal fun interface PlanningModel {
    suspend fun decide(payload: String, cloudProvider: String?): String
}

internal class AndroidModelGateway(private val context: Context, private val monitor: PerformanceMonitor) : ModelGateway, PlanningModel {
    override fun hasLocal() = LocalModelRuntime.isInstalled(context)

    override suspend fun local(text: String) = withContext(Dispatchers.IO) {
        if (LocalModelRuntime.isInstalled(context)) LocalModelRuntime.classify(context, text, report = monitor::record) else null
    }

    override suspend fun decide(payload: String, cloudProvider: String?): String {
        if (cloudProvider != null) return request(payload, cloudProvider, AgentPlanner.protocol)
        return withContext(Dispatchers.IO) {
            if (!hasLocal()) throw PlanStop("请先下载本地 Qwen3，或明确使用云端规划")
            LocalModelRuntime.classify(context, AgentPlanner.localInstruction(payload),
                systemPrompt = AgentPlanner.protocol, report = monitor::record)
        }
    }

    override suspend fun cloud(text: String, provider: String) = request(text, provider, null)

    private suspend fun request(text: String, provider: String, system: String?) = withContext(Dispatchers.IO) {
        val config = ModelConfigStore(context).use { it.load(provider) }
        if (config == null || config.apiKey.isBlank()) throw MissingConfig(provider)
        if (!CloudProviders.accepts(provider, config.endpoint)) throw MissingConfig(provider)
        val connection = URL(config.endpoint).openConnection() as HttpURLConnection
        try {
            askCloud(connection, config, text, system)
        } finally {
            connection.disconnect()
        }
    }
}

private fun askCloud(connection: HttpURLConnection, config: ModelConfig, instruction: String, system: String?): String {
    connection.instanceFollowRedirects = false
    connection.requestMethod = "POST"
    connection.connectTimeout = 15_000
    connection.readTimeout = 30_000
    connection.doOutput = true
    connection.setRequestProperty("Authorization", "Bearer ${config.apiKey}")
    connection.setRequestProperty("Content-Type", "application/json")
    val body = JSONObject().put("model", config.model)
        .put("messages", org.json.JSONArray()
            .put(JSONObject().put("role", "system").put("content", system ?: "你是 AS 手机助手的意图分析器。只输出单个 JSON 对象，不要 Markdown 或额外文字。用户明确想去某个地点、问怎么走或要求导航时，输出 {\"action\":\"navigate\",\"destination\":\"地点名称\",\"mode\":\"drive|transit|walk|bike\"}，destination 只保留地点名，去掉‘我现在要去’‘我应该走’‘我应该怎么走’‘我应该怎么坐地铁’等口语措辞。出行方式明确说公交或地铁时 mode=transit，说步行时 mode=walk，说骑行/自行车时 mode=bike；其他情况默认 mode=drive。其他请求输出 {\"action\":\"answer\",\"text\":\"简短中文回答\"}。客户端收到 navigate 后会自动打开高德并按指定方式规划；地图中的同名地点由用户确认。微信消息草稿仍需用户核对并手动发送。"))
            .put(JSONObject().put("role", "user").put("content", instruction)))
        .put("stream", false).toString()
    connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
    check(connection.responseCode in 200..299) { "HTTP ${connection.responseCode}" }
    val stream = connection.inputStream
    val response = stream.bufferedReader().use { it.readText() }
    val json = JSONObject(response)
    return json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content")
        ?.takeIf { it.isNotBlank() } ?: "模型没有返回文本"
}
