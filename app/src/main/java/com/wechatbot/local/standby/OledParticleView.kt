package com.wechatbot.local.standby

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random

/**
 * Low-luminance, pure-black OLED ambient particle field designed for 24/7 burn-in prevention.
 *
 * Key OLED longevity characteristics:
 * - True #000000 pure-black background (95%+ pixels completely off).
 * - Gentle 27 fps frame cap to minimize GPU/CPU heat during continuous plugged-in operation.
 * - Continuously drifting, low-saturation cool-tone particles with zero static anchors.
 * - Ultra-dim night preset that reduces lit pixels to minimal faint dust motes.
 */
class OledParticleView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private data class Particle(
        var x: Float,
        var y: Float,
        var vx: Float,
        var vy: Float,
        var radiusPx: Float,
        var baseAlpha: Int,
        var phase: Float,
        var phaseSpeed: Float,
        var colorIndex: Int,
        var isDrifter: Boolean
    )

    private val density = resources.displayMetrics.density
    private val rng = Random(System.currentTimeMillis())

    // Low-saturation OLED-safe palette (avoids harsh pure white or overdriven primary blue).
    private val palette = intArrayOf(
        Color.rgb(66, 152, 178),  // muted cyan
        Color.rgb(62, 146, 128),  // soft teal
        Color.rgb(104, 102, 166), // calm indigo
        Color.rgb(112, 134, 156)  // cool slate
    )

    private val particlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val linkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.85f * density
    }

    private val particles = ArrayList<Particle>(MAX_PARTICLES)

    private var ultraDimMode: Boolean = false
    private var running: Boolean = false
    private var lastFrameMs: Long = 0L
    private var colorShiftPhase: Float = 0f

    private val frameTick = Runnable {
        if (running && isAttachedToWindow && visibility == VISIBLE) {
            invalidate()
        }
    }

    fun setUltraDimMode(ultraDim: Boolean) {
        if (ultraDimMode == ultraDim) return
        ultraDimMode = ultraDim
        if (width > 0 && height > 0) {
            seedParticles(width, height)
        }
        invalidate()
    }

    fun setAnimationRunning(shouldRun: Boolean) {
        running = shouldRun
        removeCallbacks(frameTick)
        if (running && isAttachedToWindow && visibility == VISIBLE) {
            lastFrameMs = System.currentTimeMillis()
            invalidate()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        if (particles.isEmpty()) {
            seedParticles(w, h)
        } else if (oldw > 0 && oldh > 0) {
            val sx = w.toFloat() / oldw.toFloat()
            val sy = h.toFloat() / oldh.toFloat()
            for (p in particles) {
                p.x = (p.x * sx).coerceIn(0f, w.toFloat())
                p.y = (p.y * sy).coerceIn(0f, h.toFloat())
            }
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && running) {
            lastFrameMs = System.currentTimeMillis()
            invalidate()
        } else {
            removeCallbacks(frameTick)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(frameTick)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        // True OLED pixel-off pure black background.
        canvas.drawColor(Color.BLACK)

        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        if (particles.isEmpty()) {
            seedParticles(width, height)
        }

        val now = System.currentTimeMillis()
        val dtSec = if (lastFrameMs == 0L) {
            0.036f
        } else {
            ((now - lastFrameMs) / 1000f).coerceIn(0.01f, 0.12f)
        }
        lastFrameMs = now
        colorShiftPhase = (colorShiftPhase + dtSec * 0.12f) % (2f * PI.toFloat())

        // Update positions smoothly with toroidal screen wrapping.
        val pad = 16f * density
        for (p in particles) {
            p.phase = (p.phase + p.phaseSpeed * dtSec) % (2f * PI.toFloat())
            val driftBiasX = cos(p.phase * 0.5f) * 2.2f * density * dtSec
            val driftBiasY = sin(p.phase * 0.4f) * 1.8f * density * dtSec
            p.x += p.vx * dtSec + driftBiasX
            p.y += p.vy * dtSec + driftBiasY

            if (p.x < -pad) p.x = w + pad
            if (p.x > w + pad) p.x = -pad
            if (p.y < -pad) p.y = h + pad
            if (p.y > h + pad) p.y = -pad
        }

        // Draw subtle constellation connections only in normal ambient mode.
        if (!ultraDimMode) {
            val maxDist = 112f * density
            val count = particles.size
            for (i in 0 until count) {
                val a = particles[i]
                for (j in i + 1 until count) {
                    val b = particles[j]
                    val dx = a.x - b.x
                    val dy = a.y - b.y
                    if (dx > maxDist || dx < -maxDist || dy > maxDist || dy < -maxDist) continue
                    val dist = hypot(dx, dy)
                    if (dist < maxDist) {
                        val factor = 1f - (dist / maxDist)
                        val alpha = (factor * factor * 30f).toInt().coerceIn(0, 32)
                        if (alpha > 1) {
                            val baseColor = palette[a.colorIndex % palette.size]
                            linkPaint.color = Color.argb(
                                alpha,
                                Color.red(baseColor),
                                Color.green(baseColor),
                                Color.blue(baseColor)
                            )
                            canvas.drawLine(a.x, a.y, b.x, b.y, linkPaint)
                        }
                    }
                }
            }
        }

        // Draw particles with soft breathing luminance.
        for (p in particles) {
            val breath = 0.55f + 0.45f * sin(p.phase)
            val alpha = (p.baseAlpha * breath).toInt().coerceIn(4, if (ultraDimMode) 36 else 115)
            val baseColor = palette[p.colorIndex % palette.size]
            val r = Color.red(baseColor)
            val g = Color.green(baseColor)
            val b = Color.blue(baseColor)

            if (p.isDrifter && !ultraDimMode) {
                haloPaint.color = Color.argb((alpha * 0.24f).toInt().coerceAtLeast(2), r, g, b)
                canvas.drawCircle(p.x, p.y, p.radiusPx * 3.1f, haloPaint)
            }

            particlePaint.color = Color.argb(alpha, r, g, b)
            canvas.drawCircle(p.x, p.y, p.radiusPx, particlePaint)
        }

        if (running && isAttachedToWindow && visibility == VISIBLE) {
            postDelayed(frameTick, FRAME_INTERVAL_MS)
        }
    }

    private fun seedParticles(w: Int, h: Int) {
        particles.clear()
        val targetCount = if (ultraDimMode) ULTRA_DIM_PARTICLES else NORMAL_PARTICLES
        val speedScale = if (ultraDimMode) 0.55f else 1.0f

        repeat(targetCount) { idx ->
            val isDrifter = !ultraDimMode && idx < 5
            val angle = rng.nextFloat() * 2f * PI.toFloat()
            val speedDp = (if (isDrifter) rng.nextFloat() * 7f + 4f else rng.nextFloat() * 11f + 5f) * speedScale
            val radiusDp = when {
                ultraDimMode -> rng.nextFloat() * 1.1f + 0.8f
                isDrifter -> rng.nextFloat() * 1.4f + 2.2f
                else -> rng.nextFloat() * 1.3f + 1.0f
            }
            val baseAlpha = when {
                ultraDimMode -> rng.nextInt(14, 34)
                isDrifter -> rng.nextInt(65, 105)
                else -> rng.nextInt(32, 78)
            }
            particles.add(
                Particle(
                    x = rng.nextFloat() * w,
                    y = rng.nextFloat() * h,
                    vx = cos(angle) * speedDp * density,
                    vy = sin(angle) * speedDp * density,
                    radiusPx = radiusDp * density,
                    baseAlpha = baseAlpha,
                    phase = rng.nextFloat() * 2f * PI.toFloat(),
                    phaseSpeed = rng.nextFloat() * 0.65f + 0.25f,
                    colorIndex = idx % palette.size,
                    isDrifter = isDrifter
                )
            )
        }
    }

    companion object {
        private const val NORMAL_PARTICLES = 30
        private const val ULTRA_DIM_PARTICLES = 14
        private const val MAX_PARTICLES = 36
        private const val FRAME_INTERVAL_MS = 36L // ~27 fps, ultra-cool 24/7 operation
    }
}
