package com.wechatbot.local.tools

import android.content.Context
import android.os.PowerManager
import com.wechatbot.local.config.BotConfig
import com.wechatbot.local.config.ConfigRepository
import com.wechatbot.local.llm.LlmApiClient
import com.wechatbot.local.log.LogRepository
import com.wechatbot.local.memory.ChatMessage
import com.wechatbot.local.memory.MemoryProfileRepository
import com.wechatbot.local.memory.PromptAssembler
import com.wechatbot.local.search.WebSearchClient
import com.wechatbot.local.wechat.GlobalReplyCoordinator
import com.wechatbot.local.wechat.MessageDeduplicator
import com.wechatbot.local.wechat.QueuedReplyJob
import com.wechatbot.local.wechat.WeChatAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

object ScheduledJobRunner {

    private val runningJobIds = ConcurrentHashMap.newKeySet<Long>()

    suspend fun runDueJobs(context: Context) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        TodoAndToolsRepository.init(appContext)
        MemoryProfileRepository.init(appContext)

        val dueJobs = TodoAndToolsRepository.getDueJobs()
        if (dueJobs.isEmpty()) return@withContext

        val wakeLock = acquireWakeLockSafely(appContext, timeoutMs = 240_000L)
        try {
            for (job in dueJobs) {
                executeSingleJob(appContext, job, updateSchedule = true)
            }
            ScheduledJobScheduler.scheduleNextAlarm(appContext)
        } finally {
            releaseWakeLockSafely(wakeLock)
        }
    }

    suspend fun runJobNow(context: Context, jobId: Long): Result<String> = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        TodoAndToolsRepository.init(appContext)
        MemoryProfileRepository.init(appContext)
        val job = TodoAndToolsRepository.getJob(jobId)
            ?: return@withContext Result.failure(IllegalArgumentException("未找到该定时任务"))
        executeSingleJob(appContext, job, updateSchedule = false)
    }

    private suspend fun executeSingleJob(
        context: Context,
        job: ScheduledJob,
        updateSchedule: Boolean
    ): Result<String> {
        if (!runningJobIds.add(job.id)) {
            return Result.failure(IllegalStateException("该任务正在执行中"))
        }

        try {
            LogRepository.info("开始执行定时任务 [${job.name}] -> 目标群 [${job.groupName}] (${job.actionType})")
            val config = ConfigRepository(context).load()

            val generatedText = when (job.actionType.uppercase(Locale.US)) {
                ScheduledJob.ACTION_DIRECT_TEXT ->
                    "【定时提醒｜${job.name}】\n${job.payload}"

                ScheduledJob.ACTION_TODO_DIGEST ->
                    TodoAndToolsRepository.formatTodoDigest(job.groupId, job.groupName)

                else -> {
                    val llmResult = runScheduledLlmTask(config, job)
                    llmResult.getOrElse { err ->
                        val msg = "定时任务生成失败：${err.message ?: err.javaClass.simpleName}"
                        LogRepository.error("[${job.name}] $msg")
                        if (updateSchedule) {
                            val retryAt = TodoAndToolsRepository.markJobFailedWithRetry(job.id, msg)
                            if (retryAt != null) {
                                val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
                                LogRepository.info(
                                    "[${job.name}] 已自动安排延迟补跑（${fmt.format(Date(retryAt))}）"
                                )
                            }
                            ScheduledJobScheduler.scheduleNextAlarm(context)
                        }
                        return Result.failure(err)
                    }
                }
            }

            val finalMessage = PlainTextFormatter.cleanForWeChat(generatedText).take(1750)
            val statusNotes = ArrayList<String>(2)
            var deliveredAny = false
            var lastDeliveryError: String? = null

            // 1. Proactively send to target WeChat group via shared single-screen ReplyDispatchQueue.
            if (job.groupName.isNotBlank()) {
                val replyJob = QueuedReplyJob(
                    groupId = job.groupId.ifBlank { "name:${job.groupName}" },
                    groupName = job.groupName,
                    channelLabel = "定时主动推群",
                    isUiChannel = true,
                    replyText = finalMessage,
                    enqueuedAtMs = System.currentTimeMillis(),
                    humanDelayMs = 1200L,
                    onBeforeDispatch = {
                        MessageDeduplicator.recordBotReply(
                            job.groupId.ifBlank { "name:${job.groupName}" },
                            finalMessage
                        )
                    },
                    dispatchAction = {
                        WeChatAccessibilityService.sendProactiveMessageToGroup(
                            groupName = job.groupName,
                            cachedIntentProvider = {
                                GlobalReplyCoordinator.getLatestContentIntent(job.groupId, job.groupName)
                            },
                            replyText = finalMessage
                        )
                    }
                )
                val outcome = GlobalReplyCoordinator.dispatchQueue.submitAndAwait(replyJob)
                outcome.result.onSuccess {
                    deliveredAny = true
                    statusNotes.add("群推送成功")
                    LogRepository.success("定时任务 [${job.name}] 已发送到群 [${job.groupName}]")
                }.onFailure { err ->
                    val reason = err.message ?: err.javaClass.simpleName
                    lastDeliveryError = "群推送失败($reason)"
                    statusNotes.add("群推送失败($reason)")
                    LogRepository.error("定时任务 [${job.name}] 发送到群 [${job.groupName}] 失败: $reason")
                }
            }

            // 2. Optional email copy if configured on the job.
            if (job.alsoSendEmailTo.isNotBlank()) {
                val emailRes = EmailSender.sendEmail(
                    config = config.emailConfig,
                    to = job.alsoSendEmailTo,
                    subject = "[WePiBridge] ${job.name} (${PromptAssembler.currentDateIso()})",
                    bodyText = finalMessage
                )
                emailRes.onSuccess {
                    deliveredAny = true
                    statusNotes.add("邮件已发")
                    LogRepository.success("定时任务 [${job.name}] $it")
                }.onFailure { err ->
                    val reason = err.message ?: err.javaClass.simpleName
                    if (lastDeliveryError == null) lastDeliveryError = "邮件失败($reason)"
                    statusNotes.add("邮件失败($reason)")
                    LogRepository.error("定时任务 [${job.name}] 邮件发送失败: $reason")
                }
            }

            val summary = statusNotes.joinToString(" / ").ifEmpty { "已完成" }
            if (updateSchedule) {
                if (!deliveredAny && lastDeliveryError != null) {
                    val retryAt = TodoAndToolsRepository.markJobFailedWithRetry(job.id, summary)
                    if (retryAt != null) {
                        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
                        LogRepository.info("[${job.name}] 投递失败，已安排延迟补跑（${fmt.format(Date(retryAt))}）")
                    }
                    ScheduledJobScheduler.scheduleNextAlarm(context)
                } else {
                    TodoAndToolsRepository.markJobExecuted(job.id, summary)
                }
            }
            return if (!deliveredAny && lastDeliveryError != null) {
                Result.failure(IllegalStateException(summary))
            } else {
                Result.success(summary)
            }
        } finally {
            runningJobIds.remove(job.id)
        }
    }

    private suspend fun runScheduledLlmTask(
        config: BotConfig,
        job: ScheduledJob
    ): Result<String> {
        if (config.apiKey.isBlank()) {
            return Result.failure(IllegalStateException("未配置大模型 API Key"))
        }

        val profile = MemoryProfileRepository.getProfile(job.groupId)
        val effectiveModel = profile?.effectiveModel(config.modelName) ?: config.modelName
        val nowStr = SimpleDateFormat("yyyy-MM-dd HH:mm (EEE)", Locale.CHINA).format(Date())
        val basePersona = profile?.effectiveSystemPrompt(config.systemPrompt) ?: config.systemPrompt

        val systemPrompt = buildString {
            append(basePersona)
            append("\n\n当前为定时主动推送任务（当前时间：").append(nowStr)
                .append("，目标群：").append(job.groupName).append("）。\n")
            if (config.webSearchEnabled) {
                append("若任务需要最新新闻、天气或在线数据，请仅回复一行：[WEB_SEARCH:精准搜索关键词]。\n")
            }
            if (config.urlFetchEnabled) {
                append("若任务提供了链接需要读全文，请仅回复一行：[FETCH_URL:https://...]。\n")
            }
            append("最终输出严格使用适合微信群阅读的纯文本格式，严禁 Markdown 符号，先结论后分点，总字数简洁克制。")
        }

        val effectiveConfig = config.copy(
            modelName = effectiveModel,
            systemPrompt = systemPrompt
        )

        val hop1 = LlmApiClient.chatCompletion(
            config = effectiveConfig,
            history = emptyList(),
            userPrompt = job.payload,
            freshConnection = true,
            onRetry = { attempt, maxAttempts, reason ->
                LogRepository.info("定时任务 [${job.name}] 请求大模型波动（$reason），正在第 $attempt/$maxAttempts 次重连重试...")
            }
        ).getOrElse { return Result.failure(it) }

        val directive = ToolProtocolParser.parseDirective(hop1)
        val finalRaw = when (directive) {
            is ToolDirective.WebSearch -> if (config.webSearchEnabled) {
                LogRepository.info("定时任务 [${job.name}] 触发联网搜索: \"${directive.query}\"")
                val searchBlock = WebSearchClient.search(directive.query, config.searchApiKey)
                    .fold(
                        onSuccess = { it.formatForPrompt() },
                        onFailure = { "<web_search_results status=\"error\">${it.message}</web_search_results>" }
                    )
                val hop2Prompt = PromptAssembler.buildWebSearchFollowUpMessage(searchBlock)
                val history = listOf(
                    ChatMessage("user", job.payload),
                    ChatMessage("assistant", hop1)
                )
                LlmApiClient.chatCompletion(
                    config = effectiveConfig,
                    history = history,
                    userPrompt = hop2Prompt,
                    freshConnection = true,
                    onRetry = { attempt, maxAttempts, reason ->
                        LogRepository.info("定时任务 [${job.name}] 综合结果波动（$reason），正在第 $attempt/$maxAttempts 次重连重试...")
                    }
                ).getOrElse { return Result.failure(it) }
            } else {
                hop1
            }

            is ToolDirective.FetchUrl -> if (config.urlFetchEnabled) {
                LogRepository.info("定时任务 [${job.name}] 触发网页抓取: ${directive.url}")
                val pageBlock = UrlFetcher.fetch(directive.url)
                    .fold(
                        onSuccess = { it.formatForPrompt() },
                        onFailure = { "<web_page_content status=\"error\">${it.message}</web_page_content>" }
                    )
                val hop2Prompt = "$pageBlock\n\n请基于以上网页内容完成定时推送任务，使用微信纯文本格式，不要再输出指令标签。"
                val history = listOf(
                    ChatMessage("user", job.payload),
                    ChatMessage("assistant", hop1)
                )
                LlmApiClient.chatCompletion(
                    config = effectiveConfig,
                    history = history,
                    userPrompt = hop2Prompt,
                    freshConnection = true,
                    onRetry = { attempt, maxAttempts, reason ->
                        LogRepository.info("定时任务 [${job.name}] 网页汇总波动（$reason），正在第 $attempt/$maxAttempts 次重连重试...")
                    }
                ).getOrElse { return Result.failure(it) }
            } else {
                hop1
            }

            else -> hop1
        }

        val cleaned = ToolProtocolParser.stripAllDirectives(finalRaw)
        return Result.success(cleaned.ifBlank { "定时任务执行完成，但未生成有效文本。" })
    }

    private fun acquireWakeLockSafely(context: Context, timeoutMs: Long): PowerManager.WakeLock? {
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return null
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WePiBridge:ScheduledJobRunner").apply {
                setReferenceCounted(false)
                acquire(timeoutMs)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun releaseWakeLockSafely(wakeLock: PowerManager.WakeLock?) {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock.release()
            }
        } catch (_: Exception) {
        }
    }
}
