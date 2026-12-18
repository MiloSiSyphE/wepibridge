package com.wechatbot.local.wechat

import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentName
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import com.wechatbot.local.config.BotConfig
import com.wechatbot.local.config.ConfigRepository
import com.wechatbot.local.llm.FastGateDecision
import com.wechatbot.local.llm.ImageAttachment
import com.wechatbot.local.llm.InitialRouteLane
import com.wechatbot.local.llm.LlmApiClient
import com.wechatbot.local.llm.LlmUsage
import com.wechatbot.local.llm.ModelOrchestrator
import com.wechatbot.local.log.LogRepository
import com.wechatbot.local.memory.AmbientMessage
import com.wechatbot.local.memory.AssembledSessionTurn
import com.wechatbot.local.memory.ChatMessage
import com.wechatbot.local.memory.MemoryProfileRepository
import com.wechatbot.local.memory.MemorySummarizer
import com.wechatbot.local.memory.PromptAssembler
import com.wechatbot.local.memory.SessionCompactor
import com.wechatbot.local.memory.TokenEstimator
import com.wechatbot.local.profile.GroupProfile
import com.wechatbot.local.search.WebSearchClient
import com.wechatbot.local.service.KeepAliveForegroundService
import com.wechatbot.local.tools.ApprovalDecision
import com.wechatbot.local.tools.EmailSender
import com.wechatbot.local.tools.OwnerApprovalParser
import com.wechatbot.local.tools.PlainTextFormatter
import com.wechatbot.local.tools.ScheduledJob
import com.wechatbot.local.tools.ScheduledJobScheduler
import com.wechatbot.local.tools.TodoAndToolsRepository
import com.wechatbot.local.tools.ToolDirective
import com.wechatbot.local.tools.ToolProtocolParser
import com.wechatbot.local.tools.UrlFetcher
import com.wechatbot.local.tools.WebhookClient
import com.wechatbot.local.wiki.WikiDisclosureRouter
import com.wechatbot.local.wiki.WikiRepository
import com.wechatbot.local.wiki.WikiRuntimeContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

class WeChatNotificationService : NotificationListenerService() {

    private sealed class ReplyChannel {
        abstract val label: String

        class DirectRemoteInput(
            val action: RemoteInputSender.ReplyAction
        ) : ReplyChannel() {
            override val label: String = "RemoteInput/${action.source}"
        }

        class AccessibilityFallback(
            val contentIntent: PendingIntent
        ) : ReplyChannel() {
            override val label: String = "无障碍回复"
        }
    }

    private data class NotificationSnapshot(
        val notificationId: Int,
        val notificationKey: String,
        val whenTimestamp: Long,
        val title: String?,
        val text: String?,
        val bigText: String?,
        val textLines: List<String>,
        val messagingGroupTitle: String?,
        val messagingSender: String?,
        val messagingText: String?,
        val isSelfMessagingStyle: Boolean,
        val remoteInputHistory: List<String>,
        val remoteInputAction: RemoteInputSender.ReplyAction?,
        val contentIntent: PendingIntent?,
        val replySurface: String
    )

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ingestChannel = Channel<NotificationSnapshot>(capacity = Channel.UNLIMITED)
    private val summarizingGroups = ConcurrentHashMap.newKeySet<String>()

    private lateinit var configRepository: ConfigRepository
    private lateinit var groupCoordinator: GroupTaskCoordinator

    override fun onCreate() {
        super.onCreate()
        WikiRepository.init(applicationContext)
        MemoryProfileRepository.init(applicationContext)
        TodoAndToolsRepository.init(applicationContext)
        configRepository = ConfigRepository(applicationContext)
        MemoryProfileRepository.migrateLegacyWhitelistIfNeeded(configRepository.load())

        groupCoordinator = GroupTaskCoordinator(
            scope = serviceScope,
            maxConcurrentLlmCalls = GroupTaskCoordinator.DEFAULT_MAX_CONCURRENT_LLM,
            maxPendingPerGroup = GroupTaskCoordinator.DEFAULT_MAX_PENDING_PER_GROUP,
            onTaskError = { groupId, err ->
                LogRepository.error("群任务执行异常 [$groupId]: ${err.message ?: err.javaClass.simpleName}")
            }
        )

        // Stage 0: Dedicated ordered ingest coroutine off Android's Main/Binder thread.
        serviceScope.launch(Dispatchers.IO) {
            for (snapshot in ingestChannel) {
                try {
                    processNotificationSnapshot(snapshot)
                } catch (e: Exception) {
                    LogRepository.error("处理微信通知异常: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        _isConnected.value = true
        LogRepository.success("系统已绑定通知监听服务，开始监听微信通知")
        if (configRepository.load().botEnabled) {
            KeepAliveForegroundService.start(applicationContext)
        }
    }

    override fun onListenerDisconnected() {
        _isConnected.value = false
        LogRepository.error("通知监听服务已断开，正在请求系统重新绑定")
        try {
            requestRebind(ComponentName(this, WeChatNotificationService::class.java))
        } catch (e: Exception) {
            LogRepository.error("请求重新绑定监听服务失败: ${e.message}")
        }
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        _isConnected.value = false
        ingestChannel.close()
        if (::groupCoordinator.isInitialized) {
            groupCoordinator.close()
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName != WECHAT_PACKAGE) return

        val notification = sbn.notification
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) {
            LogRepository.skip("跳过微信群组汇总摘要通知 (FLAG_GROUP_SUMMARY)")
            return
        }

        val isOngoing = sbn.isOngoing ||
            (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
            (notification.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0
        if (isOngoing) {
            LogRepository.skip("跳过微信常驻/前台通知")
            return
        }

        val extras = notification.extras
        val messagingStyle =
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)
        val latestMessage = messagingStyle?.messages?.lastOrNull()
        val selfUser = messagingStyle?.user
        val latestPerson = latestMessage?.person
        val isSelfMessagingStyle = if (selfUser != null && latestPerson != null) {
            val sameKey = selfUser.key != null && selfUser.key == latestPerson.key
            val sameName = !selfUser.name.isNullOrBlank() &&
                selfUser.name.toString() == latestPerson.name?.toString()
            sameKey || sameName
        } else {
            false
        }

        val snapshot = NotificationSnapshot(
            notificationId = sbn.id,
            notificationKey = sbn.key,
            whenTimestamp = notification.`when`,
            title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
            text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString(),
            textLines = extras?.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
                ?.mapNotNull { it?.toString()?.takeIf(String::isNotBlank) }
                .orEmpty(),
            messagingGroupTitle = messagingStyle?.conversationTitle?.toString(),
            messagingSender = latestPerson?.name?.toString(),
            messagingText = latestMessage?.text?.toString(),
            isSelfMessagingStyle = isSelfMessagingStyle,
            remoteInputHistory = extras?.getCharSequenceArray(Notification.EXTRA_REMOTE_INPUT_HISTORY)
                ?.mapNotNull { it?.toString()?.takeIf(String::isNotBlank) }
                .orEmpty(),
            remoteInputAction = RemoteInputSender.extractReplyAction(notification),
            contentIntent = notification.contentIntent,
            replySurface = RemoteInputSender.describeReplySurface(notification)
        )

        ingestChannel.trySend(snapshot)
    }

    private fun processNotificationSnapshot(snapshot: NotificationSnapshot) {
        val config = configRepository.load()
        if (!config.botEnabled) {
            LogRepository.skip("已关闭自动回复总开关，跳过微信通知")
            return
        }

        if (snapshot.isSelfMessagingStyle) {
            LogRepository.skip("跳过自己发出的消息 (MessagingStyle)")
            return
        }

        val payload = RawNotificationPayload(
            title = snapshot.title,
            text = snapshot.text,
            bigText = snapshot.bigText,
            messagingGroupTitle = snapshot.messagingGroupTitle,
            messagingSender = snapshot.messagingSender,
            messagingText = snapshot.messagingText,
            textLines = snapshot.textLines
        )

        val extracted = when (val extractResult = WeChatMessageParser.extractMessage(payload)) {
            is WeChatMessageParser.ExtractResult.Skip -> {
                LogRepository.skip(extractResult.reason)
                return
            }

            is WeChatMessageParser.ExtractResult.Message -> extractResult.extracted
        }

        val profile = MemoryProfileRepository.resolveOrDiscoverProfile(
            notificationId = snapshot.notificationId,
            groupName = extracted.groupName,
            defaultEnabled = config.defaultAllowNewGroups
        )

        if (snapshot.contentIntent != null) {
            GlobalReplyCoordinator.recordContentIntent(
                groupId = profile.groupId,
                groupName = profile.displayName,
                intent = snapshot.contentIntent
            )
        }

        if (!profile.enabled) {
            LogRepository.skip("群 [${profile.displayName}] 未启用自动回复（可在群 Profile 中开启）")
            return
        }

        if (MessageDeduplicator.isBotOwnReply(profile.groupId, extracted.messageContent, snapshot.remoteInputHistory)) {
            LogRepository.skip("检测到机器人自身历史回复，跳过防死循环 [${profile.displayName}]")
            return
        }

        val effectiveTriggers = profile.effectiveTriggerKeywords(config.triggerKeywords())

        // Check Owner quote-confirmation / rejection for any pending scheduled jobs in this group
        // BEFORE requiring @mention trigger (so Owner can simply quote and reply "确认" / "取消").
        val pendingJobs = TodoAndToolsRepository.getPendingJobsForGroup(profile.groupId)
        if (pendingJobs.isNotEmpty()) {
            val approvalDecision = OwnerApprovalParser.parse(
                extracted = extracted,
                triggerKeywords = effectiveTriggers,
                pendingJobs = pendingJobs,
                ownerNames = config.ownerNames()
            )
            if (approvalDecision != null) {
                dispatchTriggeredTask(snapshot, profile, extracted.sender, extracted.messageContent) { ch ->
                    handleOwnerApprovalDecision(profile, approvalDecision, ch)
                }
                return
            }
        }

        val triggerResult = WeChatMessageParser.analyzeTrigger(extracted, effectiveTriggers)

        when (triggerResult) {
            is WeChatMessageParser.TriggerResult.NotTriggered -> {
                val matchedBotQuote = extracted.quotedContent?.let {
                    MemoryProfileRepository.findSessionMatchingBotReply(profile.groupId, it)
                }
                val directAlertFollowUp = extracted.isSingleMessageDirectAlertToMe() &&
                    MemoryProfileRepository.hasAnyRevivableSession(profile.groupId)

                if (extracted.rawBadgePrefix.isNotEmpty() || extracted.isQuoteReply) {
                    LogRepository.info(
                        "角标/引用诊断 [${profile.displayName}]: atMe=${extracted.hasAtMeBadge}, quoteMe=${extracted.hasQuoteMeBadge}, unread=${extracted.unreadBadgeCount}, quoteText=${!extracted.quotedContent.isNullOrBlank()}, matchedBot=${matchedBotQuote != null}"
                    )
                }

                if (matchedBotQuote != null || directAlertFollowUp) {
                    val reasonLabel = if (matchedBotQuote != null) {
                        "引用机器人回复 Session#e${matchedBotQuote.epoch}"
                    } else {
                        "微信直接回复/引用角标"
                    }
                    LogRepository.info("检测到引用追问 [${profile.displayName}]（免@触发 · $reasonLabel）")
                    val followUpPrompt = WeChatMessageParser.normalizeSpaces(extracted.messageContent)
                        .let { normalized ->
                            // Strip inline quote block if present so cleanPrompt only holds the user's new question.
                            val extractedQuote = extracted.quotedContent
                            if (!extractedQuote.isNullOrBlank()) {
                                normalized.replace("「$extractedQuote」", " ")
                                    .replace(Regex("""[-—─_]{3,}"""), " ")
                                    .trim()
                            } else {
                                normalized.trim()
                            }
                        }
                    dispatchTriggeredTask(snapshot, profile, extracted.sender, extracted.messageContent) { ch ->
                        handlePrompt(
                            initialProfile = profile,
                            sender = extracted.sender,
                            cleanPrompt = followUpPrompt,
                            rawMessageContent = extracted.messageContent,
                            quotedContent = extracted.quotedContent,
                            isQuoteReply = true,
                            isBareMention = followUpPrompt.isBlank(),
                            isFollowUpToBot = true,
                            explicitReviveSessionId = matchedBotQuote?.sessionId,
                            replyChannel = ch
                        )
                    }
                    return
                }

                if (profile.ambientEnabled && profile.ambientMaxMessages > 0) {
                    val ambientText = WeChatMessageParser.formatAmbientContent(extracted)
                    val recorded = MemoryProfileRepository.appendAmbientMessage(
                        groupId = profile.groupId,
                        sender = extracted.sender,
                        content = ambientText,
                        maxKeep = profile.ambientMaxMessages
                    )
                    if (recorded) {
                        LogRepository.skip("群 [${profile.displayName}] 未包含触发词（已记入旁听背景）")
                    } else {
                        LogRepository.skip("群 [${profile.displayName}] 重复旁听通知已忽略")
                    }
                } else {
                    LogRepository.skip("群 [${profile.displayName}] 未包含触发词")
                }
                return
            }

            is WeChatMessageParser.TriggerResult.Skip -> {
                LogRepository.skip(triggerResult.reason)
                return
            }

            is WeChatMessageParser.TriggerResult.ClearMemory -> {
                dispatchTriggeredTask(snapshot, profile, triggerResult.sender, triggerResult.rawMessageContent) { ch ->
                    handleClearMemory(profile, triggerResult, ch)
                }
            }

            is WeChatMessageParser.TriggerResult.ForgetAll -> {
                dispatchTriggeredTask(snapshot, profile, triggerResult.sender, triggerResult.rawMessageContent) { ch ->
                    handleForgetAll(profile, triggerResult, ch)
                }
            }

            is WeChatMessageParser.TriggerResult.RememberFact -> {
                dispatchTriggeredTask(snapshot, profile, triggerResult.sender, triggerResult.rawMessageContent) { ch ->
                    handleRememberFact(profile, triggerResult, ch)
                }
            }

            is WeChatMessageParser.TriggerResult.ViewMemory -> {
                dispatchTriggeredTask(snapshot, profile, triggerResult.sender, triggerResult.rawMessageContent) { ch ->
                    handleViewMemory(profile, triggerResult, ch)
                }
            }

            is WeChatMessageParser.TriggerResult.NewSession -> {
                dispatchTriggeredTask(snapshot, profile, triggerResult.sender, triggerResult.rawMessageContent) { ch ->
                    handleNewSession(profile, triggerResult, ch)
                }
            }

            is WeChatMessageParser.TriggerResult.BareMention -> {
                logQuoteDiagnosticsIfInteresting(
                    profile.displayName, snapshot.bigText, snapshot.text, snapshot.textLines, null, triggerResult.isQuoteReply, true
                )
                dispatchTriggeredTask(snapshot, profile, triggerResult.sender, triggerResult.rawMessageContent) { ch ->
                    handlePrompt(
                        initialProfile = profile,
                        sender = triggerResult.sender,
                        cleanPrompt = "",
                        rawMessageContent = triggerResult.rawMessageContent,
                        quotedContent = null,
                        isQuoteReply = triggerResult.isQuoteReply,
                        isBareMention = true,
                        replyChannel = ch
                    )
                }
            }

            is WeChatMessageParser.TriggerResult.Prompt -> {
                if (triggerResult.isQuoteReply || (!snapshot.bigText.isNullOrBlank() && snapshot.bigText != snapshot.text)) {
                    logQuoteDiagnosticsIfInteresting(
                        profile.displayName,
                        snapshot.bigText,
                        snapshot.text,
                        snapshot.textLines,
                        triggerResult.quotedContent,
                        triggerResult.isQuoteReply,
                        false
                    )
                }
                dispatchTriggeredTask(snapshot, profile, triggerResult.sender, triggerResult.rawMessageContent) { ch ->
                    handlePrompt(
                        initialProfile = profile,
                        sender = triggerResult.sender,
                        cleanPrompt = triggerResult.cleanPrompt,
                        rawMessageContent = triggerResult.rawMessageContent,
                        quotedContent = triggerResult.quotedContent,
                        isQuoteReply = triggerResult.isQuoteReply,
                        isBareMention = false,
                        replyChannel = ch
                    )
                }
            }
        }
    }

    private fun logQuoteDiagnosticsIfInteresting(
        groupName: String,
        bigText: String?,
        text: String?,
        textLines: List<String>,
        quotedContent: String?,
        isQuoteReply: Boolean,
        isBareMention: Boolean
    ) {
        val bigDiff = !bigText.isNullOrBlank() && bigText != text
        LogRepository.info(
            "引用/@诊断 [$groupName]: quoteText=${!quotedContent.isNullOrBlank()}, quoteTag=$isQuoteReply, bare=$isBareMention, bigTextDiff=$bigDiff, lines=${textLines.size}"
        )
    }

    private fun dispatchTriggeredTask(
        snapshot: NotificationSnapshot,
        profile: GroupProfile,
        sender: String,
        rawContent: String,
        block: suspend (ReplyChannel) -> Unit
    ) {
        if (
            MessageDeduplicator.isDuplicate(
                notificationKey = snapshot.notificationKey,
                whenTimestamp = snapshot.whenTimestamp,
                groupName = profile.groupId,
                sender = sender,
                rawContent = rawContent
            )
        ) {
            LogRepository.skip("重复通知已去重跳过 [${profile.displayName}]")
            return
        }

        val replyChannel = resolveReplyChannel(snapshot, profile.groupId, profile.displayName) ?: return
        MessageDeduplicator.markInFlight(profile.groupId, sender, rawContent)

        val enqueued = groupCoordinator.enqueue(
            groupId = profile.groupId,
            onOverflow = {
                LogRepository.skip("群 [${profile.displayName}] 待处理消息过多（已达队列上限），跳过本条防堆积")
            }
        ) {
            try {
                block(replyChannel)
            } finally {
                MessageDeduplicator.clearInFlight(profile.groupId, sender, rawContent)
            }
        }

        if (!enqueued) {
            MessageDeduplicator.clearInFlight(profile.groupId, sender, rawContent)
            return
        }

        val groupBacklog = groupCoordinator.pendingCountForGroup(profile.groupId)
        if (groupBacklog > 1) {
            LogRepository.info("群 [${profile.displayName}] 异步排队中（本群待处理 $groupBacklog 条，不同群并发独立执行）")
        }
    }

    private fun resolveReplyChannel(
        snapshot: NotificationSnapshot,
        groupId: String,
        groupName: String
    ): ReplyChannel? {
        if (snapshot.remoteInputAction != null) {
            return ReplyChannel.DirectRemoteInput(snapshot.remoteInputAction)
        }

        val contentIntent = snapshot.contentIntent
            ?: GlobalReplyCoordinator.getLatestContentIntent(groupId, groupName)
        if (contentIntent == null) {
            LogRepository.skip("[$groupName] 微信通知无 RemoteInput 也无跳转 Intent (${snapshot.replySurface})")
            return null
        }

        if (!WeChatAccessibilityService.isConnected.value) {
            LogRepository.error(
                "[$groupName] 微信通知无 RemoteInput (${snapshot.replySurface})，且无障碍回复兜底服务未开启，请先在首页开启"
            )
            return null
        }

        return ReplyChannel.AccessibilityFallback(contentIntent)
    }

    private suspend fun handleOwnerApprovalDecision(
        profile: GroupProfile,
        decision: ApprovalDecision,
        replyChannel: ReplyChannel
    ) {
        val replyText = when (decision) {
            is ApprovalDecision.Approve -> {
                val approved = TodoAndToolsRepository.approveJob(decision.job.id)
                if (approved != null) {
                    ScheduledJobScheduler.scheduleNextAlarm(applicationContext)
                    val nextStr = if (approved.nextRunAt > 0L) {
                        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(approved.nextRunAt))
                    } else {
                        approved.formatScheduleLabel()
                    }
                    LogRepository.success(
                        "机主 [${decision.actor}] 已确认挂起定时任务 [${profile.displayName}] #${approved.id}: ${approved.name} (${approved.formatScheduleLabel()})"
                    )
                    buildString {
                        append("已由机主（").append(decision.actor).append("）确认并正式挂起定时任务 #")
                            .append(approved.id).append("：\n")
                        append("• 任务：").append(approved.name).append('\n')
                        append("• 频率：").append(approved.formatScheduleLabel()).append('\n')
                        append("• 内容：").append(approved.payload).append('\n')
                        append("• 下次执行：").append(nextStr)
                    }
                } else {
                    "定时任务 #${decision.job.id} 已不存在或已被处理。"
                }
            }

            is ApprovalDecision.Reject -> {
                TodoAndToolsRepository.rejectPendingJob(decision.job.id)
                LogRepository.info(
                    "机主 [${decision.actor}] 已取消待确认定时任务 [${profile.displayName}] #${decision.job.id}: ${decision.job.name}"
                )
                "已按机主（${decision.actor}）指示取消待确认定时任务 #${decision.job.id}（${decision.job.name}）。"
            }

            is ApprovalDecision.Unauthorized -> {
                LogRepository.skip(
                    "拦截非机主 [${decision.actor}] 确认定时任务 #${decision.job.id} [${profile.displayName}]"
                )
                "定时任务 #${decision.job.id}（${decision.job.name}）需由机主（${decision.ownerNames.joinToString("/")}）引用确认后才能挂起生效。"
            }

            is ApprovalDecision.OwnerNotConfigured -> {
                LogRepository.skip("尚未配置机主昵称，定时任务 #${decision.job.id} 保持待确认状态")
                "定时任务 #${decision.job.id} 处于待确认状态，但尚未配置机主昵称。请机主先在 App「配置 → 触发与联网」填写机主昵称后再引用确认，或直接在「工具 → 定时任务」中点击批准挂起。"
            }
        }

        sendViaDispatchQueue(profile.groupId, profile.displayName, replyChannel, replyText)
    }

    private suspend fun handleClearMemory(
        profile: GroupProfile,
        cmd: WeChatMessageParser.TriggerResult.ClearMemory,
        replyChannel: ReplyChannel
    ) {
        val senderLabel = cmd.sender.ifEmpty { "群成员" }
        LogRepository.info("收到指令 [${profile.displayName}] $senderLabel: 清除本群近期记忆并重置会话")

        val cleared = MemoryProfileRepository.clearRecentMemory(profile.groupId)
        val replyText = if (cleared) {
            "已清除本群近期对话、旁听背景并重置 Session（长期记忆已保留；如需全部清空请 @ 我并发送「遗忘全部」）。"
        } else {
            "当前本群暂无近期对话记忆。"
        }

        sendViaDispatchQueue(profile.groupId, profile.displayName, replyChannel, replyText)
    }

    private suspend fun handleNewSession(
        profile: GroupProfile,
        cmd: WeChatMessageParser.TriggerResult.NewSession,
        replyChannel: ReplyChannel
    ) {
        val senderLabel = cmd.sender.ifEmpty { "群成员" }
        LogRepository.info("收到指令 [${profile.displayName}] $senderLabel: 手动新开会话纪元")

        val latest = MemoryProfileRepository.getProfile(profile.groupId) ?: profile
        val closedSessionId = MemoryProfileRepository.closeActiveSession(latest.groupId)
        if (closedSessionId != null) {
            compactSessionInBackground(
                profile = latest,
                closingSessionId = closedSessionId,
                closeAfterCompaction = true,
                reason = "手动新开会话"
            )
        }
        val replyText = if (closedSessionId != null) {
            "已结束当前会话纪元并在后台整理交接摘要，下一条消息将开启全新的低 Token KV 缓存会话（长期记忆已保留）。"
        } else {
            "当前已是全新会话状态，直接 @ 我开聊即可。"
        }

        sendViaDispatchQueue(latest.groupId, latest.displayName, replyChannel, replyText)
    }

    private suspend fun handleForgetAll(
        profile: GroupProfile,
        cmd: WeChatMessageParser.TriggerResult.ForgetAll,
        replyChannel: ReplyChannel
    ) {
        val senderLabel = cmd.sender.ifEmpty { "群成员" }
        LogRepository.info("收到指令 [${profile.displayName}] $senderLabel: 遗忘本群全部记忆")

        val cleared = MemoryProfileRepository.clearAllMemory(profile.groupId)
        val replyText = if (cleared) {
            "已彻底清空本群全部记忆（含旁听背景、当前 Session、短期对话和长期记忆），我们可以重新开始啦。"
        } else {
            "当前本群暂无任何已保存记忆。"
        }

        sendViaDispatchQueue(profile.groupId, profile.displayName, replyChannel, replyText)
    }

    private suspend fun handleRememberFact(
        profile: GroupProfile,
        cmd: WeChatMessageParser.TriggerResult.RememberFact,
        replyChannel: ReplyChannel
    ) {
        val senderLabel = cmd.sender.ifEmpty { "群成员" }
        LogRepository.info("收到指令 [${profile.displayName}] $senderLabel: 写入长期记忆「${cmd.fact.take(60)}」")

        MemoryProfileRepository.appendLongTermFact(profile.groupId, cmd.fact)
        val replyText = "已记入本群长期记忆：${cmd.fact.take(100)}"
        sendViaDispatchQueue(profile.groupId, profile.displayName, replyChannel, replyText)
    }

    private suspend fun handleViewMemory(
        profile: GroupProfile,
        cmd: WeChatMessageParser.TriggerResult.ViewMemory,
        replyChannel: ReplyChannel
    ) {
        val senderLabel = cmd.sender.ifEmpty { "群成员" }
        LogRepository.info("收到指令 [${profile.displayName}] $senderLabel: 查看本群记忆")

        val latest = MemoryProfileRepository.getProfile(profile.groupId) ?: profile
        val stats = MemoryProfileRepository.getMemoryStats(profile.groupId)
        val activeSession = MemoryProfileRepository.getActiveSession(profile.groupId)
        val openTodos = TodoAndToolsRepository.listTodos(profile.groupId, includeDone = false).size
        val sessionText = if (activeSession != null) {
            val docsText = activeSession.disclosedDocs.takeIf { it.isNotEmpty() }
                ?.joinToString(", ") ?: "仅L0索引"
            val tokenProgress =
                "${TokenEstimator.formatCompact(activeSession.estimatedTokens)}/${TokenEstimator.formatCompact(latest.sessionMaxTokens)}"
            "Session#e${activeSession.epoch}（${activeSession.turnCount} 轮 · $tokenProgress，已展开：$docsText）"
        } else {
            "待建新会话（单会话上限 ${TokenEstimator.formatCompact(latest.sessionMaxTokens)}）"
        }
        val longTermPreview = if (latest.longTermMemory.isBlank()) {
            "暂无"
        } else {
            "\n" + latest.longTermMemory.trim().take(300)
        }
        val replyText = buildString {
            append("【").append(latest.displayName).append("】记忆与会话概况\n")
            append("当前会话：").append(sessionText).append('\n')
            append("旁听缓存(L1)：").append(stats.ambientCount).append(" 条 · 未完成待办：").append(openTodos).append(" 项\n")
            append("长期记忆(L3)：").append(longTermPreview)
        }

        sendViaDispatchQueue(profile.groupId, profile.displayName, replyChannel, replyText)
    }

    private suspend fun handlePrompt(
        initialProfile: GroupProfile,
        sender: String,
        cleanPrompt: String,
        rawMessageContent: String = cleanPrompt,
        quotedContent: String?,
        isQuoteReply: Boolean,
        isBareMention: Boolean,
        isFollowUpToBot: Boolean = false,
        explicitReviveSessionId: String? = null,
        replyChannel: ReplyChannel
    ) {
        val profile = MemoryProfileRepository.getProfile(initialProfile.groupId) ?: initialProfile
        val senderLabel = sender.ifEmpty { "群成员" }
        val logPreview = when {
            !quotedContent.isNullOrBlank() && cleanPrompt.isNotBlank() ->
                "引用「${quotedContent.take(36)}」→ ${cleanPrompt.take(70)}"
            !quotedContent.isNullOrBlank() ->
                "引用「${quotedContent.take(60)}」并 @"
            isQuoteReply && cleanPrompt.isNotBlank() ->
                "[引用] ${cleanPrompt.take(80)}"
            isQuoteReply ->
                "[引用并 @]"
            isBareMention ->
                "[仅 @ 唤醒]"
            else ->
                cleanPrompt.take(100)
        }
        LogRepository.info("收到消息 [${profile.displayName}] $senderLabel: $logPreview")

        val config = configRepository.load()
        if (!config.botEnabled || !profile.enabled) {
            LogRepository.skip("自动回复已暂停或该群已停用，取消发送 [${profile.displayName}]")
            return
        }
        if (config.apiKey.isBlank()) {
            LogRepository.error("未配置 API Key，无法处理 [${profile.displayName}]，请在主界面保存后重试")
            return
        }

        val effectiveModel = profile.effectiveModel(config.modelName)
        val todayIso = PromptAssembler.currentDateIso()
        val enabledWebhooks = TodoAndToolsRepository.getEnabledWebhooks()
        val fingerprint = PromptAssembler.computeProfileFingerprint(
            globalConfig = config,
            profile = profile,
            dateIso = todayIso,
            enabledWebhooks = enabledWebhooks
        )
        val sessionMaxRounds = profile.shortTermMaxRounds
        val sessionMaxTokens = profile.sessionMaxTokens

        // Stage A: Resolve quote context BEFORE acquiring/rotating the session so that:
        // 1. Quoting our own bot message after the 5-minute cooldown revives THAT exact archived session!
        // 2. Quoting an image opens, saves, and reads the original file from MediaStore.
        var effectiveQuotedContent = quotedContent
        var effectiveIsQuoteReply = isQuoteReply
        var effectiveFollowUpToBot = isFollowUpToBot
        var effectiveReviveSessionId = explicitReviveSessionId

        if (effectiveReviveSessionId == null && !effectiveQuotedContent.isNullOrBlank()) {
            MemoryProfileRepository.findSessionMatchingBotReply(profile.groupId, effectiveQuotedContent)?.let { match ->
                effectiveFollowUpToBot = true
                effectiveReviveSessionId = match.sessionId
                LogRepository.info(
                    "通知引用命中机器人历史回复 [${profile.displayName}] -> Session#e${match.epoch}，判定为追问"
                )
            }
        }

        val isSessionCooledDown = MemoryProfileRepository.isGroupSessionCooledDown(profile.groupId)
        val hasRecentGroupImage = if (config.quotedImageVisionEnabled) {
            MemoryProfileRepository.getRecentAmbientMessages(
                groupId = profile.groupId,
                limit = 15,
                ttlMs = RECENT_IMAGE_AMBIENT_WINDOW_MS
            ).any { QuotedImageHelper.isAmbientImageMessage(it.content) }
        } else {
            false
        }
        val wantImageCapture = config.quotedImageVisionEnabled &&
            QuotedImageHelper.shouldAttemptQuotedImageCapture(
                cleanPrompt = cleanPrompt,
                quotedContent = effectiveQuotedContent,
                isQuoteReply = effectiveIsQuoteReply,
                isBareMention = isBareMention,
                hasRecentGroupImage = hasRecentGroupImage
            )
        val wantCooldownFollowUpCheck = isSessionCooledDown &&
            !effectiveFollowUpToBot &&
            effectiveReviveSessionId == null &&
            QuotedImageHelper.shouldInspectCooldownFollowUp(
                cleanPrompt = cleanPrompt,
                quotedContent = effectiveQuotedContent,
                isQuoteReply = effectiveIsQuoteReply,
                isBareMention = isBareMention,
                isSessionCooledDown = isSessionCooledDown
            )

        var capturedImages: List<ImageAttachment> = emptyList()
        var capturedImageSummary: String? = null
        var visionSystemNote: String? = null

        if (wantImageCapture || wantCooldownFollowUpCheck) {
            val captureIntent = (replyChannel as? ReplyChannel.AccessibilityFallback)?.contentIntent
                ?: GlobalReplyCoordinator.getLatestContentIntent(profile.groupId, profile.displayName)
            val missingPhotoPermForImageOnly = wantImageCapture &&
                !wantCooldownFollowUpCheck &&
                !WeChatMediaStoreReader.hasReadMediaPermission(applicationContext)
            when {
                missingPhotoPermForImageOnly -> {
                    LogRepository.info(
                        "引用识图跳过 [${profile.displayName}]：未授予相册读取权限（READ_MEDIA_IMAGES）"
                    )
                    if (QuotedImageHelper.looksLikeDirectImageRequest(cleanPrompt)) {
                        sendViaDispatchQueue(
                            profile.groupId,
                            profile.displayName,
                            replyChannel,
                            "当前手机端尚未授予相册读取权限，暂时无法读取你引用的图片，请机主在 App「配置 → 触发与联网」中授予相册权限后再试。"
                        )
                        return
                    }
                }

                !WeChatAccessibilityService.isConnected.value || captureIntent == null -> {
                    LogRepository.info(
                        "引用检查跳过 [${profile.displayName}]：无障碍服务未连接或缺少群跳转 Intent"
                    )
                }

                else -> {
                    val locatorModel = config.fastModelName.trim().ifEmpty { effectiveModel }
                    val bubbleHint = cleanPrompt.ifBlank { rawMessageContent }
                    val inspectReason = buildList {
                        if (wantImageCapture) add("识图")
                        if (wantCooldownFollowUpCheck) add("冷却追问检测")
                    }.joinToString("+")
                    LogRepository.info(
                        "启动无障碍引用检查 [${profile.displayName}]（$inspectReason · 裸@=$isBareMention, 冷却=$isSessionCooledDown · 定位模型=$locatorModel）..."
                    )
                    val captureOutcome = WeChatAccessibilityService.inspectAndCaptureQuoteViaUi(
                        groupName = profile.displayName,
                        contentIntent = captureIntent,
                        fallbackIntentProvider = {
                            GlobalReplyCoordinator.getLatestContentIntent(profile.groupId, profile.displayName)
                        },
                        allowImageSave = config.quotedImageVisionEnabled,
                        chatQuoteInspector = { chatShot, w, h ->
                            inspectChatQuoteWithVision(
                                config = config,
                                locatorModel = locatorModel,
                                screenshot = chatShot,
                                prompt = QuotedImageHelper.buildInspectChatQuotePrompt(
                                    sender = sender,
                                    promptSnippet = bubbleHint,
                                    screenWidth = w,
                                    screenHeight = h,
                                    isBareMention = isBareMention
                                ),
                                stageLabel = "聊天引用识别[${profile.displayName}]"
                            )
                        },
                        viewerSaveLocator = { viewerShot, w, h ->
                            locateUiPointWithVision(
                                config = config,
                                locatorModel = locatorModel,
                                screenshot = viewerShot,
                                prompt = QuotedImageHelper.buildLocateViewerSaveButtonPrompt(w, h),
                                parser = QuotedImageHelper::parseViewerSaveButtonResult,
                                stageLabel = "看图器保存键定位[${profile.displayName}]"
                            )
                        }
                    )
                    when (captureOutcome) {
                        is WeChatAccessibilityService.QuotedImageCaptureResult.Captured -> {
                            val saved = captureOutcome.savedImage
                            val sec = String.format(Locale.US, "%.1f", captureOutcome.elapsedMs / 1000.0)
                            val sizeKb = (saved.fileSizeBytes / 1024).coerceAtLeast(1)
                            capturedImages = listOf(saved.attachment)
                            capturedImageSummary = "${saved.attachment.width}x${saved.attachment.height}"
                            LogRepository.success(
                                "引用原图读取成功 [${profile.displayName}]: ${saved.displayName} (${saved.attachment.width}x${saved.attachment.height}, ${sizeKb}KB, ${sec}s)"
                            )
                        }

                        is WeChatAccessibilityService.QuotedImageCaptureResult.QuotedTextFound -> {
                            val sec = String.format(Locale.US, "%.1f", captureOutcome.elapsedMs / 1000.0)
                            effectiveIsQuoteReply = true
                            effectiveQuotedContent = if (captureOutcome.quotedAuthor.isNotBlank()) {
                                "${captureOutcome.quotedAuthor}: ${captureOutcome.quotedSnippet}"
                            } else {
                                captureOutcome.quotedSnippet
                            }
                            val botMatch = MemoryProfileRepository.findSessionMatchingBotReply(
                                groupId = profile.groupId,
                                quotedText = captureOutcome.quotedSnippet
                            )
                            if (botMatch != null) {
                                effectiveFollowUpToBot = true
                                effectiveReviveSessionId = botMatch.sessionId
                                LogRepository.success(
                                    "识别到引用机器人回复追问 [${profile.displayName}] -> 命中 Session#e${botMatch.epoch}（${sec}s）"
                                )
                            } else {
                                LogRepository.info(
                                    "识别到引用文字 [${profile.displayName}]（非机器人历史回复，已补充引用原文 · ${sec}s）"
                                )
                            }
                        }

                        is WeChatAccessibilityService.QuotedImageCaptureResult.NotAQuotedImage -> {
                            LogRepository.info(
                                "未检测到引用块 [${profile.displayName}]（${captureOutcome.reason}），按常规消息继续"
                            )
                            if (wantImageCapture && QuotedImageHelper.looksLikeDirectImageRequest(cleanPrompt)) {
                                visionSystemNote = "<vision_note>\n" +
                                    "系统已检查群聊界面，但未在该消息下方发现「引用图片」缩略图。\n" +
                                    "当前仅支持「长按引用目标图片 + @我」的方式读图。如果群友是在让你查看某张具体图片，请简明礼貌地请对方长按引用那张图片再 @ 你，严禁凭空猜测或编造图片内容。\n" +
                                    "</vision_note>"
                            }
                        }

                        is WeChatAccessibilityService.QuotedImageCaptureResult.Failed -> {
                            if (wantImageCapture && QuotedImageHelper.looksLikeDirectImageRequest(cleanPrompt)) {
                                LogRepository.error(
                                    "引用图片读取失败 [${profile.displayName}]: ${captureOutcome.reason}"
                                )
                                sendViaDispatchQueue(
                                    profile.groupId,
                                    profile.displayName,
                                    replyChannel,
                                    "刚才尝试保存并读取你引用的图片未成功（${captureOutcome.reason}），麻烦确认图片已加载或重新引用后再 @ 我试一次。"
                                )
                                return
                            } else {
                                LogRepository.info(
                                    "无障碍引用检查未完成 [${profile.displayName}]（${captureOutcome.reason}），按常规文本继续"
                                )
                            }
                        }
                    }
                }
            }
        }

        // Stage B: Acquire warm session (<= 5 min), rotate to a clean session after 5-min cooldown,
        // or revive the exact cooled/archived session if the user quoted one of our replies!
        val acquired = MemoryProfileRepository.acquireOrRotateSession(
            groupId = profile.groupId,
            modelName = effectiveModel,
            profileFingerprint = fingerprint,
            maxTokens = sessionMaxTokens,
            maxRounds = sessionMaxRounds,
            isFollowUpToBot = effectiveFollowUpToBot,
            reviveSessionId = effectiveReviveSessionId,
            buildFrozenSystemPrompt = { nextEpoch, handoffSummary ->
                val initRuntime = buildRuntimeContext(
                    config = config,
                    profile = profile,
                    replyChannel = replyChannel,
                    sessionEpoch = nextEpoch,
                    sessionTurns = 0,
                    sessionTokens = 0
                )
                PromptAssembler.buildFrozenSystemPrompt(
                    globalConfig = config,
                    profile = profile,
                    runtime = initRuntime,
                    handoffSummary = handoffSummary,
                    dateIso = todayIso,
                    enabledWebhooks = enabledWebhooks
                )
            }
        )

        val session = acquired.session
        if (acquired.revivedFromCooldown && !acquired.revivalReason.isNullOrBlank()) {
            LogRepository.success("追问复用记忆 [${profile.displayName}] -> ${acquired.revivalReason}")
        }
        if (acquired.rotatedFromPrevious) {
            val handoffNote = if (session.handoffSummary.isNotBlank()) "，已承接交接摘要" else ""
            LogRepository.info(
                "会话纪元轮换 [${profile.displayName}] -> Session#e${session.epoch}（${acquired.rotationReason}$handoffNote）"
            )
            if (acquired.previousSessionId != null && profile.longTermEnabled) {
                val prevMsgs = MemoryProfileRepository.getSessionMessages(acquired.previousSessionId)
                // Only spend a background L3 summary LLM call if the rotated session had >= 2 rounds.
                if (prevMsgs.size >= 4) {
                    compactSessionInBackground(
                        profile = profile,
                        closingSessionId = acquired.previousSessionId,
                        closeAfterCompaction = false,
                        reason = acquired.rotationReason ?: "旧会话轮换归档"
                    )
                }
            }
        }

        val ambientDelta = if (profile.ambientEnabled && profile.ambientMaxMessages > 0) {
            MemoryProfileRepository.getAmbientMessagesAfter(
                groupId = profile.groupId,
                afterId = session.lastAmbientId,
                limit = profile.ambientMaxMessages
            )
        } else {
            emptyList()
        }

        val runtime = buildRuntimeContext(
            config = config,
            profile = profile,
            replyChannel = replyChannel,
            sessionEpoch = session.epoch,
            sessionTurns = session.turnCount,
            sessionTokens = session.estimatedTokens
        )

        val preDocIds = WikiDisclosureRouter.selectPreDisclosureDocs(
            prompt = cleanPrompt,
            quotedContent = effectiveQuotedContent,
            longTermEnabled = profile.longTermEnabled,
            longTermMemory = profile.longTermMemory,
            alreadyDisclosed = session.disclosedDocs
        )
        val preDisclosedDocs = preDocIds.mapNotNull { WikiRepository.renderDoc(it, runtime) }

        // Optional Zero-RTT pre-fetch for explicit URL Summary ("总结 https://...").
        // Web search is now handled natively on the model/server side via web_search_options (no local RSS hop).
        val autoUrl = if (config.urlFetchEnabled) {
            ToolProtocolParser.detectAutoUrlToFetch(cleanPrompt, effectiveQuotedContent)
        } else {
            null
        }
        val preUrlBlock = if (autoUrl != null) {
            performUrlFetch(profile.displayName, autoUrl)
        } else {
            null
        }

        val isScheduleIntent = ToolProtocolParser.looksLikeScheduleCreationRequest(cleanPrompt, effectiveQuotedContent)
        val toolHintBlock = if (isScheduleIntent) {
            buildString {
                append("<tool_hint>\n")
                append("检测到群友正在请求创建定时提醒/定时任务。严禁口头假装“已设置”！\n")
                append("请立即输出单行工具指令（无需附加其他解释文字）：\n")
                append("• 每日任务：[SCHEDULE_DAILY:HH:mm|任务名|执行提示词]\n")
                append("• 每周任务：[SCHEDULE_WEEKLY:1,2,3,4,5|HH:mm|任务名|执行提示词]\n")
                append("• 单次提醒：[SCHEDULE_ONCE:YYYY-MM-DD HH:mm|提醒内容]\n")
                append("若群友未明确城市等小细节，请结合本群背景或常用默认值直接补全参数并输出指令，系统会自动进入机主确认环节。\n")
                append("</tool_hint>")
            }
        } else {
            null
        }

        val assembledBase = PromptAssembler.assembleSessionTurn(
            session = session,
            sessionHistory = acquired.historyMessages,
            ambientDelta = ambientDelta,
            preDisclosedDocs = preDisclosedDocs,
            currentSender = sender,
            currentPrompt = cleanPrompt,
            quotedContent = effectiveQuotedContent,
            isQuoteReply = effectiveIsQuoteReply,
            isBareMention = isBareMention,
            preSearchBlock = null,
            preUrlBlock = preUrlBlock,
            toolHintBlock = toolHintBlock
        )
        val assembled = when {
            capturedImages.isNotEmpty() -> {
                val sizeLabel = capturedImageSummary ?: "原图"
                val speaker = sender.trim().ifEmpty { "群成员" }
                val imgInstruction = if (isBareMention || cleanPrompt.isBlank()) {
                    "[$speaker] 引用了一张图片（$sizeLabel）并 @ 了你（未附加其他文字）。请直接查看附带的原始图片，准确识别图中的主体、品牌/品名、关键文字或核心内容，结合群内近期上下文（如有）给出清晰、直接、有帮助的解答；严禁编造图中未出现的内容。"
                } else {
                    "${assembledBase.currentUserMessage}\n\n（已附带群友引用的原始图片 $sizeLabel，请直接基于图片内容准确回答，如涉及瓶标/文字/数据等细节请如实提取并可结合联网核实，严禁编造图中未出现的内容。）"
                }
                assembledBase.copy(currentUserMessage = imgInstruction)
            }

            !visionSystemNote.isNullOrBlank() -> {
                assembledBase.copy(
                    currentUserMessage = "$visionSystemNote\n\n${assembledBase.currentUserMessage}"
                )
            }

            else -> assembledBase
        }

        val turnStartMs = System.currentTimeMillis()
        val fastModel = config.fastModelName.trim()
        val smartRoutingActive = config.isSmartRoutingActive(effectiveModel) &&
            capturedImages.isEmpty() &&
            visionSystemNote.isNullOrBlank() &&
            !acquired.revivedFromCooldown
        val deepAckActive = config.isDeepHoldingAckActive(effectiveModel) &&
            (replyChannel is ReplyChannel.AccessibilityFallback || WeChatAccessibilityService.isConnected.value)

        var preGeneratedAck: String? = null
        if (smartRoutingActive) {
            val initialLane = ModelOrchestrator.decideInitialLane(
                prompt = cleanPrompt,
                quotedContent = effectiveQuotedContent,
                preDisclosedDocIds = preDocIds,
                hasAutoUrl = autoUrl != null,
                isScheduleIntent = isScheduleIntent
            )
            if (initialLane == InitialRouteLane.TRY_FAST_GATE) {
                LogRepository.info(
                    "轻重编排 [${profile.displayName}] 尝试快模分流 model=$fastModel（主模型=$effectiveModel）"
                )
                val fastGateStartMs = System.currentTimeMillis()
                val fastConfig = config.copy(
                    modelName = fastModel,
                    systemPrompt = ModelOrchestrator.buildFastGateSystemPrompt(profile.displayName, todayIso)
                )
                val fastUserMsg = buildFastGateUserMessage(
                    ambientTail = ambientDelta.takeLast(4),
                    sender = sender,
                    cleanPrompt = cleanPrompt,
                    quotedContent = effectiveQuotedContent,
                    isQuoteReply = effectiveIsQuoteReply,
                    isBareMention = isBareMention,
                    hasRecentContext = ambientDelta.isNotEmpty() || acquired.historyMessages.isNotEmpty()
                )
                val fastResult = groupCoordinator.withLlmPermit {
                    withTimeoutOrNull(FAST_GATE_TIMEOUT_MS) {
                        LlmApiClient.chatCompletionWithUsage(
                            config = fastConfig,
                            history = acquired.historyMessages.takeLast(4),
                            userPrompt = fastUserMsg,
                            enableServerWebSearch = false,
                            maxAttempts = 2
                        )
                    }
                }
                val fastElapsedSec = String.format(
                    Locale.US,
                    "%.1f",
                    (System.currentTimeMillis() - fastGateStartMs) / 1000.0
                )
                when {
                    fastResult == null -> {
                        LogRepository.info(
                            "轻重编排 [${profile.displayName}] 快模超时(${fastElapsedSec}s)，降级交由主模型 $effectiveModel"
                        )
                    }

                    fastResult.isFailure -> {
                        val errMsg = fastResult.exceptionOrNull()?.message ?: "快模异常"
                        LogRepository.info(
                            "轻重编排 [${profile.displayName}] 快模失败($errMsg)，降级交由主模型 $effectiveModel"
                        )
                    }

                    else -> {
                        val fastReply = fastResult.getOrThrow()
                        when (val decision = ModelOrchestrator.parseFastGateOutput(fastReply.content)) {
                            is FastGateDecision.DirectReply -> {
                                val fastReplyText = sanitizeReplyLength(decision.replyText, profile.maxReplyChars)
                                val usageText = fastReply.usage.formatLogSummary()
                                val usageNote = if (usageText.isNotEmpty()) " · $usageText" else ""
                                LogRepository.info(
                                    "轻重编排 [${profile.displayName}] 快模($fastModel)直出秒回（${fastElapsedSec}s$usageNote）"
                                )
                                val storedUserText = buildStoredUserTurnText(
                                    cleanPrompt = cleanPrompt,
                                    quotedContent = effectiveQuotedContent,
                                    isQuoteReply = effectiveIsQuoteReply,
                                    isBareMention = isBareMention
                                )
                                val newLastAmbientId = ambientDelta.lastOrNull()?.id ?: session.lastAmbientId
                                val fastVerbatim = listOf(
                                    ChatMessage(role = "user", content = assembled.currentUserMessage),
                                    ChatMessage(role = "assistant", content = fastReplyText)
                                )
                                val (updatedProfile, updatedSession) = MemoryProfileRepository.recordSessionRound(
                                    sessionId = session.sessionId,
                                    groupId = profile.groupId,
                                    sender = sender,
                                    storedUserText = storedUserText,
                                    assistantText = fastReplyText,
                                    verbatimTurnMessages = fastVerbatim,
                                    newlyDisclosedDocs = emptySet(),
                                    newLastAmbientId = newLastAmbientId,
                                    actualTotalTokens = 0,
                                    maxRounds = sessionMaxRounds
                                )
                                val sentOk = sendViaDispatchQueue(
                                    groupId = profile.groupId,
                                    groupName = profile.displayName,
                                    replyChannel = replyChannel,
                                    replyText = fastReplyText,
                                    customHumanDelayMs = Random.nextLong(FAST_DELAY_MIN_MS, FAST_DELAY_MAX_MS)
                                )
                                if (sentOk && updatedProfile != null) {
                                    maybeCompactOrSummarizeAfterTurn(
                                        updatedProfile = updatedProfile,
                                        updatedSession = updatedSession,
                                        sessionMaxTokens = sessionMaxTokens,
                                        sessionMaxRounds = sessionMaxRounds
                                    )
                                }
                                return
                            }

                            is FastGateDecision.EscalateToDeep -> {
                                preGeneratedAck = decision.holdingAckText
                                LogRepository.info(
                                    "轻重编排 [${profile.displayName}] 快模($fastModel)判定升级深度(${fastElapsedSec}s) -> 主模型 $effectiveModel"
                                )
                            }
                        }
                    }
                }
            } else {
                LogRepository.info(
                    "轻重编排 [${profile.displayName}] 命中深度直通 -> 主模型 $effectiveModel（快模=$fastModel 待命安抚）"
                )
            }
        }

        val discloseLabel = buildList {
            if (acquired.revivedFromCooldown) add("追问复活")
            if (capturedImages.isNotEmpty()) add("引用原图:${capturedImageSummary ?: "1张"}")
            if (preDocIds.isNotEmpty()) add("Wiki:${preDocIds.joinToString(",")}")
            if (config.webSearchEnabled) add("模型侧联网")
            if (autoUrl != null) add("预抓网页")
            if (isScheduleIntent) add("定时工具提示")
        }.takeIf { it.isNotEmpty() }?.joinToString("+") ?: "仅L0"
        val budgetLabel =
            "${TokenEstimator.formatCompact(session.estimatedTokens)}/${TokenEstimator.formatCompact(sessionMaxTokens)}"
        LogRepository.info(
            "请求大模型 [${profile.displayName}] Session#e${session.epoch}(第${session.turnCount + 1}轮 · $budgetLabel) model=$effectiveModel（旁听增量:${ambientDelta.size}条 / 披露:$discloseLabel）"
        )

        val deepStartMs = System.currentTimeMillis()
        val effectiveConfig = config.copy(
            modelName = effectiveModel,
            systemPrompt = assembled.systemPrompt
        )

        // Stage 1 LLM concurrency gate + optional Smart 5s Holding Ack Race.
        val llmExchange = coroutineScope {
            val deepDeferred = async {
                groupCoordinator.withLlmPermit {
                    executeLlmExchangeWithToolHop(
                        config = config,
                        profile = profile,
                        sender = sender,
                        effectiveConfig = effectiveConfig,
                        assembled = assembled,
                        userImages = capturedImages,
                        preDocIds = preDocIds,
                        runtime = runtime
                    )
                }
            }

            val ackGate = AtomicBoolean(false)
            val ackJob = if (deepAckActive) {
                launch {
                    try {
                        val ackText = preGeneratedAck ?: generateDirectDeepHoldingAck(
                            config = config,
                            fastModel = fastModel,
                            groupName = profile.displayName,
                            sender = sender,
                            cleanPrompt = cleanPrompt,
                            quotedContent = effectiveQuotedContent,
                            isQuoteReply = effectiveIsQuoteReply,
                            isBareMention = isBareMention,
                            hasCapturedImage = capturedImages.isNotEmpty()
                        )
                        val holdDeadlineMs = if (wantImageCapture || wantCooldownFollowUpCheck) {
                            deepStartMs + ModelOrchestrator.SMART_ACK_HOLD_MS
                        } else {
                            maxOf(
                                turnStartMs + ModelOrchestrator.SMART_ACK_HOLD_MS,
                                deepStartMs + MIN_ESCALATED_DEEP_HOLD_MS
                            )
                        }
                        while (!deepDeferred.isCompleted && System.currentTimeMillis() < holdDeadlineMs) {
                            delay(150L)
                        }
                        if (!deepDeferred.isCompleted && ackGate.compareAndSet(false, true)) {
                            val waitedSec = String.format(
                                Locale.US,
                                "%.1f",
                                (System.currentTimeMillis() - turnStartMs) / 1000.0
                            )
                            LogRepository.info(
                                "轻重编排 [${profile.displayName}] 深度任务已耗时 ${waitedSec}s，快模($fastModel)先发过渡安抚"
                            )
                            sendViaDispatchQueue(
                                groupId = profile.groupId,
                                groupName = profile.displayName,
                                replyChannel = replyChannel,
                                replyText = ackText,
                                customHumanDelayMs = HOLDING_ACK_HUMAN_DELAY_MS,
                                countAsFinalReply = false,
                                logPrefix = "过渡安抚发送"
                            )
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Exception) {
                        LogRepository.info(
                            "轻重编排 [${profile.displayName}] 过渡安抚跳过: ${e.message ?: e.javaClass.simpleName}"
                        )
                    }
                }
            } else {
                null
            }

            val result = deepDeferred.await()
            if (ackJob != null) {
                if (ackGate.compareAndSet(false, true)) {
                    ackJob.cancel()
                } else {
                    ackJob.join()
                }
            }
            result
        }
        if (llmExchange == null) {
            sendViaDispatchQueue(
                profile.groupId,
                profile.displayName,
                replyChannel,
                "刚才模型接口网络波动超时，麻烦稍后再 @ 我重试一下。"
            )
            return
        }

        val stripped = ToolProtocolParser.stripAllDirectives(llmExchange.finalRawReply)
        val plainWeChatText = PlainTextFormatter.cleanForWeChat(stripped)
            .ifBlank { "不好意思，刚才执行工具时未生成有效回复，请再试一次。" }
        val replyText = sanitizeReplyLength(plainWeChatText, profile.maxReplyChars)

        val verbatimMessages = llmExchange.verbatimMessages.ifEmpty {
            listOf(
                ChatMessage(role = "user", content = assembled.currentUserMessage),
                ChatMessage(role = "assistant", content = replyText)
            )
        }

        val finalUsageSummary = llmExchange.finalUsage.formatLogSummary()
        if (finalUsageSummary.isNotEmpty()) {
            LogRepository.info("模型响应 [${profile.displayName}] Session#e${session.epoch}（$finalUsageSummary）")
        }

        val storedUserText = buildStoredUserTurnText(
            cleanPrompt = if (capturedImageSummary != null) {
                "[引用图片 $capturedImageSummary] $cleanPrompt".trim()
            } else {
                cleanPrompt
            },
            quotedContent = effectiveQuotedContent,
            isQuoteReply = effectiveIsQuoteReply,
            isBareMention = isBareMention
        )
        val newLastAmbientId = ambientDelta.lastOrNull()?.id ?: session.lastAmbientId
        val actualTotalTokens = (llmExchange.finalUsage.promptTokens + llmExchange.finalUsage.completionTokens).coerceAtLeast(0)

        val (updatedProfile, updatedSession) = MemoryProfileRepository.recordSessionRound(
            sessionId = session.sessionId,
            groupId = profile.groupId,
            sender = sender,
            storedUserText = storedUserText,
            assistantText = replyText,
            verbatimTurnMessages = verbatimMessages,
            newlyDisclosedDocs = llmExchange.disclosedThisTurn,
            newLastAmbientId = newLastAmbientId,
            actualTotalTokens = actualTotalTokens,
            maxRounds = sessionMaxRounds
        )

        val sentOk = sendViaDispatchQueue(profile.groupId, profile.displayName, replyChannel, replyText)

        if (sentOk && updatedProfile != null) {
            maybeCompactOrSummarizeAfterTurn(
                updatedProfile = updatedProfile,
                updatedSession = updatedSession,
                sessionMaxTokens = sessionMaxTokens,
                sessionMaxRounds = sessionMaxRounds
            )
        }
    }

    private fun maybeCompactOrSummarizeAfterTurn(
        updatedProfile: GroupProfile,
        updatedSession: com.wechatbot.local.memory.GroupSession?,
        sessionMaxTokens: Int,
        sessionMaxRounds: Int
    ) {
        val reachedTokenBudget = updatedSession != null &&
            sessionMaxTokens > 0 &&
            updatedSession.estimatedTokens >= sessionMaxTokens
        val reachedRoundLimit = updatedSession != null &&
            sessionMaxRounds > 0 &&
            updatedSession.turnCount >= sessionMaxRounds

        if (reachedTokenBudget || reachedRoundLimit) {
            val reason = if (reachedTokenBudget) {
                "达到Token压缩上限(${TokenEstimator.formatCompact(updatedSession!!.estimatedTokens)}/${TokenEstimator.formatCompact(sessionMaxTokens)})"
            } else {
                "达到单会话轮数上限(${updatedSession!!.turnCount}/$sessionMaxRounds)"
            }
            compactSessionInBackground(
                profile = updatedProfile,
                closingSessionId = updatedSession!!.sessionId,
                closeAfterCompaction = true,
                reason = reason
            )
        } else if (updatedProfile.longTermEnabled &&
            updatedProfile.turnsSinceSummary >= MemorySummarizer.AUTO_SUMMARY_EVERY_ROUNDS
        ) {
            triggerAutoSummaryInBackground(updatedProfile)
        }
    }

    private fun buildFastGateUserMessage(
        ambientTail: List<AmbientMessage>,
        sender: String,
        cleanPrompt: String,
        quotedContent: String?,
        isQuoteReply: Boolean,
        isBareMention: Boolean,
        hasRecentContext: Boolean
    ): String {
        val sb = StringBuilder()
        if (ambientTail.isNotEmpty()) {
            sb.append("【群内最近旁听】\n")
            for (msg in ambientTail) {
                val speaker = msg.sender.ifBlank { "群友" }
                sb.append(speaker).append("：").append(msg.content.trim().take(120)).append('\n')
            }
            sb.append('\n')
        }
        sb.append(
            PromptAssembler.formatCurrentUserMessage(
                sender = sender,
                prompt = cleanPrompt,
                quotedContent = quotedContent,
                isQuoteReply = isQuoteReply,
                isBareMention = isBareMention,
                hasRecentContext = hasRecentContext
            )
        )
        return sb.toString().trim()
    }

    private suspend fun generateDirectDeepHoldingAck(
        config: BotConfig,
        fastModel: String,
        groupName: String,
        sender: String,
        cleanPrompt: String,
        quotedContent: String?,
        isQuoteReply: Boolean,
        isBareMention: Boolean,
        hasCapturedImage: Boolean = false
    ): String {
        val ackConfig = config.copy(
            modelName = fastModel,
            systemPrompt = ModelOrchestrator.buildDirectDeepAckSystemPrompt(groupName)
        )
        val baseBrief = PromptAssembler.formatCurrentUserMessage(
            sender = sender,
            prompt = cleanPrompt,
            quotedContent = quotedContent,
            isQuoteReply = isQuoteReply,
            isBareMention = isBareMention,
            hasRecentContext = false
        ).take(220)
        val userBrief = if (hasCapturedImage) {
            "（系统已成功读取群友引用的高清原图，主模型正在识别图片并核实信息）$baseBrief"
        } else {
            baseBrief
        }

        val result = withTimeoutOrNull(DIRECT_ACK_LLM_TIMEOUT_MS) {
            LlmApiClient.chatCompletionWithUsage(
                config = ackConfig,
                history = emptyList(),
                userPrompt = userBrief,
                enableServerWebSearch = false,
                maxAttempts = 1
            )
        }
        val raw = result?.getOrNull()?.content.orEmpty()
        return ModelOrchestrator.sanitizeHoldingAck(raw)
    }

    private data class LlmExchangeResult(
        val finalRawReply: String,
        val finalUsage: LlmUsage,
        val disclosedThisTurn: Set<String>,
        val verbatimMessages: List<ChatMessage>
    )

    private suspend fun inspectChatQuoteWithVision(
        config: BotConfig,
        locatorModel: String,
        screenshot: ImageAttachment,
        prompt: String,
        stageLabel: String
    ): ChatQuoteInspection {
        val locatorConfig = config.copy(
            modelName = locatorModel,
            systemPrompt = "你是一个精准的 Android 微信 UI 视觉分析助手，只按要求输出合法的单行纯 JSON，不要附加任何解释或 Markdown 标记。"
        )
        val result = withTimeoutOrNull(VISION_LOCATOR_TIMEOUT_MS) {
            LlmApiClient.chatCompletionWithUsage(
                config = locatorConfig,
                history = emptyList(),
                userPrompt = prompt,
                userImages = listOf(screenshot),
                freshConnection = true,
                preferHttp1 = true,
                enableServerWebSearch = false,
                maxAttempts = 3,
                temperature = 0.0,
                onRetry = { attempt, maxAttempts, reason ->
                    LogRepository.info("$stageLabel 网络波动（$reason），正在切新连接第 $attempt/$maxAttempts 次重试...")
                }
            )
        }
        if (result == null) {
            LogRepository.info("$stageLabel 请求超时")
            return ChatQuoteInspection.Error("定位请求超时")
        }
        val raw = result.getOrElse { err ->
            val reason = err.message ?: err.javaClass.simpleName
            LogRepository.info("$stageLabel 未返回结果: $reason")
            return ChatQuoteInspection.Error(reason)
        }.content.trim()
        if (raw.isEmpty()) {
            LogRepository.info("$stageLabel 返回空白内容")
            return ChatQuoteInspection.Error("定位模型返回空白")
        }
        val parsed = QuotedImageHelper.parseChatQuoteInspection(raw)
        if (parsed is ChatQuoteInspection.None) {
            LogRepository.info("$stageLabel 返回无引用块: ${raw.take(120)}")
        }
        return parsed
    }

    private suspend fun locateUiPointWithVision(
        config: BotConfig,
        locatorModel: String,
        screenshot: ImageAttachment,
        prompt: String,
        parser: (String) -> NormalizedPoint?,
        stageLabel: String
    ): NormalizedPoint? {
        val locatorConfig = config.copy(
            modelName = locatorModel,
            systemPrompt = "你是一个精准的 Android UI 视觉定位助手，只按要求输出合法的单行纯 JSON，不要附加任何解释或 Markdown 标记。"
        )
        val result = withTimeoutOrNull(VISION_LOCATOR_TIMEOUT_MS) {
            LlmApiClient.chatCompletionWithUsage(
                config = locatorConfig,
                history = emptyList(),
                userPrompt = prompt,
                userImages = listOf(screenshot),
                freshConnection = true,
                preferHttp1 = true,
                enableServerWebSearch = false,
                maxAttempts = 3,
                temperature = 0.0,
                onRetry = { attempt, maxAttempts, reason ->
                    LogRepository.info("$stageLabel 网络波动（$reason），正在切新连接第 $attempt/$maxAttempts 次重试...")
                }
            )
        }
        val raw = result?.getOrNull()?.content.orEmpty().trim()
        if (raw.isEmpty()) {
            val err = result?.exceptionOrNull()?.message ?: "定位超时或空返回"
            LogRepository.info("$stageLabel 未返回坐标: $err")
            return null
        }
        val parsed = parser(raw)
        if (parsed == null) {
            LogRepository.info("$stageLabel 返回未命中: ${raw.take(120)}")
        }
        return parsed
    }

    private suspend fun executeLlmExchangeWithToolHop(
        config: BotConfig,
        profile: GroupProfile,
        sender: String,
        effectiveConfig: BotConfig,
        assembled: AssembledSessionTurn,
        userImages: List<ImageAttachment> = emptyList(),
        preDocIds: List<String>,
        runtime: WikiRuntimeContext
    ): LlmExchangeResult? {
        val hop1Result = LlmApiClient.chatCompletionWithUsage(
            config = effectiveConfig,
            history = assembled.historyMessages,
            userPrompt = assembled.currentUserMessage,
            userImages = userImages,
            onRetry = { attempt, maxAttempts, reason ->
                LogRepository.info(
                    "请求大模型波动 [${profile.displayName}]（$reason），正在第 $attempt/$maxAttempts 次重试..."
                )
            }
        )

        val hop1Reply = hop1Result.getOrElse { err ->
            LogRepository.error("请求大模型失败 [${profile.displayName}]: ${err.message ?: err.javaClass.simpleName}")
            return null
        }

        val disclosedThisTurn = LinkedHashSet(preDocIds)
        val directive = ToolProtocolParser.parseDirective(hop1Reply.content)
        if (directive == null) {
            if (ToolProtocolParser.hasUnparsedDirectiveSyntax(hop1Reply.content)) {
                LogRepository.error(
                    "检测到无法解析的工具标签 [${profile.displayName}]：${hop1Reply.content.take(160)}"
                )
            }
            return LlmExchangeResult(
                finalRawReply = hop1Reply.content,
                finalUsage = hop1Reply.usage,
                disclosedThisTurn = disclosedThisTurn,
                verbatimMessages = emptyList()
            )
        }

        val hop1Usage = hop1Reply.usage.formatLogSummary().ifEmpty { "无用量字段" }
        val hop2UserMsg: String = when (directive) {
            is ToolDirective.FetchWiki -> {
                val fetchedDocs = directive.docIds.mapNotNull { WikiRepository.renderDoc(it, runtime) }
                if (fetchedDocs.isEmpty()) {
                    return LlmExchangeResult(hop1Reply.content, hop1Reply.usage, disclosedThisTurn, emptyList())
                }
                disclosedThisTurn.addAll(fetchedDocs.map { it.id })
                LogRepository.info("模型展开 Wiki [${profile.displayName}] -> [${directive.docIds.joinToString(",")}]（Hop1: $hop1Usage）")
                PromptAssembler.buildFetchWikiFollowUpMessage(fetchedDocs)
            }

            is ToolDirective.WebSearch -> {
                // Local RSS search is retired in favor of native server-side web_search_options.
                val hint = if (config.webSearchEnabled) {
                    "已停用本地 RSS 搜索，当前已启用模型侧原生实时联网搜索（web_search_options）。请直接使用你内置的实时联网能力检索「${directive.query}」并给出最终纯文本回答，不要再输出 [WEB_SEARCH:...] 标签。"
                } else {
                    "实时联网搜索当前已关闭，请基于已有知识直接简明作答并说明时效局限。"
                }
                LogRepository.info("拦截旧版 [WEB_SEARCH] 标签，交由模型侧原生联网处理 [${profile.displayName}]")
                PromptAssembler.buildToolResultFollowUpMessage("web_search", hint)
            }

            is ToolDirective.FetchUrl -> {
                if (!config.urlFetchEnabled) {
                    PromptAssembler.buildToolResultFollowUpMessage("fetch_url", "网页正文抓取当前已关闭。")
                } else {
                    LogRepository.info("模型触发网页抓取 [${profile.displayName}] -> ${directive.url}（Hop1: $hop1Usage）")
                    val block = performUrlFetch(profile.displayName, directive.url)
                    PromptAssembler.buildToolResultFollowUpMessage("fetch_url", block)
                }
            }

            is ToolDirective.SendEmail -> {
                LogRepository.info("模型触发发邮件 [${profile.displayName}] -> to=${directive.to.ifBlank { "(默认收件人)" }}, subject=${directive.subject.take(40)}")
                val emailRes = EmailSender.sendEmail(
                    config = config.emailConfig,
                    to = directive.to,
                    subject = directive.subject,
                    bodyText = PlainTextFormatter.cleanForWeChat(directive.body)
                )
                val summary = emailRes.fold(
                    onSuccess = {
                        LogRepository.success("邮件工具执行成功 [${profile.displayName}]: $it")
                        "邮件发送成功：$it"
                    },
                    onFailure = { err ->
                        LogRepository.error("邮件工具执行失败 [${profile.displayName}]: ${err.message}")
                        "邮件发送失败：${err.message ?: err.javaClass.simpleName}"
                    }
                )
                PromptAssembler.buildToolResultFollowUpMessage("send_email", summary)
            }

            is ToolDirective.TodoAdd -> {
                val item = TodoAndToolsRepository.addTodo(
                    groupId = profile.groupId,
                    content = directive.content,
                    creator = sender,
                    dueText = directive.dueText
                )
                LogRepository.info("新增群待办 [${profile.displayName}] #${item.id}: ${item.content}")
                PromptAssembler.buildToolResultFollowUpMessage(
                    "todo_add",
                    "已添加待办 #${item.id}：${item.content}" +
                        if (item.dueText.isNotBlank()) "（截止：${item.dueText}）" else ""
                )
            }

            is ToolDirective.TodoList -> {
                val digest = TodoAndToolsRepository.formatTodoDigest(profile.groupId, profile.displayName)
                LogRepository.info("查询群待办 [${profile.displayName}]")
                PromptAssembler.buildToolResultFollowUpMessage("todo_list", digest)
            }

            is ToolDirective.TodoDone -> {
                val completed = TodoAndToolsRepository.completeTodo(profile.groupId, directive.target)
                val resultText = if (completed != null) {
                    LogRepository.info("完成群待办 [${profile.displayName}] #${completed.id}: ${completed.content}")
                    "已标记完成待办：${completed.content}"
                } else {
                    "未找到匹配的未完成待办：${directive.target}"
                }
                PromptAssembler.buildToolResultFollowUpMessage("todo_done", resultText)
            }

            is ToolDirective.ScheduleList -> {
                val summary = TodoAndToolsRepository.formatGroupJobsSummary(profile.groupId, profile.displayName)
                LogRepository.info("查询本群定时任务状态 [${profile.displayName}]")
                PromptAssembler.buildToolResultFollowUpMessage("schedule_list", summary)
            }

            is ToolDirective.ScheduleOnce -> {
                val targetMs = TodoAndToolsRepository.parseOnceDateTime(directive.dateTimeText)
                if (targetMs != null && targetMs > System.currentTimeMillis() - 60_000L) {
                    val cal = java.util.Calendar.getInstance().apply { timeInMillis = targetMs }
                    val needsOwnerConfirm = config.requireOwnerConfirmForScheduledJobs
                    val saved = TodoAndToolsRepository.saveJob(
                        ScheduledJob(
                            name = "群提醒：${directive.reminderText.take(18)}",
                            groupId = profile.groupId,
                            groupName = profile.displayName,
                            scheduleType = ScheduledJob.SCHEDULE_ONCE,
                            hour = cal.get(java.util.Calendar.HOUR_OF_DAY),
                            minute = cal.get(java.util.Calendar.MINUTE),
                            nextRunAt = targetMs,
                            actionType = ScheduledJob.ACTION_DIRECT_TEXT,
                            payload = directive.reminderText,
                            enabled = !needsOwnerConfirm,
                            approvalStatus = if (needsOwnerConfirm) ScheduledJob.APPROVAL_PENDING else ScheduledJob.APPROVAL_APPROVED,
                            requestedBy = sender
                        )
                    )
                    if (needsOwnerConfirm) {
                        LogRepository.info(
                            "新建待确认单次提醒 [${profile.displayName}] #${saved.id}（发起人=${sender.ifBlank { "群友" }}，等待机主引用确认）"
                        )
                        val card = buildPendingJobConfirmationCard(saved, sender, config.ownerNames())
                        return LlmExchangeResult(
                            finalRawReply = card,
                            finalUsage = hop1Reply.usage,
                            disclosedThisTurn = disclosedThisTurn,
                            verbatimMessages = listOf(
                                ChatMessage(role = "user", content = assembled.currentUserMessage),
                                ChatMessage(role = "assistant", content = card)
                            )
                        )
                    }
                    ScheduledJobScheduler.scheduleNextAlarm(applicationContext)
                    val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                    LogRepository.success("群内新建单次提醒 [${profile.displayName}] #${saved.id} -> ${fmt.format(Date(targetMs))}")
                    PromptAssembler.buildToolResultFollowUpMessage(
                        "schedule_once",
                        "已成功创建单次定时提醒（编号 #${saved.id}），将于 ${fmt.format(Date(targetMs))} 主动推送到本群：${directive.reminderText}"
                    )
                } else {
                    PromptAssembler.buildToolResultFollowUpMessage(
                        "schedule_once",
                        "定时时间格式无法解析或已过期：${directive.dateTimeText}，请确认使用未来的 YYYY-MM-DD HH:mm 时间。"
                    )
                }
            }

            is ToolDirective.ScheduleDaily -> {
                val timeMatch = Regex("""^(\d{1,2}):(\d{2})$""").matchEntire(directive.timeText.trim())
                val h = timeMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
                val m = timeMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
                if (h != null && m != null && h in 0..23 && m in 0..59) {
                    val existingApproved = TodoAndToolsRepository.findMatchingApprovedJob(
                        groupId = profile.groupId,
                        scheduleType = ScheduledJob.SCHEDULE_DAILY,
                        hour = h,
                        minute = m
                    )
                    val needsOwnerConfirm = config.requireOwnerConfirmForScheduledJobs
                    val saved = TodoAndToolsRepository.saveJob(
                        ScheduledJob(
                            name = directive.name,
                            groupId = profile.groupId,
                            groupName = profile.displayName,
                            scheduleType = ScheduledJob.SCHEDULE_DAILY,
                            hour = h,
                            minute = m,
                            actionType = ScheduledJob.ACTION_LLM_PROMPT,
                            payload = directive.prompt,
                            enabled = !needsOwnerConfirm,
                            approvalStatus = if (needsOwnerConfirm) ScheduledJob.APPROVAL_PENDING else ScheduledJob.APPROVAL_APPROVED,
                            requestedBy = sender
                        )
                    )
                    if (needsOwnerConfirm) {
                        LogRepository.info(
                            "新建待确认每日定时任务 [${profile.displayName}] #${saved.id} -> ${saved.formatScheduleLabel()}（发起人=${sender.ifBlank { "群友" }}，等待机主引用确认）"
                        )
                        val card = buildPendingJobConfirmationCard(saved, sender, config.ownerNames(), existingApproved)
                        return LlmExchangeResult(
                            finalRawReply = card,
                            finalUsage = hop1Reply.usage,
                            disclosedThisTurn = disclosedThisTurn,
                            verbatimMessages = listOf(
                                ChatMessage(role = "user", content = assembled.currentUserMessage),
                                ChatMessage(role = "assistant", content = card)
                            )
                        )
                    }
                    ScheduledJobScheduler.scheduleNextAlarm(applicationContext)
                    LogRepository.success("群内新建每日定时任务 [${profile.displayName}] #${saved.id} -> ${saved.formatScheduleLabel()}")
                    PromptAssembler.buildToolResultFollowUpMessage(
                        "schedule_daily",
                        "已创建每日定时任务「${saved.name}」（${saved.formatScheduleLabel()}），到点后将自动执行并推送到本群。"
                    )
                } else {
                    PromptAssembler.buildToolResultFollowUpMessage(
                        "schedule_daily",
                        "每日定时时间格式无效：${directive.timeText}（应为 HH:mm）。"
                    )
                }
            }

            is ToolDirective.ScheduleWeekly -> {
                val timeMatch = Regex("""^(\d{1,2}):(\d{2})$""").matchEntire(directive.timeText.trim())
                val h = timeMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
                val m = timeMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
                if (h != null && m != null && h in 0..23 && m in 0..59) {
                    val existingApproved = TodoAndToolsRepository.findMatchingApprovedJob(
                        groupId = profile.groupId,
                        scheduleType = ScheduledJob.SCHEDULE_WEEKLY,
                        hour = h,
                        minute = m,
                        daysOfWeek = directive.daysOfWeek
                    )
                    val needsOwnerConfirm = config.requireOwnerConfirmForScheduledJobs
                    val saved = TodoAndToolsRepository.saveJob(
                        ScheduledJob(
                            name = directive.name,
                            groupId = profile.groupId,
                            groupName = profile.displayName,
                            scheduleType = ScheduledJob.SCHEDULE_WEEKLY,
                            hour = h,
                            minute = m,
                            daysOfWeek = directive.daysOfWeek,
                            actionType = ScheduledJob.ACTION_LLM_PROMPT,
                            payload = directive.prompt,
                            enabled = !needsOwnerConfirm,
                            approvalStatus = if (needsOwnerConfirm) ScheduledJob.APPROVAL_PENDING else ScheduledJob.APPROVAL_APPROVED,
                            requestedBy = sender
                        )
                    )
                    if (needsOwnerConfirm) {
                        LogRepository.info(
                            "新建待确认每周定时任务 [${profile.displayName}] #${saved.id} -> ${saved.formatScheduleLabel()}（发起人=${sender.ifBlank { "群友" }}，等待机主引用确认）"
                        )
                        val card = buildPendingJobConfirmationCard(saved, sender, config.ownerNames(), existingApproved)
                        return LlmExchangeResult(
                            finalRawReply = card,
                            finalUsage = hop1Reply.usage,
                            disclosedThisTurn = disclosedThisTurn,
                            verbatimMessages = listOf(
                                ChatMessage(role = "user", content = assembled.currentUserMessage),
                                ChatMessage(role = "assistant", content = card)
                            )
                        )
                    }
                    ScheduledJobScheduler.scheduleNextAlarm(applicationContext)
                    LogRepository.success("群内新建每周定时任务 [${profile.displayName}] #${saved.id} -> ${saved.formatScheduleLabel()}")
                    PromptAssembler.buildToolResultFollowUpMessage(
                        "schedule_weekly",
                        "已创建每周定时任务「${saved.name}」（${saved.formatScheduleLabel()}），到点后将自动执行并推送到本群。"
                    )
                } else {
                    PromptAssembler.buildToolResultFollowUpMessage(
                        "schedule_weekly",
                        "每周定时时间格式无效：${directive.timeText}（应为 HH:mm）。"
                    )
                }
            }

            is ToolDirective.CallWebhook -> {
                val hook = TodoAndToolsRepository.findEnabledWebhookByName(directive.webhookName)
                val resultText = if (hook == null) {
                    "未找到名为「${directive.webhookName}」的已启用 Webhook（仅可调用机主在工具箱中预先配置的白名单 Webhook）。"
                } else {
                    LogRepository.info("模型触发 Webhook [${profile.displayName}] -> ${hook.name}")
                    WebhookClient.invoke(hook, profile.displayName, directive.payload).fold(
                        onSuccess = { res ->
                            LogRepository.success("Webhook [${hook.name}] HTTP ${res.statusCode}")
                            "Webhook「${hook.name}」调用成功（HTTP ${res.statusCode}）" +
                                if (res.responsePreview.isNotBlank()) "，返回：${res.responsePreview}" else ""
                        },
                        onFailure = { err ->
                            LogRepository.error("Webhook [${hook.name}] 失败: ${err.message}")
                            "Webhook「${hook.name}」调用失败：${err.message ?: err.javaClass.simpleName}"
                        }
                    )
                }
                PromptAssembler.buildToolResultFollowUpMessage("call_webhook", resultText)
            }
        }

        val hop2History = assembled.historyMessages +
            ChatMessage(role = "user", content = assembled.currentUserMessage) +
            ChatMessage(role = "assistant", content = hop1Reply.content)

        val hop2Result = LlmApiClient.chatCompletionWithUsage(
            config = effectiveConfig,
            history = hop2History,
            userPrompt = hop2UserMsg,
            onRetry = { attempt, maxAttempts, reason ->
                LogRepository.info(
                    "工具二跳综合波动 [${profile.displayName}]（$reason），正在第 $attempt/$maxAttempts 次重试..."
                )
            }
        )

        val hop2Reply = hop2Result.getOrElse { err ->
            LogRepository.error("工具二跳综合失败 [${profile.displayName}]: ${err.message ?: err.javaClass.simpleName}")
            return null
        }

        val verbatimMessages = listOf(
            ChatMessage(role = "user", content = assembled.currentUserMessage),
            ChatMessage(role = "assistant", content = hop1Reply.content),
            ChatMessage(role = "user", content = hop2UserMsg),
            ChatMessage(role = "assistant", content = hop2Reply.content)
        )

        return LlmExchangeResult(
            finalRawReply = hop2Reply.content,
            finalUsage = hop2Reply.usage,
            disclosedThisTurn = disclosedThisTurn,
            verbatimMessages = verbatimMessages
        )
    }

    private fun buildPendingJobConfirmationCard(
        job: ScheduledJob,
        requester: String,
        ownerNames: List<String>,
        existingDuplicate: ScheduledJob? = null
    ): String {
        val requesterLabel = requester.trim().ifEmpty { "群成员" }
        return buildString {
            append("【待机主确认定时任务 #").append(job.id).append("】\n")
            append("• 任务：").append(job.name).append('\n')
            append("• 频率：").append(job.formatScheduleLabel()).append('\n')
            append("• 内容：").append(job.payload).append('\n')
            append("• 发起人：").append(requesterLabel)
            if (existingDuplicate != null) {
                append("\n• 重复提示：本群已存在同时间生效任务 #").append(existingDuplicate.id)
                    .append("「").append(existingDuplicate.name).append("」")
                if (existingDuplicate.lastResult.isNotBlank()) {
                    append("（上次记录：").append(existingDuplicate.lastResult.take(80)).append("）")
                }
            }
            append("\n\n")
            if (ownerNames.isNotEmpty()) {
                append("当前任务尚未生效。请机主（")
                    .append(ownerNames.joinToString("/"))
                    .append("）引用本条消息回复「确认」正式挂起，或回复「取消」驳回。")
            } else {
                append("当前任务尚未生效（暂未配置机主昵称）。请机主在 App「配置 → 触发与联网」填写机主昵称后引用本条回复「确认」，或直接在「工具 → 定时任务」点击批准挂起。")
            }
        }
    }

    private suspend fun performWebSearch(
        groupName: String,
        query: String,
        searchApiKey: String
    ): String {
        val result = WebSearchClient.search(query = query, tavilyApiKey = searchApiKey)
        return result.fold(
            onSuccess = { response ->
                LogRepository.info(
                    "联网搜索完成 [$groupName] provider=${response.provider}, 命中 ${response.items.size} 条（\"${query.take(40)}\"）"
                )
                response.formatForPrompt()
            },
            onFailure = { err ->
                LogRepository.error(
                    "联网搜索未取回结果 [$groupName]（\"${query.take(40)}\"）: ${err.message ?: err.javaClass.simpleName}"
                )
                "<web_search_results query=\"${query.replace("\"", "'")}\" status=\"error\">当前联网检索暂时不可用（${err.message ?: "网络异常"}），请如实告知无法获取最新在线信息，勿编造事实。</web_search_results>"
            }
        )
    }

    private suspend fun performUrlFetch(groupName: String, url: String): String {
        val result = UrlFetcher.fetch(url)
        return result.fold(
            onSuccess = { page ->
                LogRepository.info("网页抓取完成 [$groupName] title=\"${page.title.take(36)}\", ${page.content.length}字")
                page.formatForPrompt()
            },
            onFailure = { err ->
                LogRepository.error("网页抓取失败 [$groupName] ($url): ${err.message ?: err.javaClass.simpleName}")
                "<web_page_content url=\"${url.replace("\"", "'")}\" status=\"error\">网页抓取失败（${err.message ?: "无法读取"}），请如实说明未能读取原文，勿猜测内容。</web_page_content>"
            }
        )
    }

    private fun buildRuntimeContext(
        config: BotConfig,
        profile: GroupProfile,
        replyChannel: ReplyChannel,
        sessionEpoch: Int,
        sessionTurns: Int,
        sessionTokens: Int
    ): WikiRuntimeContext {
        val effectiveModel = profile.effectiveModel(config.modelName)
        val stats = MemoryProfileRepository.getMemoryStats(profile.groupId)
        val tokenProgress =
            "${TokenEstimator.formatCompact(sessionTokens)}/${TokenEstimator.formatCompact(profile.sessionMaxTokens)}"
        val sessionSummary = "Session#e$sessionEpoch（$sessionTurns 轮 · $tokenProgress），L1 旁听 ${stats.ambientCount} 条，L3 长期记忆 ${stats.longTermChars} 字"
        return WikiRuntimeContext(
            appVersion = APP_VERSION_NAME,
            effectiveModel = effectiveModel,
            summaryModel = config.summaryModelName.trim(),
            groupName = profile.displayName,
            triggerKeywords = profile.effectiveTriggerKeywords(config.triggerKeywords()),
            maxReplyChars = profile.maxReplyChars,
            replyChannelMode = replyChannel.label,
            sessionMaxRounds = profile.shortTermMaxRounds,
            sessionMaxTokens = profile.sessionMaxTokens,
            sessionStatusSummary = sessionSummary,
            longTermEnabled = profile.longTermEnabled,
            longTermMemory = profile.longTermMemory
        )
    }

    private fun buildStoredUserTurnText(
        cleanPrompt: String,
        quotedContent: String?,
        isQuoteReply: Boolean,
        isBareMention: Boolean
    ): String {
        val quote = quotedContent?.trim().orEmpty()
        val prompt = cleanPrompt.trim()
        return when {
            quote.isNotEmpty() && prompt.isNotEmpty() -> "（引用「${quote.take(120)}」）$prompt"
            quote.isNotEmpty() -> "（引用「${quote.take(120)}」）"
            isQuoteReply && prompt.isNotEmpty() -> "（引用消息）$prompt"
            isQuoteReply -> "（引用了近期消息并 @ 了机器人）"
            isBareMention -> "（@ 了机器人）"
            else -> prompt
        }
    }

    private fun compactSessionInBackground(
        profile: GroupProfile,
        closingSessionId: String,
        closeAfterCompaction: Boolean,
        reason: String
    ) {
        if (!summarizingGroups.add(profile.groupId)) return

        serviceScope.launch(Dispatchers.IO) {
            try {
                val latestConfig = configRepository.load()
                if (latestConfig.apiKey.isBlank()) return@launch
                val latestProfile = MemoryProfileRepository.getProfile(profile.groupId) ?: return@launch

                val sessionMsgs = MemoryProfileRepository.getSessionMessages(closingSessionId)
                val fallbackTurns = MemoryProfileRepository.getRecentShortTermTurns(
                    groupId = latestProfile.groupId,
                    maxRounds = 12
                )
                val ambient = MemoryProfileRepository.getRecentAmbientMessages(
                    groupId = latestProfile.groupId,
                    limit = 12
                )
                if (sessionMsgs.isEmpty() && fallbackTurns.isEmpty()) return@launch

                val summaryModel = latestConfig.summaryModelName.trim()
                    .ifEmpty { latestProfile.effectiveModel(latestConfig.modelName) }
                LogRepository.info("后台压缩会话 [${latestProfile.displayName}] ($reason) model=$summaryModel")

                val compactResult = SessionCompactor.compactSession(
                    config = latestConfig,
                    profile = latestProfile,
                    sessionMessages = sessionMsgs,
                    recentTurnsFallback = fallbackTurns,
                    recentAmbient = ambient
                )

                compactResult.onSuccess { compacted ->
                    MemoryProfileRepository.applySessionCompaction(
                        groupId = latestProfile.groupId,
                        closingSessionId = closingSessionId,
                        updatedLongTermMemory = compacted.longTermMemory,
                        handoffSummary = compacted.handoffSummary,
                        closeSession = closeAfterCompaction
                    )
                    val rotateText = if (closeAfterCompaction) "，下轮将无缝开启新会话" else ""
                    LogRepository.success(
                        "会话压缩完成 [${latestProfile.displayName}]：L3=${compacted.longTermMemory.length}字，交接摘要=${compacted.handoffSummary.length}字$rotateText"
                    )
                }.onFailure { err ->
                    LogRepository.error(
                        "后台压缩会话失败 [${latestProfile.displayName}]: ${err.message ?: err.javaClass.simpleName}"
                    )
                }
            } finally {
                summarizingGroups.remove(profile.groupId)
            }
        }
    }

    private fun triggerAutoSummaryInBackground(profile: GroupProfile) {
        if (!summarizingGroups.add(profile.groupId)) return

        serviceScope.launch(Dispatchers.IO) {
            try {
                val latestConfig = configRepository.load()
                if (latestConfig.apiKey.isBlank()) return@launch
                val latestProfile = MemoryProfileRepository.getProfile(profile.groupId) ?: return@launch
                if (!latestProfile.longTermEnabled) return@launch

                val turns = MemoryProfileRepository.getRecentShortTermTurns(
                    groupId = latestProfile.groupId,
                    maxRounds = maxOf(latestProfile.shortTermMaxRounds, 10)
                )
                val ambient = MemoryProfileRepository.getRecentAmbientMessages(
                    groupId = latestProfile.groupId,
                    limit = maxOf(latestProfile.ambientMaxMessages, 15)
                )

                val summaryModel = latestConfig.summaryModelName.trim()
                    .ifEmpty { latestProfile.effectiveModel(latestConfig.modelName) }
                LogRepository.info("后台自动提炼长期记忆 [${latestProfile.displayName}] model=$summaryModel")

                val summaryResult = MemorySummarizer.summarizeGroup(
                    config = latestConfig,
                    profile = latestProfile,
                    recentTurns = turns,
                    recentAmbient = ambient
                )
                summaryResult.onSuccess { summary ->
                    MemoryProfileRepository.updateLongTermMemory(
                        groupId = latestProfile.groupId,
                        newMemory = summary,
                        resetSummaryCounter = true
                    )
                    LogRepository.success("长期记忆已自动更新 [${latestProfile.displayName}]（${summary.length} 字）")
                }.onFailure { err ->
                    LogRepository.error(
                        "后台提炼长期记忆失败 [${latestProfile.displayName}]: ${err.message ?: err.javaClass.simpleName}"
                    )
                }
            } finally {
                summarizingGroups.remove(profile.groupId)
            }
        }
    }

    private suspend fun sendViaDispatchQueue(
        groupId: String,
        groupName: String,
        replyChannel: ReplyChannel,
        replyText: String,
        customHumanDelayMs: Long? = null,
        countAsFinalReply: Boolean = true,
        logPrefix: String = "发送"
    ): Boolean {
        val delayMs = customHumanDelayMs ?: Random.nextLong(DELAY_MIN_MS, DELAY_MAX_MS)
        val job = QueuedReplyJob(
            groupId = groupId,
            groupName = groupName,
            channelLabel = replyChannel.label,
            isUiChannel = replyChannel is ReplyChannel.AccessibilityFallback,
            replyText = replyText,
            enqueuedAtMs = System.currentTimeMillis(),
            humanDelayMs = delayMs,
            onBeforeDispatch = {
                MessageDeduplicator.recordBotReply(groupId, replyText)
            },
            dispatchAction = {
                when (replyChannel) {
                    is ReplyChannel.DirectRemoteInput -> {
                        val primary = RemoteInputSender.sendReply(
                            context = applicationContext,
                            replyAction = replyChannel.action,
                            replyText = replyText
                        )
                        if (primary.isFailure && WeChatAccessibilityService.isConnected.value) {
                            LogRepository.info("[$groupName] RemoteInput 发送失败，切换无障碍兜底重试")
                            WeChatAccessibilityService.sendProactiveMessageToGroup(
                                groupName = groupName,
                                cachedIntentProvider = {
                                    GlobalReplyCoordinator.getLatestContentIntent(groupId, groupName)
                                },
                                replyText = replyText
                            )
                        } else {
                            primary
                        }
                    }

                    is ReplyChannel.AccessibilityFallback -> WeChatAccessibilityService.sendReplyViaUi(
                        groupName = groupName,
                        contentIntent = replyChannel.contentIntent,
                        fallbackIntentProvider = {
                            GlobalReplyCoordinator.getLatestContentIntent(groupId, groupName)
                        },
                        replyText = replyText
                    )
                }
            }
        )

        val outcome = GlobalReplyCoordinator.dispatchQueue.submitAndAwait(job)
        val queueNote = if (outcome.queueDepthAtEnqueue > 0) {
            val sec = String.format(Locale.US, "%.1f", outcome.waitedInQueueMs / 1000.0)
            "，排队${sec}s"
        } else {
            ""
        }

        return outcome.result.fold(
            onSuccess = {
                if (countAsFinalReply) {
                    val total = replyCounter.incrementAndGet()
                    _totalRepliesSent.value = total
                }
                LogRepository.success("${logPrefix}成功 [$groupName] (${replyChannel.label}$queueNote): ${replyText.take(100)}")
                true
            },
            onFailure = { err ->
                LogRepository.error(
                    "${logPrefix}失败 [$groupName] (${replyChannel.label}$queueNote): ${err.message ?: err.javaClass.simpleName}"
                )
                false
            }
        )
    }

    private fun sanitizeReplyLength(reply: String, profileMaxChars: Int): String {
        val trimmed = reply.trim()
        val hardCap = if (profileMaxChars > 0) {
            maxOf(profileMaxChars + 80, 120).coerceAtMost(MAX_REPLY_CHARS)
        } else {
            MAX_REPLY_CHARS
        }
        return if (trimmed.length > hardCap) {
            trimmed.substring(0, hardCap) + "…"
        } else {
            trimmed
        }
    }

    companion object {
        const val WECHAT_PACKAGE = "com.tencent.mm"
        private const val APP_VERSION_NAME = "1.3.0"
        private const val DELAY_MIN_MS = 2500L
        private const val DELAY_MAX_MS = 4501L
        private const val FAST_DELAY_MIN_MS = 1400L
        private const val FAST_DELAY_MAX_MS = 2601L
        private const val HOLDING_ACK_HUMAN_DELAY_MS = 600L
        private const val FAST_GATE_TIMEOUT_MS = 12_000L
        private const val DIRECT_ACK_LLM_TIMEOUT_MS = 4_200L
        private const val VISION_LOCATOR_TIMEOUT_MS = 30_000L
        private const val RECENT_IMAGE_AMBIENT_WINDOW_MS = 15 * 60_000L
        private const val MIN_ESCALATED_DEEP_HOLD_MS = 1_500L
        private const val MAX_REPLY_CHARS = 1800

        private val replyCounter = AtomicInteger(0)

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _totalRepliesSent = MutableStateFlow(0)
        val totalRepliesSent: StateFlow<Int> = _totalRepliesSent.asStateFlow()
    }
}
