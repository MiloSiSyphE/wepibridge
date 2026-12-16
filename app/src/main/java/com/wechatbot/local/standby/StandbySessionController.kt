package com.wechatbot.local.standby

import android.content.Context
import com.wechatbot.local.config.ConfigRepository
import com.wechatbot.local.config.StandbyConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates standby session lifecycle and idle inactivity detection across
 * StandbyActivity, MainActivity, KeepAliveForegroundService, and WeChatAccessibilityService.
 *
 * - Manual entry sets `standbyDesired = true`; WeChat auto-reply temporarily pauses Standby
 *   and restores it once WeChat returns to background.
 * - Explicit exit clears `standbyDesired` and resets `lastUserActivityMs` so the user has
 *   a full fresh idle window (default 5 minutes, configurable) before auto-entering again.
 */
object StandbySessionController {

    private val _standbyDesired = MutableStateFlow(false)
    val standbyDesired: StateFlow<Boolean> = _standbyDesired.asStateFlow()

    private val lastUserActivityMs = AtomicLong(System.currentTimeMillis())

    @Volatile
    private var isStandbyResumed: Boolean = false

    fun markUserEnteredStandby() {
        _standbyDesired.value = true
    }

    fun markUserExitedStandby(nowMs: Long = System.currentTimeMillis()) {
        _standbyDesired.value = false
        isStandbyResumed = false
        lastUserActivityMs.set(nowMs)
    }

    fun markActivityResumed() {
        isStandbyResumed = true
    }

    fun markActivityPaused() {
        isStandbyResumed = false
    }

    fun isStandbyCurrentlyVisible(): Boolean = isStandbyResumed

    fun recordUserActivity(nowMs: Long = System.currentTimeMillis()) {
        lastUserActivityMs.set(nowMs)
    }

    fun getIdleElapsedMs(nowMs: Long = System.currentTimeMillis()): Long {
        return (nowMs - lastUserActivityMs.get()).coerceAtLeast(0L)
    }

    fun isIdleTimeoutReached(
        config: StandbyConfig,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val minutes = config.idleTimeoutMinutes
        if (minutes <= 0 || isStandbyResumed) return false
        val thresholdMs = minutes * 60_000L
        return (nowMs - lastUserActivityMs.get()) >= thresholdMs
    }

    fun shouldRestoreAfterWeChatReply(context: Context): Boolean {
        if (!_standbyDesired.value || isStandbyResumed) return false
        return try {
            val config = ConfigRepository(context.applicationContext).load()
            config.standbyConfig.autoReturnAfterReply
        } catch (_: Exception) {
            false
        }
    }
}
