package com.wechatbot.local.tools

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.wechatbot.local.log.LogRepository
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ScheduledJobScheduler {

    private const val ALARM_REQUEST_CODE = 4091
    const val ACTION_RUN_SCHEDULED_JOBS = "com.wechatbot.local.action.RUN_SCHEDULED_JOBS"

    fun scheduleNextAlarm(context: Context) {
        val appContext = context.applicationContext
        TodoAndToolsRepository.init(appContext)
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return

        val pendingIntent = buildAlarmPendingIntent(appContext)
        val nextRunAt = TodoAndToolsRepository.getEarliestNextRunAt()
        if (nextRunAt == null) {
            alarmManager.cancel(pendingIntent)
            return
        }

        val triggerAt = maxOf(nextRunAt, System.currentTimeMillis() + 3_000L)
        try {
            val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()
            if (canExact) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAt,
                    pendingIntent
                )
            } else {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAt,
                    pendingIntent
                )
            }
            val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
            LogRepository.info("已更新下次定时任务唤醒时间：${fmt.format(Date(triggerAt))}")
        } catch (e: SecurityException) {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                triggerAt,
                pendingIntent
            )
        } catch (e: Exception) {
            LogRepository.error("设置定时任务闹钟失败: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun buildAlarmPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, ScheduledJobReceiver::class.java).apply {
            action = ACTION_RUN_SCHEDULED_JOBS
        }
        return PendingIntent.getBroadcast(
            context,
            ALARM_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
