package com.wechatbot.local

import com.wechatbot.local.llm.ImageAttachment
import com.wechatbot.local.llm.LlmApiClient
import com.wechatbot.local.memory.ChatMessage
import com.wechatbot.local.tools.PlainTextFormatter
import com.wechatbot.local.wechat.ChatQuoteInspection
import com.wechatbot.local.wechat.NormalizedPoint
import com.wechatbot.local.wechat.QuotedImageHelper
import com.wechatbot.local.wechat.RawNotificationPayload
import com.wechatbot.local.wechat.WeChatMessageParser
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuotedImageVisionTest {

    @Test
    fun `shouldAttemptQuotedImageCapture matches image inspection requests bare mentions and natural identify phrasing`() {
        // Explicit image cues
        assertTrue(QuotedImageHelper.shouldAttemptQuotedImageCapture("看一下图片", null, false))
        assertTrue(QuotedImageHelper.shouldAttemptQuotedImageCapture("这张图讲了什么", null, false))
        assertTrue(QuotedImageHelper.shouldAttemptQuotedImageCapture("帮我提取截图里的文字", null, false))
        assertTrue(QuotedImageHelper.shouldAttemptQuotedImageCapture("OCR 识别一下", null, false))
        assertTrue(QuotedImageHelper.shouldAttemptQuotedImageCapture("看图说话", null, false))
        assertTrue(QuotedImageHelper.shouldAttemptQuotedImageCapture("图里的数据准吗", null, false))
        assertTrue(QuotedImageHelper.shouldAttemptQuotedImageCapture("怎么看", "张三: [图片]", true))

        // Regression cases from real group testing: natural identification without word "图" + bare @ mention
        assertTrue(QuotedImageHelper.shouldAttemptQuotedImageCapture("识别一下 这是什么酒", null, false))
        assertTrue(QuotedImageHelper.shouldAttemptQuotedImageCapture("这是啥牌子", null, false))
        assertTrue(QuotedImageHelper.shouldAttemptQuotedImageCapture("帮我认一下", null, false))
        assertTrue(QuotedImageHelper.shouldAttemptQuotedImageCapture("这瓶多少钱", null, false))
        assertTrue(QuotedImageHelper.shouldAttemptQuotedImageCapture("翻译一下", null, false))
        assertTrue(QuotedImageHelper.shouldAttemptQuotedImageCapture("看看", null, false))
        assertTrue(QuotedImageHelper.shouldAttemptQuotedImageCapture("", null, false, isBareMention = true))
        assertTrue(QuotedImageHelper.shouldAttemptQuotedImageCapture("多少钱", null, false, hasRecentGroupImage = true))

        // Plain text queries without recent group image must NOT trigger WeChat screen flash.
        assertFalse(QuotedImageHelper.shouldAttemptQuotedImageCapture("介绍一下", null, false))
        assertFalse(QuotedImageHelper.shouldAttemptQuotedImageCapture("今天上海天气怎么样", null, false))
        assertFalse(QuotedImageHelper.shouldAttemptQuotedImageCapture("在吗", null, false))
        assertFalse(QuotedImageHelper.shouldAttemptQuotedImageCapture("翻译一下这段很长的英文段落 Hello world how are you doing today", null, false))
        assertFalse(QuotedImageHelper.shouldAttemptQuotedImageCapture("今天上海天气怎么样", null, false, hasRecentGroupImage = true))

        // Non-inspection image questions (generation / tools) must not trigger quoted-image capture.
        assertFalse(QuotedImageHelper.shouldAttemptQuotedImageCapture("帮我画一张图片", null, false))
        assertFalse(QuotedImageHelper.shouldAttemptQuotedImageCapture("怎么压缩图片体积", null, false))
        assertFalse(QuotedImageHelper.shouldAttemptQuotedImageCapture("生成一张猫咪图片", null, false))
    }

    @Test
    fun `looksLikeDirectImageRequest identifies explicit visual requests`() {
        assertTrue(QuotedImageHelper.looksLikeDirectImageRequest("看一下图片"))
        assertTrue(QuotedImageHelper.looksLikeDirectImageRequest("帮我看图"))
        assertTrue(QuotedImageHelper.looksLikeDirectImageRequest("这张图里写的啥"))
        assertTrue(QuotedImageHelper.looksLikeDirectImageRequest("识别一下 这是什么酒"))
        assertTrue(QuotedImageHelper.looksLikeDirectImageRequest("这是什么花"))
        assertFalse(QuotedImageHelper.looksLikeDirectImageRequest("介绍一下 AirPods"))
    }

    @Test
    fun `isAmbientImageMessage detects WeChat ambient image placeholders`() {
        assertTrue(QuotedImageHelper.isAmbientImageMessage("[图片]"))
        assertTrue(QuotedImageHelper.isAmbientImageMessage("（引用「张三: [图片]」）看看"))
        assertFalse(QuotedImageHelper.isAmbientImageMessage("今天吃什么"))
    }

    @Test
    fun `parseQuotedImageLocateResult parses clean and fenced JSON and rejects out-of-bounds`() {
        val clean = QuotedImageHelper.parseQuotedImageLocateResult("""{"found":true,"x":438,"y":580}""")
        assertEquals(NormalizedPoint(438, 580), clean)
        val (px, py) = clean!!.toPixelCoords(1080, 2092)
        assertEquals(473, px.toInt())
        assertEquals(1213, py.toInt())

        val fenced = QuotedImageHelper.parseQuotedImageLocateResult(
            "```json\n{\"found\": true, \"x\": 440.4, \"y\": 579.6}\n```"
        )
        assertEquals(NormalizedPoint(440, 580), fenced)

        assertNull(QuotedImageHelper.parseQuotedImageLocateResult("""{"found":false}"""))
        // Out of chat viewport (status bar / bottom input bar)
        assertNull(QuotedImageHelper.parseQuotedImageLocateResult("""{"found":true,"x":438,"y":20}"""))
        assertNull(QuotedImageHelper.parseQuotedImageLocateResult("""{"found":true,"x":438,"y":970}"""))
    }

    @Test
    fun `parseViewerSaveButtonResult parses download icon and guards toolbar region`() {
        val ok = QuotedImageHelper.parseViewerSaveButtonResult("""{"has_save_button":true,"x":702,"y":927}""")
        assertEquals(NormalizedPoint(702, 927), ok)
        val (px, py) = ok!!.toPixelCoords(1080, 2092)
        assertEquals(758, px.toInt())
        assertEquals(1939, py.toInt())

        val altKeys = QuotedImageHelper.parseViewerSaveButtonResult("""{"has_save_button":true,"save_x":700,"save_y":925}""")
        assertEquals(NormalizedPoint(700, 925), altKeys)

        assertNull(QuotedImageHelper.parseViewerSaveButtonResult("""{"has_save_button":false,"x":702,"y":927}"""))
        // Must reject coordinates outside the bottom-right floating toolbar band
        assertNull(QuotedImageHelper.parseViewerSaveButtonResult("""{"has_save_button":true,"x":500,"y":400}"""))
        assertNull(QuotedImageHelper.parseViewerSaveButtonResult("""{"has_save_button":true,"x":120,"y":927}"""))
    }

    @Test
    fun `isWeChatSavedImageMatch filters WeiXin directory and mmexport files strictly`() {
        assertTrue(QuotedImageHelper.isWeChatSavedImageMatch("Pictures/WeiXin/", "mmexport1797496847335.jpg"))
        assertTrue(QuotedImageHelper.isWeChatSavedImageMatch("Pictures/WeiXin/", "IMG_001.jpg"))
        assertTrue(QuotedImageHelper.isWeChatSavedImageMatch("", "mmexport1797496847335.jpg"))
        assertFalse(QuotedImageHelper.isWeChatSavedImageMatch("Pictures/Screenshots/", "Screenshot_20261217.png"))
        assertFalse(QuotedImageHelper.isWeChatSavedImageMatch("DCIM/Camera/", "PXL_20261217.jpg"))
    }

    @Test
    fun `LlmApiClient buildRequestPayload preserves string content without images and emits multimodal array with images`() {
        val textOnly = LlmApiClient.buildRequestPayload(
            model = "demo-model",
            systemPrompt = "sys",
            history = listOf(ChatMessage("user", "hi"), ChatMessage("assistant", "hello")),
            userPrompt = "question"
        )
        val textMsgs = textOnly.getJSONArray("messages")
        assertTrue(textMsgs.getJSONObject(3).get("content") is String)
        assertEquals("question", textMsgs.getJSONObject(3).getString("content"))

        val withImg = LlmApiClient.buildRequestPayload(
            model = "demo-model",
            systemPrompt = "sys",
            history = emptyList(),
            userPrompt = "看看这张图",
            userImages = listOf(
                ImageAttachment(
                    mimeType = "image/jpeg",
                    base64Data = "QUJD",
                    width = 1179,
                    height = 2556,
                    detail = "high"
                )
            ),
            enableServerWebSearch = true,
            temperature = 0.0
        )
        assertEquals(0.0, withImg.getDouble("temperature"), 0.001)
        assertNotNull(withImg.optJSONObject("web_search_options"))
        val multiMsgs = withImg.getJSONArray("messages")
        val contentObj = multiMsgs.getJSONObject(1).get("content")
        assertTrue(contentObj is JSONArray)
        val parts = contentObj as JSONArray
        assertEquals(2, parts.length())
        assertEquals("text", parts.getJSONObject(0).getString("type"))
        assertEquals("看看这张图", parts.getJSONObject(0).getString("text"))
        assertEquals("image_url", parts.getJSONObject(1).getString("type"))
        val imageUrl = parts.getJSONObject(1).getJSONObject("image_url")
        assertEquals("data:image/jpeg;base64,QUJD", imageUrl.getString("url"))
        assertEquals("high", imageUrl.getString("detail"))
    }

    @Test
    fun `parseChatQuoteInspection parses image, text follow-up, none, and legacy found format`() {
        val imgRes = QuotedImageHelper.parseChatQuoteInspection("""{"quote_type":"image","x":397,"y":850}""")
        assertEquals(ChatQuoteInspection.QuotedImage(NormalizedPoint(397, 850)), imgRes)

        val textRes = QuotedImageHelper.parseChatQuoteInspection(
            """{"quote_type":"text","quoted_author":"AI助手","quoted_snippet":"这是日本清酒「十四代 龍泉（龙泉）」"}"""
        )
        assertEquals(
            ChatQuoteInspection.QuotedText("AI助手", "这是日本清酒「十四代 龍泉（龙泉）」"),
            textRes
        )

        assertEquals(
            ChatQuoteInspection.None,
            QuotedImageHelper.parseChatQuoteInspection("""{"quote_type":"none"}""")
        )
        assertEquals(
            ChatQuoteInspection.QuotedImage(NormalizedPoint(438, 580)),
            QuotedImageHelper.parseChatQuoteInspection("""{"found":true,"x":438,"y":580}""")
        )
    }

    @Test
    fun `shouldInspectCooldownFollowUp activates only after cooldown for concise non-utility prompts`() {
        assertFalse(QuotedImageHelper.shouldInspectCooldownFollowUp("大概多少钱", null, false, false, isSessionCooledDown = false))
        assertTrue(QuotedImageHelper.shouldInspectCooldownFollowUp("大概多少钱", null, false, false, isSessionCooledDown = true))
        assertTrue(QuotedImageHelper.shouldInspectCooldownFollowUp("比獭祭好吗", null, false, false, isSessionCooledDown = true))
        assertFalse(QuotedImageHelper.shouldInspectCooldownFollowUp("今天上海天气怎么样", null, false, false, isSessionCooledDown = true))
        assertFalse(QuotedImageHelper.shouldInspectCooldownFollowUp("在吗", null, false, false, isSessionCooledDown = true))
    }

    @Test
    fun `WeChatMessageParser preserves single-message direct alert badges and guards aggregate unread or mention-all`() {
        val singleAtMe = WeChatMessageParser.extractMessage(
            RawNotificationPayload(
                title = "测试群",
                text = "[有人@我] 张三: 大概多少钱",
                bigText = null,
                messagingGroupTitle = null,
                messagingSender = null,
                messagingText = null
            )
        ) as WeChatMessageParser.ExtractResult.Message
        assertTrue(singleAtMe.extracted.hasAtMeBadge)
        assertEquals(1, singleAtMe.extracted.unreadBadgeCount)
        assertTrue(singleAtMe.extracted.isSingleMessageDirectAlertToMe())

        // Multi-message aggregate unread badge must NOT falsely trigger on the latest unrelated chatter!
        val aggregateUnread = WeChatMessageParser.extractMessage(
            RawNotificationPayload(
                title = "测试群",
                text = "[2条][有人@我] 李四: 哈哈哈",
                bigText = null,
                messagingGroupTitle = null,
                messagingSender = null,
                messagingText = null
            )
        ) as WeChatMessageParser.ExtractResult.Message
        assertTrue(aggregateUnread.extracted.hasAtMeBadge)
        assertEquals(2, aggregateUnread.extracted.unreadBadgeCount)
        assertFalse(aggregateUnread.extracted.isSingleMessageDirectAlertToMe())

        // @所有人 announcement must NOT trigger as follow-up!
        val mentionAll = WeChatMessageParser.extractMessage(
            RawNotificationPayload(
                title = "测试群",
                text = "[有人@我] 群主: @所有人 明天开会",
                bigText = null,
                messagingGroupTitle = null,
                messagingSender = null,
                messagingText = null
            )
        ) as WeChatMessageParser.ExtractResult.Message
        assertFalse(mentionAll.extracted.isSingleMessageDirectAlertToMe())
    }

    @Test
    fun `PlainTextFormatter deduplicates adjacent identical halves from upstream stream glitches`() {
        assertEquals(
            "收到，我正在辨认图片里的物品，稍等给你回复。",
            PlainTextFormatter.cleanForWeChat("收到，我正在辨认图片里的物品，稍等给你回复。收到，我正在辨认图片里的物品，稍等给你回复。")
        )
        assertEquals(
            "好的，没问题，马上处理。",
            PlainTextFormatter.cleanForWeChat("好的，没问题，马上处理。\n\n好的，没问题，马上处理。")
        )
        assertEquals(
            "第一段内容。\n\n第二段不同内容。",
            PlainTextFormatter.cleanForWeChat("第一段内容。\n\n第二段不同内容。")
        )
    }

    @Test
    fun `cached viewer save point codec enforces toolbar bounds`() {
        assertEquals("viewer_save_btn_1080x2092", QuotedImageHelper.formatCachedSaveButtonKey(1080, 2092))
        val encoded = QuotedImageHelper.encodeCachedSavePoint(NormalizedPoint(703, 925))
        assertEquals("703,925", encoded)
        assertEquals(NormalizedPoint(703, 925), QuotedImageHelper.decodeCachedSavePoint(encoded))
        assertNull(QuotedImageHelper.decodeCachedSavePoint("100,925")) // x outside toolbar band
        assertNull(QuotedImageHelper.decodeCachedSavePoint("703,200")) // y outside toolbar band
        assertNull(QuotedImageHelper.decodeCachedSavePoint("bad"))
        assertNull(QuotedImageHelper.decodeCachedSavePoint(null))
    }

    @Test
    fun `visual diff helpers detect viewer transition and toolbar auto-hide`() {
        val w = 200
        val h = 400
        val darkBg = 0xFF181818.toInt()
        val photoPixel = 0xFFCC4433.toInt()
        val whiteIcon = 0xFFF5F5F5.toInt()
        val greyCircle = 0xFF555555.toInt()

        // Same screen -> not transitioned
        assertFalse(
            QuotedImageHelper.hasScreenTransitioned(
                width = w,
                height = h,
                pixelA = { _, _ -> darkBg },
                pixelB = { _, _ -> darkBg }
            )
        )

        // Chat -> full-screen photo viewer -> transitioned
        assertTrue(
            QuotedImageHelper.hasScreenTransitioned(
                width = w,
                height = h,
                pixelA = { _, _ -> darkBg },
                pixelB = { _, _ -> photoPixel }
            )
        )

        // Toolbar visible at (140, 360) with translucent grey circle + bright white ↓ icon
        val viewerWithToolbar: (Int, Int) -> Int = { x, y ->
            val dx = x - 140
            val dy = y - 360
            when {
                dx * dx + dy * dy <= 16 * 16 -> whiteIcon
                dx * dx + dy * dy <= 34 * 34 -> greyCircle
                else -> darkBg
            }
        }
        val viewerToolbarHidden: (Int, Int) -> Int = { _, _ -> darkBg }

        assertTrue(
            QuotedImageHelper.hasBrightSaveIconPixels(
                width = w,
                height = h,
                centerX = 140,
                centerY = 360,
                pixelAt = viewerWithToolbar
            )
        )
        assertFalse(
            QuotedImageHelper.hasBrightSaveIconPixels(
                width = w,
                height = h,
                centerX = 140,
                centerY = 360,
                pixelAt = viewerToolbarHidden
            )
        )

        // Toolbar still visible -> true
        assertTrue(
            QuotedImageHelper.isToolbarButtonStillVisible(
                width = w,
                height = h,
                centerX = 140,
                centerY = 360,
                pixelInitial = viewerWithToolbar,
                pixelNow = viewerWithToolbar
            )
        )
        // Toolbar auto-hidden -> false (must trigger clean re-open instead of tapping hidden toolbar!)
        assertFalse(
            QuotedImageHelper.isToolbarButtonStillVisible(
                width = w,
                height = h,
                centerX = 140,
                centerY = 360,
                pixelInitial = viewerWithToolbar,
                pixelNow = viewerToolbarHidden
            )
        )
    }
}
