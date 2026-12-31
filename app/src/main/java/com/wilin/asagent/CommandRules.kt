package com.wilin.asagent

internal fun isRideCodeRequest(text: String): Boolean {
    val normalized = text.replace(" ", "").lowercase()
    return normalized.contains("乘车码") && (normalized.contains("微信") || normalized.startsWith("打开"))
}

internal fun parseWeChatMessage(text: String): Pair<String, String>? {
    val normalized = text.trim().replaceFirst(Regex("^(?:请)?(?:帮我)?先(?:帮我)?"), "")
        .replace(Regex("^(?:请)?(?:打开|启动|进入)(?:一下)?微信[，,：:\\s]*"), "")
        .replace(Regex("^(?:请)?(?:用|通过|在)微信[，,：:\\s]*"), "")
    val match = Regex("^给(.+?)发(?:一句|一条|消息|微信)?(?:说)?[，,：:]?(.+)$").matchEntire(normalized) ?: return null
    val contact = match.groupValues[1].trim().removeSuffix("发").trim()
    val message = match.groupValues[2].trim().trimStart('：', ':', '，', ',')
    return if (contact.isNotBlank() && message.isNotBlank()) contact to message else null
}

data class AlarmRequest(
    val hour: Int?,
    val minute: Int?,
    val days: List<Int>?,
    val label: String = "ASAgent语音闹钟"
)

internal fun parseAlarmRequest(text: String): AlarmRequest? {
    val normalized = text.trim()
    if (listOf("闹钟", "叫醒", "起床", "叫我").none(normalized::contains)) return null

    val relativeMinutes = when {
        normalized.contains("半小时后") || normalized.contains("半小时之后") -> 30
        else -> {
            val minutesMatch = Regex("([0-9零〇一二三四五六七八九十]{1,3})分钟(?:之后|后)").find(normalized)
            val hoursMatch = Regex("([0-9零〇一二三四五六七八九十]{1,3})小时(?:之后|后)").find(normalized)
            when {
                minutesMatch != null -> (parseChineseNumber(minutesMatch.groupValues[1]) ?: return null).toLong()
                hoursMatch != null -> (parseChineseNumber(hoursMatch.groupValues[1]) ?: return null).toLong() * 60
                else -> null
            }
        }
    }
    if (relativeMinutes != null) {
        val target = java.util.Calendar.getInstance().apply { add(java.util.Calendar.MINUTE, relativeMinutes.toInt()) }
        return AlarmRequest(target.get(java.util.Calendar.HOUR_OF_DAY), target.get(java.util.Calendar.MINUTE), null)
    }

    val time = Regex("(?:([0-9]{1,2})[:：]([0-9]{1,2})|([0-9零〇一二三四五六七八九十]{1,3})点(?:(半)|([0-9零〇一二三四五六七八九十]{1,2})分?)?)")
        .find(normalized)
    val hour: Int?
    val minute: Int?
    if (time == null) {
        hour = null
        minute = null
    } else if (time.groupValues[1].isNotEmpty()) {
        hour = time.groupValues[1].toIntOrNull() ?: return null
        minute = time.groupValues[2].toIntOrNull() ?: return null
    } else {
        hour = parseChineseNumber(time.groupValues[3]) ?: return null
        minute = when {
            time.groupValues[4] == "半" -> 30
            time.groupValues[5].isNotEmpty() -> parseChineseNumber(time.groupValues[5]) ?: return null
            else -> 0
        }
    }

    val adjustedHour = if (hour == null) null else when {
        (normalized.contains("下午") || normalized.contains("晚上") || normalized.contains("傍晚") || normalized.contains("夜里")) && hour in 1..11 -> hour + 12
        normalized.contains("中午") && hour in 1..10 -> hour + 12
        else -> hour
    }
    if (adjustedHour != null && adjustedHour !in 0..23) return null
    if (minute != null && minute !in 0..59) return null

    val days = when {
        listOf("每天", "每日", "天天").any(normalized::contains) -> (java.util.Calendar.SUNDAY..java.util.Calendar.SATURDAY).toList()
        listOf("工作日", "每个工作日").any(normalized::contains) -> listOf(
            java.util.Calendar.MONDAY, java.util.Calendar.TUESDAY, java.util.Calendar.WEDNESDAY,
            java.util.Calendar.THURSDAY, java.util.Calendar.FRIDAY
        )
        listOf("周末", "每个周末").any(normalized::contains) -> listOf(java.util.Calendar.SATURDAY, java.util.Calendar.SUNDAY)
        else -> {
            val dayMap = mapOf(
                '一' to java.util.Calendar.MONDAY, '二' to java.util.Calendar.TUESDAY,
                '三' to java.util.Calendar.WEDNESDAY, '四' to java.util.Calendar.THURSDAY,
                '五' to java.util.Calendar.FRIDAY, '六' to java.util.Calendar.SATURDAY,
                '日' to java.util.Calendar.SUNDAY, '天' to java.util.Calendar.SUNDAY
            )
            val found = Regex("(?:周|星期|礼拜)([一二三四五六日天])").findAll(normalized)
                .mapNotNull { dayMap[it.groupValues[1].firstOrNull()] }.distinct().toList()
            found.ifEmpty { null }
        }
    }
    return AlarmRequest(adjustedHour, minute, days)
}

internal fun parseChineseNumber(value: String): Int? {
    value.toIntOrNull()?.let { return it }
    val digits = mapOf('零' to 0, '〇' to 0, '一' to 1, '二' to 2, '三' to 3, '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)
    if (value == "十") return 10
    if ('十' in value) {
        val parts = value.split('十', limit = 2)
        val tens = if (parts[0].isEmpty()) 1 else digits[parts[0].last()] ?: return null
        val units = if (parts.size < 2 || parts[1].isEmpty()) 0 else digits[parts[1].first()] ?: return null
        return tens * 10 + units
    }
    if (value.length == 1) return digits[value.first()]
    return null
}
