package com.wechatbot.local.wechat

data class RawNotificationPayload(
    val title: String?,
    val text: String?,
    val bigText: String?,
    val messagingGroupTitle: String?,
    val messagingSender: String?,
    val messagingText: String?
)

object WeChatMessageParser {

    private val leadingBadgeRegex =
        Regex("""^(?:\[\d+条\]|\[有人@我\]|\[\d+\s*messages?\]|\[You were mentioned\]|\s)+""")
    private val horizontalWhitespaceRegex = Regex("""[ \t\u000B\u000C]+""")
    private val newlineSpacingRegex = Regex(""" *\n *""")
    private val clearMemoryPunctuationRegex = Regex("""[\s。！!.?？]+""")

    sealed class ParseResult {
        data class Prompt(
            val groupName: String,
            val sender: String,
            val cleanPrompt: String,
            val rawMessageContent: String
        ) : ParseResult()

        data class ClearMemory(
            val groupName: String,
            val sender: String,
            val rawMessageContent: String
        ) : ParseResult()

        data class Skip(val reason: String) : ParseResult()
    }

    fun parse(
        payload: RawNotificationPayload,
        triggerKeywords: List<String>,
        groupWhitelist: Set<String>
    ): ParseResult {
        val groupName = payload.messagingGroupTitle?.trim()?.takeIf { it.isNotEmpty() }
            ?: payload.title?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ParseResult.Skip("通知标题（群名）为空")

        val rawBody = payload.messagingText?.trim()?.takeIf { it.isNotEmpty() }
            ?: payload.text?.trim()?.takeIf { it.isNotEmpty() }
            ?: payload.bigText?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ParseResult.Skip("群 [$groupName] 通知正文为空")

        val strippedBody = rawBody.replace(leadingBadgeRegex, "").trim()
        if (strippedBody.isEmpty()) {
            return ParseResult.Skip("群 [$groupName] 剥离角标后正文为空")
        }

        val explicitSender = payload.messagingSender?.trim()?.takeIf { it.isNotEmpty() }
        val (sender, messageContent) = if (explicitSender != null) {
            explicitSender to strippedBody
        } else {
            splitSenderAndContent(strippedBody)
        }

        if (sender == "我" || sender.equals("You", ignoreCase = true)) {
            return ParseResult.Skip("跳过自己发出的消息 [$groupName]")
        }

        if (groupWhitelist.isNotEmpty() && groupName !in groupWhitelist) {
            return ParseResult.Skip("群 [$groupName] 不在白名单中")
        }

        val normalizedContent = normalizeSpaces(messageContent)
        val normalizedKeywords = triggerKeywords
            .map { normalizeSpaces(it).trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        if (normalizedKeywords.isEmpty()) {
            return ParseResult.Skip("未配置有效触发词")
        }

        val matched = normalizedKeywords.any { keyword ->
            normalizedContent.contains(keyword, ignoreCase = true)
        }
        if (!matched) {
            return ParseResult.Skip("群 [$groupName] 未包含触发词")
        }

        var strippedPrompt = normalizedContent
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

        if (cleanPrompt.replace(clearMemoryPunctuationRegex, "") == "清除记忆") {
            return ParseResult.ClearMemory(
                groupName = groupName,
                sender = sender,
                rawMessageContent = messageContent
            )
        }

        if (cleanPrompt.isBlank()) {
            return ParseResult.Skip("群 [$groupName] 剥离触发词后内容为空")
        }

        return ParseResult.Prompt(
            groupName = groupName,
            sender = sender,
            cleanPrompt = cleanPrompt,
            rawMessageContent = messageContent
        )
    }

    internal fun normalizeSpaces(text: String): String {
        return text
            .replace('\u2005', ' ')
            .replace('\u00A0', ' ')
            .replace('\u3000', ' ')
            .replace("\u200B", "")
            .replace("\uFEFF", "")
    }

    private fun splitSenderAndContent(text: String): Pair<String, String> {
        val colonIndex = text.indexOfAny(charArrayOf(':', '：'))
        if (colonIndex in 1..40) {
            val prefix = text.substring(0, colonIndex).trim()
            val isUrlScheme = prefix.equals("http", ignoreCase = true) ||
                prefix.equals("https", ignoreCase = true)
            val hasNewline = prefix.contains('\n') || prefix.contains('\r')
            if (prefix.isNotEmpty() && !isUrlScheme && !hasNewline) {
                val content = text.substring(colonIndex + 1).trim()
                return prefix to content
            }
        }
        return "" to text
    }
}
