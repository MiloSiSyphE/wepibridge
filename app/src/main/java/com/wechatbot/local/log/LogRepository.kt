package com.wechatbot.local.log

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong

object LogRepository {

    private const val LOGCAT_TAG = "WeChatBot"
    private const val MAX_ENTRIES = 500
    private val idGenerator = AtomicLong(1L)
    private val timeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
    private val lock = Any()
    private val buffer = ArrayDeque<LogEntry>(MAX_ENTRIES)

    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    fun info(message: String) = append(LogLevel.INFO, message)

    fun skip(message: String) = append(LogLevel.SKIP, message)

    fun success(message: String) = append(LogLevel.SUCCESS, message)

    fun error(message: String) = append(LogLevel.ERROR, message)

    fun append(level: LogLevel, message: String) {
        val entry = LogEntry(
            id = idGenerator.getAndIncrement(),
            timestamp = LocalTime.now().format(timeFormatter),
            level = level,
            message = message
        )
        mirrorToLogcat(level, message)
        val snapshot = synchronized(lock) {
            if (buffer.size >= MAX_ENTRIES) {
                buffer.removeFirst()
            }
            buffer.addLast(entry)
            buffer.toList()
        }
        _logs.value = snapshot
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
        }
        _logs.value = emptyList()
    }

    private fun mirrorToLogcat(level: LogLevel, message: String) {
        try {
            when (level) {
                LogLevel.INFO -> Log.i(LOGCAT_TAG, "[INFO] $message")
                LogLevel.SKIP -> Log.d(LOGCAT_TAG, "[SKIP] $message")
                LogLevel.SUCCESS -> Log.i(LOGCAT_TAG, "[OK] $message")
                LogLevel.ERROR -> Log.e(LOGCAT_TAG, "[ERR] $message")
            }
        } catch (_: RuntimeException) {
            // Safe no-op in pure JVM unit tests where android.util.Log is stubbed.
        }
    }
}
