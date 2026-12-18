package com.wechatbot.local.wechat

import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

data class NormalizedPoint(
    val normX: Int,
    val normY: Int
) {
    fun toPixelCoords(width: Int, height: Int): Pair<Float, Float> {
        val x = (normX.coerceIn(0, 1000) / 1000f) * width.toFloat()
        val y = (normY.coerceIn(0, 1000) / 1000f) * height.toFloat()
        return x to y
    }
}

sealed class ChatQuoteInspection {
    data class QuotedImage(val point: NormalizedPoint) : ChatQuoteInspection()
    data class QuotedText(val quotedAuthor: String, val quotedSnippet: String) : ChatQuoteInspection()
    data object None : ChatQuoteInspection()
    data class Error(val reason: String) : ChatQuoteInspection()
}

/**
 * Pure-Kotlin routing, prompt templates, and coordinate-grounding parsers for
 * the "Quote an image + @bot -> Accessibility open & save -> read MediaStore original" workflow.
 */
object QuotedImageHelper {

    private val explicitImageQuoteTags = listOf(
        "[图片]", "[image]", "[photo]"
    )

    private val strongImageInspectionCues = listOf(
        "看图", "看一下图", "看下图", "看看图", "帮我看图", "帮看图",
        "看看这张", "看一下这张", "看下这张", "帮我看下这张", "帮我看一下这张",
        "识图", "认图", "读图", "解图", "解析图", "分析图", "总结图", "总结一下图", "总结这张",
        "翻译图", "翻译这张", "翻译一下这张",
        "这张图", "这图", "该图", "原图", "图片", "截图", "截屏", "照片", "相片", "配图",
        "图里", "图中", "图上", "画的是", "拍的是", "上面写的", "图中的", "图里的",
        "ocr", "提取文字", "识别文字", "识别图"
    )

    /**
     * Natural Chinese phrasing when a user quotes a photo and asks the bot to identify or inspect
     * it WITHOUT explicitly typing the word "图/图片" (e.g. "识别一下 这是什么酒", "这是啥", "帮我认一下").
     */
    private val visualIdentifyCues = listOf(
        "识别一下", "识别下", "帮我识别", "帮识别", "识别出", "识别这", "辨认", "辨别",
        "认一下", "认下", "认一认", "帮我认", "帮认", "鉴定一下", "鉴定下", "帮我鉴定",
        "这是什么", "这是啥", "这啥", "这是哪", "这叫什么", "这叫啥", "这属于什么",
        "什么牌子", "什么品牌", "什么型号", "什么品种", "什么酒", "什么花", "什么车", "什么表", "什么菜", "什么东西",
        "哪款", "哪个牌子", "哪个品牌", "啥牌子", "啥酒", "啥型号",
        "上面写", "里面写", "写的啥", "写的什么", "什么字",
        "这瓶", "这杯", "这道", "这件", "这双", "这台", "这辆", "这只", "这条", "这盒", "这袋", "这罐", "这包", "这本", "这页", "这张"
    )

    private val shortInspectOrTranslateCues = listOf(
        "看看", "看一下", "看下", "帮我看", "帮看", "瞧瞧", "瞅瞅",
        "识别", "翻译", "翻一下", "提取", "解释一下", "解读一下", "总结一下", "分析一下"
    )

    private val directInspectionAnchorCues = listOf(
        "这张", "这图", "该图", "图里", "图中", "图上",
        "看图", "看一下图", "看下图", "看看图", "识图", "读图", "截图", "截屏",
        "ocr", "提取文字", "识别文字",
        "识别一下", "识别下", "帮我识别", "辨认", "认一下", "帮我认",
        "这是什么", "这是啥", "这啥", "这瓶", "这杯", "这件", "这双", "这台", "这辆", "这盒", "这罐"
    )

    private val nonInspectionExclusions = listOf(
        "生成图片", "生成一张", "画一张", "画个图", "画幅图", "找一张", "发一张", "搜一张",
        "压缩图片", "图片压缩", "图片转", "图片格式", "图片大小", "图片尺寸", "怎么做图", "什么软件作图"
    )

    private val nonImageTopicExclusions = listOf(
        "天气", "预报", "定时", "提醒", "闹钟", "发邮件", "邮件", "待办", "todo",
        "在吗", "你好", "早安", "晚安", "谢谢", "哈哈", "清除记忆", "查看记忆", "新开会话", "遗忘全部"
    )

    fun isAmbientImageMessage(content: String?): Boolean {
        val lower = content?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (lower.isEmpty()) return false
        return explicitImageQuoteTags.any { lower.contains(it) }
    }

    /**
     * Decides whether a triggered @mention message should invoke the Accessibility
     * quoted-image capture flow.
     *
     * Because Android WeChat 8.0.80 notifications strip quoted-image metadata from EXTRA_TEXT:
     * 1. Bare mentions ("@bot" with no text) ALWAYS check for a quoted-image thumbnail, since
     *    quoting a photo + bare "@bot" is the most common gesture.
     * 2. Explicit image cues ("看一下图片", "这张图", "截图", "OCR") and natural visual
     *    identification phrasing ("识别一下 这是什么酒", "这是啥", "帮我认一下") trigger capture.
     * 3. Short inspection/translate cues ("看看", "翻译一下") trigger when concise (<= 16 chars)
     *    or when a quote tag is present.
     * 4. When an `[图片]` appeared in this group's recent L1 ambient messages, short non-utility
     *    questions (<= 24 chars) also check for a quoted-image thumbnail.
     */
    fun shouldAttemptQuotedImageCapture(
        cleanPrompt: String,
        quotedContent: String?,
        isQuoteReply: Boolean,
        isBareMention: Boolean = false,
        hasRecentGroupImage: Boolean = false
    ): Boolean {
        val quoteLower = quotedContent?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (explicitImageQuoteTags.any { quoteLower.contains(it) }) {
            return true
        }

        val promptTrimmed = cleanPrompt.trim()
        val promptLower = promptTrimmed.lowercase(Locale.ROOT)

        // Bare mention ("@bot" with empty body) — very frequently used when quoting an image!
        if (isBareMention || promptLower.isEmpty()) {
            return true
        }

        // 1. Explicit image/screenshot/OCR wording
        if (strongImageInspectionCues.any { promptLower.contains(it) }) {
            val hasDirectAnchor = directInspectionAnchorCues.any { promptLower.contains(it) }
            val hasExclusion = nonInspectionExclusions.any { promptLower.contains(it) }
            return !(hasExclusion && !hasDirectAnchor)
        }

        // 2. Natural identification/demonstrative phrasing without saying "图片"
        if (visualIdentifyCues.any { promptLower.contains(it) }) {
            return true
        }

        // 3. Concise inspect/translate prompts (e.g. "看看", "翻译一下", "识别", "总结一下")
        //    Avoid triggering on long pure-text prompts like "翻译一下这段英文: Hello world..."
        if ((promptTrimmed.length <= 16 || (isQuoteReply && quoteLower.isEmpty())) &&
            shortInspectOrTranslateCues.any { promptLower.contains(it) }
        ) {
            return true
        }

        // 4. Recent [图片] posted in the group within the last few minutes + concise question
        if (hasRecentGroupImage &&
            promptTrimmed.length <= 24 &&
            nonImageTopicExclusions.none { promptLower.contains(it) } &&
            nonInspectionExclusions.none { promptLower.contains(it) }
        ) {
            return true
        }

        return false
    }

    /**
     * Returns true when the user's text strongly implies they expected the bot to inspect
     * a specific image (used to prevent hallucination if no quoted-image pill was found in chat).
     */
    fun looksLikeDirectImageRequest(cleanPrompt: String): Boolean {
        val lower = cleanPrompt.trim().lowercase(Locale.ROOT)
        if (lower.isEmpty()) return false
        return directInspectionAnchorCues.any { lower.contains(it) } ||
            lower.contains("看一下图片") ||
            lower.contains("看下图片") ||
            lower.contains("看看图片") ||
            lower.contains("分析图片") ||
            lower.contains("解析图片") ||
            lower.contains("翻译图片") ||
            lower.contains("总结图片") ||
            lower.contains("什么酒") ||
            lower.contains("什么牌子") ||
            lower.contains("什么型号")
    }

    /**
     * When a group's session has cooled down (> 5 min idle) and the notification didn't include
     * quoted text, checks whether a concise @mention might be quoting one of our previous bot
     * messages as a follow-up (so we can read the quote pill and revive that exact session).
     */
    fun shouldInspectCooldownFollowUp(
        cleanPrompt: String,
        quotedContent: String?,
        isQuoteReply: Boolean,
        isBareMention: Boolean,
        isSessionCooledDown: Boolean
    ): Boolean {
        if (!isSessionCooledDown) return false
        if (!quotedContent.isNullOrBlank()) return false
        if (isQuoteReply || isBareMention) return true

        val trimmed = cleanPrompt.trim()
        if (trimmed.isEmpty() || trimmed.length > 30) return false
        val lower = trimmed.lowercase(Locale.ROOT)
        if (nonImageTopicExclusions.any { lower.contains(it) }) return false
        if (nonInspectionExclusions.any { lower.contains(it) }) return false
        return true
    }

    fun buildInspectChatQuotePrompt(
        sender: String,
        promptSnippet: String,
        screenWidth: Int,
        screenHeight: Int,
        isBareMention: Boolean = false
    ): String {
        val senderHint = sender.trim().take(24)
        val textHint = promptSnippet.trim().replace(Regex("""\s+"""), " ").take(48)
        return buildString {
            append("这是微信群聊界面截图（尺寸 ").append(screenWidth).append('x').append(screenHeight).append("）。\n")
            append("任务：找到目标消息气泡，并检查该气泡正下方是否有微信【灰底引用块】。\n")
            append("目标消息特征：")
            if (senderHint.isNotEmpty()) {
                append("左侧消息发送者「").append(senderHint).append("」")
                if (textHint.isNotEmpty() || isBareMention) append("，")
            }
            when {
                isBareMention && textHint.isNotEmpty() ->
                    append("消息气泡仅包含触发词「").append(textHint).append("」（无其他正文）")
                isBareMention ->
                    append("消息气泡仅包含 @ 机器人的触发词（无其他正文）")
                textHint.isNotEmpty() ->
                    append("消息文字包含「").append(textHint).append("」")
            }
            append("（如有多条相似消息，务必取最靠近屏幕底部、最新的一条；若群未显示昵称，则优先按气泡文字与最底部左侧气泡定位；忽略右侧绿色自己发出的气泡）。\n")
            append("检查该左侧气泡正下方的灰底引用块，分三种情况只输出单行纯 JSON：\n")
            append("1. 引用块包含【方形小图片缩略图】：{\"quote_type\":\"image\",\"x\":438,\"y\":580}（x/y 为小缩略图中心点，整数 0~1000）\n")
            append("2. 引用块是【文字引用】（没有图片缩略图）：{\"quote_type\":\"text\",\"quoted_author\":\"被引用作者名\",\"quoted_snippet\":\"完整摘录引用块里显示的文字\"}\n")
            append("3. 该气泡正下方【没有灰底引用块】：{\"quote_type\":\"none\"}\n")
            append("严禁输出多余解释或 Markdown 代码块。")
        }
    }

    fun parseChatQuoteInspection(rawResponse: String): ChatQuoteInspection {
        val json = extractFirstJsonObject(rawResponse) ?: return ChatQuoteInspection.None
        val quoteType = json.optString("quote_type", "").trim().lowercase(Locale.ROOT)
        return when (quoteType) {
            "image" -> {
                val pt = extractPoint(json, primaryX = "x", primaryY = "y")
                if (pt != null && pt.normX in 30..970 && pt.normY in 80..920) {
                    ChatQuoteInspection.QuotedImage(pt)
                } else {
                    ChatQuoteInspection.None
                }
            }

            "text" -> {
                val author = json.optString("quoted_author", "").trim()
                val snippet = json.optString("quoted_snippet", "").trim()
                if (snippet.isNotEmpty()) {
                    ChatQuoteInspection.QuotedText(author, snippet)
                } else {
                    ChatQuoteInspection.None
                }
            }

            "none" -> ChatQuoteInspection.None

            else -> {
                // Backward-compatible fallback for legacy {"found":true,"x":...,"y":...} output.
                val legacyPoint = parseQuotedImageLocateResult(rawResponse)
                if (legacyPoint != null) {
                    ChatQuoteInspection.QuotedImage(legacyPoint)
                } else {
                    ChatQuoteInspection.None
                }
            }
        }
    }

    fun buildLocateQuotedImagePrompt(
        sender: String,
        promptSnippet: String,
        screenWidth: Int,
        screenHeight: Int,
        isBareMention: Boolean = false
    ): String {
        val senderHint = sender.trim().take(24)
        val textHint = promptSnippet.trim().replace(Regex("""\s+"""), " ").take(48)
        return buildString {
            append("这是微信群聊界面截图（尺寸 ").append(screenWidth).append('x').append(screenHeight).append("）。\n")
            append("任务：定位目标消息正下方的「引用图片小缩略图」。\n")
            append("目标消息特征：")
            if (senderHint.isNotEmpty()) {
                append("发送者「").append(senderHint).append("」")
                if (textHint.isNotEmpty() || isBareMention) append("，")
            }
            when {
                isBareMention && textHint.isNotEmpty() ->
                    append("消息气泡仅包含触发词「").append(textHint).append("」（无其他正文）")
                isBareMention ->
                    append("消息气泡仅包含 @ 机器人的触发词（无其他正文）")
                textHint.isNotEmpty() ->
                    append("消息文字包含「").append(textHint).append("」")
            }
            append("（如有多条相似消息，务必取最靠近屏幕底部、最新的一条）。\n")
            append("注意：部分微信群可能未开启显示群成员昵称，如果画面中看不到发送者名字，请优先依据【气泡文字内容】和【最靠近底部的左侧消息气泡】定位。\n")
            append("请检查该条左侧消息气泡正下方，是否存在一个灰底引用块，且引用块里面包含一张【方形小图片缩略图】（纯文字引用不算，右侧绿色自己发出的气泡也不算）。\n")
            append("如果找到，返回该小图片缩略图中心点的归一化坐标（整数 0~1000，左上角[0,0]，右下角[1000,1000]）。\n")
            append("严禁输出多余解释，只输出单行纯 JSON：\n")
            append("找到：{\"found\":true,\"x\":438,\"y\":580}\n")
            append("未找到：{\"found\":false}")
        }
    }

    fun buildLocateViewerSaveButtonPrompt(screenWidth: Int, screenHeight: Int): String {
        return buildString {
            append("这是 Android 微信界面截图（尺寸 ").append(screenWidth).append('x').append(screenHeight).append("）。\n")
            append("任务：判断当前是否已打开微信【全屏看图器】，并找出屏幕最底部悬浮的半透明圆形工具栏中的「下载/保存图片」按钮中心坐标。\n")
            append("重要提醒：\n")
            append("1. 被查看的图片本身可能也是一张手机截屏，请忽略图片内容本身，只看屏幕最底部（y 约 850~970 区域）微信自带的那一排半透明圆形图标按钮（通常依次为：AI处理、转发箭头、下载保存↓、九宫格、更多···）。\n")
            append("2. 「下载/保存图片」图标特征：圆形灰色半透明底，里面是一个【向下的箭头指向底部小托盘/方框】，通常位于转发箭头和九宫格图标之间。\n")
            append("3. 如果当前仍在聊天列表、文字引用页或底部没有这排圆形看图工具栏，请返回 {\"has_save_button\":false}。\n")
            append("严禁输出多余解释，只输出单行纯 JSON（归一化坐标 0~1000）：\n")
            append("存在：{\"has_save_button\":true,\"x\":702,\"y\":927}\n")
            append("不存在：{\"has_save_button\":false}")
        }
    }

    fun parseQuotedImageLocateResult(rawResponse: String): NormalizedPoint? {
        val json = extractFirstJsonObject(rawResponse) ?: return null
        if (!json.optBoolean("found", false)) return null
        val point = extractPoint(json, primaryX = "x", primaryY = "y") ?: return null
        // Strictly inside the chat message viewport (excluding top status/header bar and bottom input bar).
        if (point.normX !in 30..970 || point.normY !in 80..920) return null
        return point
    }

    fun parseViewerSaveButtonResult(rawResponse: String): NormalizedPoint? {
        val json = extractFirstJsonObject(rawResponse) ?: return null
        val hasButton = if (json.has("has_save_button")) {
            json.optBoolean("has_save_button", false)
        } else {
            json.optBoolean("found", false)
        }
        if (!hasButton) return null

        val point = extractPoint(json, primaryX = "x", primaryY = "y")
            ?: extractPoint(json, primaryX = "save_x", primaryY = "save_y")
            ?: return null

        // Strictly inside the bottom-right floating toolbar band of WeChat's full-screen image viewer.
        if (point.normX !in 420..960 || point.normY !in 760..985) return null
        return point
    }

    fun isWeChatSavedImageMatch(relativePath: String?, displayName: String?): Boolean {
        val pathLower = relativePath?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val nameLower = displayName?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return pathLower.contains("weixin") ||
            pathLower.contains("wechat") ||
            nameLower.startsWith("mmexport")
    }

    fun formatCachedSaveButtonKey(width: Int, height: Int): String =
        "viewer_save_btn_${width}x${height}"

    fun encodeCachedSavePoint(point: NormalizedPoint): String =
        "${point.normX},${point.normY}"

    fun decodeCachedSavePoint(raw: String?): NormalizedPoint? {
        val parts = raw?.trim()?.split(",") ?: return null
        if (parts.size != 2) return null
        val x = parts[0].trim().toIntOrNull() ?: return null
        val y = parts[1].trim().toIntOrNull() ?: return null
        if (x !in 420..960 || y !in 760..985) return null
        return NormalizedPoint(x, y)
    }

    /**
     * Computes the fraction of sampled pixels inside [left..right) x [top..bottom) whose L1 RGB
     * difference between two frames meets or exceeds [pixelThreshold].
     */
    fun computeRegionDiffRatio(
        width: Int,
        height: Int,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        step: Int = 2,
        pixelThreshold: Int = 45,
        pixelA: (x: Int, y: Int) -> Int,
        pixelB: (x: Int, y: Int) -> Int
    ): Float {
        val x0 = left.coerceIn(0, (width - 1).coerceAtLeast(0))
        val y0 = top.coerceIn(0, (height - 1).coerceAtLeast(0))
        val x1 = right.coerceIn(0, width)
        val y1 = bottom.coerceIn(0, height)
        if (x1 <= x0 || y1 <= y0) return 0f

        val stride = step.coerceAtLeast(1)
        var total = 0
        var changed = 0
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                val a = pixelA(x, y)
                val b = pixelB(x, y)
                val delta = abs(((a ushr 16) and 0xFF) - ((b ushr 16) and 0xFF)) +
                    abs(((a ushr 8) and 0xFF) - ((b ushr 8) and 0xFF)) +
                    abs((a and 0xFF) - (b and 0xFF))
                total++
                if (delta >= pixelThreshold) {
                    changed++
                }
                x += stride
            }
            y += stride
        }
        return if (total > 0) changed.toFloat() / total.toFloat() else 0f
    }

    /**
     * Samples the main screen viewport (excluding top status bar and bottom gesture/toolbar strip)
     * to detect whether tapping a quoted thumbnail actually transitioned from chat to full-screen viewer.
     */
    fun computeViewportChangeRatio(
        width: Int,
        height: Int,
        pixelA: (x: Int, y: Int) -> Int,
        pixelB: (x: Int, y: Int) -> Int
    ): Float {
        return computeRegionDiffRatio(
            width = width,
            height = height,
            left = (width * 0.06f).roundToInt(),
            top = (height * 0.10f).roundToInt(),
            right = (width * 0.94f).roundToInt(),
            bottom = (height * 0.88f).roundToInt(),
            step = 16,
            pixelThreshold = 45,
            pixelA = pixelA,
            pixelB = pixelB
        )
    }

    fun hasScreenTransitioned(
        width: Int,
        height: Int,
        pixelA: (x: Int, y: Int) -> Int,
        pixelB: (x: Int, y: Int) -> Int,
        minDiffRatio: Float = 0.15f
    ): Boolean = computeViewportChangeRatio(width, height, pixelA, pixelB) >= minDiffRatio

    /**
     * WeChat's full-screen image viewer auto-hides its bottom floating toolbar after ~3-5 seconds.
     * Comparing the save-button patch between the initial viewer frame (toolbar visible) and a fresh
     * pre-tap frame reliably detects whether the toolbar is still on screen before dispatching a tap
     * (tapping when hidden would close the viewer instead of saving).
     */
    fun isToolbarButtonStillVisible(
        width: Int,
        height: Int,
        centerX: Int,
        centerY: Int,
        radiusPx: Int = 44,
        pixelInitial: (x: Int, y: Int) -> Int,
        pixelNow: (x: Int, y: Int) -> Int,
        maxChangedRatio: Float = 0.18f
    ): Boolean {
        val diff = computeRegionDiffRatio(
            width = width,
            height = height,
            left = centerX - radiusPx,
            top = centerY - radiusPx,
            right = centerX + radiusPx,
            bottom = centerY + radiusPx,
            step = 2,
            pixelThreshold = 45,
            pixelA = pixelInitial,
            pixelB = pixelNow
        )
        return diff < maxChangedRatio
    }

    /**
     * Checks whether the floating save button patch contains bright white icon strokes (the ↓ glyph),
     * used as a lightweight local sanity check before taking the cached fast-path tap.
     */
    fun hasBrightSaveIconPixels(
        width: Int,
        height: Int,
        centerX: Int,
        centerY: Int,
        radiusPx: Int = 28,
        minBrightRatio: Float = 0.06f,
        pixelAt: (x: Int, y: Int) -> Int
    ): Boolean {
        val x0 = (centerX - radiusPx).coerceIn(0, (width - 1).coerceAtLeast(0))
        val y0 = (centerY - radiusPx).coerceIn(0, (height - 1).coerceAtLeast(0))
        val x1 = (centerX + radiusPx).coerceIn(0, width)
        val y1 = (centerY + radiusPx).coerceIn(0, height)
        if (x1 <= x0 || y1 <= y0) return false

        var total = 0
        var bright = 0
        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                val argb = pixelAt(x, y)
                val r = (argb ushr 16) and 0xFF
                val g = (argb ushr 8) and 0xFF
                val b = argb and 0xFF
                total++
                if (r >= 190 && g >= 190 && b >= 190) {
                    bright++
                }
                x += 2
            }
            y += 2
        }
        return total > 0 && (bright.toFloat() / total.toFloat()) >= minBrightRatio
    }

    private fun extractPoint(
        json: JSONObject,
        primaryX: String,
        primaryY: String
    ): NormalizedPoint? {
        if (json.has(primaryX) && json.has(primaryY)) {
            val xVal = json.optDouble(primaryX, Double.NaN)
            val yVal = json.optDouble(primaryY, Double.NaN)
            if (!xVal.isNaN() && !yVal.isNaN()) {
                return NormalizedPoint(xVal.roundToInt(), yVal.roundToInt())
            }
        }
        val arr = json.optJSONArray("point") ?: json.optJSONArray("center")
        if (arr != null && arr.length() >= 2) {
            val xVal = arr.optDouble(0, Double.NaN)
            val yVal = arr.optDouble(1, Double.NaN)
            if (!xVal.isNaN() && !yVal.isNaN()) {
                return NormalizedPoint(xVal.roundToInt(), yVal.roundToInt())
            }
        }
        return null
    }

    private fun extractFirstJsonObject(raw: String): JSONObject? {
        val cleaned = raw
            .replace(Regex("""```(?:json)?\s*""", RegexOption.IGNORE_CASE), "")
            .replace("```", "")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return try {
            JSONObject(cleaned.substring(start, end + 1))
        } catch (_: Exception) {
            null
        }
    }
}
