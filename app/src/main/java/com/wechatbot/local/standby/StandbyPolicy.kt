package com.wechatbot.local.standby

import com.wechatbot.local.config.StandbyConfig
import kotlin.math.abs

/**
 * Pure deterministic OLED burn-in mitigation & display policy helpers.
 */
object StandbyPolicy {

    /**
     * Spatial anchor sequence visiting 9 distinct regions in non-adjacent order
     * so consecutive slides never reuse the same OLED subpixel band.
     */
    private val anchorGridFractions: List<Pair<Float, Float>> = listOf(
        0.50f to 0.45f,
        0.18f to 0.20f,
        0.82f to 0.76f,
        0.22f to 0.74f,
        0.80f to 0.22f,
        0.50f to 0.16f,
        0.50f to 0.80f,
        0.15f to 0.48f,
        0.85f to 0.48f
    )

    fun isNightQuietHour(hourOfDay: Int): Boolean {
        val h = ((hourOfDay % 24) + 24) % 24
        return h in 0..6
    }

    fun resolveEffectiveMode(
        config: StandbyConfig,
        hourOfDay: Int,
        sessionManualMode: String? = null
    ): String {
        val override = sessionManualMode?.trim()?.uppercase()
        if (override == StandbyConfig.MODE_NEWS_PARTICLES ||
            override == StandbyConfig.MODE_PARTICLES_CLOCK ||
            override == StandbyConfig.MODE_ULTRA_DIM
        ) {
            return override
        }
        if (config.nightAutoUltraDim && isNightQuietHour(hourOfDay)) {
            return StandbyConfig.MODE_ULTRA_DIM
        }
        return config.normalizedMode()
    }

    /**
     * Maps perceptual standby brightness percentage (3..45%) onto Android's linear
     * window `screenBrightness` curve using gamma compaction so HDR OLED panels
     * (like Pixel Fold's 1000-nit panel) genuinely emit a gentle 15-25 nit glow at 10%
     * and ~5 nits in ultra-dim mode instead of blasting 120+ nits.
     */
    fun resolveWindowBrightness(config: StandbyConfig, effectiveMode: String): Float {
        if (effectiveMode == StandbyConfig.MODE_ULTRA_DIM) {
            return 0.004f
        }
        val pct = config.brightnessPercent.coerceIn(3, 45) / 100.0
        val mapped = 0.004 + Math.pow(pct, 1.8) * 0.45
        return mapped.toFloat().coerceIn(0.004f, 0.20f)
    }

    fun shouldRunBlackoutRest(cycleIndex: Int): Boolean {
        return cycleIndex > 0 && cycleIndex % 10 == 0
    }

    /**
     * Computes (translationX, translationY) relative to centered layout so the content block
     * roams smoothly across the entire safe viewport without ever clipping off-screen.
     */
    fun computeSafeTranslation(
        cycleIndex: Int,
        viewportWidth: Int,
        viewportHeight: Int,
        contentWidth: Int,
        contentHeight: Int,
        safeMarginPx: Int
    ): Pair<Float, Float> {
        val availX = (viewportWidth - contentWidth - safeMarginPx * 2).coerceAtLeast(0)
        val availY = (viewportHeight - contentHeight - safeMarginPx * 2).coerceAtLeast(0)

        val idx = abs(cycleIndex) % anchorGridFractions.size
        val (fx, fy) = anchorGridFractions[idx]

        // Add subtle secondary micro-jitter (different period = 7) so revisiting the same
        // zone still shifts pixel alignment by several pixels.
        val microPhase = abs(cycleIndex) % 7
        val jitterX = ((microPhase - 3) / 3f) * 0.08f
        val jitterY = ((((microPhase * 2) % 7) - 3) / 3f) * 0.08f

        val clampedFx = (fx + jitterX).coerceIn(0.05f, 0.95f)
        val clampedFy = (fy + jitterY).coerceIn(0.05f, 0.95f)

        val tx = (clampedFx - 0.5f) * availX
        val ty = (clampedFy - 0.5f) * availY
        return tx to ty
    }
}
