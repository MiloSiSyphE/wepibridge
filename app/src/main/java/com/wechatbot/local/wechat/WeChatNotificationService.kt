package com.wechatbot.local.wechat

import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentName
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import com.wechatbot.local.config.BotConfig
import com.wechatbot.local.config.ConfigRepository
import com.wechatbot.local.llm.LlmApiClient
import com.wechatbot.local.log.LogRepository
import com.wechatbot.local.memory.ChatMessage
import com.wechatbot.local.memory.MemoryProfileRepository
import com.wechatbot.local.memory.MemorySummarizer
import com.wechatbot.local.memory.PromptAssembler
import com.wechatbot.local.memory.SessionCompactor
import com.wechatbot.local.memory.TokenEstimator
import com.wechatbot.local.profile.GroupProfile
import com.wechatbot.local.search.WebSearchClient
import com.wechatbot.local.service.KeepAliveForegroundService
import com.wechatbot.local.wiki.WikiDisclosureRouter
import com.wechatbot.local.wiki.WikiRepository
import com.wechatbot.local.wiki.WikiRuntimeContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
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
    private val latestGroupContentIntents = ConcurrentHashMap<String, PendingIntent>()
    private val summarizingGroups = ConcurrentHashMap.newKeySet<String>()

    private lateinit var configRepository: ConfigRepository
    private lateinit var groupCoordinator: GroupTaskCoordinator
    private lateinit var replyDispatchQueue: ReplyDispatchQueue

    override fun onCreate() {
        super.onCreate()
        WikiRepository.init(applicationContext)
        MemoryProfileRepository.init(applicationContext)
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

        replyDispatchQueue = ReplyDispatchQueue(
            scope = serviceScope,
            onLogInfo = { msg -> LogRepository.info(msg) }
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
        if (::replyDispatchQueue.isInitialized) {
            replyDispatchQueue.close()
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

        // Extract immutable snapshot quickly on Binder thread (<1ms), then offload SQLite & dispatch to IO/async stages.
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
            latestGroupContentIntents[profile.groupId] = snapshot.contentIntent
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
        val triggerResult = WeChatMessageParser.analyzeTrigger(extracted, effectiveTriggers)

        when (triggerResult) {
            is WeChatMessageParser.TriggerResult.NotTriggered -> {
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

        val contentIntent = snapshot.contentIntent ?: latestGroupContentIntents[groupId]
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
            "\n" + latest.longTermMemory.trim().take(320)
        }
        val replyText = buildString {
            append("【").append(latest.displayName).append("】记忆与会话概况\n")
            append("当前会话：").append(sessionText).append('\n')
            append("旁听缓存(L1)：").append(stats.ambientCount).append(" 条\n")
            append("长期记忆(L3)：").append(longTermPreview)
        }

        sendViaDispatchQueue(profile.groupId, profile.displayName, replyChannel, replyText)
    }

    private suspend fun handlePrompt(
        initialProfile: GroupProfile,
        sender: String,
        cleanPrompt: String,
        quotedContent: String?,
        isQuoteReply: Boolean,
        isBareMention: Boolean,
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
        val fingerprint = PromptAssembler.computeProfileFingerprint(config, profile, dateIso = todayIso)
        val sessionMaxRounds = profile.shortTermMaxRounds
        val sessionMaxTokens = profile.sessionMaxTokens

        val acquired = MemoryProfileRepository.acquireOrRotateSession(
            groupId = profile.groupId,
            modelName = effectiveModel,
            profileFingerprint = fingerprint,
            maxTokens = sessionMaxTokens,
            maxRounds = sessionMaxRounds,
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
                    dateIso = todayIso
                )
            }
        )

        val session = acquired.session
        if (acquired.rotatedFromPrevious) {
            val handoffNote = if (session.handoffSummary.isNotBlank()) "，已承接交接摘要" else ""
            LogRepository.info(
                "会话纪元轮换 [${profile.displayName}] -> Session#e${session.epoch}（${acquired.rotationReason}$handoffNote）"
            )
            if (acquired.previousSessionId != null && profile.longTermEnabled) {
                compactSessionInBackground(
                    profile = profile,
                    closingSessionId = acquired.previousSessionId,
                    closeAfterCompaction = false,
                    reason = acquired.rotationReason ?: "旧会话轮换归档"
                )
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
            quotedContent = quotedContent,
            longTermEnabled = profile.longTermEnabled,
            longTermMemory = profile.longTermMemory,
            alreadyDisclosed = session.disclosedDocs
        )
        val preDisclosedDocs = preDocIds.mapNotNull { WikiRepository.renderDoc(it, runtime) }

        // Optional Zero-RTT Web Search when user explicitly says "搜一下 / 联网查 / websearch ...".
        val explicitSearchQuery = if (config.webSearchEnabled) {
            WikiDisclosureRouter.detectExplicitWebSearchQuery(cleanPrompt, quotedContent)
        } else {
            null
        }
        val preSearchBlock = if (explicitSearchQuery != null) {
            performWebSearch(profile.displayName, explicitSearchQuery, config.searchApiKey)
        } else {
            null
        }

        val assembled = PromptAssembler.assembleSessionTurn(
            session = session,
            sessionHistory = acquired.historyMessages,
            ambientDelta = ambientDelta,
            preDisclosedDocs = preDisclosedDocs,
            currentSender = sender,
            currentPrompt = cleanPrompt,
            quotedContent = quotedContent,
            isQuoteReply = isQuoteReply,
            isBareMention = isBareMention,
            preSearchBlock = preSearchBlock
        )

        val discloseLabel = buildList {
            if (preDocIds.isNotEmpty()) add("Wiki:${preDocIds.joinToString(",")}")
            if (explicitSearchQuery != null) add("预搜索")
        }.takeIf { it.isNotEmpty() }?.joinToString("+") ?: "仅L0"
        val budgetLabel =
            "${TokenEstimator.formatCompact(session.estimatedTokens)}/${TokenEstimator.formatCompact(sessionMaxTokens)}"
        LogRepository.info(
            "请求大模型 [${profile.displayName}] Session#e${session.epoch}(第${session.turnCount + 1}轮 · $budgetLabel) model=$effectiveModel（旁听增量:${ambientDelta.size}条 / 披露:$discloseLabel）"
        )

        val effectiveConfig = config.copy(
            modelName = effectiveModel,
            systemPrompt = assembled.systemPrompt
        )

        // Stage 1 LLM concurrency gate: different groups execute LLM calls in parallel up to 4 at once,
        // and ALWAYS release the LLM permit BEFORE waiting in the global ReplyDispatchQueue!
        val llmExchange = groupCoordinator.withLlmPermit {
            executeLlmExchangeWithOptionalSecondHop(
                profile = profile,
                effectiveConfig = effectiveConfig,
                assembled = assembled,
                preDocIds = preDocIds,
                runtime = runtime,
                allowWebSearchHop = config.webSearchEnabled && explicitSearchQuery == null,
                searchApiKey = config.searchApiKey
            )
        } ?: return

        val cleanedReply = WikiDisclosureRouter.stripAllProtocolDirectives(llmExchange.finalRawReply)
            .ifBlank { "不好意思，刚才查资料走神了，能再说一下问题吗？" }
        val replyText = sanitizeReplyLength(cleanedReply, profile.maxReplyChars)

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
            cleanPrompt = cleanPrompt,
            quotedContent = quotedContent,
            isQuoteReply = isQuoteReply,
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

        // Stage 2: Serialized global FIFO send queue (prevents multi-group UI / clipboard fights).
        val sentOk = sendViaDispatchQueue(profile.groupId, profile.displayName, replyChannel, replyText)

        if (sentOk && updatedProfile != null) {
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
    }

    private data class LlmExchangeResult(
        val finalRawReply: String,
        val finalUsage: com.wechatbot.local.llm.LlmUsage,
        val disclosedThisTurn: Set<String>,
        val verbatimMessages: List<ChatMessage>
    )

    private suspend fun executeLlmExchangeWithOptionalSecondHop(
        profile: GroupProfile,
        effectiveConfig: BotConfig,
        assembled: com.wechatbot.local.memory.AssembledSessionTurn,
        preDocIds: List<String>,
        runtime: WikiRuntimeContext,
        allowWebSearchHop: Boolean,
        searchApiKey: String
    ): LlmExchangeResult? {
        val hop1Result = LlmApiClient.chatCompletionWithUsage(
            config = effectiveConfig,
            history = assembled.historyMessages,
            userPrompt = assembled.currentUserMessage,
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
        val verbatimMessages = ArrayList<ChatMessage>(4)
        var finalRawReply = hop1Reply.content
        var finalUsage = hop1Reply.usage

        val fetchRequestedIds = WikiDisclosureRouter.parseFetchWikiDirective(hop1Reply.content)
        val webSearchQuery = if (fetchRequestedIds.isEmpty() && allowWebSearchHop) {
            WikiDisclosureRouter.parseWebSearchDirective(hop1Reply.content)
        } else {
            null
        }

        if (fetchRequestedIds.isNotEmpty()) {
            val fetchedDocs = fetchRequestedIds.mapNotNull { WikiRepository.renderDoc(it, runtime) }
            if (fetchedDocs.isNotEmpty()) {
                val hop1Usage = hop1Reply.usage.formatLogSummary().ifEmpty { "无用量字段" }
                LogRepository.info(
                    "模型按需展开 Wiki [${profile.displayName}] -> [${fetchRequestedIds.joinToString(",")}]（Hop1: $hop1Usage）"
                )
                val hop2UserMsg = PromptAssembler.buildFetchWikiFollowUpMessage(fetchedDocs)
                val hop2History = assembled.historyMessages +
                    ChatMessage(role = "user", content = assembled.currentUserMessage) +
                    ChatMessage(role = "assistant", content = hop1Reply.content)

                val hop2Result = LlmApiClient.chatCompletionWithUsage(
                    config = effectiveConfig,
                    history = hop2History,
                    userPrompt = hop2UserMsg,
                    onRetry = { attempt, maxAttempts, reason ->
                        LogRepository.info(
                            "二跳补查波动 [${profile.displayName}]（$reason），正在第 $attempt/$maxAttempts 次重试..."
                        )
                    }
                )

                val hop2Reply = hop2Result.getOrElse { err ->
                    LogRepository.error("二跳补查失败 [${profile.displayName}]: ${err.message ?: err.javaClass.simpleName}")
                    return null
                }

                disclosedThisTurn.addAll(fetchedDocs.map { it.id })
                finalRawReply = hop2Reply.content
                finalUsage = hop2Reply.usage

                verbatimMessages.add(ChatMessage(role = "user", content = assembled.currentUserMessage))
                verbatimMessages.add(ChatMessage(role = "assistant", content = hop1Reply.content))
                verbatimMessages.add(ChatMessage(role = "user", content = hop2UserMsg))
                verbatimMessages.add(ChatMessage(role = "assistant", content = hop2Reply.content))
            }
        } else if (webSearchQuery != null) {
            val hop1Usage = hop1Reply.usage.formatLogSummary().ifEmpty { "无用量字段" }
            LogRepository.info(
                "模型触发实时联网搜索 [${profile.displayName}] -> \"$webSearchQuery\"（Hop1: $hop1Usage）"
            )
            val searchBlock = performWebSearch(profile.displayName, webSearchQuery, searchApiKey)
            val hop2UserMsg = PromptAssembler.buildWebSearchFollowUpMessage(searchBlock)
            val hop2History = assembled.historyMessages +
                ChatMessage(role = "user", content = assembled.currentUserMessage) +
                ChatMessage(role = "assistant", content = hop1Reply.content)

            val hop2Result = LlmApiClient.chatCompletionWithUsage(
                config = effectiveConfig,
                history = hop2History,
                userPrompt = hop2UserMsg,
                onRetry = { attempt, maxAttempts, reason ->
                    LogRepository.info(
                        "联网搜索综合阶段波动 [${profile.displayName}]（$reason），正在第 $attempt/$maxAttempts 次重试..."
                    )
                }
            )

            val hop2Reply = hop2Result.getOrElse { err ->
                LogRepository.error("联网搜索综合生成失败 [${profile.displayName}]: ${err.message ?: err.javaClass.simpleName}")
                return null
            }

            finalRawReply = hop2Reply.content
            finalUsage = hop2Reply.usage

            verbatimMessages.add(ChatMessage(role = "user", content = assembled.currentUserMessage))
            verbatimMessages.add(ChatMessage(role = "assistant", content = hop1Reply.content))
            verbatimMessages.add(ChatMessage(role = "user", content = hop2UserMsg))
            verbatimMessages.add(ChatMessage(role = "assistant", content = hop2Reply.content))
        }

        return LlmExchangeResult(
            finalRawReply = finalRawReply,
            finalUsage = finalUsage,
            disclosedThisTurn = disclosedThisTurn,
            verbatimMessages = verbatimMessages
        )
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
        replyText: String
    ): Boolean {
        val delayMs = Random.nextLong(DELAY_MIN_MS, DELAY_MAX_MS)
        val job = QueuedReplyJob(
            groupId = groupId,
            groupName = groupName,
            channelLabel = replyChannel.label,
            isUiChannel = replyChannel is ReplyChannel.AccessibilityFallback,
            replyText = replyText,
            enqueuedAtMs = System.currentTimeMillis(),
            humanDelayMs = delayMs,
            onBeforeDispatch = {
                // Record bot echo right when actually leaving the queue so echo TTL aligns with send time.
                MessageDeduplicator.recordBotReply(groupId, replyText)
            },
            dispatchAction = {
                when (replyChannel) {
                    is ReplyChannel.DirectRemoteInput -> RemoteInputSender.sendReply(
                        context = applicationContext,
                        replyAction = replyChannel.action,
                        replyText = replyText
                    )

                    is ReplyChannel.AccessibilityFallback -> WeChatAccessibilityService.sendReplyViaUi(
                        groupName = groupName,
                        contentIntent = replyChannel.contentIntent,
                        fallbackIntentProvider = { latestGroupContentIntents[groupId] },
                        replyText = replyText
                    )
                }
            }
        )

        val outcome = replyDispatchQueue.submitAndAwait(job)
        val queueNote = if (outcome.queueDepthAtEnqueue > 0) {
            val sec = String.format(Locale.US, "%.1f", outcome.waitedInQueueMs / 1000.0)
            "，排队${sec}s"
        } else {
            ""
        }

        return outcome.result.fold(
            onSuccess = {
                val total = replyCounter.incrementAndGet()
                _totalRepliesSent.value = total
                LogRepository.success("发送成功 [$groupName] (${replyChannel.label}$queueNote): ${replyText.take(100)}")
                true
            },
            onFailure = { err ->
                LogRepository.error(
                    "发送失败 [$groupName] (${replyChannel.label}$queueNote): ${err.message ?: err.javaClass.simpleName}"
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
        private const val APP_VERSION_NAME = "1.1.0"
        private const val DELAY_MIN_MS = 2500L
        private const val DELAY_MAX_MS = 4501L
        private const val MAX_REPLY_CHARS = 1800

        private val replyCounter = AtomicInteger(0)

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _totalRepliesSent = MutableStateFlow(0)
        val totalRepliesSent: StateFlow<Int> = _totalRepliesSent.asStateFlow()
    }
}
