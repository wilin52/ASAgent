package com.wilin.asagent

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val task = intent.getStringExtra("task") ?: "你的定时任务时间到了"
        val permissionMissing = android.os.Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        AgentDebugLog.add(context, "提醒广播已触发；通知权限缺失=$permissionMissing")
        if (permissionMissing) return
        val manager = context.getSystemService(NotificationManager::class.java)
        val channelId = "agent_reminders"
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(channelId, "定时任务提醒", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle("AS 语音助手提醒")
            .setContentText(task)
            .setStyle(NotificationCompat.BigTextStyle().bigText(task))
            .setAutoCancel(true)
            .build()
        manager.notify(intent.getIntExtra("notificationId", 1), notification)
    }
}
