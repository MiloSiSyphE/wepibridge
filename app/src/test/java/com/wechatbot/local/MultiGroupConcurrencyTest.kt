package com.wechatbot.local

import com.wechatbot.local.wechat.GroupTaskCoordinator
import com.wechatbot.local.wechat.QueuedReplyJob
import com.wechatbot.local.wechat.ReplyDispatchQueue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class MultiGroupConcurrencyTest {

    @Test
    fun differentGroupsRunInParallelWhileSameGroupRunsStrictlyFifo() = runBlocking(Dispatchers.Default) {
        val coordinator = GroupTaskCoordinator(
            scope = this,
            maxConcurrentLlmCalls = 4,
            maxPendingPerGroup = 6
        )

        val groupAEvents = Collections.synchronizedList(mutableListOf<String>())
        val activeGroups = AtomicInteger(0)
        val maxParallelGroups = AtomicInteger(0)

        val a1Started = CompletableDeferred<Unit>()
        val b1Started = CompletableDeferred<Unit>()
        val releaseBoth = CompletableDeferred<Unit>()
        val a2Finished = CompletableDeferred<Unit>()

        coordinator.enqueue("groupA") {
            groupAEvents.add("A1-start")
            val cur = activeGroups.incrementAndGet()
            maxParallelGroups.accumulateAndGet(cur, ::maxOf)
            a1Started.complete(Unit)
            releaseBoth.await()
            activeGroups.decrementAndGet()
            groupAEvents.add("A1-end")
        }

        coordinator.enqueue("groupA") {
            groupAEvents.add("A2-start")
            delay(20L)
            groupAEvents.add("A2-end")
            a2Finished.complete(Unit)
        }

        coordinator.enqueue("groupB") {
            val cur = activeGroups.incrementAndGet()
            maxParallelGroups.accumulateAndGet(cur, ::maxOf)
            b1Started.complete(Unit)
            releaseBoth.await()
            activeGroups.decrementAndGet()
        }

        // Wait until both groupA and groupB are executing simultaneously.
        a1Started.await()
        b1Started.await()
        assertTrue("Different groups must run concurrently", maxParallelGroups.get() >= 2)

        releaseBoth.complete(Unit)
        a2Finished.await()

        assertEquals(listOf("A1-start", "A1-end", "A2-start", "A2-end"), groupAEvents.toList())
        coordinator.close()
    }

    @Test
    fun coordinatorBoundsGlobalLlmConcurrencyAndPerGroupBacklog() = runBlocking(Dispatchers.Default) {
        val coordinator = GroupTaskCoordinator(
            scope = this,
            maxConcurrentLlmCalls = 2,
            maxPendingPerGroup = 2
        )

        val activeLlm = AtomicInteger(0)
        val maxActiveLlm = AtomicInteger(0)
        val doneList = List(4) { CompletableDeferred<Unit>() }

        for (i in 0 until 4) {
            coordinator.enqueue("g$i") {
                coordinator.withLlmPermit {
                    val cur = activeLlm.incrementAndGet()
                    maxActiveLlm.accumulateAndGet(cur, ::maxOf)
                    delay(80L)
                    activeLlm.decrementAndGet()
                }
                doneList[i].complete(Unit)
            }
        }
        doneList.awaitAll()
        assertEquals(2, maxActiveLlm.get())

        // Test per-group backlog overflow protection.
        val holdFirst = CompletableDeferred<Unit>()
        val firstStarted = CompletableDeferred<Unit>()
        val overflowCount = AtomicInteger(0)

        assertTrue(coordinator.enqueue("floodGroup") {
            firstStarted.complete(Unit)
            holdFirst.await()
        })
        firstStarted.await()
        assertTrue(coordinator.enqueue("floodGroup") { })
        assertFalse(
            coordinator.enqueue("floodGroup", onOverflow = { overflowCount.incrementAndGet() }) { }
        )
        assertEquals(1, overflowCount.get())

        holdFirst.complete(Unit)
        delay(50L)
        coordinator.close()
    }

    @Test
    fun replyDispatchQueueSerializesCrossGroupSendsAndEnforcesCooldown() = runBlocking(Dispatchers.Default) {
        val queue = ReplyDispatchQueue(
            scope = this,
            uiInterSendCooldownMinMs = 120L,
            uiInterSendCooldownMaxMs = 120L,
            directInterSendCooldownMs = 40L,
            sendTimeoutMs = 5_000L
        )

        val activeSends = AtomicInteger(0)
        val maxActiveSends = AtomicInteger(0)
        val dispatchOrder = Collections.synchronizedList(mutableListOf<String>())
        val beforeDispatchOrder = Collections.synchronizedList(mutableListOf<String>())
        val finishTimes = Collections.synchronizedList(mutableListOf<Long>())
        val startTimes = Collections.synchronizedList(mutableListOf<Long>())

        val now = System.currentTimeMillis()
        val deferreds = listOf("A", "B", "C").map { name ->
            async {
                queue.submitAndAwait(
                    QueuedReplyJob(
                        groupId = "notif:$name",
                        groupName = "群$name",
                        channelLabel = "无障碍回复",
                        isUiChannel = true,
                        replyText = "回复$name",
                        enqueuedAtMs = now,
                        humanDelayMs = 40L,
                        onBeforeDispatch = { beforeDispatchOrder.add(name) },
                        dispatchAction = {
                            val cur = activeSends.incrementAndGet()
                            maxActiveSends.accumulateAndGet(cur, ::maxOf)
                            startTimes.add(System.currentTimeMillis())
                            dispatchOrder.add(name)
                            delay(50L)
                            finishTimes.add(System.currentTimeMillis())
                            activeSends.decrementAndGet()
                            Result.success(Unit)
                        }
                    )
                )
            }
        }

        val outcomes = deferreds.awaitAll()
        assertTrue(outcomes.all { it.result.isSuccess })
        assertEquals("Never allow two sends at once", 1, maxActiveSends.get())
        assertEquals(3, dispatchOrder.size)
        assertEquals(dispatchOrder.toList(), beforeDispatchOrder.toList())

        // Verify inter-send UI cooldown was respected between consecutive sends.
        val gap1 = startTimes[1] - finishTimes[0]
        val gap2 = startTimes[2] - finishTimes[1]
        assertTrue("Expected gap1 >= 100ms, got ${gap1}ms", gap1 >= 100L)
        assertTrue("Expected gap2 >= 100ms, got ${gap2}ms", gap2 >= 100L)

        queue.close()
    }

    @Test
    fun replyDispatchQueueTimesOutStuckSendWithoutBlockingNextGroup() = runBlocking(Dispatchers.Default) {
        val queue = ReplyDispatchQueue(
            scope = this,
            uiInterSendCooldownMinMs = 20L,
            uiInterSendCooldownMaxMs = 20L,
            sendTimeoutMs = 150L
        )

        val now = System.currentTimeMillis()
        val stuckJob = async {
            queue.submitAndAwait(
                QueuedReplyJob(
                    groupId = "notif:stuck",
                    groupName = "卡住群",
                    channelLabel = "无障碍回复",
                    isUiChannel = true,
                    replyText = "卡住测试",
                    enqueuedAtMs = now,
                    humanDelayMs = 0L,
                    dispatchAction = {
                        delay(5_000L)
                        Result.success(Unit)
                    }
                )
            )
        }

        delay(30L)
        val healthyJob = async {
            queue.submitAndAwait(
                QueuedReplyJob(
                    groupId = "notif:ok",
                    groupName = "正常群",
                    channelLabel = "无障碍回复",
                    isUiChannel = true,
                    replyText = "正常发送",
                    enqueuedAtMs = System.currentTimeMillis(),
                    humanDelayMs = 0L,
                    dispatchAction = { Result.success(Unit) }
                )
            )
        }

        val stuckOutcome = stuckJob.await()
        val healthyOutcome = healthyJob.await()

        assertTrue(stuckOutcome.result.isFailure)
        assertTrue(stuckOutcome.result.exceptionOrNull()?.message?.contains("超时") == true)
        assertTrue("Next group must succeed even after prior timeout", healthyOutcome.result.isSuccess)

        queue.close()
    }
}
