package com.wechatbot.local

import com.wechatbot.local.config.BotConfig
import com.wechatbot.local.llm.FastGateDecision
import com.wechatbot.local.llm.InitialRouteLane
import com.wechatbot.local.llm.ModelOrchestrator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelOrchestratorTest {

    @Test
    fun botConfigDualModelFlagsBehaveCorrectly() {
        val singleModel = BotConfig(modelName = "deep-model", fastModelName = "")
        assertFalse(singleModel.hasDistinctFastModel("deep-model"))
        assertFalse(singleModel.isSmartRoutingActive("deep-model"))
        assertFalse(singleModel.isDeepHoldingAckActive("deep-model"))
        assertFalse(singleModel.isDualModelOrchestrationActive("deep-model"))

        val sameModel = BotConfig(modelName = "deep-model", fastModelName = "DEEP-MODEL")
        assertFalse(sameModel.hasDistinctFastModel("deep-model"))
        assertFalse(sameModel.isDualModelOrchestrationActive("deep-model"))

        val dualBoth = BotConfig(
            modelName = "deep-model",
            fastModelName = "fast-model",
            smartRoutingEnabled = true,
            ackBeforeDeepEnabled = true
        )
        assertTrue(dualBoth.hasDistinctFastModel("deep-model"))
        assertTrue(dualBoth.isSmartRoutingActive("deep-model"))
        assertTrue(dualBoth.isDeepHoldingAckActive("deep-model"))
        assertTrue(dualBoth.isDualModelOrchestrationActive("deep-model"))

        val ackOnly = dualBoth.copy(smartRoutingEnabled = false, ackBeforeDeepEnabled = true)
        assertFalse(ackOnly.isSmartRoutingActive("deep-model"))
        assertTrue(ackOnly.isDeepHoldingAckActive("deep-model"))
        assertTrue(ackOnly.isDualModelOrchestrationActive("deep-model"))

        val bothOff = dualBoth.copy(smartRoutingEnabled = false, ackBeforeDeepEnabled = false)
        assertFalse(bothOff.isDualModelOrchestrationActive("deep-model"))
    }

    @Test
    fun decideInitialLaneRoutesCasualPromptsToFastGate() {
        val casualPrompts = listOf(
            "在吗",
            "早安",
            "哈哈笑死我了",
            "不错不错",
            "晚上吃啥好",
            "谢谢老哥"
        )
        for (prompt in casualPrompts) {
            val lane = ModelOrchestrator.decideInitialLane(
                prompt = prompt,
                quotedContent = null,
                preDisclosedDocIds = emptyList(),
                hasAutoUrl = false,
                isScheduleIntent = false
            )
            assertEquals("Expected TRY_FAST_GATE for '$prompt'", InitialRouteLane.TRY_FAST_GATE, lane)
        }
    }

    @Test
    fun decideInitialLaneRoutesDeepResearchAndToolsDirectlyToDeep() {
        assertEquals(
            InitialRouteLane.DIRECT_DEEP,
            ModelOrchestrator.decideInitialLane(
                prompt = "查一下今天北京天气",
                quotedContent = null,
                preDisclosedDocIds = emptyList(),
                hasAutoUrl = false,
                isScheduleIntent = false
            )
        )
        assertEquals(
            InitialRouteLane.DIRECT_DEEP,
            ModelOrchestrator.decideInitialLane(
                prompt = "请帮我调研一下某区域锂矿的矿权归属和上市公司控股关系",
                quotedContent = null,
                preDisclosedDocIds = emptyList(),
                hasAutoUrl = false,
                isScheduleIntent = false
            )
        )
        assertEquals(
            InitialRouteLane.DIRECT_DEEP,
            ModelOrchestrator.decideInitialLane(
                prompt = "总结一下",
                quotedContent = null,
                preDisclosedDocIds = emptyList(),
                hasAutoUrl = true,
                isScheduleIntent = false
            )
        )
        assertEquals(
            InitialRouteLane.DIRECT_DEEP,
            ModelOrchestrator.decideInitialLane(
                prompt = "每天早上提醒",
                quotedContent = null,
                preDisclosedDocIds = emptyList(),
                hasAutoUrl = false,
                isScheduleIntent = true
            )
        )
        assertEquals(
            InitialRouteLane.DIRECT_DEEP,
            ModelOrchestrator.decideInitialLane(
                prompt = "你是怎么实现的",
                quotedContent = null,
                preDisclosedDocIds = listOf("architecture"),
                hasAutoUrl = false,
                isScheduleIntent = false
            )
        )
    }

    @Test
    fun parseFastGateOutputHandlesDirectReplyAndEscalation() {
        val direct = ModelOrchestrator.parseFastGateOutput("在呢，**有什么**可以帮你？")
        assertTrue(direct is FastGateDecision.DirectReply)
        assertEquals("在呢，有什么可以帮你？", (direct as FastGateDecision.DirectReply).replyText)

        val escalatedWithAck = ModelOrchestrator.parseFastGateOutput(
            "[ESCALATE_DEEP:收到，我帮你联网核实一下最新情况，稍等马上回你。]"
        )
        assertTrue(escalatedWithAck is FastGateDecision.EscalateToDeep)
        assertEquals(
            "收到，我帮你联网核实一下最新情况，稍等马上回你。",
            (escalatedWithAck as FastGateDecision.EscalateToDeep).holdingAckText
        )

        val escalatedFullWidthColon = ModelOrchestrator.parseFastGateOutput(
            "[escalate_deep：“好的，正在深度检索相关资料，请稍候。”]"
        )
        assertTrue(escalatedFullWidthColon is FastGateDecision.EscalateToDeep)
        assertEquals(
            "好的，正在深度检索相关资料，请稍候。",
            (escalatedFullWidthColon as FastGateDecision.EscalateToDeep).holdingAckText
        )

        val escalatedNoAck = ModelOrchestrator.parseFastGateOutput("[ESCALATE_DEEP]")
        assertTrue(escalatedNoAck is FastGateDecision.EscalateToDeep)
        assertEquals(
            ModelOrchestrator.DEFAULT_HOLDING_ACK,
            (escalatedNoAck as FastGateDecision.EscalateToDeep).holdingAckText
        )
    }

    @Test
    fun parseFastGateOutputEscalatesSafelyIfToolTagLeaks() {
        val leakedTool = ModelOrchestrator.parseFastGateOutput("[TODO_LIST]")
        assertTrue(leakedTool is FastGateDecision.EscalateToDeep)
        assertEquals(
            ModelOrchestrator.DEFAULT_HOLDING_ACK,
            (leakedTool as FastGateDecision.EscalateToDeep).holdingAckText
        )

        val leakedMalformed = ModelOrchestrator.parseFastGateOutput("[SCHEDULE_DAILY:08:00|早报]")
        assertTrue(leakedMalformed is FastGateDecision.EscalateToDeep)
    }

    @Test
    fun sanitizeHoldingAckCleansMarkdownAndCapsLength() {
        assertEquals(
            ModelOrchestrator.DEFAULT_HOLDING_ACK,
            ModelOrchestrator.sanitizeHoldingAck("   ")
        )
        assertEquals(
            ModelOrchestrator.DEFAULT_HOLDING_ACK,
            ModelOrchestrator.sanitizeHoldingAck("好的")
        )
        val cleaned = ModelOrchestrator.sanitizeHoldingAck("「**收到**，正在核实，\n请稍等。」")
        assertEquals("收到，正在核实， 请稍等。", cleaned)

        val tooLong = "收到，我这就去帮你把全网最近三年的详细财报、公告、产业链数据以及各个公司的股权穿透关系全部拉出来仔细核对一遍再给你一个极其详尽的深度报告。"
        val capped = ModelOrchestrator.sanitizeHoldingAck(tooLong)
        assertTrue("Expected length <= 60, was ${capped.length}", capped.length <= 60)
        assertTrue(capped.endsWith("…"))

        // Duplicate / commentary+final_answer concatenation from Responses-to-Chat proxies:
        val exactDup = ModelOrchestrator.sanitizeHoldingAck(
            "收到，我正在辨认图片里的物品，稍等给你回复。收到，我正在辨认图片里的物品，稍等给你回复。"
        )
        assertEquals("收到，我正在辨认图片里的物品，稍等给你回复。", exactDup)

        val commentaryPlusFinal = ModelOrchestrator.sanitizeHoldingAck(
            "收到，我先根据原图辨认一下，稍后告诉你。收到，我先辨认一下图片内容，稍后告诉你。"
        )
        assertEquals("收到，我先辨认一下图片内容，稍后告诉你。", commentaryPlusFinal)
    }
}
