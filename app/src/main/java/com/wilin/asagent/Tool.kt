package com.wilin.asagent

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.Settings

internal sealed class ToolResult(val message: String) {
    class Launched(message: String) : ToolResult(message)
    class Scheduled(message: String) : ToolResult(message)
    class NeedsPermission(message: String) : ToolResult(message)
    class Unavailable(message: String) : ToolResult(message)
    class Failed(message: String) : ToolResult(message)
}

internal fun interface Tool {
    fun execute(action: AgentIntent.Action): ToolResult
}

internal class AndroidTool(private val activity: Activity) : Tool {
    override fun execute(action: AgentIntent.Action): ToolResult = try {
        dispatch(action)
    } catch (_: SecurityException) {
        ToolResult.NeedsPermission("系统拒绝了操作，请检查应用权限后重试")
    } catch (_: android.content.ActivityNotFoundException) {
        ToolResult.Unavailable("没有找到支持此操作的应用，请检查安装状态")
    } catch (_: Exception) {
        ToolResult.Failed("工具执行失败，请重试")
    }

    private fun dispatch(action: AgentIntent.Action): ToolResult = when (action) {
        is AgentIntent.Navigate -> navigate(action)
        is AgentIntent.Nearby -> amap(
            "androidamap://poi?sourceApplication=ASAgent&keywords=${Uri.encode(action.keyword)}&dev=0",
            "已打开高德附近搜索，请确认结果"
        )
        is AgentIntent.Alarm -> alarm(action.request)
        is AgentIntent.Reminder -> reminder(action)
        is AgentIntent.Draft -> weChat(action)
        AgentIntent.RideCode -> weChat(null)
        is AgentIntent.OpenApp -> {
            val launch = activity.packageManager.getLaunchIntentForPackage(action.packageName)
            if (launch == null) ToolResult.Unavailable("未找到${action.name}")
            else {
                activity.startActivity(launch)
                ToolResult.Launched("已打开${action.name}")
            }
        }
    }

    private fun navigate(action: AgentIntent.Navigate): ToolResult {
        val encoded = Uri.encode(action.destination)
        val type = when (action.mode) {
            TravelMode.DRIVE -> return amap(
                "androidamap://keywordNavi?sourceApplication=ASAgent&keyword=$encoded&style=0",
                "已打开高德驾车规划，请确认地点"
            )
            TravelMode.TRANSIT -> 1
            TravelMode.WALK -> 2
            TravelMode.BIKE -> 3
        }
        return amap("amapuri://route/plan/?sourceApplication=ASAgent&dname=$encoded&dev=0&t=$type",
            "已打开高德${action.mode.label()}规划，请确认起点和目的地")
    }

    private fun amap(uri: String, message: String): ToolResult {
        activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)).setPackage("com.autonavi.minimap"))
        return ToolResult.Launched(message)
    }

    private fun weChat(draft: AgentIntent.Draft?): ToolResult {
        val launch = activity.packageManager.getLaunchIntentForPackage("com.tencent.mm")
            ?: return ToolResult.Unavailable("未找到微信，请先安装微信")
        if (!WeChatNavigationService.accessibilityEnabled(activity)) {
            activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return ToolResult.NeedsPermission("请启用 ASAgent 微信导航后重试")
        }
        with(WeChatNavigationService) {
            val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            prefs.edit().putBoolean(KEY_ACTIVE, true).putInt(KEY_PHASE, 0).putInt(KEY_BACK_COUNT, 0)
                .putString(KEY_ACTION, if (draft == null) "ride_code" else "wechat_message")
                .putString(KEY_CONTACT, draft?.contact).putString(KEY_MESSAGE, draft?.message).apply()
            try {
                activity.startActivity(launch)
            } catch (error: Exception) {
                prefs.edit().putBoolean(KEY_ACTIVE, false).remove(KEY_CONTACT).remove(KEY_MESSAGE).apply()
                throw error
            }
        }
        return ToolResult.Launched(if (draft == null) "正在微信中搜索乘车码，请确认城市"
            else "正在准备微信草稿，请核对联系人和内容后手动发送")
    }

    private fun alarm(request: AlarmRequest): ToolResult {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_MESSAGE, request.label)
        request.hour?.let { intent.putExtra(AlarmClock.EXTRA_HOUR, it).putExtra(AlarmClock.EXTRA_SKIP_UI, true) }
        request.minute?.let { intent.putExtra(AlarmClock.EXTRA_MINUTES, it) }
        request.days?.let { intent.putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, ArrayList(it)) }
        activity.startActivity(intent)
        val time = request.hour?.let { "%02d:%02d".format(it, request.minute ?: 0) }
        return ToolResult.Launched(if (time == null) "已打开系统时钟，请选择时间"
            else "已请求系统时钟设置 $time 闹钟" + if (request.days == null) "" else "（重复）")
    }

    private fun reminder(action: AgentIntent.Reminder): ToolResult {
        if (action.task.isBlank() || action.minutes !in 1L..9999L) return ToolResult.Failed("提醒参数无效")
        if (Build.VERSION.SDK_INT >= 33 &&
            activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2001)
            return ToolResult.NeedsPermission("尚未登记，请允许通知权限后重新设置提醒")
        }
        val id = (System.currentTimeMillis() % Int.MAX_VALUE).toInt()
        val intent = Intent(activity, ReminderReceiver::class.java)
            .putExtra("task", action.task).putExtra("notificationId", id)
        val pending = PendingIntent.getBroadcast(activity, id, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val alarm = activity.getSystemService(AlarmManager::class.java)
            ?: return ToolResult.Unavailable("系统提醒服务不可用")
        alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + action.minutes * 60_000, pending)
        return ToolResult.Scheduled("已登记约 ${action.minutes} 分钟后的提醒")
    }
}
