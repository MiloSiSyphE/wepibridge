package com.wechatbot.local.memory

data class AmbientMessage(
    val id: Long = 0L,
    val groupId: String,
    val sender: String,
    val content: String,
    val createdAt: Long
)

data class StoredChatTurn(
    val id: Long = 0L,
    val groupId: String,
    val sender: String,
    val role: String,
    val content: String,
    val createdAt: Long
)

data class GroupSession(
    val sessionId: String,
    val groupId: String,
    val epoch: Int,
    val isActive: Boolean,
    val modelName: String,
    val profileFingerprint: String,
    val frozenSystemPrompt: String,
    val handoffSummary: String = "",
    val disclosedDocs: Set<String> = emptySet(),
    val lastAmbientId: Long = 0L,
    val turnCount: Int = 0,
    val estimatedTokens: Int = 0,
    val createdAt: Long = 0L,
    val lastActiveAt: Long = 0L
)

data class SessionAcquireResult(
    val session: GroupSession,
    val historyMessages: List<ChatMessage>,
    val rotatedFromPrevious: Boolean,
    val rotationReason: String?,
    val previousSessionId: String? = null,
    val revivedFromCooldown: Boolean = false,
    val revivalReason: String? = null
)

data class BotReplySessionMatch(
    val sessionId: String,
    val epoch: Int,
    val matchedReplyPreview: String
)

data class GroupMemoryStats(
    val ambientCount: Int,
    val shortTermRounds: Int,
    val longTermChars: Int,
    val activeSessionEpoch: Int = 0,
    val activeSessionTurns: Int = 0,
    val activeSessionTokens: Int = 0
)

object TokenEstimator {
    fun estimateText(text: String): Int {
        if (text.isBlank()) return 0
        var cjkCount = 0
        var otherCount = 0
        for (ch in text) {
            if (ch.code >= 0x2E80) {
                cjkCount++
            } else if (!ch.isWhitespace()) {
                otherCount++
            }
        }
        val estimated = (cjkCount * 1.2 + otherCount * 0.32).toInt()
        return estimated.coerceAtLeast(1)
    }

    fun estimateMessages(messages: List<ChatMessage>): Int {
        var total = 0
        for (msg in messages) {
            total += estimateText(msg.content) + 8
        }
        return total
    }

    fun formatCompact(tokens: Int): String {
        return when {
            tokens <= 0 -> "0"
            tokens < 1000 -> "${tokens}t"
            else -> String.format(java.util.Locale.US, "%.1fK", tokens / 1000.0)
        }
    }
}
