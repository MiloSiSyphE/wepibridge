package com.wechatbot.local.wechat

import kotlin.math.abs
import kotlin.math.roundToInt

object WeChatAccessibilityHelper {

    data class GreenClusterResult(
        val centerX: Float,
        val centerY: Float,
        val pixelCount: Int
    )

    enum class BottomBarInputMode {
        VOICE_HOLD_TO_TALK,
        TEXT_INPUT,
        UNKNOWN
    }

    data class BottomBarAnalysis(
        val mode: BottomBarInputMode,
        val leftIconCenterX: Float,
        val leftIconCenterY: Float,
        val centerHighContrastRatio: Float,
        val leftHighContrastRatio: Float,
        val leftIconSymmetryIoU: Float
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

    private fun rgbLuminance(argb: Int): Int {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return (r + g + b) / 3
    }

    /**
     * Classifies WeChat's chat bottom bar before tapping anything so Accessibility automation NEVER
     * taps the "按住 说话" voice-message bar and NEVER accidentally taps the Speaker icon to switch
     * a text-mode chat into voice mode.
     *
     * Uses two theme-invariant (Dark & Light) visual signals:
     * 1. Left toggle icon horizontal mirror symmetry inside its circular ring:
     *    - Keyboard icon (shown when currently in VOICE_HOLD_TO_TALK mode): symmetric grid + spacebar (IoU ~ 1.0)
     *    - Speaker/soundwave icon (shown when currently in TEXT_INPUT mode): rightward arcs (IoU ~ 0.2)
     * 2. Center input box high-contrast text distribution:
     *    - VOICE_HOLD_TO_TALK has crisp centered "按住 说话" text with empty left/right margins.
     *    - TEXT_INPUT ("可按住 转文字") has low-contrast hint text (0% high-contrast) or left-aligned draft.
     */
    fun analyzeBottomBarInputMode(
        width: Int,
        height: Int,
        barCenterY: Int,
        density: Float,
        pixelAt: (x: Int, y: Int) -> Int
    ): BottomBarAnalysis {
        val fallbackIconX = (25f * density).coerceIn(0f, (width - 1).coerceAtLeast(0).toFloat())
        val fallbackIconY = barCenterY.coerceIn(0, (height - 1).coerceAtLeast(0)).toFloat()
        if (width < 200 || height < 400 || density <= 0f) {
            return BottomBarAnalysis(BottomBarInputMode.UNKNOWN, fallbackIconX, fallbackIconY, 0f, 0f, -1f)
        }

        fun safeLum(x: Int, y: Int): Int {
            val cx = x.coerceIn(0, width - 1)
            val cy = y.coerceIn(0, height - 1)
            return rgbLuminance(pixelAt(cx, cy))
        }

        val bgY = (barCenterY - (24f * density).roundToInt()).coerceIn(0, height - 1)
        val bgSamples = intArrayOf(
            safeLum((width * 0.06f).roundToInt(), bgY),
            safeLum((width * 0.20f).roundToInt(), bgY),
            safeLum((width * 0.50f).roundToInt(), bgY),
            safeLum((width * 0.70f).roundToInt(), bgY)
        ).apply { sort() }
        val barBgLum = bgSamples[bgSamples.size / 2]

        // Step 1: Locate left toggle icon (Keyboard or Speaker) inside its bottom-left ROI.
        val searchX0 = (8f * density).roundToInt().coerceIn(0, width - 1)
        val searchX1 = (44f * density).roundToInt().coerceIn(searchX0 + 1, width)
        val searchY0 = (barCenterY - (20f * density).roundToInt()).coerceIn(0, height - 1)
        val searchY1 = (barCenterY + (20f * density).roundToInt()).coerceIn(searchY0 + 1, height)

        var minX = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        var minY = Int.MAX_VALUE
        var maxY = Int.MIN_VALUE
        var iconPixels = 0
        for (y in searchY0 until searchY1) {
            for (x in searchX0 until searchX1) {
                if (abs(safeLum(x, y) - barBgLum) >= 70) {
                    iconPixels++
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (iconPixels < 20) {
            return BottomBarAnalysis(BottomBarInputMode.UNKNOWN, fallbackIconX, fallbackIconY, 0f, 0f, -1f)
        }

        val iconCenterX = (minX + maxX) / 2f
        val iconCenterY = (minY + maxY) / 2f
        val iconRadius = maxOf(maxX - minX, maxY - minY) / 2f
        if (iconRadius < 7f * density || iconRadius > 22f * density) {
            return BottomBarAnalysis(BottomBarInputMode.UNKNOWN, fallbackIconX, fallbackIconY, 0f, 0f, -1f)
        }

        // Step 2: Measure left-right mirror symmetry strictly inside the circular border.
        val innerR = (iconRadius * 0.62f).roundToInt().coerceAtLeast(4)
        var litTotal = 0
        var litSym = 0
        var dy = -innerR
        while (dy <= innerR) {
            var dx = 2
            while (dx <= innerR) {
                if (dx * dx + dy * dy <= innerR * innerR) {
                    val onLeft = abs(safeLum((iconCenterX - dx).roundToInt(), (iconCenterY + dy).roundToInt()) - barBgLum) >= 70
                    val onRight = abs(safeLum((iconCenterX + dx).roundToInt(), (iconCenterY + dy).roundToInt()) - barBgLum) >= 70
                    if (onLeft || onRight) {
                        litTotal++
                        if (onLeft && onRight) {
                            litSym++
                        }
                    }
                }
                dx += 2
            }
            dy += 2
        }
        val symmetryIoU = if (litTotal >= 12) litSym.toFloat() / litTotal.toFloat() else -1f

        // Step 3: Measure high-contrast text ratios across left / center / right bands of the input box.
        val boxBgY = (iconCenterY - 14f * density).roundToInt().coerceIn(0, height - 1)
        val boxBgs = intArrayOf(
            safeLum((width * 0.22f).roundToInt(), boxBgY),
            safeLum((width * 0.30f).roundToInt(), boxBgY),
            safeLum((width * 0.45f).roundToInt(), boxBgY),
            safeLum((width * 0.55f).roundToInt(), boxBgY),
            safeLum((width * 0.68f).roundToInt(), boxBgY)
        ).apply { sort() }
        val boxBgLum = boxBgs[boxBgs.size / 2]

        fun bandHighContrast(xFrac0: Float, xFrac1: Float): Float {
            val bx0 = (width * xFrac0).roundToInt().coerceIn(0, width - 1)
            val bx1 = (width * xFrac1).roundToInt().coerceIn(bx0 + 1, width)
            val by0 = (iconCenterY - 13f * density).roundToInt().coerceIn(0, height - 1)
            val by1 = (iconCenterY + 13f * density).roundToInt().coerceIn(by0 + 1, height)
            var total = 0
            var highContrast = 0
            var y = by0
            while (y < by1) {
                var x = bx0
                while (x < bx1) {
                    total++
                    if (abs(safeLum(x, y) - boxBgLum) >= 75) {
                        highContrast++
                    }
                    x += 2
                }
                y += 2
            }
            return if (total > 0) highContrast.toFloat() / total.toFloat() else 0f
        }

        val leftHc = bandHighContrast(0.17f, 0.32f)
        val centerHc = bandHighContrast(0.34f, 0.60f)
        val rightHc = bandHighContrast(0.64f, 0.74f)
        val hasCenteredVoiceText = centerHc >= 0.055f && leftHc <= 0.015f && rightHc <= 0.015f

        val mode = when {
            symmetryIoU >= 0.72f -> BottomBarInputMode.VOICE_HOLD_TO_TALK
            symmetryIoU in 0f..0.50f -> BottomBarInputMode.TEXT_INPUT
            hasCenteredVoiceText -> BottomBarInputMode.VOICE_HOLD_TO_TALK
            else -> BottomBarInputMode.UNKNOWN
        }

        return BottomBarAnalysis(
            mode = mode,
            leftIconCenterX = iconCenterX,
            leftIconCenterY = iconCenterY,
            centerHighContrastRatio = centerHc,
            leftHighContrastRatio = leftHc,
            leftIconSymmetryIoU = symmetryIoU
        )
    }
}
