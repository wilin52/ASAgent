package com.wilin.asagent

import org.json.JSONObject

internal enum class DemoScenario(val title: String, val goal: String) {
    SEQUENCE("顺序执行", "先查时间，然后步行去西站，最后打开乘车码"),
    FALLBACK("失败重规划", "步行去西站，如果地图不可用就打开乘车码"),
    LOOP("循环保护", "步行去西站")
}

internal data class DemoFrame(val events: List<String>, val message: String, val done: Boolean)

/** A bounded, scripted walkthrough. No Context, provider credentials or AndroidTool. */
internal class AgentDemo(private val scenario: DemoScenario) {
    private val session = ReactSession(scenario.goal, null, PlanningModel { payload, provider ->
        check(provider == null)
        val data = JSONObject(payload)
        val history = data.getJSONArray("history")
        val observation = history.optJSONObject(history.length() - 1)?.optString("observation")
        when {
            data.optString("clause") == "查时间" -> """{"action":"time"}"""
            data.optString("clause") == "打开乘车码" || observation == "unavailable" ->
                """{"action":"ride_code"}"""
            observation == "launched" && scenario != DemoScenario.LOOP ->
                """{"action":"finish","text":"备选步骤已受理"}"""
            else -> """{"action":"navigate","mode":"walk","destination":"西站"}"""
        }
    })
    private var pending: Decision.Call? = null
    private var terminal: DemoFrame? = null
    private val tool = Tool { action ->
        if (scenario == DemoScenario.FALLBACK && action is AgentIntent.Navigate)
            ToolResult.Unavailable("模拟地图不可用")
        else ToolResult.Launched("模拟受理")
    }

    suspend fun advance(): DemoFrame {
        terminal?.let { return it }
        fun finish(text: String) = DemoFrame(session.transcript, text, true).also { terminal = it }
        return try {
            pending?.let { session.accept(it.action, tool.execute(it.action)) }
            pending = null
            when (val next = session.next({ "09:30（示例时间）" }) {}) {
                is Decision.Call -> {
                    pending = next
                    DemoFrame(session.transcript, next.label, false)
                }
                is Decision.Finish -> finish(next.text)
                else -> finish("演示脚本与决策不匹配")
            }
        } catch (stop: PlanStop) {
            finish(stop.message.orEmpty())
        }
    }
}
