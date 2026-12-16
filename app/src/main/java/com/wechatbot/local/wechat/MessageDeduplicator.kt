package com.wechatbot.local.wechat

object MessageDeduplicator {

    private const val KEY_TTL_MS = 120_000L
    private const val CONTENT_TTL_MS = 30_000L
    private const val BOT_REPLY_TTL_MS = 180_000L
    private const val MAX_REPLIES_PER_GROUP = 20
    private const val MIN_PREFIX_MATCH_LENGTH = 8

    private data class RecordedReply(
        val normalizedText: String,
        val timestampMs: Long
    )

    private val lock = Any()
    private val seenNotificationKeys = LinkedHashMap<String, Long>()
    private val seenRecentMessages = LinkedHashMap<String, Long>()
    private val inFlightSignatures = HashSet<String>()
    private val recentBotReplies = HashMap<String, ArrayDeque<RecordedReply>>()

    fun isDuplicate(
        notificationKey: String,
        whenTimestamp: Long,
        groupName: String,
        sender: String,
        rawContent: String,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val normGroup = normalizeText(groupName)
        val normSender = normalizeText(sender)
        val normContent = normalizeText(rawContent)

        val keySignature = "$notificationKey|$whenTimestamp|$normGroup|$normContent"
        val contentSignature = buildContentSignature(normGroup, normSender, normContent)

        synchronized(lock) {
            evictExpiredEntriesLocked(nowMs)

            if (
                contentSignature in inFlightSignatures ||
                keySignature in seenNotificationKeys ||
                contentSignature in seenRecentMessages
            ) {
                return true
            }

            seenNotificationKeys[keySignature] = nowMs
            seenRecentMessages[contentSignature] = nowMs
            return false
        }
    }

    fun markInFlight(groupName: String, sender: String, rawContent: String) {
        val signature = buildContentSignature(
            normalizeText(groupName),
            normalizeText(sender),
            normalizeText(rawContent)
        )
        synchronized(lock) {
            inFlightSignatures.add(signature)
        }
    }

    fun clearInFlight(
        groupName: String,
        sender: String,
        rawContent: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val signature = buildContentSignature(
            normalizeText(groupName),
            normalizeText(sender),
            normalizeText(rawContent)
        )
        synchronized(lock) {
            inFlightSignatures.remove(signature)
            // Refresh post-completion dedup window so late notification re-posts are still skipped.
            seenRecentMessages[signature] = nowMs
        }
    }

    fun recordBotReply(
        groupName: String,
        replyText: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val normReply = normalizeText(replyText)
        if (normReply.isEmpty()) return

        synchronized(lock) {
            val deque = recentBotReplies.getOrPut(groupName) { ArrayDeque() }
            evictGroupRepliesLocked(deque, nowMs)
            deque.addLast(RecordedReply(normReply, nowMs))
            while (deque.size > MAX_REPLIES_PER_GROUP) {
                deque.removeFirst()
            }
        }
    }

    fun isBotOwnReply(
        groupName: String,
        candidateContent: String,
        remoteInputHistory: List<String>,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val normCandidate = normalizeText(candidateContent)
        if (normCandidate.isEmpty()) return false

        val hasEllipsis = normCandidate.endsWith("...") || normCandidate.endsWith("…")
        val candidatePrefix = normCandidate
            .removeSuffix("...")
            .removeSuffix("…")
            .trim()

        for (histItem in remoteInputHistory) {
            val normHist = normalizeText(histItem)
            if (matchesReply(normCandidate, candidatePrefix, hasEllipsis, normHist)) {
                return true
            }
        }

        synchronized(lock) {
            val deque = recentBotReplies[groupName] ?: return false
            evictGroupRepliesLocked(deque, nowMs)
            if (deque.isEmpty()) {
                recentBotReplies.remove(groupName)
                return false
            }
            return deque.any { recorded ->
                matchesReply(normCandidate, candidatePrefix, hasEllipsis, recorded.normalizedText)
            }
        }
    }

    fun reset() {
        synchronized(lock) {
            seenNotificationKeys.clear()
            seenRecentMessages.clear()
            inFlightSignatures.clear()
            recentBotReplies.clear()
        }
    }

    private fun buildContentSignature(
        normGroup: String,
        normSender: String,
        normContent: String
    ): String = "$normGroup|$normSender|$normContent"

    private fun matchesReply(
        normCandidate: String,
        candidatePrefix: String,
        hasEllipsis: Boolean,
        recordedText: String
    ): Boolean {
        if (recordedText.isEmpty()) return false
        if (normCandidate == recordedText) return true
        if (hasEllipsis && candidatePrefix.isNotEmpty() && recordedText.startsWith(candidatePrefix)) {
            return true
        }
        return candidatePrefix.length >= MIN_PREFIX_MATCH_LENGTH &&
            recordedText.startsWith(candidatePrefix)
    }

    private fun evictExpiredEntriesLocked(nowMs: Long) {
        val keyIterator = seenNotificationKeys.entries.iterator()
        while (keyIterator.hasNext()) {
            if (nowMs - keyIterator.next().value > KEY_TTL_MS) {
                keyIterator.remove()
            }
        }
        val msgIterator = seenRecentMessages.entries.iterator()
        while (msgIterator.hasNext()) {
            if (nowMs - msgIterator.next().value > CONTENT_TTL_MS) {
                msgIterator.remove()
            }
        }
    }

    private fun evictGroupRepliesLocked(deque: ArrayDeque<RecordedReply>, nowMs: Long) {
        while (deque.isNotEmpty() && nowMs - deque.first().timestampMs > BOT_REPLY_TTL_MS) {
            deque.removeFirst()
        }
    }

    private fun normalizeText(text: String): String {
        return WeChatMessageParser.normalizeSpaces(text)
            .replace(Regex("""\s+"""), " ")
            .trim()
    }
}
