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
