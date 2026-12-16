package com.wechatbot.local.service

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.service.notification.NotificationListenerService
import com.wechatbot.local.log.LogRepository
import com.wechatbot.local.tools.ScheduledJobScheduler
import com.wechatbot.local.wechat.WeChatNotificationService

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent?.action != Intent.ACTION_BOOT_COMPLETED) return

        LogRepository.info("检测到设备开机完成，请求重新绑定通知监听服务并恢复定时任务")
        ScheduledJobScheduler.scheduleNextAlarm(context.applicationContext)
        try {
            NotificationListenerService.requestRebind(
                ComponentName(context.applicationContext, WeChatNotificationService::class.java)
            )
        } catch (e: Exception) {
            LogRepository.error("开机请求重绑监听服务失败: ${e.message ?: e.javaClass.simpleName}")
        }
    }
}
