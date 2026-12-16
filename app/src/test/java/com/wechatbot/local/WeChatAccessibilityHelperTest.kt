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
}
