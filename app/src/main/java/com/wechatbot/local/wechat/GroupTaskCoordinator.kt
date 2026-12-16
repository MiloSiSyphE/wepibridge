package com.wechatbot.local.wechat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Coordinates multi-group asynchronous execution:
 * - Same group: strictly FIFO sequential via a dedicated per-group Channel worker
 *   (preserves Append-Only Session KV Cache ordering and prevents same-group reply races).
 * - Different groups: run concurrently in parallel (bounded by a global LLM concurrency Semaphore
 *   so simultaneous triggers across many groups don't burst 429 rate limits).
 * - Per-group backlog cap: prevents flood/spam in one group from accumulating unbounded pending jobs.
 */
class GroupTaskCoordinator(
    private val scope: CoroutineScope,
    maxConcurrentLlmCalls: Int = DEFAULT_MAX_CONCURRENT_LLM,
    private val maxPendingPerGroup: Int = DEFAULT_MAX_PENDING_PER_GROUP,
    private val onTaskError: (groupId: String, Throwable) -> Unit = { _, _ -> }
) {
    private class GroupActor(
        val channel: Channel<suspend () -> Unit>,
        val pendingCount: AtomicInteger
    )

    private val actors = ConcurrentHashMap<String, GroupActor>()
    private val llmSemaphore = Semaphore(maxConcurrentLlmCalls.coerceAtLeast(1))

    fun enqueue(
        groupId: String,
        onOverflow: () -> Unit = {},
        task: suspend () -> Unit
    ): Boolean {
        val actor = actors.computeIfAbsent(groupId) { createActor(groupId) }
        val newCount = actor.pendingCount.incrementAndGet()
        if (newCount > maxPendingPerGroup) {
            actor.pendingCount.decrementAndGet()
            onOverflow()
            return false
        }

        val offered = actor.channel.trySend(task)
        if (!offered.isSuccess) {
            actor.pendingCount.decrementAndGet()
            return false
        }
        return true
    }

    suspend fun <T> withLlmPermit(block: suspend () -> T): T {
        return llmSemaphore.withPermit {
            block()
        }
    }

    fun pendingCountForGroup(groupId: String): Int {
        return actors[groupId]?.pendingCount?.get()?.coerceAtLeast(0) ?: 0
    }

    fun close() {
        for (actor in actors.values) {
            actor.channel.close()
        }
        actors.clear()
    }

    private fun createActor(groupId: String): GroupActor {
        val ch = Channel<suspend () -> Unit>(capacity = Channel.UNLIMITED)
        val counter = AtomicInteger(0)
        scope.launch {
            for (task in ch) {
                try {
                    task()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    onTaskError(groupId, e)
                } finally {
                    counter.decrementAndGet()
                }
            }
        }
        return GroupActor(ch, counter)
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENT_LLM = 4
        const val DEFAULT_MAX_PENDING_PER_GROUP = 6
    }
}
