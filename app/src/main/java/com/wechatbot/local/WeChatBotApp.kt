package com.wechatbot.local

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import com.wechatbot.local.config.ConfigRepository
import com.wechatbot.local.memory.MemoryProfileRepository
import com.wechatbot.local.service.KeepAliveForegroundService
import com.wechatbot.local.tools.ScheduledJobScheduler
import com.wechatbot.local.tools.TodoAndToolsRepository
import com.wechatbot.local.wiki.WikiRepository

class WeChatBotApp : Application() {

    override fun onCreate() {
        super.onCreate()
        createKeepAliveNotificationChannel()
        WikiRepository.init(this)
        MemoryProfileRepository.init(this)
        TodoAndToolsRepository.init(this)
        MemoryProfileRepository.migrateLegacyWhitelistIfNeeded(ConfigRepository(this).load())
        ScheduledJobScheduler.scheduleNextAlarm(this)
    }

    private fun createKeepAliveNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val existing = manager.getNotificationChannel(KeepAliveForegroundService.CHANNEL_ID)
        if (existing != null) return

        val channel = NotificationChannel(
            KeepAliveForegroundService.CHANNEL_ID,
            getString(R.string.keepalive_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.keepalive_channel_desc)
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }
}
