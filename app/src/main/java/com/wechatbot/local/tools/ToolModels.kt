package com.wechatbot.local.tools

data class ScheduledJob(
    val id: Long = 0L,
    val name: String,
    val groupId: String,
    val groupName: String,
    val scheduleType: String = SCHEDULE_DAILY,
    val hour: Int = 8,
    val minute: Int = 30,
    val daysOfWeek: String = "",
    val nextRunAt: Long = 0L,
    val actionType: String = ACTION_LLM_PROMPT,
    val payload: String,
    val alsoSendEmailTo: String = "",
    val enabled: Boolean = true,
    val approvalStatus: String = APPROVAL_APPROVED,
    val requestedBy: String = "",
    val retryCount: Int = 0,
    val lastRunAt: Long = 0L,
    val lastResult: String = "",
    val createdAt: Long = 0L
) {
    fun isPendingApproval(): Boolean =
        approvalStatus.equals(APPROVAL_PENDING, ignoreCase = true)

    fun parsedDaysOfWeek(): Set<Int> {
        return daysOfWeek
            .split(',', '，', ' ')
            .mapNotNull { it.trim().toIntOrNull() }
            .filter { it in 1..7 }
            .toSet()
    }

    fun formatScheduleLabel(): String {
        val hhmm = String.format(java.util.Locale.US, "%02d:%02d", hour.coerceIn(0, 23), minute.coerceIn(0, 59))
        return when (scheduleType.uppercase()) {
            SCHEDULE_ONCE -> {
                if (nextRunAt > 0L) {
                    val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
                    "单次 ${fmt.format(java.util.Date(nextRunAt))}"
                } else {
                    "单次 $hhmm"
                }
            }

            SCHEDULE_WEEKLY -> {
                val names = mapOf(1 to "周一", 2 to "周二", 3 to "周三", 4 to "周四", 5 to "周五", 6 to "周六", 7 to "周日")
                val days = parsedDaysOfWeek().sorted().mapNotNull { names[it] }.joinToString("/")
                    .ifEmpty { "每周" }
                "$days $hhmm"
            }

            else -> "每天 $hhmm"
        }
    }

    companion object {
        const val SCHEDULE_ONCE = "ONCE"
        const val SCHEDULE_DAILY = "DAILY"
        const val SCHEDULE_WEEKLY = "WEEKLY"

        const val ACTION_LLM_PROMPT = "LLM_PROMPT"
        const val ACTION_DIRECT_TEXT = "DIRECT_TEXT"
        const val ACTION_TODO_DIGEST = "TODO_DIGEST"

        const val APPROVAL_APPROVED = "APPROVED"
        const val APPROVAL_PENDING = "PENDING"
    }
}

data class GroupTodoItem(
    val id: Long = 0L,
    val groupId: String,
    val content: String,
    val creator: String = "",
    val dueText: String = "",
    val done: Boolean = false,
    val createdAt: Long = 0L,
    val completedAt: Long = 0L
)

data class WebhookConfig(
    val id: Long = 0L,
    val name: String,
    val description: String = "",
    val url: String,
    val method: String = "POST",
    val authHeaderName: String = "",
    val authHeaderValue: String = "",
    val enabled: Boolean = true,
    val createdAt: Long = 0L
)
