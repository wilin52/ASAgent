package com.wilin.asagent

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

internal class PlanStop(message: String, val malformed: Boolean = false) : Exception(message)

internal sealed interface Decision {
    data class Call(val action: AgentIntent.Action, val label: String) : Decision
    data class Ask(val text: String) : Decision
    data class Finish(val text: String) : Decision
    data object Time : Decision
}

internal class ExecutionBudget {
    private val seen = mutableSetOf<String>()
    var steps = 0
        private set
    var replans = 0
        private set
    private var questions = 0

    fun admit(label: String, question: Boolean = false) {
        val key = label.lowercase().filterNot { it.isWhitespace() || it in "，。！？,.!?" }
        if (!seen.add(if (question) "ask/$key" else "act/$key")) throw PlanStop("检测到重复步骤，已停止")
        if (question) {
            if (++questions > 2) throw PlanStop("已达到两次追问上限")
        } else {
            if (steps >= 5) throw PlanStop("已达到五步执行上限")
            steps++
        }
    }

    fun replan() {
        if (replans >= 2 || steps >= 5) throw PlanStop("已达到重规划或执行上限")
        replans++
    }
}

/** One goal, one bounded event history. Only observations, never model scratch text. */
internal class ReactSession(
    private val goal: String,
    val provider: String?,
    private val model: PlanningModel,
    private val decisionTimeoutMs: Long = 45_000,
    private val prior: String? = null
) {
    private val budget = ExecutionBudget()
    private val sequence by lazy { if (provider == null) AgentPlanner.sequence(goal) else null }
    private var cursor = 0
    private var repairUsed = false
    private var repairing = false
    private val history = JSONArray()
    private val events = mutableListOf<String>()
    val transcript get() = events.toList()
    private var unresolvedFailure = false
    private var pending: Decision? = null
    val step get() = budget.steps
    val summary get() = (goal.take(80) + " " + events.joinToString(" ")).trim()

    fun reply(text: String) {
        val ask = pending as? Decision.Ask ?: throw PlanStop("当前没有待补充的信息")
        if (text.length !in 1..256 || parseWeChatMessage(text) != null) throw PlanStop("请简短补充信息，不含微信草稿")
        history.put(JSONObject().put("question", ask.text).put("reply", text))
        events += ask.text + " · " + text
        pending = null
    }

    private fun observe(label: String, result: String) {
        history.put(JSONObject().put("step", label).put("observation", result))
        val display = when (result) {
            "launched" -> "已打开，外部结果待核对"
            "scheduled" -> "已登记"
            "unavailable" -> "工具不可用"
            else -> result
        }
        events += "$label · $display"
        if (result != "unavailable" && !unresolvedFailure) cursor++
        pending = null
    }

    fun accept(action: AgentIntent.Action, result: ToolResult) {
        val call = pending as? Decision.Call ?: throw PlanStop("没有待执行动作")
        if (call.action != action) throw PlanStop("执行参数已改变")
        unresolvedFailure = result is ToolResult.Unavailable
        when (result) {
            is ToolResult.Launched -> observe(call.label, "launched")
            is ToolResult.Scheduled -> observe(call.label, "scheduled")
            is ToolResult.Unavailable -> {
                observe(call.label, "unavailable")
                budget.replan()
            }
            else -> throw PlanStop(result.message)
        }
    }

    suspend fun next(time: suspend () -> String, trace: (String) -> Unit): Decision {
        check(pending == null)
        while (true) {
            val plan = sequence
            if (plan != null && cursor == plan.steps.size)
                return Decision.Finish("所有步骤均已受理，请核对执行记录")
            val clause = plan?.steps?.get(cursor)
            // Retain full records for the UI and cycle guard. Compact only the model input.
            val recent = if (clause != null && history.length() > 2) {
                JSONArray().put(history.get(history.length() - 2)).put(history.get(history.length() - 1))
            } else history
            trace("模型规划")
            val payload = JSONObject().put("prior", prior?.takeLast(120).takeIf { provider == null })
                .put("goal", if (clause != null) clause else goal).put("clause", clause)
                .put("history", recent).put("remaining", 5 - step)
                .put("repair", true.takeIf { repairing }).toString()
            if (provider == null && payload.length > 640) throw PlanStop("本地规划上下文过长，请缩短任务")
            repairing = false
            val raw = withTimeout(decisionTimeoutMs) { model.decide(payload, provider) }
            currentCoroutineContext().ensureActive()
            trace("校验规划")
            val decision = try {
                val decoded = AgentPlanner.decode(raw)
                if (provider == null) AgentPlanner.ground(decoded, clause ?: goal) else decoded
            } catch (e: PlanStop) {
                if (clause == null || repairUsed || !e.malformed) throw e
                repairUsed = true
                repairing = true
                continue
            }
            when (decision) {
                is Decision.Finish -> {
                    if (unresolvedFailure) throw PlanStop("工具不可用，未完成该操作")
                    if (clause != null) {
                        if (!repairUsed) {
                            repairUsed = true
                            repairing = true
                            continue
                        }
                        throw PlanStop("模型提前结束，已停止剩余步骤")
                    }
                    return decision
                }
                is Decision.Ask -> budget.admit(decision.text, question = true)
                is Decision.Call -> budget.admit(decision.label)
                Decision.Time -> {
                    budget.admit("当前时间")
                    trace("读取时间")
                    observe("当前时间", time())
                    continue
                }
            }
            pending = decision
            return decision
        }
    }
}
