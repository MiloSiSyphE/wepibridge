package com.wechatbot.local.tools

object PlainTextFormatter {

    private val fencedCodeBlockRegex = Regex("""```[a-zA-Z0-9_+-]*\n?([\s\S]*?)```""")
    private val headingRegex = Regex("""(?m)^\s{0,3}#{1,6}\s+(.+?)\s*#*\s*$""")
    private val boldAsteriskRegex = Regex("""\*\*([^\n*]+?)\*\*""")
    private val boldUnderscoreRegex = Regex("""__([^\n_]+?)__""")
    private val italicAsteriskRegex = Regex("""(?<![\w*])\*([^\n*]+?)\*(?![\w*])""")
    private val inlineCodeRegex = Regex("""`([^`\n]+)`""")
    private val openAiCitationRegex = Regex("""[（(]\s*\[([^\]]+)\]\((https?://[^)\s]+)\)\s*[）)]""")
    private val markdownLinkRegex = Regex("""\[([^\]]+)\]\((https?://[^)\s]+)\)""")
    private val utmOpenAiParamRegex = Regex("""([?&])utm_source=openai(?:&|$)""", RegexOption.IGNORE_CASE)
    private val blockquoteRegex = Regex("""(?m)^\s*>\s?""")
    private val hrRegex = Regex("""(?m)^\s*([-*_])\1{2,}\s*$""")
    private val bulletDashRegex = Regex("""(?m)^(\s*)[-*]\s+""")
    private val tableDividerRegex = Regex("""^\s*\|?(?:\s*:?-{2,}:?\s*\|)+\s*:?-{2,}:?\s*\|?\s*$""")
    private val multiBlankLinesRegex = Regex("""\n{3,}""")

    fun cleanForWeChat(raw: String): String {
        if (raw.isBlank()) return ""
        var text = raw.replace("\r\n", "\n").trim()

        // 1. Convert fenced code blocks into clean plain text blocks.
        text = fencedCodeBlockRegex.replace(text) { m ->
            m.groupValues[1].trim()
        }

        // 2a. Convert OpenAI native search parenthesized citations ([domain](url?utm_source=openai)) -> （来源：domain）.
        text = openAiCitationRegex.replace(text) { m ->
            val label = m.groupValues[1].trim()
            if (label.isEmpty()) "" else "（来源：$label）"
        }

        // 2b. Convert Markdown links [title](url) -> title (url) (or just url if identical), stripping utm_source=openai.
        text = markdownLinkRegex.replace(text) { m ->
            val label = m.groupValues[1].trim()
            val url = stripTrackingParams(m.groupValues[2].trim())
            if (label.equals(url, ignoreCase = true)) url else "$label ($url)"
        }

        // 3. Convert simple Markdown pipe tables into readable plain-text rows.
        text = convertPipeTables(text)

        // 4. Headings -> 【Title】.
        text = headingRegex.replace(text) { m ->
            val title = m.groupValues[1].trim()
            if (title.startsWith("【") && title.endsWith("】")) title else "【$title】"
        }

        // 5. Remove bold/italic/inline-code markers without losing text.
        text = boldAsteriskRegex.replace(text) { it.groupValues[1] }
        text = boldUnderscoreRegex.replace(text) { it.groupValues[1] }
        text = italicAsteriskRegex.replace(text) { it.groupValues[1] }
        text = inlineCodeRegex.replace(text) { it.groupValues[1] }

        // 6. Clean blockquotes, horizontal rules, and leading markdown dashes.
        text = blockquoteRegex.replace(text, "")
        text = hrRegex.replace(text, "")
        text = bulletDashRegex.replace(text) { m -> "${m.groupValues[1]}• " }

        return deduplicateAdjacentHalfRepeat(
            text
                .replace(multiBlankLinesRegex, "\n\n")
                .trim()
        )
    }

    /**
     * Guards against upstream Responses-to-Chat proxies occasionally streaming two identical
     * output blocks (e.g., commentary + final_answer) back-to-back into delta.content.
     */
    internal fun deduplicateAdjacentHalfRepeat(text: String): String {
        val trimmed = text.trim()
        if (trimmed.length < 12) return trimmed

        // Case 1: Exact byte-for-byte halved repeat (e.g. "A。A。")
        if (trimmed.length % 2 == 0) {
            val mid = trimmed.length / 2
            val first = trimmed.substring(0, mid)
            val second = trimmed.substring(mid)
            if (first == second) return first.trim()
        }

        // Case 2: Separated by whitespace/newlines (e.g. "A。\n\nA。")
        val mid = trimmed.length / 2
        val windowStart = (mid - 4).coerceAtLeast(6)
        val windowEnd = (mid + 4).coerceAtMost(trimmed.length - 6)
        for (split in windowStart..windowEnd) {
            if (trimmed[split].isWhitespace()) {
                val left = trimmed.substring(0, split).trim()
                val right = trimmed.substring(split).trim()
                if (left.length >= 6 && left == right) {
                    return left
                }
            }
        }
        return trimmed
    }

    private fun convertPipeTables(input: String): String {
        val lines = input.lines()
        val out = ArrayList<String>(lines.size)
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val next = lines.getOrNull(i + 1)
            if (line.contains('|') && next != null && tableDividerRegex.matches(next)) {
                val headers = splitTableCells(line)
                i += 2
                while (i < lines.size && lines[i].contains('|') && lines[i].trim().isNotEmpty()) {
                    val cells = splitTableCells(lines[i])
                    if (cells.isNotEmpty()) {
                        val rowText = if (headers.size == cells.size && headers.size >= 2) {
                            val pairs = headers.indices.mapNotNull { idx ->
                                val h = headers[idx]
                                val v = cells[idx]
                                if (h.isEmpty() && v.isEmpty()) null else "$h：$v"
                            }
                            "• " + pairs.joinToString("；")
                        } else {
                            "• " + cells.joinToString(" | ")
                        }
                        out.add(rowText)
                    }
                    i++
                }
            } else {
                out.add(line)
                i++
            }
        }
        return out.joinToString("\n")
    }

    private fun stripTrackingParams(url: String): String {
        val cleaned = utmOpenAiParamRegex.replace(url) { m ->
            if (m.value.endsWith("&")) m.groupValues[1] else ""
        }
        return cleaned.trimEnd('?', '&')
    }

    private fun splitTableCells(row: String): List<String> {
        return row.trim()
            .removePrefix("|")
            .removeSuffix("|")
            .split('|')
            .map { it.trim() }
    }
}
