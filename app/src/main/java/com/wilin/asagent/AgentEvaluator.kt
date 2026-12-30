package com.wilin.asagent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

internal data class Metrics(
    val counts: Map<RouteSource, Int> = emptyMap(),
    val invalid: Int = 0,
    val totalMs: Long = 0,
    val tools: Int = 0,
    val accepted: Int = 0
) {
    val requests get() = counts.values.sum()
}

internal data class ReplayRow(
    val input: String, val expected: String, val actual: String, val passed: Boolean
)

internal class AgentEvaluator {
    private val current = MutableStateFlow(Metrics())
    val metrics = current.asStateFlow()

    fun resolved(source: RouteSource, elapsed: Long, valid: Boolean) {
        val m = current.value
        current.value = m.copy(
            counts = m.counts + (source to (m.counts.getOrDefault(source, 0) + 1)),
            totalMs = m.totalMs + elapsed,
            invalid = m.invalid + if (valid) 0 else 1
        )
    }

    fun executed(result: ToolResult) {
        val m = current.value
        val accepted = result is ToolResult.Launched || result is ToolResult.Scheduled
        current.value = m.copy(tools = m.tools + 1, accepted = m.accepted + if (accepted) 1 else 0)
    }

    fun reset() { current.value = Metrics() }

    private data class Sample(
        val input: String, val expected: AgentIntent, val source: RouteSource,
        val context: TaskContext = TaskContext(), val local: String? = null
    )

    // Each sample has its own synthetic context. No platform tools or production gateways.
    suspend fun replay(): List<ReplayRow> = withContext(Dispatchers.Default) {
        val station = AgentIntent.Navigate("兴东地铁站", TravelMode.TRANSIT)
        val walk = station.copy(mode = TravelMode.WALK)
        val prefs = Preferences(mode = TravelMode.TRANSIT, places = mapOf("公司" to station.destination))
        val personal = TaskContext(prefs)
        val offline = TaskContext(situation = Situation("12:00", NetworkState.OFFLINE, null, "电量未知",
            PowerPolicy("常规", 2, 120000L, false, false, false, null, null), "位置已关闭", "未知"))
        val samples = listOf(
            Sample("现在几点", AgentIntent.Answer("12:00"), RouteSource.CONTEXT, offline),
            Sample("你好", AgentIntent.Invalid("当前离线，无法调用云端，请联网后重试"), RouteSource.OFFLINE, offline),
            Sample("去办公室", AgentIntent.PlaceChoices(listOf(station), listOf("公司"),
                AgentIntent.Navigate("办公室", TravelMode.TRANSIT)), RouteSource.SEMANTIC, personal),
            Sample("去公司", station, RouteSource.MEMORY, personal),
            Sample("步行去公司", walk, RouteSource.MEMORY, personal),
            Sample("去公司", AgentIntent.Navigate("公司", TravelMode.DRIVE), RouteSource.FALLBACK,
                TaskContext(prefs.copy(enabled = false))),
            Sample("改成步行", walk, RouteSource.FOLLOW_UP, personal.copy(recent = station)),
            Sample("改成步行", AgentIntent.Invalid("没有可用的近期路线，请说出目的地"), RouteSource.FOLLOW_UP),
            Sample("去兴东地铁站", station, RouteSource.POWER, personal.copy(powerSave = true)),
            Sample("去兴东地铁站怎么坐公交", station, RouteSource.FALLBACK,
                local = """{"action":"answer","text":"请查询地图"}"""),
            Sample("步行去兴东地铁站", walk, RouteSource.LOCAL, personal,
                """{"action":"navigate","destination":"兴东地铁站","mode":"drive"}"""),
            Sample("给小林发消息我去公司", AgentIntent.Draft("小林", "我去公司"), RouteSource.RULE, personal),
            Sample("打开微信乘车码", AgentIntent.RideCode, RouteSource.RULE),
            Sample("搜索附近咖啡店", AgentIntent.Nearby("咖啡店"), RouteSource.RULE),
            Sample("早上七点半叫醒我", AgentIntent.Alarm(AlarmRequest(7, 30, null)), RouteSource.RULE),
            Sample("十分钟后提醒我喝水", AgentIntent.Reminder("喝水", 10), RouteSource.LOCAL,
                local = """{"action":"reminder","task":"喝水","minutes":10}"""),
            Sample("你好", AgentIntent.Answer("你好"), RouteSource.CLOUD, local = "{")
        )
        samples.map { sample ->
            var source = RouteSource.RULE
            val gateway = object : ModelGateway {
                override suspend fun local(text: String) = sample.local
                override suspend fun cloud(text: String, provider: String) = """{"action":"answer","text":"你好"}"""
            }
            val actual = try {
                AgentOrchestrator(gateway).resolve(sample.input, "", false, sample.context) { source = it }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                AgentIntent.Invalid(error.javaClass.simpleName)
            }
            ReplayRow(sample.input, "${sample.source.label} · ${sample.expected}", "${source.label} · $actual",
                actual == sample.expected && source == sample.source)
        }
    }
}
