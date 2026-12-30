package com.wilin.asagent

internal enum class RouteSource(val label: String) {
    CONTEXT("设备情景"), OFFLINE("设备离线"), SEMANTIC("记忆候选"), RULE("本地规则"), MEMORY("地点别名"), FOLLOW_UP("近期路线"), POWER("省电模式"),
    LOW_MEMORY("内存紧张"), LOW_MEMORY_CLOUD("内存紧张 · 云端"),
    THERMAL("高热 · 导航规则"), HOT_CLOUD("高热 · 云端"), SAVE_CLOUD("省电 · 云端"),
    COMPLEX("复杂请求 · 云端"), LOCAL_RETRY("云端回退本地"),
    LOCAL("本地模型"), FALLBACK("导航规则兜底"), CLOUD("云端模型")
}

internal class AgentOrchestrator(models: ModelGateway, private val retriever: MemoryRetriever = MemoryRetriever()) {
    private val router = ModelRouter(models)

    suspend fun resolve(
        text: String,
        provider: String,
        cloudOnly: Boolean,
        context: TaskContext,
        trace: TraceManager? = null,
        progress: (RouteSource) -> Unit
    ): AgentIntent {
        if (!cloudOnly) {
            progress(RouteSource.RULE)
            context.situation?.answer(text)?.let {
                progress(RouteSource.CONTEXT)
                return AgentIntent.Answer(it)
            }
            parseWeChatMessage(text)?.let { return AgentIntent.Draft(it.first, it.second) }
            if (isRideCodeRequest(text)) return AgentIntent.RideCode
            parseAlarmRequest(text)?.let { return AgentIntent.Alarm(it) }
            context.followUp(text)?.let {
                progress(RouteSource.FOLLOW_UP)
                return it
            }

            val route = AgentIntentParser.fromInstruction(text)
            val home = Regex("^(?:请|帮我)?(?:带我|我要|我想)?回家[。！!？?]*$").matches(text)
            val memoryRoute = route ?: if (home) AgentIntent.Navigate("家", TravelMode.DRIVE) else null
            if (memoryRoute != null) {
                context.memory?.places?.get(memoryRoute.destination)?.let { place ->
                    progress(RouteSource.MEMORY)
                    return context.personalize(memoryRoute.copy(destination = place), text)
                }
            }
            parseNearbyPoiRequest(text)?.let { return AgentIntent.Nearby(it) }
            if (memoryRoute != null && context.memory?.places?.let { it.isNotEmpty() && memoryRoute.destination !in it.values } == true) {
                trace?.enter("地点向量检索")
                val hits = retriever.search(memoryRoute.destination, context)
                trace?.enter("候选处理与路由")
                if (hits.isNotEmpty()) {
                    progress(RouteSource.SEMANTIC)
                    val routes = hits.map { context.personalize(memoryRoute.copy(destination = it.destination), text) }
                    return AgentIntent.PlaceChoices(routes, hits.map { it.alias }, context.personalize(memoryRoute, text))
                }
            }
            return router.resolve(text, provider, false, context, route, trace, progress)
        }
        return router.resolve(text, provider, true, context, null, trace, progress)
    }

    fun execute(action: AgentIntent.Action, tool: Tool): ToolResult = tool.execute(action)
}
