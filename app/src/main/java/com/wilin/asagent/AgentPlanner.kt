package com.wilin.asagent

internal data class AgentPlan(val steps: List<String>, val index: Int = 0) {
    init {
        require(steps.size in 2..5 && steps.none { it.isBlank() } && index in steps.indices)
    }
    val current get() = steps[index]
    val hasNext get() = index < steps.lastIndex
    val containsDraft get() = steps.any { parseWeChatMessage(it) != null }
    fun next() = copy(index = index + 1)
}

internal object AgentPlanner {
    val dynamicPrefix = Regex("""^(?:请)?(?:帮我)?(智能规划|动态规划|云端规划|继续规划)[：:,，\s]*""")
    const val protocol = """你是手机助手。只返回一个JSON，选择用户要求的下一个未执行动作。不要解释。
导航到地点：{"action":"navigate","destination":"地点名","mode":"walk"}。步行walk，公交transit，骑车bike，驾车drive。只提取地点。
查附近：{"action":"nearby","keyword":"类别"}
打开微信乘车码：{"action":"ride_code"}，没有其他字段。
定时提醒：{"action":"reminder","minutes":整数,"task":"原文中提醒我之后的文字"}
查询时间：{"action":"time"}
仅在缺少必要信息时：{"action":"ask","text":"问题"}
所有要求已处理：{"action":"finish","text":"简短总结"}
按顺序一次只做一步。launched表示已打开，scheduled表示已登记，unavailable表示不可用。历史动作禁止重复。"""

    // Only track explicit sequences. Conditional branches and implicit goals
    // remain under model control and still share the same execution budget.
    fun sequence(goal: String): AgentPlan? {
        if (Regex("如果|若|否则|失败|不可用|打不开|不行|要是").containsMatchIn(goal)) return null
        return try {
            plan(goal)
        } catch (_: IllegalArgumentException) {
            throw PlanStop("请拆成最多五个完整步骤")
        }
    }

    private fun canonicalClause(text: String): String {
        val command = text.trim().trimEnd('。', '！', '？', '?')
        return when {
            Regex("^(?:请|帮我|请帮我)?(?:查|看|查询|告诉我|报)(?:一下|下|看)?(?:当前|现在的?|此刻的?)?时间$|^现在几点了?$").matches(command) ->
                "查询时间"
            Regex("^(?:请|帮我|请帮我)?(?:打开|出示|调出|显示)(?:一下)?(?:微信)?乘车码$").matches(command) ->
                "打开微信乘车码"
            else -> command
        }
    }

    // If a model echoes the entire navigation command, extract the destination
    // from that exact clause. Never infer a new destination from an unrelated turn.
    fun ground(decision: Decision, clause: String): Decision {
        val action = (decision as? Decision.Call)?.action as? AgentIntent.Navigate ?: return decision
        if (clause.any { it in "，,；;" } || clause.contains("附近")) return decision
        val parsed = AgentIntentParser.fromInstruction(clause) ?: return decision
        if (action.destination != clause && action.destination != parsed.destination) return decision
        val route = parsed.copy(mode = parseExplicitTravelMode(clause) ?: action.mode)
        return Decision.Call(route, route.mode.label() + "前往 " + route.destination)
    }

    // Supply a smaller model with the outstanding explicit clause. Implicit plans
    // still use the goal and observation history. Never send the expected test action.
    fun localInstruction(payload: String): String {
        val request = org.json.JSONObject(payload)
        val goal = request.getString("goal")
        val history = request.getJSONArray("history")
        val events = List(history.length()) { history.getJSONObject(it) }
        val observations = events.filter { it.has("observation") }
        val branch = Regex("""^(.+?)[，,]如果.+?(?:不可用|失败|打不开)(?:就|则|请)?(.+)$""").matchEntire(goal)
        val explicit = if (branch == null) sequence(goal) else null
        val failed = observations.lastOrNull()?.optString("observation") == "unavailable"
        val focus = when {
            request.has("clause") -> request.getString("clause")
            branch != null && observations.isEmpty() -> branch.groupValues[1]
            branch != null && failed && observations.size == 1 -> branch.groupValues[2]
            explicit != null && !failed -> explicit.steps.getOrNull(observations.size)
            observations.isEmpty() -> goal
            else -> null
        }
        return buildString {
            if (request.has("prior")) appendLine("背景：" + request.getString("prior"))
            if (focus == null) {
                appendLine(goal)
                appendLine("已处理：" + history)
                append("还有未完成的下一步吗？没有则输出finish。")
            } else {
                val dependsOnHistory = Regex("刚才|那里|那边|上个|同一|改为|改成|之前|上一步").containsMatchIn(focus)
                val standaloneFallback = branch != null && failed && !dependsOnHistory
                if (events.isNotEmpty() && !standaloneFallback && (!request.has("clause") || dependsOnHistory || failed))
                    appendLine("历史：" + history)
                appendLine("当前要求：" + canonicalClause(focus))
                if (request.optBoolean("repair")) appendLine("上次输出无效，当前步骤尚未处理，不要提前结束。")
                val reply = events.lastOrNull()?.optString("reply").orEmpty()
                if (reply.isNotBlank()) appendLine("用户补充：" + reply)
                if (reply.isBlank() && Regex("先问|询问|问我").containsMatchIn(focus)) {
                    append("用户要求先提问，请用ask返回问题。")
                } else append("只输出当前动作JSON，参数沿用中文原文，不翻译。")
            }
        }
    }

    fun decode(raw: String): Decision {
        if (raw.length > 2048) throw PlanStop("规划响应过长")
        val clean = raw.trim().replaceFirst(Regex("""^<think>\s*</think>\s*"""), "")
        if (clean == "finish") return Decision.Finish("请核对执行记录")
        val json = try {
            val reader = org.json.JSONTokener(clean)
            (reader.nextValue() as org.json.JSONObject).also { require(reader.nextClean().code == 0) }
        } catch (_: Exception) { throw PlanStop("规划响应格式无效", malformed = true) }
        fun field(key: String, limit: Int = 128) = (json.opt(key) as? String)?.trim()
            ?.takeIf { it.length in 1..limit && it.none(Char::isISOControl) }
            ?: throw PlanStop("规划参数无效")
        if (field("action") in setOf("query_time", "get_time", "current_time")) json.put("action", "time")
        val verb = field("action")
        if (verb in setOf("bike", "walk", "drive", "transit") && !json.has("mode") && json.has("destination")) {
            json.put("action", "navigate").put("mode", verb)
        }
        val action = field("action")
        val fields = when (action) {
            "ask", "finish" -> setOf("text")
            "nearby" -> setOf("keyword")
            "navigate" -> setOf("destination", "mode")
            "reminder" -> setOf("task", "minutes")
            else -> emptySet()
        }
        if (json.keys().asSequence().any { it != "action" && it !in fields })
            throw PlanStop("规划包含额外参数")
        return when (action) {
            "ask" -> Decision.Ask(field("text"))
            "finish" -> Decision.Finish(if (json.has("text")) field("text", 512) else "请核对执行记录")
            "time" -> Decision.Time
            "ride_code" -> Decision.Call(AgentIntent.RideCode, "打开微信乘车码")
            "nearby" -> Decision.Call(AgentIntent.Nearby(field("keyword", 40)), "附近搜索 · " + field("keyword"))
            "navigate" -> {
                field("destination")
                if (field("mode") == "bus") json.put("mode", "transit")
                val route = AgentIntentParser.fromModel(json.toString()) as? AgentIntent.Navigate
                    ?: throw PlanStop("导航参数无效")
                Decision.Call(route, route.mode.label() + "前往 " + route.destination)
            }
            "reminder" -> {
                val original = field("task")
                val prefix = Regex("""^([0-9零〇一二三四五六七八九十]+)分钟后提醒我(.+)$""").matchEntire(original)
                if (prefix != null && parseChineseNumber(prefix.groupValues[1]) == json.optInt("minutes"))
                    json.put("task", prefix.groupValues[2])
                val reminder = AgentIntentParser.fromModel(json.toString()) as? AgentIntent.Reminder
                    ?: throw PlanStop("提醒参数无效")
                Decision.Call(reminder, reminder.minutes.toString() + " 分钟后提醒 " + reminder.task)
            }
            else -> throw PlanStop("规划器请求了不支持的工具")
        }
    }

    private val separator = Regex("""[，,。]?\s*(?:然后再?|接着|最后|之后再|[；;]|[，,]\s*再|再(?=去|导航|打开|设置|给|搜索|提醒|改成|步行|骑车|开车|[0-9一二三四五六七八九十半]+(?:分钟|小时)))\s*[，,]?\s*""")
    private val prefix = Regex("^(?:请)?(?:帮我)?先(?:帮我)?")

    // A message body can contain commands. Keep the whole remaining draft together.
    fun plan(input: String): AgentPlan? {
        val text = input.replaceFirst(prefix, "")
        val parts = mutableListOf<String>()
        var start = 0
        var quote: Char? = null
        val quotes = mapOf('“' to '”', '「' to '」', '"' to '"', '‘' to '’')
        var cursor = 0
        for (match in separator.findAll(text)) {
            while (cursor < match.range.first) {
                val ch = text[cursor++]
                if (quote == null) quote = quotes[ch] else if (ch == quote) quote = null
            }
            if (quote != null || match.range.first == start) continue
            val step = text.substring(start, match.range.first).trim()
            if (parseWeChatMessage(step) != null) break
            if (step.isBlank()) continue
            parts += step
            start = match.range.last + 1
        }
        if (parts.isEmpty()) return null
        parts += text.substring(start).trim()
        require(parts.size <= 5 && parts.none { it.isBlank() }) { "请拆成 2 至 5 个完整步骤" }
        return AgentPlan(parts)
    }
}
