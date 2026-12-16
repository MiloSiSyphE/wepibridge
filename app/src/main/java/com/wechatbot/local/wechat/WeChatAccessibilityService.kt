package com.wechatbot.local.wechat

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.ActivityOptions
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import com.wechatbot.local.log.LogRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.abs

class WeChatAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnected.value = true
        LogRepository.success("无障碍回复兜底服务已连接")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // On-demand node/visual inspection runs only when a matched reply is queued.
    }

    override fun onInterrupt() {
        LogRepository.error("无障碍回复兜底服务被系统中断")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) {
            instance = null
        }
        _isConnected.value = false
        LogRepository.info("无障碍回复兜底服务已断开")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        _isConnected.value = false
        super.onDestroy()
    }

    private suspend fun executeReplyWithRetry(
        groupName: String,
        contentIntent: PendingIntent,
        fallbackIntentProvider: () -> PendingIntent?,
        replyText: String
    ): Result<Unit> {
        val keyguardManager = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (keyguardManager?.isKeyguardLocked == true) {
            return Result.failure(
                IllegalStateException("手机处于锁屏状态，无障碍无法操作微信界面（请取消锁屏密码或开启充电常亮）")
            )
        }

        val wakeLock = acquireScreenWakeLockIfNeeded()
        var lastError: Throwable = IllegalStateException("无障碍回复失败")
        var weChatOpened = false
        var lastStatusBarBottom = dp(44f).toInt()

        return try {
            for (attempt in 1..MAX_UI_ATTEMPTS) {
                // If WeChat is somehow still in foreground (e.g. another chat still closing),
                // cleanly exit to Home first so the target group's contentIntent routes reliably.
                if (findAllWeChatRoots().isNotEmpty()) {
                    LogRepository.info("[$groupName] 检测到微信仍停留在前台，先退回桌面再打开目标群")
                    exitWeChatToHome(lastStatusBarBottom)
                    delay(350L)
                }

                // Always prefer the freshest group PendingIntent captured while waiting in queue.
                val freshIntent = fallbackIntentProvider()
                val activeIntent = freshIntent ?: contentIntent

                try {
                    launchContentIntent(activeIntent)
                } catch (e: PendingIntent.CanceledException) {
                    val alternateIntent = if (activeIntent === contentIntent) {
                        fallbackIntentProvider()
                    } else {
                        contentIntent
                    }
                    if (alternateIntent != null && alternateIntent !== activeIntent) {
                        LogRepository.info("[$groupName] 通知 Intent 已失效，切换备用群通知 Intent 重试")
                        launchContentIntent(alternateIntent)
                    } else {
                        throw e
                    }
                }

                val weChatRoots = waitForWeChatRoots(timeoutMs = 5000L)
                if (weChatRoots.isEmpty()) {
                    lastError = IllegalStateException("等待微信聊天窗口超时，未检测到微信前台界面")
                    if (attempt < MAX_UI_ATTEMPTS) {
                        LogRepository.info("[$groupName] 第 $attempt 次未检测到微信前台，重试打开...")
                        delay(600L)
                        continue
                    }
                    return Result.failure(lastError)
                }

                weChatOpened = true
                lastStatusBarBottom = findSystemBarEdge(
                    weChatRoots,
                    "android:id/statusBarBackground",
                    bottomEdge = true
                ) ?: lastStatusBarBottom

                // Allow ChattingMainUI transition animation to settle.
                delay(750L)

                val settledRoots = findAllWeChatRoots().ifEmpty { weChatRoots }
                val totalNodes = settledRoots.sumOf { collectNodes(it).size }

                val attemptOutcome = if (totalNodes > HIDDEN_TREE_NODE_THRESHOLD) {
                    executeViaNodeTree(groupName, settledRoots, replyText)
                } else {
                    executeViaVisualGestureFallback(
                        groupName = groupName,
                        weChatRoots = settledRoots,
                        totalNodes = totalNodes,
                        statusBarBottom = lastStatusBarBottom,
                        replyText = replyText
                    )
                }

                if (attemptOutcome.sent) {
                    weChatOpened = false // already exited cleanly
                    return Result.success(Unit)
                }

                lastError = attemptOutcome.error ?: IllegalStateException("无障碍发送失败")
                if (!attemptOutcome.retryable || attempt >= MAX_UI_ATTEMPTS) {
                    return Result.failure(lastError)
                }

                LogRepository.info(
                    "[$groupName] 第 $attempt 次界面发送未成功（${lastError.message}），正在自动重试（第 ${attempt + 1}/$MAX_UI_ATTEMPTS 次）..."
                )
                exitWeChatToHome(lastStatusBarBottom)
                weChatOpened = false
                delay(700L)
            }
            Result.failure(lastError)
        } catch (e: PendingIntent.CanceledException) {
            Result.failure(IllegalStateException("微信通知跳转 Intent 已失效", e))
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            if (weChatOpened) {
                // Always exit ChattingMainUI so WeChat continues posting notifications for next messages.
                exitWeChatToHome(lastStatusBarBottom)
            }
            try {
                if (wakeLock?.isHeld == true) {
                    wakeLock.release()
                }
            } catch (_: Exception) {
            }
        }
    }

    private data class AttemptOutcome(
        val sent: Boolean,
        val retryable: Boolean = true,
        val error: Throwable? = null
    )

    private suspend fun executeViaNodeTree(
        groupName: String,
        initialRoots: List<AccessibilityNodeInfo>,
        replyText: String
    ): AttemptOutcome {
        val titleMatched = waitForGroupTitle(groupName, timeoutMs = 2000L)
        if (!titleMatched) {
            val roots = findAllWeChatRoots().ifEmpty { initialRoots }
            val totalNodes = roots.sumOf { collectNodes(it).size }
            val topTexts = collectHeaderTexts(roots).take(6)
            return AttemptOutcome(
                sent = false,
                retryable = true,
                error = IllegalStateException(
                    "未确认进入目标群 [$groupName]，为防误发已中止（窗口=${roots.size}, 节点=$totalNodes, 顶部文本=$topTexts）"
                )
            )
        }

        var inputNode = findChatEditText(findAllWeChatRoots().ifEmpty { initialRoots })
        if (inputNode == null) {
            val switched = trySwitchToKeyboard(findAllWeChatRoots().ifEmpty { initialRoots })
            if (switched) {
                delay(450L)
                inputNode = findChatEditText(findAllWeChatRoots().ifEmpty { initialRoots })
            }
        }
        if (inputNode == null) {
            return AttemptOutcome(
                sent = false,
                retryable = true,
                error = IllegalStateException("未在微信群聊界面找到文本输入框")
            )
        }

        val textEntered = enterReplyText(inputNode, replyText)
        if (!textEntered) {
            return AttemptOutcome(
                sent = false,
                retryable = true,
                error = IllegalStateException("向微信输入框写入回复文本失败")
            )
        }

        delay(350L)
        val sendClicked = waitAndClickSendButton(timeoutMs = 2500L)
        if (!sendClicked) {
            return AttemptOutcome(
                sent = false,
                retryable = true,
                error = IllegalStateException("未找到或无法点击微信「发送」按钮")
            )
        }

        delay(600L)
        leaveChatAndReturnHome(groupName)
        return AttemptOutcome(sent = true)
    }

    private suspend fun executeViaVisualGestureFallback(
        groupName: String,
        weChatRoots: List<AccessibilityNodeInfo>,
        totalNodes: Int,
        statusBarBottom: Int,
        replyText: String
    ): AttemptOutcome {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return AttemptOutcome(
                sent = false,
                retryable = false,
                error = IllegalStateException(
                    "微信隐藏了无障碍节点（节点=$totalNodes），且当前系统低于 Android 11，无法使用截图识别发送键"
                )
            )
        }

        LogRepository.info("[$groupName] 微信 8.0 已屏蔽节点树（节点=$totalNodes），使用手势 + 剪贴板 + 绿色发送键识别模式")

        val metrics = resources.displayMetrics
        val screenWidth = metrics.widthPixels
        val screenHeight = metrics.heightPixels
        val navBarTop = findSystemBarEdge(weChatRoots, "android:id/navigationBarBackground", bottomEdge = false)
            ?: (screenHeight - dp(24f).toInt())

        // 1. Focus bottom input bar FIRST (before copying to clipboard, so Pixel's bottom-left
        // clipboard preview overlay cannot intercept our tap and launch Quick Share).
        var imeTop = waitForStableImeTop(statusBarBottom, screenHeight, timeoutMs = 450L)
        if (imeTop == null) {
            val inputTapX = screenWidth * 0.48f
            val inputTapY = (navBarTop - dp(28f)).coerceAtLeast(statusBarBottom + dp(120f))
            dispatchTap(inputTapX, inputTapY)
            imeTop = waitForStableImeTop(statusBarBottom, screenHeight, timeoutMs = 1800L)

            // If keyboard still didn't appear, WeChat may be in voice-input mode ("按住 说话").
            if (imeTop == null) {
                dispatchTap(dp(28f), inputTapY)
                delay(400L)
                dispatchTap(inputTapX, inputTapY)
                imeTop = waitForStableImeTop(statusBarBottom, screenHeight, timeoutMs = 2000L)
            }
        }

        if (imeTop == null) {
            return AttemptOutcome(
                sent = false,
                retryable = true,
                error = IllegalStateException("点击微信输入框后未检测到输入法弹出")
            )
        }

        // 1.5 If WeChat's green Send button is ALREADY visible before we paste anything,
        // an unsent draft was left in the input box — clear it so we never concatenate replies.
        if (detectGreenSendButtonOnce(statusBarBottom, screenWidth, screenHeight) != null) {
            LogRepository.info("[$groupName] 检测到输入框存在残留草稿，先自动清空再粘贴新回复")
            clearLeftoverDraft(statusBarBottom, screenWidth, screenHeight)
        }

        // 2. Write reply to clipboard AFTER Gboard is open & settled.
        val clipboardReady = copyToClipboard(replyText)
        if (!clipboardReady) {
            return AttemptOutcome(
                sent = false,
                retryable = true,
                error = IllegalStateException("写入系统剪贴板失败")
            )
        }

        // 3. Paste via cascading strategies, ALWAYS measuring LIVE imeTop when scanning green Send button!
        var sendButton: WeChatAccessibilityHelper.GreenClusterResult? = null
        var menuDiagnostic = emptyList<String>()

        // Attempt A: Poll Gboard's top clipboard suggestion chip directly.
        if (waitAndPasteFromImeSuggestionStrip(replyText, timeoutMs = 1600L)) {
            sendButton = waitForGreenSendButton(statusBarBottom, screenWidth, screenHeight)
        }

        // Attempt B: Open Gboard's clipboard panel (directly or via "打开功能菜单") and tap the copied entry.
        if (sendButton == null) {
            val latestIme = findImeWindow()
            if (latestIme != null) {
                val pastedViaPanel = tryPasteFromImeClipboardPanel(latestIme, replyText) { labels ->
                    menuDiagnostic = labels
                }
                if (pastedViaPanel) {
                    sendButton = waitForGreenSendButton(statusBarBottom, screenWidth, screenHeight)
                }
            }
        }

        // Attempt C: Long-press near left cursor of WeChat's input bar and tap "粘贴".
        if (sendButton == null) {
            val liveImeTop = readLiveImeTop(statusBarBottom, screenHeight) ?: imeTop
            val liveInputBarY = (liveImeTop - dp(26f)).coerceAtLeast(statusBarBottom + dp(80f))
            val cursorX = dp(86f).coerceAtMost(screenWidth * 0.30f)
            dispatchTap(cursorX, liveInputBarY, durationMs = 700L)
            delay(450L)
            val clickedPasteNode = clickPasteInAnyWindow()
            if (!clickedPasteNode) {
                dispatchTap(
                    cursorX + dp(8f),
                    (liveInputBarY - dp(44f)).coerceAtLeast(statusBarBottom + dp(20f))
                )
            }
            sendButton = waitForGreenSendButton(statusBarBottom, screenWidth, screenHeight)
        }

        if (sendButton == null) {
            val liveImeTop = readLiveImeTop(statusBarBottom, screenHeight) ?: imeTop
            val imeLabels = findImeWindow()?.let { collectImeSampleLabels(it).take(8) }.orEmpty()
            val extra = if (menuDiagnostic.isNotEmpty()) ", 菜单样本=$menuDiagnostic" else ""
            return AttemptOutcome(
                sent = false,
                retryable = true,
                error = IllegalStateException(
                    "未能识别到微信绿色「发送」按钮（liveImeTop=$liveImeTop, 输入法样本=$imeLabels$extra）"
                )
            )
        }

        // 4. Tap green Send button + closed-loop verification (confirm button disappears after send).
        LogRepository.info(
            "[$groupName] 已识别微信绿色发送键 (${sendButton.centerX.toInt()},${sendButton.centerY.toInt()}, px=${sendButton.pixelCount})，正在点击发送"
        )
        val firstTapOk = dispatchTap(sendButton.centerX, sendButton.centerY)
        if (!firstTapOk) {
            return AttemptOutcome(
                sent = false,
                retryable = false,
                error = IllegalStateException("模拟点击微信绿色「发送」按钮失败")
            )
        }

        delay(950L)
        val stillGreen = detectGreenSendButtonOnce(statusBarBottom, screenWidth, screenHeight)
        if (stillGreen != null) {
            LogRepository.info(
                "[$groupName] 950ms 后绿色发送键仍在屏幕 (${stillGreen.centerX.toInt()},${stillGreen.centerY.toInt()})，补点一次确保发出"
            )
            dispatchTap(stillGreen.centerX, stillGreen.centerY)
            delay(650L)
        }

        exitWeChatToHome(statusBarBottom)
        return AttemptOutcome(sent = true)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun clearLeftoverDraft(
        statusBarBottom: Int,
        screenWidth: Int,
        screenHeight: Int
    ) {
        repeat(3) {
            val imeWindow = findImeWindow() ?: return
            val root = imeWindow.root ?: return
            val deleteKey = collectNodes(root).firstOrNull { node ->
                if (!node.isVisibleToUser) return@firstOrNull false
                WeChatAccessibilityHelper.isDeleteKeyLabel(node.contentDescription?.toString()) ||
                    WeChatAccessibilityHelper.isDeleteKeyLabel(node.text?.toString())
            } ?: return

            val rect = Rect()
            deleteKey.getBoundsInScreen(rect)
            if (rect.width() <= 0 || rect.height() <= 0) return

            // Hold Backspace on Gboard to rapidly clear any multi-line unsent draft.
            dispatchTap(rect.exactCenterX(), rect.exactCenterY(), durationMs = 1400L)
            delay(350L)
            if (detectGreenSendButtonOnce(statusBarBottom, screenWidth, screenHeight) == null) {
                return
            }
        }
    }

    private suspend fun exitWeChatToHome(statusBarBottom: Int) {
        // Tap WeChat's top-left back arrow to exit ChattingMainUI even while Gboard is open.
        dispatchTap(dp(28f), statusBarBottom + dp(24f))
        delay(450L)
        // If keyboard is still visible (e.g. first tap was absorbed), dismiss IME then exit chat.
        if (findImeWindow() != null) {
            performGlobalAction(GLOBAL_ACTION_BACK)
            delay(280L)
            dispatchTap(dp(28f), statusBarBottom + dp(24f))
            delay(360L)
        }
        performGlobalAction(GLOBAL_ACTION_HOME)
        waitUntilWeChatLeavesForeground(timeoutMs = 1200L)
    }

    private suspend fun waitUntilWeChatLeavesForeground(timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (findAllWeChatRoots().isEmpty() && findImeWindow() == null) {
                return
            }
            delay(150L)
        }
    }

    private suspend fun copyToClipboard(text: String): Boolean = withContext(Dispatchers.Main) {
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return@withContext false
            clipboard.setPrimaryClip(ClipData.newPlainText("wechatbot_reply", text))
            true
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun waitAndPasteFromImeSuggestionStrip(
        replyText: String,
        timeoutMs: Long
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (tryPasteFromImeSuggestionStrip(replyText)) {
                return true
            }
            delay(200L)
        }
        return tryPasteFromImeSuggestionStrip(replyText)
    }

    private suspend fun tryPasteFromImeSuggestionStrip(replyText: String): Boolean {
        val imeWindows = findAllImeWindows()
        for (window in imeWindows) {
            val root = window.root ?: continue
            val match = collectNodes(root).firstOrNull { node ->
                if (!node.isVisibleToUser) return@firstOrNull false
                val t = node.text?.toString()
                val d = node.contentDescription?.toString()
                WeChatAccessibilityHelper.matchesClipboardSnippet(t, replyText) ||
                    WeChatAccessibilityHelper.matchesClipboardSnippet(d, replyText) ||
                    WeChatAccessibilityHelper.isClipboardSuggestionDesc(d)
            }
            if (match != null && clickNodeOrTapBounds(match)) {
                return true
            }
        }
        return false
    }

    private suspend fun tryPasteFromImeClipboardPanel(
        imeWindow: AccessibilityWindowInfo,
        replyText: String,
        onMenuLabels: (List<String>) -> Unit = {}
    ): Boolean {
        val root = imeWindow.root ?: return false
        var clipboardBtn = findClipboardButton(root)

        if (clipboardBtn == null) {
            val menuBtn = collectNodes(root).firstOrNull { node ->
                if (!node.isVisibleToUser) return@firstOrNull false
                WeChatAccessibilityHelper.isImeFeaturesMenuLabel(node.contentDescription?.toString()) ||
                    WeChatAccessibilityHelper.isImeFeaturesMenuLabel(node.text?.toString())
            }
            if (menuBtn != null && clickNodeOrTapBounds(menuBtn)) {
                delay(450L)
                val menuIme = findImeWindow() ?: imeWindow
                onMenuLabels(collectImeSampleLabels(menuIme).take(10))
                val menuRoot = menuIme.root ?: return false
                clipboardBtn = findClipboardButton(menuRoot)
            }
        }

        if (clipboardBtn == null) return false
        if (!clickNodeOrTapBounds(clipboardBtn)) return false
        delay(500L)

        val updatedIme = findImeWindow() ?: imeWindow
        val updatedRoot = updatedIme.root ?: return false
        onMenuLabels(collectImeSampleLabels(updatedIme).take(10))

        val clipItem = collectNodes(updatedRoot).firstOrNull { node ->
            if (!node.isVisibleToUser) return@firstOrNull false
            WeChatAccessibilityHelper.matchesClipboardSnippet(node.text?.toString(), replyText) ||
                WeChatAccessibilityHelper.matchesClipboardSnippet(node.contentDescription?.toString(), replyText)
        } ?: return false

        return clickNodeOrTapBounds(clipItem)
    }

    private fun findClipboardButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        return collectNodes(root).firstOrNull { node ->
            if (!node.isVisibleToUser) return@firstOrNull false
            WeChatAccessibilityHelper.isClipboardToolbarLabel(node.contentDescription?.toString()) ||
                WeChatAccessibilityHelper.isClipboardToolbarLabel(node.text?.toString())
        }
    }

    private suspend fun clickPasteInAnyWindow(): Boolean {
        val allWindows = try {
            windows
        } catch (_: Exception) {
            emptyList()
        }
        for (window in allWindows) {
            val root = window.root ?: continue
            val match = collectNodes(root).firstOrNull { node ->
                if (!node.isVisibleToUser) return@firstOrNull false
                WeChatAccessibilityHelper.isPasteLabel(node.text?.toString()) ||
                    WeChatAccessibilityHelper.isPasteLabel(node.contentDescription?.toString())
            }
            if (match != null && clickNodeOrTapBounds(match)) {
                return true
            }
        }
        return false
    }

    private suspend fun clickNodeOrTapBounds(node: AccessibilityNodeInfo): Boolean {
        val clickable = findClickableNode(node)
        if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            return true
        }
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.width() > 0 && rect.height() > 0) {
            return dispatchTap(rect.exactCenterX(), rect.exactCenterY())
        }
        return false
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun waitForGreenSendButton(
        statusBarBottom: Int,
        screenWidth: Int,
        screenHeight: Int,
        maxFrames: Int = 3
    ): WeChatAccessibilityHelper.GreenClusterResult? {
        delay(420L)
        repeat(maxFrames) { frame ->
            detectGreenSendButtonOnce(statusBarBottom, screenWidth, screenHeight)?.let { return it }
            if (frame + 1 < maxFrames) {
                delay(260L)
            }
        }
        return null
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun detectGreenSendButtonOnce(
        statusBarBottom: Int,
        screenWidth: Int,
        screenHeight: Int
    ): WeChatAccessibilityHelper.GreenClusterResult? {
        val liveImeTop = readLiveImeTop(statusBarBottom, screenHeight) ?: return null
        val bitmap = captureScreenshotBitmap() ?: return null
        return try {
            // Narrow far-right ROI strictly inside WeChat's input bar right above Gboard,
            // excluding dark-mode green chat bubbles above the input bar.
            val roiLeft = (screenWidth * 0.80f).toInt()
            val roiTop = (liveImeTop - dp(62f)).toInt().coerceAtLeast(statusBarBottom)
            val roiRight = screenWidth - 2
            val roiBottom = (liveImeTop - dp(4f)).toInt()

            WeChatAccessibilityHelper.findGreenSendButtonCentroid(
                width = bitmap.width,
                height = bitmap.height,
                left = roiLeft,
                top = roiTop,
                right = roiRight,
                bottom = roiBottom,
                step = 2,
                minPixels = 55
            ) { x, y -> bitmap.getPixel(x, y) }
        } finally {
            bitmap.recycle()
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun captureScreenshotBitmap(): Bitmap? =
        suspendCancellableCoroutine { continuation ->
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            val bitmap = try {
                                val hwBuffer = screenshot.hardwareBuffer
                                val colorSpace = screenshot.colorSpace
                                hwBuffer.use { buf ->
                                    val wrapped = Bitmap.wrapHardwareBuffer(buf, colorSpace)
                                    val copy = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                                    wrapped?.recycle()
                                    copy
                                }
                            } catch (_: Exception) {
                                null
                            }
                            if (continuation.isActive) continuation.resume(bitmap)
                        }

                        override fun onFailure(errorCode: Int) {
                            if (continuation.isActive) continuation.resume(null)
                        }
                    }
                )
            } catch (_: Exception) {
                if (continuation.isActive) continuation.resume(null)
            }
        }

    private suspend fun dispatchTap(x: Float, y: Float, durationMs: Long = 80L): Boolean =
        suspendCancellableCoroutine { continuation ->
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val dispatched = try {
                dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            if (continuation.isActive) continuation.resume(true)
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            if (continuation.isActive) continuation.resume(false)
                        }
                    },
                    null
                )
            } catch (_: Exception) {
                false
            }
            if (!dispatched && continuation.isActive) {
                continuation.resume(false)
            }
        }

    private fun readLiveImeTop(statusBarBottom: Int, screenHeight: Int): Int? {
        val imeWindow = findImeWindow() ?: return null
        val rect = Rect()
        imeWindow.getBoundsInScreen(rect)
        if (rect.top <= statusBarBottom + dp(100f) || rect.top >= screenHeight - dp(120f)) {
            return null
        }
        return rect.top
    }

    private suspend fun waitForStableImeTop(
        statusBarBottom: Int,
        screenHeight: Int,
        timeoutMs: Long
    ): Int? {
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastTop: Int? = null
        var stableHits = 0
        while (System.currentTimeMillis() < deadline) {
            val currentTop = readLiveImeTop(statusBarBottom, screenHeight)
            if (currentTop != null) {
                if (lastTop != null && abs(currentTop - lastTop) <= 4) {
                    stableHits++
                    if (stableHits >= 1) return currentTop
                } else {
                    stableHits = 0
                }
                lastTop = currentTop
            } else {
                lastTop = null
                stableHits = 0
            }
            delay(160L)
        }
        return readLiveImeTop(statusBarBottom, screenHeight) ?: lastTop
    }

    private fun findAllImeWindows(): List<AccessibilityWindowInfo> {
        val allWindows = try {
            windows
        } catch (_: Exception) {
            emptyList()
        }
        return allWindows.filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
    }

    private fun findImeWindow(): AccessibilityWindowInfo? {
        return findAllImeWindows().firstOrNull { window ->
            val rect = Rect()
            window.getBoundsInScreen(rect)
            rect.height() > dp(120f)
        }
    }

    private fun collectImeSampleLabels(imeWindow: AccessibilityWindowInfo): List<String> {
        val root = imeWindow.root ?: return emptyList()
        val labels = LinkedHashSet<String>()
        for (node in collectNodes(root)) {
            if (!node.isVisibleToUser) continue
            val t = node.text?.toString()?.trim().orEmpty()
            val d = node.contentDescription?.toString()?.trim().orEmpty()
            if (t.isNotEmpty()) labels.add(t.take(18))
            if (d.isNotEmpty()) labels.add(d.take(18))
            if (labels.size >= 12) break
        }
        return labels.toList()
    }

    private fun findSystemBarEdge(
        roots: List<AccessibilityNodeInfo>,
        viewId: String,
        bottomEdge: Boolean
    ): Int? {
        val rect = Rect()
        for (root in roots) {
            for (node in collectNodes(root)) {
                if (node.viewIdResourceName == viewId) {
                    node.getBoundsInScreen(rect)
                    val edge = if (bottomEdge) rect.bottom else rect.top
                    if (edge > 0) return edge
                }
            }
        }
        return null
    }

    private fun dp(value: Float): Float = value * resources.displayMetrics.density

    @Suppress("DEPRECATION")
    private fun acquireScreenWakeLockIfNeeded(): PowerManager.WakeLock? {
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return null
        if (powerManager.isInteractive) return null
        return try {
            powerManager.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "WeChatBot:AccessibilityReplyWake"
            ).apply {
                setReferenceCounted(false)
                acquire(20_000L)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun launchContentIntent(contentIntent: PendingIntent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val options = ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(
                    ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                )
                .toBundle()
            contentIntent.send(this, 0, null, null, null, null, options)
        } else {
            contentIntent.send()
        }
    }

    private suspend fun waitForWeChatRoots(timeoutMs: Long): List<AccessibilityNodeInfo> {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val roots = findAllWeChatRoots()
            if (roots.isNotEmpty()) return roots
            delay(200L)
        }
        return findAllWeChatRoots()
    }

    private suspend fun waitForGroupTitle(groupName: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val roots = findAllWeChatRoots()
            if (roots.isNotEmpty() && hasMatchingGroupTitle(roots, groupName)) {
                return true
            }
            delay(200L)
        }
        val roots = findAllWeChatRoots()
        return roots.isNotEmpty() && hasMatchingGroupTitle(roots, groupName)
    }

    private fun findAllWeChatRoots(): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>()
        val active = rootInActiveWindow
        if (active?.packageName?.toString() == WeChatNotificationService.WECHAT_PACKAGE) {
            roots.add(active)
        }
        val interactiveWindows = try {
            windows
        } catch (_: Exception) {
            emptyList()
        }
        for (window in interactiveWindows) {
            if (window.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                val root = window.root
                if (root?.packageName?.toString() == WeChatNotificationService.WECHAT_PACKAGE &&
                    roots.none { it == root }
                ) {
                    roots.add(root)
                }
            }
        }
        return roots
    }

    private fun hasMatchingGroupTitle(roots: List<AccessibilityNodeInfo>, groupName: String): Boolean {
        val headerLimitY = (resources.displayMetrics.heightPixels * 0.35f).toInt()
        val rect = Rect()
        return roots.any { root ->
            collectNodes(root).any { node ->
                if (!node.isVisibleToUser) return@any false
                node.getBoundsInScreen(rect)
                if (rect.top > headerLimitY || rect.bottom <= 0) return@any false
                WeChatAccessibilityHelper.matchesGroupTitle(node.text?.toString(), groupName) ||
                    WeChatAccessibilityHelper.matchesGroupTitle(node.contentDescription?.toString(), groupName)
            }
        }
    }

    private fun collectHeaderTexts(roots: List<AccessibilityNodeInfo>): List<String> {
        val headerLimitY = (resources.displayMetrics.heightPixels * 0.25f).toInt()
        val rect = Rect()
        val texts = LinkedHashSet<String>()
        for (root in roots) {
            for (node in collectNodes(root)) {
                if (!node.isVisibleToUser) continue
                node.getBoundsInScreen(rect)
                if (rect.top > headerLimitY || rect.bottom <= 0) continue
                val t = node.text?.toString()?.trim().orEmpty()
                if (t.isNotEmpty()) texts.add(t)
            }
        }
        return texts.toList()
    }

    private fun findChatEditText(roots: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
        val minTopY = (resources.displayMetrics.heightPixels * 0.20f).toInt()
        val rect = Rect()
        val candidates = roots.flatMap { collectNodes(it) }.filter { node ->
            if (!node.isVisibleToUser || !node.isEditable) return@filter false
            if (node.className?.toString() != "android.widget.EditText") return@filter false
            node.getBoundsInScreen(rect)
            rect.top >= minTopY && rect.width() > 0 && rect.height() > 0
        }
        return candidates.maxByOrNull { node ->
            val r = Rect()
            node.getBoundsInScreen(r)
            r.bottom
        }
    }

    private fun trySwitchToKeyboard(roots: List<AccessibilityNodeInfo>): Boolean {
        val minTopY = (resources.displayMetrics.heightPixels * 0.50f).toInt()
        val rect = Rect()
        val match = roots.flatMap { collectNodes(it) }.firstOrNull { node ->
            if (!node.isVisibleToUser) return@firstOrNull false
            node.getBoundsInScreen(rect)
            if (rect.top < minTopY) return@firstOrNull false
            WeChatAccessibilityHelper.isSwitchToKeyboardLabel(node.contentDescription?.toString()) ||
                WeChatAccessibilityHelper.isSwitchToKeyboardLabel(node.text?.toString())
        } ?: return false

        val clickable = findClickableNode(match) ?: return false
        return clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private suspend fun enterReplyText(
        inputNode: AccessibilityNodeInfo,
        replyText: String
    ): Boolean {
        inputNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        delay(120L)

        val setTextArgs = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, replyText)
        }
        if (inputNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArgs)) {
            return true
        }

        return withContext(Dispatchers.Main) {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return@withContext false
            clipboard.setPrimaryClip(ClipData.newPlainText("wechatbot_reply", replyText))
            inputNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            delay(150L)
            inputNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }
    }

    private suspend fun waitAndClickSendButton(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val roots = findAllWeChatRoots()
            if (roots.isNotEmpty()) {
                val button = findSendButton(roots)
                if (button != null && button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
            }
            delay(150L)
        }
        return false
    }

    private fun findSendButton(roots: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
        val minTopY = (resources.displayMetrics.heightPixels * 0.20f).toInt()
        val rect = Rect()
        val matches = roots.flatMap { collectNodes(it) }.filter { node ->
            if (!node.isVisibleToUser) return@filter false
            node.getBoundsInScreen(rect)
            if (rect.top < minTopY || rect.width() <= 0 || rect.height() <= 0) return@filter false
            WeChatAccessibilityHelper.isSendButtonLabel(node.text?.toString()) ||
                WeChatAccessibilityHelper.isSendButtonLabel(node.contentDescription?.toString())
        }
        val preferred = matches.firstOrNull {
            it.className?.toString() == "android.widget.Button" && it.isClickable
        } ?: matches.firstOrNull() ?: return null

        return findClickableNode(preferred)
    }

    private suspend fun leaveChatAndReturnHome(groupName: String) {
        val roots = findAllWeChatRoots()
        val clickedBackArrow = roots.isNotEmpty() && clickWeChatBackButton(roots)
        delay(350L)

        repeat(2) {
            val currentRoots = findAllWeChatRoots()
            if (currentRoots.isEmpty()) return@repeat
            if (!hasMatchingGroupTitle(currentRoots, groupName) && clickedBackArrow) {
                return@repeat
            }
            if (hasMatchingGroupTitle(currentRoots, groupName)) {
                performGlobalAction(GLOBAL_ACTION_BACK)
                delay(320L)
            }
        }

        delay(200L)
        performGlobalAction(GLOBAL_ACTION_HOME)
        waitUntilWeChatLeavesForeground(timeoutMs = 1200L)
    }

    private fun clickWeChatBackButton(roots: List<AccessibilityNodeInfo>): Boolean {
        val maxTopY = (resources.displayMetrics.heightPixels * 0.25f).toInt()
        val rect = Rect()
        val match = roots.flatMap { collectNodes(it) }.firstOrNull { node ->
            if (!node.isVisibleToUser) return@firstOrNull false
            node.getBoundsInScreen(rect)
            if (rect.top > maxTopY || rect.bottom <= 0) return@firstOrNull false
            WeChatAccessibilityHelper.isBackButtonLabel(node.contentDescription?.toString()) ||
                WeChatAccessibilityHelper.isBackButtonLabel(node.text?.toString())
        } ?: return false

        val clickable = findClickableNode(match) ?: return false
        return clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun findClickableNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 5) {
            if (current.isClickable) return current
            current = current.parent
            depth++
        }
        return null
    }

    private fun collectNodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val result = ArrayList<AccessibilityNodeInfo>(128)
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.addLast(root)
        while (queue.isNotEmpty() && result.size < MAX_TRAVERSAL_NODES) {
            val node = queue.removeFirst()
            result.add(node)
            val childCount = node.childCount
            for (i in 0 until childCount) {
                node.getChild(i)?.let { queue.addLast(it) }
            }
        }
        return result
    }

    companion object {
        private const val MAX_TRAVERSAL_NODES = 2000
        private const val HIDDEN_TREE_NODE_THRESHOLD = 10
        private const val MAX_UI_ATTEMPTS = 2
        private const val RECONNECT_WAIT_MS = 4000L

        @Volatile
        private var instance: WeChatAccessibilityService? = null

        private val uiReplyMutex = Mutex()

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        suspend fun sendReplyViaUi(
            groupName: String,
            contentIntent: PendingIntent,
            fallbackIntentProvider: () -> PendingIntent? = { null },
            replyText: String
        ): Result<Unit> {
            return uiReplyMutex.withLock {
                val service = waitForServiceInstance()
                    ?: return@withLock Result.failure(
                        IllegalStateException("无障碍回复兜底服务未连接，请先在系统设置中开启")
                    )
                service.executeReplyWithRetry(
                    groupName = groupName,
                    contentIntent = contentIntent,
                    fallbackIntentProvider = fallbackIntentProvider,
                    replyText = replyText
                )
            }
        }

        private suspend fun waitForServiceInstance(): WeChatAccessibilityService? {
            instance?.let { return it }
            val deadline = System.currentTimeMillis() + RECONNECT_WAIT_MS
            while (System.currentTimeMillis() < deadline) {
                instance?.let { return it }
                delay(250L)
            }
            return instance
        }
    }
}
