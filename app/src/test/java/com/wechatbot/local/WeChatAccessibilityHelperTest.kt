package com.wechatbot.local

import com.wechatbot.local.wechat.WeChatAccessibilityHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatAccessibilityHelperTest {

    @Test
    fun matchesGroupTitleHandlesExactMemberCountAndEllipsis() {
        assertTrue(WeChatAccessibilityHelper.matchesGroupTitle("周末运动小分队", "周末运动小分队"))
        assertTrue(WeChatAccessibilityHelper.matchesGroupTitle("周末运动小分队(12)", "周末运动小分队"))
        assertTrue(WeChatAccessibilityHelper.matchesGroupTitle("周末运动小分队 (12)", "周末运动小分队"))
        assertTrue(WeChatAccessibilityHelper.matchesGroupTitle("周末运动小分队（8）", "周末运动小分队"))
        assertTrue(WeChatAccessibilityHelper.matchesGroupTitle("周末运动…", "周末运动小分队"))
        assertFalse(WeChatAccessibilityHelper.matchesGroupTitle("羽毛球群(5)", "周末运动小分队"))
        assertFalse(WeChatAccessibilityHelper.matchesGroupTitle("", "周末运动小分队"))
    }

    @Test
    fun recognizesWeChatSendKeyboardBackAndClipboardLabels() {
        assertTrue(WeChatAccessibilityHelper.isSendButtonLabel("发送"))
        assertTrue(WeChatAccessibilityHelper.isSendButtonLabel("Send"))
        assertTrue(WeChatAccessibilityHelper.isSendButtonLabel("send"))
        assertFalse(WeChatAccessibilityHelper.isSendButtonLabel("更多功能按钮"))

        assertTrue(WeChatAccessibilityHelper.isSwitchToKeyboardLabel("切换到键盘"))
        assertTrue(WeChatAccessibilityHelper.isSwitchToKeyboardLabel("Switch to keyboard"))
        assertFalse(WeChatAccessibilityHelper.isSwitchToKeyboardLabel("按住 说话"))

        assertTrue(WeChatAccessibilityHelper.isBackButtonLabel("返回"))
        assertTrue(WeChatAccessibilityHelper.isBackButtonLabel("Back"))
        assertFalse(WeChatAccessibilityHelper.isBackButtonLabel("返回顶部"))

        assertTrue(WeChatAccessibilityHelper.isPasteLabel("粘贴"))
        assertTrue(WeChatAccessibilityHelper.isPasteLabel("Paste"))
        assertTrue(WeChatAccessibilityHelper.isClipboardToolbarLabel("剪贴板"))
        assertTrue(WeChatAccessibilityHelper.isClipboardToolbarLabel("Open clipboard"))
        assertTrue(WeChatAccessibilityHelper.isImeFeaturesMenuLabel("打开功能菜单"))
        assertTrue(WeChatAccessibilityHelper.isImeFeaturesMenuLabel("Open features menu"))
        assertFalse(WeChatAccessibilityHelper.isImeFeaturesMenuLabel("空格键"))
        assertTrue(
            WeChatAccessibilityHelper.matchesClipboardSnippet(
                "床前明月光，疑是地上霜…",
                "床前明月光，疑是地上霜，举头望明月"
            )
        )
    }

    @Test
    fun detectsWeChatSendGreenAndExcludesChatBubbleGreen() {
        val sendGreen = 0xFF07C160.toInt()
        val darkSendGreen = 0xFF059B4C.toInt()
        val chatBubbleGreen = 0xFF95EC69.toInt()
        val white = 0xFFFFFFFF.toInt()

        assertTrue(WeChatAccessibilityHelper.isWeChatSendGreen(sendGreen))
        assertTrue(WeChatAccessibilityHelper.isWeChatSendGreen(darkSendGreen))
        assertFalse(WeChatAccessibilityHelper.isWeChatSendGreen(chatBubbleGreen))
        assertFalse(WeChatAccessibilityHelper.isWeChatSendGreen(white))

        val cluster = WeChatAccessibilityHelper.findGreenSendButtonCentroid(
            width = 100,
            height = 100,
            left = 60,
            top = 50,
            right = 100,
            bottom = 90,
            step = 1,
            minPixels = 50
        ) { x, y ->
            if (x in 70..89 && y in 60..79) sendGreen else white
        }
        assertNotNull(cluster)
        assertEquals(79.5f, cluster!!.centerX, 0.5f)
        assertEquals(69.5f, cluster.centerY, 0.5f)

        val noCluster = WeChatAccessibilityHelper.findGreenSendButtonCentroid(
            width = 100,
            height = 100,
            left = 60,
            top = 50,
            right = 100,
            bottom = 90,
            step = 1,
            minPixels = 50
        ) { _, _ -> chatBubbleGreen }
        assertNull(noCluster)
    }

    @Test
    fun analyzesWeChatBottomBarVoiceVsTextModeInDarkAndLightThemes() {
        val w = 1080
        val h = 2092
        val density = 2.625f
        val barCy = 1953
        val iconCx = 65
        val iconCy = 1953
        val iconR = 36

        fun makeScreen(
            darkMode: Boolean,
            voiceMode: Boolean,
            hasIcon: Boolean = true
        ): (Int, Int) -> Int {
            val barBg = if (darkMode) 0xFF1E1E1E.toInt() else 0xFFF7F7F7.toInt()
            val boxBg = if (darkMode) 0xFF2B2B2B.toInt() else 0xFFFFFFFF.toInt()
            val fg = if (darkMode) 0xFFD5D5D5.toInt() else 0xFF191919.toInt()
            val dimHint = if (darkMode) 0xFF565656.toInt() else 0xFFB8B8B8.toInt()

            return { x, y ->
                val dx = x - iconCx
                val dy = y - iconCy
                val distSq = dx * dx + dy * dy
                when {
                    hasIcon && distSq in (iconR - 3) * (iconR - 3)..iconR * iconR -> fg
                    hasIcon && voiceMode && distSq < 23 * 23 -> {
                        // Symmetric Keyboard icon: two key rows + centered spacebar
                        val inRow1 = dy in -12..-6 && (dx in -18..-12 || dx in -8..-2 || dx in 2..8 || dx in 12..18)
                        val inRow2 = dy in -2..3 && (dx in -18..-12 || dx in -8..-2 || dx in 2..8 || dx in 12..18)
                        val inSpace = dy in 10..15 && dx in -10..10
                        if (inRow1 || inRow2 || inSpace) fg else barBg
                    }
                    hasIcon && !voiceMode && distSq < 23 * 23 -> {
                        // Asymmetric Speaker soundwave icon: dot on left + curved waves toward right
                        val inDot = dx in -16..-12 && dy in -2..2
                        val inArc1 = dx in -2..2 && dy in -8..8
                        val inArc2 = dx in 8..13 && dy in -16..16
                        if (inDot || inArc1 || inArc2) fg else barBg
                    }
                    y in 1900..2005 && x in 135..840 -> {
                        if (voiceMode && x in 400..600 && y in 1935..1970 && ((x + y) % 3 == 0)) {
                            fg
                        } else if (!voiceMode && x in 380..620 && y in 1935..1970 && ((x + y) % 3 == 0)) {
                            dimHint
                        } else {
                            boxBg
                        }
                    }
                    else -> barBg
                }
            }
        }

        val darkVoice = WeChatAccessibilityHelper.analyzeBottomBarInputMode(
            w, h, barCy, density, makeScreen(darkMode = true, voiceMode = true)
        )
        assertEquals(WeChatAccessibilityHelper.BottomBarInputMode.VOICE_HOLD_TO_TALK, darkVoice.mode)
        assertEquals(65f, darkVoice.leftIconCenterX, 2f)
        assertEquals(1953f, darkVoice.leftIconCenterY, 2f)
        assertTrue(darkVoice.leftIconSymmetryIoU >= 0.85f)
        assertTrue(darkVoice.centerHighContrastRatio >= 0.055f)

        val darkText = WeChatAccessibilityHelper.analyzeBottomBarInputMode(
            w, h, barCy, density, makeScreen(darkMode = true, voiceMode = false)
        )
        assertEquals(WeChatAccessibilityHelper.BottomBarInputMode.TEXT_INPUT, darkText.mode)
        assertTrue(darkText.leftIconSymmetryIoU <= 0.45f)
        assertEquals(0f, darkText.centerHighContrastRatio, 0.001f)

        val lightVoice = WeChatAccessibilityHelper.analyzeBottomBarInputMode(
            w, h, barCy, density, makeScreen(darkMode = false, voiceMode = true)
        )
        assertEquals(WeChatAccessibilityHelper.BottomBarInputMode.VOICE_HOLD_TO_TALK, lightVoice.mode)

        val lightText = WeChatAccessibilityHelper.analyzeBottomBarInputMode(
            w, h, barCy, density, makeScreen(darkMode = false, voiceMode = false)
        )
        assertEquals(WeChatAccessibilityHelper.BottomBarInputMode.TEXT_INPUT, lightText.mode)

        val nonChat = WeChatAccessibilityHelper.analyzeBottomBarInputMode(
            w, h, barCy, density, makeScreen(darkMode = true, voiceMode = false, hasIcon = false)
        )
        assertEquals(WeChatAccessibilityHelper.BottomBarInputMode.UNKNOWN, nonChat.mode)
    }
}
