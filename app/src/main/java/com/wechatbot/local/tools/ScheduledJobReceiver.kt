package com.wechatbot.local.tools

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.wechatbot.local.service.KeepAliveForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class ScheduledJobReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null) return
        val appContext = context.applicationContext

        // Prefer handing execution to the long-lived KeepAliveForegroundService so multi-job
        // LLM + web search + WeChat sending never collides with BroadcastReceiver goAsync() limits.
        if (KeepAliveForegroundService.triggerScheduledJobs(appContext)) {
            return
        }

        // Fallback if ForegroundService start is restricted on a given OEM state.
        val pendingResult = goAsync()
        receiverScope.launch {
            try {
                ScheduledJobRunner.runDueJobs(appContext)
            } finally {
                ScheduledJobScheduler.scheduleNextAlarm(appContext)
                pendingResult.finish()
            }
        }
    }

    companion object {
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
