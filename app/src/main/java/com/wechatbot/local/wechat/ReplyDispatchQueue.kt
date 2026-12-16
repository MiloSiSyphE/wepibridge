package com.wechatbot.local.wechat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

data class QueuedReplyJob(
    val groupId: String,
    val groupName: String,
    val channelLabel: String,
    val isUiChannel: Boolean,
    val replyText: String,
    val enqueuedAtMs: Long,
    val humanDelayMs: Long,
    val onBeforeDispatch: () -> Unit = {},
    val dispatchAction: suspend () -> Result<Unit>
)

data class ReplyDispatchOutcome(
    val result: Result<Unit>,
    val waitedInQueueMs: Long,
    val queueDepthAtEnqueue: Int
)

/**
 * Single-consumer FIFO outbound reply queue.
 *
 * Guarantees that across all WeChat groups:
 * 1. At most ONE reply is actively dispatched at a time (eliminates WeChat UI / clipboard / Gboard collisions).
 * 2. Humanized delay overlaps with queue wait time instead of stacking redundantly.
 * 3. Mandatory inter-send cooldown runs after a UI Accessibility send finishes so WeChat's activity
 *    back-stack and launcher transition fully settle before the next group's PendingIntent launches.
 * 4. A stuck send is bounded by a hard timeout and never deadlocks subsequent groups.
 */
class ReplyDispatchQueue(
    scope: CoroutineScope,
    private val uiInterSendCooldownMinMs: Long = DEFAULT_UI_COOLDOWN_MIN_MS,
    private val uiInterSendCooldownMaxMs: Long = DEFAULT_UI_COOLDOWN_MAX_MS,
    private val directInterSendCooldownMs: Long = DEFAULT_DIRECT_COOLDOWN_MS,
    private val sendTimeoutMs: Long = DEFAULT_SEND_TIMEOUT_MS,
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val onLogInfo: (String) -> Unit = {}
) {
    private data class Envelope(
        val job: QueuedReplyJob,
        val queueDepthAtEnqueue: Int,
        val deferred: CompletableDeferred<ReplyDispatchOutcome>
    )

    private val channel = Channel<Envelope>(capacity = Channel.UNLIMITED)
    private val queuedCounter = AtomicInteger(0)

    private val _pendingCount = MutableStateFlow(0)
    val pendingCount: StateFlow<Int> = _pendingCount.asStateFlow()

    @Volatile
    private var lastSendFinishedAtMs: Long = 0L

    @Volatile
    private var lastSendWasUiChannel: Boolean = false

    private val workerJob = scope.launch {
        for (envelope in channel) {
            try {
                val outcome = processEnvelope(envelope)
                envelope.deferred.complete(outcome)
            } catch (e: CancellationException) {
                envelope.deferred.cancel(e)
                throw e
            } catch (e: Throwable) {
                envelope.deferred.complete(
                    ReplyDispatchOutcome(
                        result = Result.failure(e),
                        waitedInQueueMs = (nowProvider() - envelope.job.enqueuedAtMs).coerceAtLeast(0L),
                        queueDepthAtEnqueue = envelope.queueDepthAtEnqueue
                    )
                )
            } finally {
                val remaining = queuedCounter.decrementAndGet().coerceAtLeast(0)
                _pendingCount.value = remaining
            }
        }
    }

    suspend fun submitAndAwait(job: QueuedReplyJob): ReplyDispatchOutcome {
        val depthBefore = queuedCounter.getAndIncrement()
        _pendingCount.value = depthBefore + 1
        if (depthBefore > 0) {
            onLogInfo("回复进入全局发送队列 [${job.groupName}]（前方排队 $depthBefore 条，串行调度防界面冲突）")
        }

        val deferred = CompletableDeferred<ReplyDispatchOutcome>()
        val sendResult = channel.trySend(
            Envelope(
                job = job,
                queueDepthAtEnqueue = depthBefore,
                deferred = deferred
            )
        )
        if (!sendResult.isSuccess) {
            val remaining = queuedCounter.decrementAndGet().coerceAtLeast(0)
            _pendingCount.value = remaining
            return ReplyDispatchOutcome(
                result = Result.failure(IllegalStateException("发送队列已关闭")),
                waitedInQueueMs = 0L,
                queueDepthAtEnqueue = depthBefore
            )
        }
        return deferred.await()
    }

    fun close() {
        channel.close()
        workerJob.cancel()
    }

    private suspend fun processEnvelope(envelope: Envelope): ReplyDispatchOutcome {
        val job = envelope.job
        val now = nowProvider()

        // 1. Overlap humanized delay with time already spent waiting in queue.
        val elapsedSinceEnqueue = (now - job.enqueuedAtMs).coerceAtLeast(0L)
        val remainingHumanDelay = (job.humanDelayMs - elapsedSinceEnqueue).coerceAtLeast(0L)

        // 2. Enforce cooldown after previous reply finished so WeChat finishes exiting to Home cleanly.
        val requiredCooldown = when {
            lastSendFinishedAtMs <= 0L -> 0L
            lastSendWasUiChannel || job.isUiChannel -> randomCooldownMs()
            else -> directInterSendCooldownMs
        }
        val elapsedSinceLastSend = if (lastSendFinishedAtMs > 0L) {
            (now - lastSendFinishedAtMs).coerceAtLeast(0L)
        } else {
            Long.MAX_VALUE
        }
        val remainingCooldown = (requiredCooldown - elapsedSinceLastSend).coerceAtLeast(0L)

        val waitMs = maxOf(remainingHumanDelay, remainingCooldown)
        if (waitMs > 0L) {
            val sec = String.format(java.util.Locale.US, "%.1f", waitMs / 1000.0)
            val reason = if (remainingCooldown > remainingHumanDelay) {
                "多群切换冷却"
            } else {
                "拟人化防风控延迟"
            }
            onLogInfo("${reason} ${sec}s 后发送 [${job.groupName}] (${job.channelLabel})")
            delayFn(waitMs)
        }

        // Record bot echo right before actual dispatch so echo TTL starts at real send time.
        job.onBeforeDispatch()

        val waitedTotalMs = (nowProvider() - job.enqueuedAtMs).coerceAtLeast(0L)
        val dispatchResult = try {
            withTimeoutOrNull(sendTimeoutMs) {
                job.dispatchAction()
            } ?: Result.failure(
                IllegalStateException("发送超时（超过 ${sendTimeoutMs / 1000}s），已释放队列避免阻塞其他群")
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }

        lastSendFinishedAtMs = nowProvider()
        lastSendWasUiChannel = job.isUiChannel

        return ReplyDispatchOutcome(
            result = dispatchResult,
            waitedInQueueMs = waitedTotalMs,
            queueDepthAtEnqueue = envelope.queueDepthAtEnqueue
        )
    }

    private fun randomCooldownMs(): Long {
        if (uiInterSendCooldownMaxMs <= uiInterSendCooldownMinMs) {
            return uiInterSendCooldownMinMs.coerceAtLeast(0L)
        }
        return Random.nextLong(uiInterSendCooldownMinMs, uiInterSendCooldownMaxMs + 1L)
    }

    companion object {
        const val DEFAULT_UI_COOLDOWN_MIN_MS = 1800L
        const val DEFAULT_UI_COOLDOWN_MAX_MS = 2600L
        const val DEFAULT_DIRECT_COOLDOWN_MS = 800L
        const val DEFAULT_SEND_TIMEOUT_MS = 45_000L
    }
}
