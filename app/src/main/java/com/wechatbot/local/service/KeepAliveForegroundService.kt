package com.wechatbot.local.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.service.notification.NotificationListenerService
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.wechatbot.local.R
import com.wechatbot.local.config.ConfigRepository
import com.wechatbot.local.log.LogRepository
import com.wechatbot.local.tools.ScheduledJobRunner
import com.wechatbot.local.tools.ScheduledJobScheduler
import com.wechatbot.local.ui.MainActivity
import com.wechatbot.local.wechat.WeChatAccessibilityService
import com.wechatbot.local.wechat.WeChatNotificationService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class KeepAliveForegroundService : Service() {

    private lateinit var configRepository: ConfigRepository
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var watchdogJob: Job? = null
    private var statusObserverJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        configRepository = ConfigRepository(applicationContext)
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            _isRunning.value = false
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        val wasRunning = _isRunning.value
        _isRunning.value = true
        if (!wasRunning) {
            LogRepository.info("前台保活服务已启动（含 5 分钟自愈看门狗）")
        }
        startWatchdogAndStatusObserver()
        if (intent?.action == ACTION_RUN_SCHEDULED_JOBS) {
            serviceScope.launch {
                ScheduledJobRunner.runDueJobs(applicationContext)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        _isRunning.value = false
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startWatchdogAndStatusObserver() {
        if (statusObserverJob?.isActive != true) {
            statusObserverJob = serviceScope.launch {
                combine(
                    WeChatNotificationService.isConnected,
                    WeChatAccessibilityService.isConnected,
                    WeChatNotificationService.totalRepliesSent
                ) { _, _, _ -> Unit }.collect {
                    refreshForegroundNotification()
                }
            }
        }

        if (watchdogJob?.isActive != true) {
            watchdogJob = serviceScope.launch {
                var ticks = 0
                ScheduledJobScheduler.scheduleNextAlarm(applicationContext)
                while (isActive) {
                    delay(SCHEDULER_TICK_MS)
                    ticks++
                    ScheduledJobRunner.runDueJobs(applicationContext)
                    WeChatAccessibilityService.maybeEnterStandbyOnIdle()
                    if (ticks % 5 == 0) {
                        tryHealNotificationListener()
                        refreshForegroundNotification()
                    }
                }
            }
        }
    }

    private fun tryHealNotificationListener() {
        val granted = NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)
        if (granted && !WeChatNotificationService.isConnected.value) {
            LogRepository.info("保活看门狗检测到通知监听断开，自动请求系统重绑")
            try {
                NotificationListenerService.requestRebind(
                    ComponentName(this, WeChatNotificationService::class.java)
                )
            } catch (e: Exception) {
                LogRepository.error("保活看门狗重绑通知监听失败: ${e.message}")
            }
        }
    }

    private fun refreshForegroundNotification() {
        if (!_isRunning.value) return
        try {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            manager.notify(NOTIFICATION_ID, buildNotification())
        } catch (_: Exception) {
        }
    }

    private fun buildNotification(): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val botEnabled = configRepository.load().botEnabled
        val contentText = if (botEnabled) {
            val listenerTag = if (WeChatNotificationService.isConnected.value) "监听在线" else "监听待连"
            val a11yTag = if (WeChatAccessibilityService.isConnected.value) "无障碍在线" else "无障碍未开"
            val count = WeChatNotificationService.totalRepliesSent.value
            "$listenerTag · $a11yTag · 本次已回复 $count 条"
        } else {
            getString(R.string.keepalive_notif_text_paused)
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.keepalive_notif_title))
            .setContentText(contentText)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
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

    companion object {
        const val CHANNEL_ID = "wechatbot_keep_alive"
        private const val NOTIFICATION_ID = 1001
        private const val SCHEDULER_TICK_MS = 60 * 1000L
        private const val ACTION_START = "com.wechatbot.local.action.START_KEEP_ALIVE"
        private const val ACTION_STOP = "com.wechatbot.local.action.STOP_KEEP_ALIVE"
        private const val ACTION_RUN_SCHEDULED_JOBS = "com.wechatbot.local.action.SERVICE_RUN_SCHEDULED_JOBS"

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        fun start(context: Context) {
            val appContext = context.applicationContext
            val intent = Intent(appContext, KeepAliveForegroundService::class.java).apply {
                action = ACTION_START
            }
            try {
                ContextCompat.startForegroundService(appContext, intent)
            } catch (e: Exception) {
                LogRepository.error("启动前台保活服务受限: ${e.message ?: e.javaClass.simpleName}")
            }
        }

        fun triggerScheduledJobs(context: Context): Boolean {
            val appContext = context.applicationContext
            val intent = Intent(appContext, KeepAliveForegroundService::class.java).apply {
                action = ACTION_RUN_SCHEDULED_JOBS
            }
            return try {
                if (_isRunning.value) {
                    appContext.startService(intent)
                } else {
                    ContextCompat.startForegroundService(appContext, intent)
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        fun stop(context: Context) {
            val appContext = context.applicationContext
            val intent = Intent(appContext, KeepAliveForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                appContext.startService(intent)
            } catch (_: Exception) {
                appContext.stopService(Intent(appContext, KeepAliveForegroundService::class.java))
            }
        }
    }
}
