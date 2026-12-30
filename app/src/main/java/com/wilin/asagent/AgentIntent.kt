package com.wilin.asagent

import org.json.JSONObject

/** A validated action the agent may route to an Android tool. */
sealed interface AgentIntent {
    sealed interface Action : AgentIntent
    data class Nearby(val keyword: String) : Action
    data class Alarm(val request: AlarmRequest) : Action
    data class Draft(val contact: String, val message: String) : Action
    data object RideCode : Action
    data class OpenApp(val name: String, val packageName: String) : Action
    data class Navigate(val destination: String, val mode: TravelMode) : Action
    data class PlaceChoices(val options: List<Navigate>, val aliases: List<String>, val literal: Navigate) : AgentIntent
    data class Answer(val text: String) : AgentIntent
    data class Reminder(val task: String, val minutes: Long) : Action
    data class Invalid(val reason: String) : AgentIntent
}

enum class TravelMode { DRIVE, TRANSIT, WALK, BIKE }

/** Shared, deterministic decoding for local and cloud model responses. */
object AgentIntentParser {
    fun fromInstruction(text: String): AgentIntent.Navigate? {
        val destination = parseNavigationDestination(text) ?: return null
        return AgentIntent.Navigate(destination, parseExplicitTravelMode(text) ?: TravelMode.DRIVE)
    }

    fun fromModel(raw: String): AgentIntent {
        val json = parseLocalActionObject(raw)
            ?: return AgentIntent.Invalid("模型没有返回有效 JSON 对象")
        return when (json.optString("action")) {
            "navigate" -> {
                val destination = cleanDestination(json.string("destination"))
                if (destination.isBlank() || destination.length > 128) AgentIntent.Invalid("导航目的地无效")
                else if (json.has("mode") && json.string("mode") !in setOf("drive", "walk", "bike", "transit"))
                    AgentIntent.Invalid("交通方式无效")
                else AgentIntent.Navigate(destination, TravelMode.valueOf(json.optString("mode", "drive").uppercase()))
            }
            "answer" -> json.string("text").trim().takeIf(String::isNotBlank)
                ?.let(AgentIntent::Answer) ?: AgentIntent.Invalid("回答内容为空")
            "reminder" -> {
                val task = json.string("task").trim()
                val minutes = (json.opt("minutes") as? Number)?.toString()?.toLongOrNull() ?: -1L
                if (task.isBlank() || minutes !in 1L..9999L) AgentIntent.Invalid("提醒参数无效")
                else AgentIntent.Reminder(task, minutes)
            }
            else -> AgentIntent.Invalid("不支持的 action")
        }
    }
}

fun TravelMode.label(): String = when (this) {
    TravelMode.DRIVE -> "驾车"
    TravelMode.TRANSIT -> "公交/地铁"
    TravelMode.WALK -> "步行"
    TravelMode.BIKE -> "骑行"
}

fun parseNavigationDestination(text: String): String? {
    val normalized = text.trim()
    val destination = Regex(
        "^(?:请|帮我|请帮我)?(?:我现在|我|现在)?(?:想|要|应该|该)?(?:怎么|如何)?" +
            "(?:步行|走路|骑行|骑车|开车|驾车|自驾|(?:坐|搭|乘坐|乘)?(?:公交车?|地铁)|带我)?" +
            "(?:导航到|去往|去)(.+)$"
    ).matchEntire(normalized)?.groupValues?.get(1) ?: return null
    return cleanDestination(destination).takeIf { it.isNotBlank() && it.length <= 128 }
}

internal fun parseExplicitTravelMode(text: String): TravelMode? {
    val value = text.replace("地铁站", "").replace("公交车站", "").replace("公交站", "")
    return when {
        listOf("公交", "地铁", "公交车", "公共交通", "坐车").any(value::contains) -> TravelMode.TRANSIT
        listOf("骑行", "骑车", "自行车").any(value::contains) -> TravelMode.BIKE
        listOf("步行", "走路", "徒步").any(value::contains) -> TravelMode.WALK
        listOf("驾车", "开车", "自驾").any(value::contains) -> TravelMode.DRIVE
        else -> null
    }
}

/** Returns the POI category for an explicit nearby-search command. */
fun parseNearbyPoiRequest(text: String): String? {
    val normalized = text.trim().trimEnd('。', '！', '!', '?', '？')
    if (!listOf("附近", "周边", "离我近").any(normalized::contains)) return null
    val query = normalized
        .replace(Regex("^(打开高德(地图)?|在高德(地图)?里?|帮我|请|帮我打开)+"), "")
        .replace(Regex("^(搜索|查找|找一下|找)"), "")
        .replace(Regex("^(附近|周边)(的)?"), "")
        .replace(Regex("(附近|周边)(的)?"), "")
        .replace(Regex("^(搜索|查找|找一下|找)"), "")
        .trim()
    return query.takeIf { it.isNotBlank() && it.length <= 40 }
}

private fun parseLocalActionObject(raw: String): JSONObject? = runCatching {
    val start = raw.indexOf('{')
    val end = raw.lastIndexOf('}')
    if (start < 0 || end <= start) null else JSONObject(raw.substring(start, end + 1))
}.getOrNull()

private fun cleanDestination(destination: String): String = destination.trim().replace(
    Regex("(?:(?:应该|我该|我应该)?(?:坐|乘|搭)?(?:哪路|几路)公交车?|怎么坐(?:公交车?|地铁|公共交通)|我应该(?:怎么走|如何走|走|怎么去|如何去|怎么坐(?:地铁|公交车?|公共交通))|我该(?:怎么走|如何走|走|怎么坐(?:地铁|公交车?))|应该(?:怎么走|如何走|走|怎么去|怎么坐(?:地铁|公交车?|公共交通))|(?:坐|乘|搭)?(?:地铁|公交车?|公共交通)(?:怎么走|路线|怎么去)?|怎么走|怎么去|怎么过去|路线怎么走)[。！？!?]*$"), ""
).trim().trimEnd('。', '！', '!', '?', '？')

private fun JSONObject.string(key: String) = (opt(key) as? String).orEmpty()
