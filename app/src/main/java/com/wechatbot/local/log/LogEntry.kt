package com.wechatbot.local.log

enum class LogLevel {
    INFO,
    SKIP,
    SUCCESS,
    ERROR
}

data class LogEntry(
    val id: Long,
    val timestamp: String,
    val level: LogLevel,
    val message: String
)
