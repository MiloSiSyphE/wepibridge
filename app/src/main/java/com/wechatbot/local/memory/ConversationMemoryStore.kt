package com.wechatbot.local.memory

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object ConversationMemoryStore {

    const val MAX_ROUNDS = 6
    private const val MAX_MESSAGES = MAX_ROUNDS * 2

    private val lock = Any()
    private val groupHistories = LinkedHashMap<String, ArrayDeque<ChatMessage>>()

    private val _activeGroupCount = MutableStateFlow(0)
    val activeGroupCount: StateFlow<Int> = _activeGroupCount.asStateFlow()

    fun getHistory(groupName: String): List<ChatMessage> {
        synchronized(lock) {
            return groupHistories[groupName]?.toList().orEmpty()
        }
    }

    fun appendRound(groupName: String, userContent: String, assistantContent: String) {
        val cleanUser = userContent.trim()
        val cleanAssistant = assistantContent.trim()
        if (groupName.isBlank() || cleanUser.isEmpty() || cleanAssistant.isEmpty()) return

        synchronized(lock) {
            val deque = groupHistories.getOrPut(groupName) { ArrayDeque() }
            deque.addLast(ChatMessage(role = "user", content = cleanUser))
            deque.addLast(ChatMessage(role = "assistant", content = cleanAssistant))
            while (deque.size > MAX_MESSAGES) {
                deque.removeFirst()
            }
            _activeGroupCount.value = groupHistories.size
        }
    }

    fun clearGroup(groupName: String): Boolean {
        synchronized(lock) {
            val removed = groupHistories.remove(groupName) != null
            _activeGroupCount.value = groupHistories.size
            return removed
        }
    }

    fun clearAll() {
        synchronized(lock) {
            groupHistories.clear()
            _activeGroupCount.value = 0
        }
    }
}
