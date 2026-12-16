package com.wechatbot.local

import com.wechatbot.local.config.StandbyConfig
import com.wechatbot.local.standby.StandbyHeadline
import com.wechatbot.local.standby.StandbyNewsRepository
import com.wechatbot.local.standby.StandbyPolicy
import com.wechatbot.local.standby.StandbySessionController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class StandbyDeskTest {

    @Test
    fun standbyConfigDefaultsAndCustomKeywordsWork() {
        val cfg = StandbyConfig()
        assertEquals(StandbyConfig.MODE_NEWS_PARTICLES, cfg.normalizedMode())
        assertEquals(
            setOf(StandbyConfig.CHANNEL_AI_TECH, StandbyConfig.CHANNEL_FINANCE),
            cfg.channels()
        )
        assertEquals("AI科技 · 财经市场", cfg.channelsDisplaySummary())

        val withCustom = cfg.copy(customKeywords = "半导体，新能源, 半导体, 机器人")
        assertEquals(listOf("半导体", "新能源", "机器人"), withCustom.customKeywordList())
    }

    @Test
    fun nightWindowAndEffectiveModeResolutionRespectManualOverride() {
        val cfg = StandbyConfig(
            mode = StandbyConfig.MODE_NEWS_PARTICLES,
            brightnessPercent = 12,
            nightAutoUltraDim = true
        )
        assertTrue(StandbyPolicy.isNightQuietHour(0))
        assertTrue(StandbyPolicy.isNightQuietHour(3))
        assertTrue(StandbyPolicy.isNightQuietHour(6))
        assertFalse(StandbyPolicy.isNightQuietHour(7))
        assertFalse(StandbyPolicy.isNightQuietHour(23))

        // At 02:00 with auto night dim enabled -> ULTRA_DIM at ~0.004 linear (~5 nits on HDR OLED)
        val nightMode = StandbyPolicy.resolveEffectiveMode(cfg, hourOfDay = 2)
        assertEquals(StandbyConfig.MODE_ULTRA_DIM, nightMode)
        assertEquals(0.004f, StandbyPolicy.resolveWindowBrightness(cfg, nightMode), 0.0005f)

        // Manual override in session wins over night ultra-dim and uses perceptual gamma curve
        val overridden = StandbyPolicy.resolveEffectiveMode(
            cfg,
            hourOfDay = 2,
            sessionManualMode = StandbyConfig.MODE_NEWS_PARTICLES
        )
        assertEquals(StandbyConfig.MODE_NEWS_PARTICLES, overridden)
        val dayBrt = StandbyPolicy.resolveWindowBrightness(cfg, overridden)
        assertTrue("Expected gentle OLED linear brightness in 0.01..0.03, got $dayBrt", dayBrt in 0.01f..0.03f)
    }

    @Test
    fun pixelShiftRemainsInsideSafeBoundsAndMigratesEveryCycle() {
        val vw = 1080
        val vh = 2092
        val cw = 900
        val ch = 460
        val margin = 60
        val maxAbsX = (vw - cw - margin * 2) / 2f
        val maxAbsY = (vh - ch - margin * 2) / 2f

        var prev: Pair<Float, Float>? = null
        for (cycle in 0..24) {
            val pos = StandbyPolicy.computeSafeTranslation(cycle, vw, vh, cw, ch, margin)
            assertTrue("X overflow at cycle=$cycle: ${pos.first}", abs(pos.first) <= maxAbsX + 0.5f)
            assertTrue("Y overflow at cycle=$cycle: ${pos.second}", abs(pos.second) <= maxAbsY + 0.5f)
            if (prev != null) {
                assertNotEquals("Consecutive cycles must migrate OLED pixels", prev, pos)
            }
            prev = pos
        }

        assertFalse(StandbyPolicy.shouldRunBlackoutRest(0))
        assertFalse(StandbyPolicy.shouldRunBlackoutRest(9))
        assertTrue(StandbyPolicy.shouldRunBlackoutRest(10))
        assertTrue(StandbyPolicy.shouldRunBlackoutRest(20))
    }

    @Test
    fun newsHeadlineCleaningStripsDuplicateMediaSuffix() {
        val (title1, src1) = StandbyNewsRepository.cleanHeadlineAndSource(
            "新一代多模态大模型发布并开放 API - 36氪",
            "36氪"
        )
        assertEquals("新一代多模态大模型发布并开放 API", title1)
        assertEquals("36氪", src1)

        val (title2, src2) = StandbyNewsRepository.cleanHeadlineAndSource(
            "美联储公布最新利率决议 | 华尔街见闻",
            "GoogleNews"
        )
        assertEquals("美联储公布最新利率决议", title2)
        assertEquals("华尔街见闻", src2)
    }

    @Test
    fun newsInterleavingBalancesChannelsAndDeduplicates() {
        val ai = listOf(
            StandbyHeadline("AI · 科技", "OpenAI 发布新推理模型", "", "界面新闻", "12-16 20:00"),
            StandbyHeadline("AI · 科技", "国产算力芯片出货量创新高", "", "科创板日报", "12-16 19:30")
        )
        val fin = listOf(
            StandbyHeadline("财经 · 市场", "OpenAI发布新推理模型！", "", "财联社", "12-16 20:05"),
            StandbyHeadline("财经 · 市场", "全球科技股尾盘走强", "", "澎湃新闻", "12-16 19:00")
        )

        val merged = StandbyNewsRepository.interleaveAndDeduplicate(listOf(ai, fin), maxTotal = 10)
        assertEquals(3, merged.size)
        assertEquals("AI · 科技", merged[0].channelTag)
        assertEquals("AI · 科技", merged[1].channelTag) // fin[0] was duplicate of ai[0]
        assertEquals("财经 · 市场", merged[2].channelTag)
    }

    @Test
    fun publishedTimeFormatsRfc1123Cleanly() {
        val formatted = StandbyNewsRepository.formatPublishedTime("Wed, 16 Dec 2026 14:20:00 GMT")
        assertTrue("Expected MM-dd HH:mm format, got: $formatted", formatted.matches(Regex("""\d{2}-\d{2} \d{2}:\d{2}""")))
    }

    @Test
    fun standbySessionControllerTracksDesiredState() {
        StandbySessionController.markUserExitedStandby()
        assertFalse(StandbySessionController.standbyDesired.value)

        StandbySessionController.markUserEnteredStandby()
        assertTrue(StandbySessionController.standbyDesired.value)

        // Pausing for WeChat reply does NOT clear standbyDesired
        StandbySessionController.markActivityPaused()
        assertTrue(StandbySessionController.standbyDesired.value)

        // Explicit exit clears standbyDesired
        StandbySessionController.markUserExitedStandby()
        assertFalse(StandbySessionController.standbyDesired.value)
    }

    @Test
    fun standbyIdleTimeoutDefaultsToFiveMinutesAndIsConfigurable() {
        val cfg = StandbyConfig()
        assertEquals(5, cfg.idleTimeoutMinutes)

        val t0 = 1_700_000_000_000L
        StandbySessionController.markUserExitedStandby(nowMs = t0)

        // 4 min 59s -> not reached
        assertFalse(StandbySessionController.isIdleTimeoutReached(cfg, nowMs = t0 + 299_000L))
        // 5 min 00s -> reached
        assertTrue(StandbySessionController.isIdleTimeoutReached(cfg, nowMs = t0 + 300_000L))

        // User touch resets idle countdown
        StandbySessionController.recordUserActivity(nowMs = t0 + 280_000L)
        assertFalse(StandbySessionController.isIdleTimeoutReached(cfg, nowMs = t0 + 500_000L))
        assertTrue(StandbySessionController.isIdleTimeoutReached(cfg, nowMs = t0 + 580_000L))

        // Disabled when idleTimeoutMinutes == 0
        val disabledCfg = cfg.copy(idleTimeoutMinutes = 0)
        assertFalse(StandbySessionController.isIdleTimeoutReached(disabledCfg, nowMs = t0 + 9_999_999L))
    }
}
