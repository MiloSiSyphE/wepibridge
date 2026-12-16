package com.wechatbot.local.wechat

object WeChatAccessibilityHelper {

    data class GreenClusterResult(
        val centerX: Float,
        val centerY: Float,
        val pixelCount: Int
    )

    fun matchesGroupTitle(nodeText: String?, groupName: String): Boolean {
        val clean = nodeText?.trim().orEmpty()
        val target = groupName.trim()
        if (clean.isEmpty() || target.isEmpty()) return false
        if (clean == target) return true
        if (
            clean.startsWith("$target(") ||
            clean.startsWith("$target (") ||
            clean.startsWith("$target（") ||
            clean.startsWith("$target （")
        ) {
            return true
        }
        if (target.length >= 6 && (clean.endsWith("…") || clean.endsWith("..."))) {
            val prefix = clean.removeSuffix("…").removeSuffix("...").trim()
            if (prefix.length >= 4 && target.startsWith(prefix)) {
                return true
            }
        }
        return false
    }

    fun isSendButtonLabel(text: String?): Boolean {
        val clean = text?.trim().orEmpty()
        return clean == "发送" || clean.equals("Send", ignoreCase = true)
    }

    fun isSwitchToKeyboardLabel(desc: String?): Boolean {
        val clean = desc?.trim().orEmpty()
        if (clean.isEmpty()) return false
        return clean.contains("切换到键盘") ||
            clean.contains("键盘") ||
            clean.contains("keyboard", ignoreCase = true)
    }

    fun isBackButtonLabel(desc: String?): Boolean {
        val clean = desc?.trim().orEmpty()
        return clean == "返回" || clean.equals("Back", ignoreCase = true)
    }

    fun isPasteLabel(text: String?): Boolean {
        val clean = text?.trim().orEmpty()
        return clean == "粘贴" || clean.equals("Paste", ignoreCase = true)
    }

    fun isDeleteKeyLabel(text: String?): Boolean {
        val clean = text?.trim().orEmpty()
        if (clean.isEmpty()) return false
        return clean == "删除" ||
            clean.contains("退格") ||
            clean.equals("Delete", ignoreCase = true) ||
            clean.equals("Backspace", ignoreCase = true)
    }

    fun isClipboardToolbarLabel(text: String?): Boolean {
        val clean = text?.trim().orEmpty()
        if (clean.isEmpty()) return false
        return clean.contains("剪贴板") || clean.contains("clipboard", ignoreCase = true)
    }

    fun isImeFeaturesMenuLabel(text: String?): Boolean {
        val clean = text?.trim().orEmpty()
        if (clean.isEmpty()) return false
        return clean.contains("打开功能菜单") ||
            clean.contains("功能菜单") ||
            clean.contains("features menu", ignoreCase = true) ||
            clean.contains("open features", ignoreCase = true)
    }

    fun isClipboardSuggestionDesc(text: String?): Boolean {
        val clean = text?.trim().orEmpty()
        if (clean.isEmpty()) return false
        return clean.contains("从剪贴板粘贴") ||
            clean.contains("粘贴剪贴板") ||
            clean.contains("最近复制") ||
            clean.contains("paste from clipboard", ignoreCase = true) ||
            clean.contains("clipboard suggestion", ignoreCase = true)
    }

    fun matchesClipboardSnippet(nodeText: String?, replyText: String): Boolean {
        val cleanNode = nodeText?.replace(Regex("""\s+"""), " ")?.trim().orEmpty()
        val cleanReply = replyText.replace(Regex("""\s+"""), " ").trim()
        if (cleanNode.isEmpty() || cleanReply.isEmpty()) return false
        if (cleanNode == cleanReply) return true
        val probeLen = minOf(cleanReply.length, 4)
        val prefix = cleanReply.substring(0, probeLen)
        if (cleanNode.contains(prefix, ignoreCase = false)) return true

        val strippedNode = cleanNode.replace(Regex("""[^\p{L}\p{N}]"""), "")
        val strippedReply = cleanReply.replace(Regex("""[^\p{L}\p{N}]"""), "")
        if (strippedReply.length >= 3) {
            val corePrefix = strippedReply.substring(0, minOf(strippedReply.length, 4))
            if (strippedNode.contains(corePrefix, ignoreCase = true)) return true
        }
        return false
    }

    /**
     * Matches WeChat's iconic emerald-green Send button (#07C160 / #06AD56) while excluding
     * light-mode sent chat bubbles (#95EC69, which has red channel ~149).
     */
    fun isWeChatSendGreen(argb: Int): Boolean {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return r <= 65 && g >= 135 && (g - r) >= 70 && (g - b) >= 30
    }

    fun findGreenSendButtonCentroid(
        width: Int,
        height: Int,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        step: Int = 2,
        minPixels: Int = 80,
        pixelAt: (x: Int, y: Int) -> Int
    ): GreenClusterResult? {
        val x0 = left.coerceIn(0, (width - 1).coerceAtLeast(0))
        val y0 = top.coerceIn(0, (height - 1).coerceAtLeast(0))
        val x1 = right.coerceIn(0, width)
        val y1 = bottom.coerceIn(0, height)
        if (x1 <= x0 || y1 <= y0) return null

        var sumX = 0L
        var sumY = 0L
        var count = 0
        val stride = step.coerceAtLeast(1)

        var y = y0
        while (y < y1) {
            var x = x0
            while (x < x1) {
                if (isWeChatSendGreen(pixelAt(x, y))) {
                    sumX += x
                    sumY += y
                    count++
                }
                x += stride
            }
            y += stride
        }

        if (count < minPixels) return null
        return GreenClusterResult(
            centerX = sumX.toFloat() / count.toFloat(),
            centerY = sumY.toFloat() / count.toFloat(),
            pixelCount = count
        )
    }
}
