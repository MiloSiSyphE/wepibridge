package com.wechatbot.local

import com.wechatbot.local.wiki.WikiDisclosureRouter
import com.wechatbot.local.wiki.WikiRepository
import com.wechatbot.local.wiki.WikiRuntimeContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class WikiProgressiveDisclosureTest {

    private val runtime = WikiRuntimeContext(
        appVersion = "1.1.0",
        effectiveModel = "demo-chat-model",
        summaryModel = "demo-mini-model",
        groupName = "周末活动群",
        triggerKeywords = listOf("@助手", "@bot"),
        maxReplyChars = 150,
        replyChannelMode = "无障碍回复",
        sessionMaxRounds = 12,
        sessionStatusSummary = "Session#e2（已对话 3/12 轮）",
        longTermEnabled = true,
        longTermMemory = "- 固定每周六下午3点在南区球场打球\n- 小王不吃香菜"
    )

    @Before
    fun loadActualAssetWikiFiles() {
        val wikiDir = File("src/main/assets/wiki")
        assertTrue("Expected wiki assets dir at ${wikiDir.absolutePath}", wikiDir.isDirectory)
        WikiRepository.initForDirectory(wikiDir)
    }

    @Test
    fun allWikiAssetsRenderCleanlyWithoutUnresolvedPlaceholders() {
        for (docId in WikiRepository.ALL_VALID_DOC_IDS) {
            val doc = WikiRepository.renderDoc(docId, runtime)
            assertNotNull("Doc $docId should render", doc)
            assertTrue("Doc $docId content should not be empty", doc!!.content.isNotBlank())
            assertFalse(
                "Doc $docId still has unresolved template placeholder: ${doc.content}",
                doc.content.contains("{{")
            )
        }

        val identity = WikiRepository.renderDoc(WikiRepository.DOC_IDENTITY, runtime)!!
        assertTrue(identity.content.contains("demo-chat-model"))
        assertTrue(identity.content.contains("demo-mini-model"))
        assertTrue(identity.content.contains("周末活动群"))
        assertTrue(identity.content.contains("@助手"))

        val groupMem = WikiRepository.renderDoc(WikiRepository.DOC_GROUP_MEMORY, runtime)!!
        assertTrue(groupMem.content.contains("南区球场"))
        assertTrue(groupMem.content.contains("小王不吃香菜"))
    }

    @Test
    fun routerDisclosesOnlyRelevantDocsAndDeduplicatesWithinSession() {
        val chitchat = WikiDisclosureRouter.selectPreDisclosureDocs(
            prompt = "今天天气真好啊",
            quotedContent = null,
            longTermEnabled = true,
            longTermMemory = runtime.longTermMemory,
            alreadyDisclosed = emptySet()
        )
        assertTrue("Normal chitchat should disclose nothing", chitchat.isEmpty())

        val modelQuestion = WikiDisclosureRouter.selectPreDisclosureDocs(
            prompt = "你现在用的是什么模型？",
            quotedContent = null,
            longTermEnabled = true,
            longTermMemory = runtime.longTermMemory,
            alreadyDisclosed = emptySet()
        )
        assertEquals(listOf(WikiRepository.DOC_IDENTITY), modelQuestion)

        // Already disclosed in current session -> must not re-inject!
        val repeatQuestion = WikiDisclosureRouter.selectPreDisclosureDocs(
            prompt = "再问一次你是什么模型",
            quotedContent = null,
            longTermEnabled = true,
            longTermMemory = runtime.longTermMemory,
            alreadyDisclosed = setOf(WikiRepository.DOC_IDENTITY)
        )
        assertTrue(repeatQuestion.isEmpty())

        // Entity overlap with long-term memory triggers progressive group_memory disclosure.
        val recallQuestion = WikiDisclosureRouter.selectPreDisclosureDocs(
            prompt = "周六去南区球场打球吗",
            quotedContent = null,
            longTermEnabled = true,
            longTermMemory = runtime.longTermMemory,
            alreadyDisclosed = emptySet()
        )
        assertEquals(listOf(WikiRepository.DOC_GROUP_MEMORY), recallQuestion)
    }

    @Test
    fun parsesAndStripsSecondHopFetchWikiDirectivesSafely() {
        assertEquals(
            listOf("identity", "architecture"),
            WikiDisclosureRouter.parseFetchWikiDirective("[FETCH_WIKI: identity, architecture]")
        )
        assertEquals(
            listOf("group_memory"),
            WikiDisclosureRouter.parseFetchWikiDirective("[FETCH_WIKI:group_memory,unknown_doc]")
        )
        // Normal explanatory prose mentioning the syntax must NOT trigger a 2nd hop.
        assertTrue(
            WikiDisclosureRouter.parseFetchWikiDirective(
                "我内部支持通过 [FETCH_WIKI:identity] 这种协议按需查阅本地文档，平时不会一次性全塞进上下文。"
            ).isEmpty()
        )
        assertEquals(
            "你好呀",
            WikiDisclosureRouter.stripFetchWikiDirectives("[FETCH_WIKI:identity] 你好呀")
        )
    }
}
