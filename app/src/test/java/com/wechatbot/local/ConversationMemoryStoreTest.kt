package com.wechatbot.local

import com.wechatbot.local.memory.ConversationMemoryStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ConversationMemoryStoreTest {

    @Before
    fun setUp() {
        ConversationMemoryStore.clearAll()
    }

    @Test
    fun keepsAtMostSixRoundsPerGroupUsingFifoEviction() {
        for (i in 1..7) {
            ConversationMemoryStore.appendRound("研发群", "Q$i", "A$i")
        }

        val history = ConversationMemoryStore.getHistory("研发群")
        assertEquals(ConversationMemoryStore.MAX_ROUNDS * 2, history.size)
        assertEquals("user", history.first().role)
        assertEquals("Q2", history.first().content)
        assertEquals("assistant", history.last().role)
        assertEquals("A7", history.last().content)
    }

    @Test
    fun isolatesGroupsAndSupportsClearingSingleGroup() {
        ConversationMemoryStore.appendRound("群A", "你好A", "收到A")
        ConversationMemoryStore.appendRound("群B", "你好B", "收到B")

        assertEquals(2, ConversationMemoryStore.activeGroupCount.value)

        val clearedA = ConversationMemoryStore.clearGroup("群A")
        assertTrue(clearedA)
        assertFalse(ConversationMemoryStore.clearGroup("群A"))
        assertEquals(1, ConversationMemoryStore.activeGroupCount.value)
        assertTrue(ConversationMemoryStore.getHistory("群A").isEmpty())
        assertEquals(2, ConversationMemoryStore.getHistory("群B").size)
    }
}
