package com.wechatbot.local.wechat

data class RawNotificationPayload(
    val title: String?,
    val text: String?,
    val bigText: String?,
    val messagingGroupTitle: String?,
    val messagingSender: String?,
    val messagingText: String?,
    val textLines: List<String> = emptyList()
)

data class ExtractedMessage(
    val groupName: String,
    val sender: String,
    val messageContent: String,
    val quotedContent: String? = null,
    val isQuoteReply: Boolean = false,
    val hasAtMeBadge: Boolean = false,
    val hasQuoteMeBadge: Boolean = false,
    val unreadBadgeCount: Int = 1,
    val rawBadgePrefix: String = ""
) {
    /**
     * True when the WeChat notification itself signaled a direct mention/reply-to-me badge
     * on a single latest message (excluding multi-message unread aggregates and @所有人).
     */
    fun isSingleMessageDirectAlertToMe(): Boolean {
        val lower = messageContent.lowercase()
        val isMentionAll = lower.contains("@所有人") || lower.contains("@all")
        if (isMentionAll) return false
        if (hasQuoteMeBadge) return true
        return hasAtMeBadge && unreadBadgeCount <= 1
    }
}

object WeChatMessageParser {

    private val leadingBadgeRegex =
        Regex("""^(?:\[\d+条\]|\[有人@我\]|\[有人引用我\]|\[引用了我\]|\[有人回复我\]|\[回复了我\]|\[\d+\s*messages?\]|\[You were mentioned\]|\[Replied to you\]|\s)+""", RegexOption.IGNORE_CASE)
    private val unreadCountBadgeRegex =
        Regex("""\[(\d+)(?:条|\s*messages?)\]""", RegexOption.IGNORE_CASE)
    private val atMeBadgeRegex =
        Regex("""(?:\[有人@我\]|\[You were mentioned\])""", RegexOption.IGNORE_CASE)
    private val quoteMeBadgeRegex =
        Regex("""(?:\[有人引用我\]|\[引用了我\]|\[有人回复我\]|\[回复了我\]|\[Replied to you\])""", RegexOption.IGNORE_CASE)
    private val horizontalWhitespaceRegex = Regex("""[ \t\u000B\u000C]+""")
    private val newlineSpacingRegex = Regex(""" *\n *""")
    private val commandPunctuationRegex = Regex("""[\s。！!.?？]+""")
    private val quoteBlockWithSepRegex =
        Regex("""^「([\s\S]+?)」\s*(?:(?:[-—─_]\s*){3,}|\n+)\s*([\s\S]*)$""")
    private val quoteBlockTrailingRegex =
        Regex("""^([\s\S]*?)\s*(?:(?:[-—─_]\s*){3,}|\n+)\s*「([^」\n]{1,40}[:：][\s\S]+?)」$""")
    private val quoteBlockInlineRegex =
        Regex("""^「([^」\n]{1,40}[:：][^」\n]{1,260})」\s+([\s\S]+)$""")
    private val leadingQuotePlaceholderRegex =
        Regex("""^(?:(?:\[引用消息\]|\[引用\]|\[Quote\]|\[Quoted message\])\s*)+""", RegexOption.IGNORE_CASE)
    private val quotePlaceholderRegex =
        Regex("""(?:\[引用消息\]|\[引用\]|\[Quote\]|\[Quoted message\])""", RegexOption.IGNORE_CASE)
    private val rememberCommandRegex =
        Regex("""^(?:记住|记一下|帮我记住)(?:[:：\s]+([\s\S]+))?$""")

    sealed class ExtractResult {
        data class Message(val extracted: ExtractedMessage) : ExtractResult()
        data class Skip(val reason: String) : ExtractResult()
    }

    sealed class TriggerResult {
        data class NotTriggered(val extracted: ExtractedMessage) : TriggerResult()

        data class Prompt(
            val groupName: String,
            val sender: String,
            val cleanPrompt: String,
            val rawMessageContent: String,
            val quotedContent: String? = null,
            val isQuoteReply: Boolean = false
        ) : TriggerResult()

        data class BareMention(
            val groupName: String,
            val sender: String,
            val rawMessageContent: String,
            val isQuoteReply: Boolean = false
        ) : TriggerResult()

        data class ClearMemory(
            val groupName: String,
            val sender: String,
            val rawMessageContent: String
        ) : TriggerResult()

        data class ForgetAll(
            val groupName: String,
            val sender: String,
            val rawMessageContent: String
        ) : TriggerResult()

        data class RememberFact(
            val groupName: String,
            val sender: String,
            val fact: String,
            val rawMessageContent: String
        ) : TriggerResult()

        data class ViewMemory(
            val groupName: String,
            val sender: String,
            val rawMessageContent: String
        ) : TriggerResult()

        data class NewSession(
            val groupName: String,
            val sender: String,
            val rawMessageContent: String
        ) : TriggerResult()

        data class Skip(val reason: String) : TriggerResult()
    }

    sealed class ParseResult {
        data class Prompt(
            val groupName: String,
            val sender: String,
            val cleanPrompt: String,
            val rawMessageContent: String,
            val quotedContent: String? = null,
            val isQuoteReply: Boolean = false
        ) : ParseResult()

        data class ClearMemory(
            val groupName: String,
            val sender: String,
            val rawMessageContent: String
        ) : ParseResult()

        data class ForgetAll(
            val groupName: String,
            val sender: String,
            val rawMessageContent: String
        ) : ParseResult()

        data class RememberFact(
            val groupName: String,
            val sender: String,
            val fact: String,
            val rawMessageContent: String
        ) : ParseResult()

        data class ViewMemory(
            val groupName: String,
            val sender: String,
            val rawMessageContent: String
        ) : ParseResult()

        data class NewSession(
            val groupName: String,
            val sender: String,
            val rawMessageContent: String
        ) : ParseResult()

        data class Skip(val reason: String) : ParseResult()
    }

    private data class QuoteExtraction(
        val quotedContent: String?,
        val replyBody: String,
        val isQuoteReply: Boolean
    )

    fun extractMessage(payload: RawNotificationPayload): ExtractResult {
        val groupName = payload.messagingGroupTitle?.trim()?.takeIf { it.isNotEmpty() }
            ?: payload.title?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ExtractResult.Skip("通知标题（群名）为空")

        val rawBody = chooseBestBody(payload)
            ?: return ExtractResult.Skip("群 [$groupName] 通知正文为空")

        val leadingMatch = leadingBadgeRegex.find(rawBody)
        val rawBadgePrefix = leadingMatch?.value?.trim().orEmpty()
        val hasAtMeBadge = atMeBadgeRegex.containsMatchIn(rawBadgePrefix)
        val hasQuoteMeBadge = quoteMeBadgeRegex.containsMatchIn(rawBadgePrefix)
        val unreadBadgeCount = unreadCountBadgeRegex.find(rawBadgePrefix)
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?.coerceAtLeast(1)
            ?: 1

        val rawStrippedBody = rawBody.replace(leadingBadgeRegex, "").trim()
        val hasLeadingQuoteTag = leadingQuotePlaceholderRegex.containsMatchIn(rawStrippedBody)
        val strippedBody = rawStrippedBody.replace(leadingQuotePlaceholderRegex, "").trim()
        if (strippedBody.isEmpty()) {
            return ExtractResult.Skip("群 [$groupName] 剥离角标后正文为空")
        }

        val explicitSender = payload.messagingSender?.trim()?.takeIf { it.isNotEmpty() }
        val (sender, messageContent) = if (explicitSender != null) {
            explicitSender to strippedBody
        } else {
            splitSenderAndContent(strippedBody)
        }

        if (sender == "我" || sender.equals("You", ignoreCase = true)) {
            return ExtractResult.Skip("跳过自己发出的消息 [$groupName]")
        }

        val normalized = normalizeSpaces(messageContent)
        val quote = extractQuote(normalized)

        return ExtractResult.Message(
            ExtractedMessage(
                groupName = groupName,
                sender = sender,
                messageContent = messageContent,
                quotedContent = quote.quotedContent,
                isQuoteReply = hasLeadingQuoteTag || hasQuoteMeBadge || quote.isQuoteReply,
                hasAtMeBadge = hasAtMeBadge,
                hasQuoteMeBadge = hasQuoteMeBadge,
                unreadBadgeCount = unreadBadgeCount,
                rawBadgePrefix = rawBadgePrefix
            )
        )
    }

    fun analyzeTrigger(
        extracted: ExtractedMessage,
        triggerKeywords: List<String>
    ): TriggerResult {
        val normalizedKeywords = triggerKeywords
            .map { normalizeSpaces(it).trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        if (normalizedKeywords.isEmpty()) {
            return TriggerResult.Skip("未配置有效触发词")
        }

        val normalizedContent = normalizeSpaces(extracted.messageContent)
        val quote = extractQuote(normalizedContent)
        val isQuoteReply = extracted.isQuoteReply || quote.isQuoteReply
        val bodyToCheck = quote.replyBody

        // Match trigger keywords ONLY against the user's new reply body,
        // so quoting an old message that contained "@bot" won't falsely trigger.
        val matched = normalizedKeywords.any { keyword ->
            bodyToCheck.contains(keyword, ignoreCase = true)
        }
        if (!matched) {
            return TriggerResult.NotTriggered(extracted)
        }

        var strippedPrompt = bodyToCheck
        for (keyword in normalizedKeywords.sortedByDescending { it.length }) {
            strippedPrompt = strippedPrompt.replace(
                Regex(Regex.escape(keyword), RegexOption.IGNORE_CASE),
                " "
            )
        }

        val cleanPrompt = strippedPrompt
            .replace(horizontalWhitespaceRegex, " ")
            .replace(newlineSpacingRegex, "\n")
            .trim()

        val compactCmd = cleanPrompt.replace(commandPunctuationRegex, "")
        when (compactCmd) {
            "清除记忆" -> {
                return TriggerResult.ClearMemory(
                    groupName = extracted.groupName,
                    sender = extracted.sender,
                    rawMessageContent = extracted.messageContent
                )
            }

            "遗忘全部", "清除全部记忆", "清空全部记忆" -> {
                return TriggerResult.ForgetAll(
                    groupName = extracted.groupName,
                    sender = extracted.sender,
                    rawMessageContent = extracted.messageContent
                )
            }

            "查看记忆" -> {
                return TriggerResult.ViewMemory(
                    groupName = extracted.groupName,
                    sender = extracted.sender,
                    rawMessageContent = extracted.messageContent
                )
            }

            "新开会话", "新会话", "重置会话", "切换会话" -> {
                return TriggerResult.NewSession(
                    groupName = extracted.groupName,
                    sender = extracted.sender,
                    rawMessageContent = extracted.messageContent
                )
            }
        }

        val rememberMatch = rememberCommandRegex.matchEntire(cleanPrompt)
        if (rememberMatch != null) {
            val inlineFact = rememberMatch.groupValues.getOrNull(1)?.trim().orEmpty()
            val resolvedFact = inlineFact.ifEmpty { quote.quotedContent.orEmpty().trim() }
            if (resolvedFact.isNotEmpty()) {
                return TriggerResult.RememberFact(
                    groupName = extracted.groupName,
                    sender = extracted.sender,
                    fact = resolvedFact,
                    rawMessageContent = extracted.messageContent
                )
            }
        }

        if (cleanPrompt.isBlank()) {
            if (!quote.quotedContent.isNullOrBlank()) {
                return TriggerResult.Prompt(
                    groupName = extracted.groupName,
                    sender = extracted.sender,
                    cleanPrompt = "",
                    rawMessageContent = extracted.messageContent,
                    quotedContent = quote.quotedContent,
                    isQuoteReply = true
                )
            }
            return TriggerResult.BareMention(
                groupName = extracted.groupName,
                sender = extracted.sender,
                rawMessageContent = extracted.messageContent,
                isQuoteReply = isQuoteReply
            )
        }

        return TriggerResult.Prompt(
            groupName = extracted.groupName,
            sender = extracted.sender,
            cleanPrompt = cleanPrompt,
            rawMessageContent = extracted.messageContent,
            quotedContent = quote.quotedContent,
            isQuoteReply = isQuoteReply
        )
    }

    fun parse(
        payload: RawNotificationPayload,
        triggerKeywords: List<String>,
        groupWhitelist: Set<String>
    ): ParseResult {
        val extracted = when (val result = extractMessage(payload)) {
            is ExtractResult.Skip -> return ParseResult.Skip(result.reason)
            is ExtractResult.Message -> result.extracted
        }

        if (groupWhitelist.isNotEmpty() && extracted.groupName !in groupWhitelist) {
            return ParseResult.Skip("群 [${extracted.groupName}] 不在白名单中")
        }

        return when (val trigger = analyzeTrigger(extracted, triggerKeywords)) {
            is TriggerResult.NotTriggered -> ParseResult.Skip("群 [${extracted.groupName}] 未包含触发词")
            is TriggerResult.Skip -> ParseResult.Skip(trigger.reason)
            is TriggerResult.BareMention -> {
                if (trigger.isQuoteReply) {
                    ParseResult.Prompt(
                        groupName = trigger.groupName,
                        sender = trigger.sender,
                        cleanPrompt = "",
                        rawMessageContent = trigger.rawMessageContent,
                        quotedContent = null,
                        isQuoteReply = true
                    )
                } else {
                    ParseResult.Skip("群 [${trigger.groupName}] 剥离触发词后内容为空")
                }
            }

            is TriggerResult.ClearMemory -> ParseResult.ClearMemory(
                groupName = trigger.groupName,
                sender = trigger.sender,
                rawMessageContent = trigger.rawMessageContent
            )

            is TriggerResult.ForgetAll -> ParseResult.ForgetAll(
                groupName = trigger.groupName,
                sender = trigger.sender,
                rawMessageContent = trigger.rawMessageContent
            )

            is TriggerResult.RememberFact -> ParseResult.RememberFact(
                groupName = trigger.groupName,
                sender = trigger.sender,
                fact = trigger.fact,
                rawMessageContent = trigger.rawMessageContent
            )

            is TriggerResult.ViewMemory -> ParseResult.ViewMemory(
                groupName = trigger.groupName,
                sender = trigger.sender,
                rawMessageContent = trigger.rawMessageContent
            )

            is TriggerResult.NewSession -> ParseResult.NewSession(
                groupName = trigger.groupName,
                sender = trigger.sender,
                rawMessageContent = trigger.rawMessageContent
            )

            is TriggerResult.Prompt -> ParseResult.Prompt(
                groupName = trigger.groupName,
                sender = trigger.sender,
                cleanPrompt = trigger.cleanPrompt,
                rawMessageContent = trigger.rawMessageContent,
                quotedContent = trigger.quotedContent,
                isQuoteReply = trigger.isQuoteReply
            )
        }
    }

    internal fun normalizeSpaces(text: String): String {
        return text
            .replace('\u2005', ' ')
            .replace('\u00A0', ' ')
            .replace('\u3000', ' ')
            .replace("\u200B", "")
            .replace("\uFEFF", "")
    }

    internal fun formatAmbientContent(extracted: ExtractedMessage): String {
        val normalized = normalizeSpaces(extracted.messageContent).trim()
        val quote = extractQuote(normalized)
        val quoted = quote.quotedContent?.replace(Regex("""\s+"""), " ")?.trim()
        val reply = quote.replyBody.replace(Regex("""\s+"""), " ").trim()
        return when {
            !quoted.isNullOrEmpty() && reply.isNotEmpty() -> "（引用「${quoted.take(120)}」）$reply"
            !quoted.isNullOrEmpty() -> "（引用「${quoted.take(120)}」）"
            quote.isQuoteReply && reply.isNotEmpty() -> "（引用消息）$reply"
            else -> normalized
        }
    }

    private fun chooseBestBody(payload: RawNotificationPayload): String? {
        val messagingText = payload.messagingText?.trim()?.takeIf { it.isNotEmpty() }
        if (messagingText != null) return messagingText

        val text = payload.text?.trim()?.takeIf { it.isNotEmpty() }
        val bigText = payload.bigText?.trim()?.takeIf { it.isNotEmpty() }

        // Prefer bigText when it carries fuller content (e.g. quoted block or multiline text).
        return when {
            bigText != null && (text == null || bigText.length > text.length) -> bigText
            text != null -> text
            bigText != null -> bigText
            else -> payload.textLines.lastOrNull { it.isNotBlank() }?.trim()
        }
    }

    private fun extractQuote(normalizedContent: String): QuoteExtraction {
        val trimmed = normalizedContent.trim()
        val blockMatch = quoteBlockWithSepRegex.matchEntire(trimmed)
        if (blockMatch != null) {
            val quoted = blockMatch.groupValues[1].trim()
            val reply = blockMatch.groupValues[2].trim()
            if (quoted.isNotEmpty()) {
                return QuoteExtraction(
                    quotedContent = quoted,
                    replyBody = reply,
                    isQuoteReply = true
                )
            }
        }

        val trailingMatch = quoteBlockTrailingRegex.matchEntire(trimmed)
        if (trailingMatch != null) {
            val reply = trailingMatch.groupValues[1].trim()
            val quoted = trailingMatch.groupValues[2].trim()
            if (quoted.isNotEmpty()) {
                return QuoteExtraction(
                    quotedContent = quoted,
                    replyBody = reply,
                    isQuoteReply = true
                )
            }
        }

        val inlineMatch = quoteBlockInlineRegex.matchEntire(trimmed)
        if (inlineMatch != null) {
            val quoted = inlineMatch.groupValues[1].trim()
            val reply = inlineMatch.groupValues[2].trim()
            if (quoted.isNotEmpty()) {
                return QuoteExtraction(
                    quotedContent = quoted,
                    replyBody = reply,
                    isQuoteReply = true
                )
            }
        }

        if (quotePlaceholderRegex.containsMatchIn(trimmed)) {
            val cleaned = quotePlaceholderRegex.replace(trimmed, " ")
                .replace(horizontalWhitespaceRegex, " ")
                .replace(newlineSpacingRegex, "\n")
                .trim()
            return QuoteExtraction(
                quotedContent = null,
                replyBody = cleaned,
                isQuoteReply = true
            )
        }

        return QuoteExtraction(
            quotedContent = null,
            replyBody = trimmed,
            isQuoteReply = false
        )
    }

    private fun splitSenderAndContent(text: String): Pair<String, String> {
        val colonIndex = text.indexOfAny(charArrayOf(':', '：'))
        if (colonIndex in 1..40) {
            val prefix = text.substring(0, colonIndex).trim()
            val isUrlScheme = prefix.equals("http", ignoreCase = true) ||
                prefix.equals("https", ignoreCase = true)
            val hasNewline = prefix.contains('\n') || prefix.contains('\r')
            val looksLikeQuoteOrTag = prefix.startsWith("「") ||
                prefix.startsWith("[") ||
                prefix.startsWith("“")
            if (prefix.isNotEmpty() && !isUrlScheme && !hasNewline && !looksLikeQuoteOrTag) {
                val content = text.substring(colonIndex + 1).trim()
                return prefix to content
            }
        }
        return "" to text
    }
}
