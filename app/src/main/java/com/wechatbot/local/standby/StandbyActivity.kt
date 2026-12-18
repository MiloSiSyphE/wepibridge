package com.wechatbot.local.standby

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.wechatbot.local.R
import com.wechatbot.local.config.ConfigRepository
import com.wechatbot.local.config.StandbyConfig
import com.wechatbot.local.databinding.ActivityStandbyBinding
import com.wechatbot.local.log.LogRepository
import com.wechatbot.local.wechat.WeChatAccessibilityService
import com.wechatbot.local.wechat.WeChatNotificationService
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class StandbyActivity : AppCompatActivity() {

    private lateinit var binding: ActivityStandbyBinding
    private lateinit var configRepository: ConfigRepository
    private lateinit var gestureDetector: GestureDetector

    private var standbyConfig: StandbyConfig = StandbyConfig()
    private var sessionManualMode: String? = null
    private var effectiveMode: String = StandbyConfig.MODE_NEWS_PARTICLES

    private var headlines: List<StandbyHeadline> = emptyList()
    private var currentHeadlineIndex: Int = 0
    private var cycleIndex: Int = 0
    private var lastNewsError: String? = null
    private var isFetchingNews: Boolean = false
    private var lastFeedFetchedAtMs: Long = 0L
    private var lastNewsAttemptAtMs: Long = 0L
    private var lastCheckedHourOfDay: Int = -1

    private var hudHideJob: Job? = null
    private var slideLoopJob: Job? = null

    private val clockFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val dateFormat = SimpleDateFormat("M月d日 EEEE", Locale.CHINA)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        binding = ActivityStandbyBinding.inflate(layoutInflater)
        setContentView(binding.root)

        configRepository = ConfigRepository(this)
        standbyConfig = configRepository.load().standbyConfig

        sessionManualMode = savedInstanceState?.getString(KEY_MANUAL_MODE)
        currentHeadlineIndex = savedInstanceState?.getInt(KEY_HEADLINE_INDEX, 0) ?: 0
        cycleIndex = savedInstanceState?.getInt(KEY_CYCLE_INDEX, 0) ?: 0

        StandbySessionController.markUserEnteredStandby()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                exitStandbyExplicitly()
            }
        })

        configureResponsiveContentWidth()
        setupGesturesAndHud()
        applyImmersiveFullscreen()
        applyEffectiveModeAndBrightness()
        renderCurrentContent()
        observeBotTelemetryAndNews()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        sessionManualMode?.let { outState.putString(KEY_MANUAL_MODE, it) }
        outState.putInt(KEY_HEADLINE_INDEX, currentHeadlineIndex)
        outState.putInt(KEY_CYCLE_INDEX, cycleIndex)
    }

    override fun onResume() {
        super.onResume()
        standbyConfig = configRepository.load().standbyConfig
        StandbySessionController.markActivityResumed()
        applyImmersiveFullscreen()
        applyEffectiveModeAndBrightness()
        binding.particleView.setAnimationRunning(true)
        binding.standbyContentGroup.post {
            applyPixelShiftPosition(animated = false)
        }
        startSlideChoreographer()
    }

    override fun onPause() {
        binding.particleView.setAnimationRunning(false)
        slideLoopJob?.cancel()
        hudHideJob?.cancel()
        StandbySessionController.markActivityPaused()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveFullscreen()
        }
    }

    private fun applyImmersiveFullscreen() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun configureResponsiveContentWidth() {
        val dm = resources.displayMetrics
        val density = dm.density
        val widthDp = dm.widthPixels / density
        val maxContentDp = if (widthDp >= 560f) 480f else (widthDp - 44f).coerceIn(260f, 340f)
        val lp = binding.standbyContentGroup.layoutParams as? FrameLayout.LayoutParams
            ?: FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        lp.width = (maxContentDp * density).toInt()
        lp.gravity = Gravity.CENTER
        binding.standbyContentGroup.layoutParams = lp
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGesturesAndHud() {
        gestureDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    toggleHudOverlay()
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    exitStandbyExplicitly()
                    return true
                }
            }
        )

        binding.standbyRoot.setOnTouchListener { _, event ->
            gestureDetector.onTouchEvent(event)
            true
        }

        binding.btnHudModeNews.setOnClickListener {
            switchSessionMode(StandbyConfig.MODE_NEWS_PARTICLES)
            scheduleHudAutoHide()
        }
        binding.btnHudModeClock.setOnClickListener {
            switchSessionMode(StandbyConfig.MODE_PARTICLES_CLOCK)
            scheduleHudAutoHide()
        }
        binding.btnHudModeUltraDim.setOnClickListener {
            switchSessionMode(StandbyConfig.MODE_ULTRA_DIM)
            scheduleHudAutoHide()
        }
        binding.btnHudNextNews.setOnClickListener {
            advanceSlideImmediately()
            scheduleHudAutoHide()
        }
        binding.btnHudRefreshNews.setOnClickListener {
            refreshNewsNow(force = true)
            scheduleHudAutoHide()
        }
        binding.btnHudDimDown.setOnClickListener {
            adjustBrightnessBy(-5)
            scheduleHudAutoHide()
        }
        binding.btnHudDimUp.setOnClickListener {
            adjustBrightnessBy(5)
            scheduleHudAutoHide()
        }
        binding.btnHudExit.setOnClickListener {
            exitStandbyExplicitly()
        }
    }

    private fun switchSessionMode(targetMode: String) {
        sessionManualMode = targetMode
        val updated = standbyConfig.copy(mode = targetMode)
        standbyConfig = updated
        configRepository.saveStandbyConfig(updated)
        applyEffectiveModeAndBrightness()
        renderCurrentContent()
        binding.standbyContentGroup.post {
            applyPixelShiftPosition(animated = true)
        }
        if (targetMode == StandbyConfig.MODE_NEWS_PARTICLES && headlines.isEmpty()) {
            refreshNewsNow(force = false)
        }
        startSlideChoreographer()
    }

    private fun adjustBrightnessBy(deltaPercent: Int) {
        val next = (standbyConfig.brightnessPercent + deltaPercent).coerceIn(3, 45)
        standbyConfig = standbyConfig.copy(brightnessPercent = next)
        configRepository.saveStandbyConfig(standbyConfig)
        applyEffectiveModeAndBrightness()
    }

    private fun applyEffectiveModeAndBrightness() {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        effectiveMode = StandbyPolicy.resolveEffectiveMode(
            config = standbyConfig,
            hourOfDay = hour,
            sessionManualMode = sessionManualMode
        )

        val isUltraDim = effectiveMode == StandbyConfig.MODE_ULTRA_DIM
        binding.particleView.setUltraDimMode(isUltraDim)

        val brightness = StandbyPolicy.resolveWindowBrightness(standbyConfig, effectiveMode)
        window.attributes = window.attributes.apply {
            screenBrightness = brightness
        }

        // Apply OLED-safe mode typography & luminance styling.
        val isNewsMode = effectiveMode == StandbyConfig.MODE_NEWS_PARTICLES
        binding.paneNewsMode.isVisible = isNewsMode
        binding.paneClockMode.isVisible = !isNewsMode

        if (isUltraDim) {
            binding.tvBigClock.textSize = 40f
            binding.tvBigClock.setTextColor(Color.parseColor("#3E4A54"))
            binding.tvBigDate.isVisible = false
            binding.tvStandbyBotStatus.setTextColor(Color.parseColor("#2B353E"))
            binding.tvStandbyBotStatus.gravity = Gravity.CENTER_HORIZONTAL
        } else if (!isNewsMode) {
            binding.tvBigClock.textSize = 60f
            binding.tvBigClock.setTextColor(Color.parseColor("#9BA8B5"))
            binding.tvBigDate.isVisible = true
            binding.tvStandbyBotStatus.setTextColor(Color.parseColor("#4E5D6B"))
            binding.tvStandbyBotStatus.gravity = Gravity.CENTER_HORIZONTAL
        } else {
            binding.tvStandbyBotStatus.setTextColor(Color.parseColor("#475563"))
            binding.tvStandbyBotStatus.gravity = Gravity.START
        }

        updateHudVisualState()
    }

    private fun updateHudVisualState() {
        val activeColor = Color.parseColor("#5BB5AA")
        val inactiveColor = Color.parseColor("#7D8C9A")

        binding.btnHudModeNews.setTextColor(
            if (effectiveMode == StandbyConfig.MODE_NEWS_PARTICLES) activeColor else inactiveColor
        )
        binding.btnHudModeClock.setTextColor(
            if (effectiveMode == StandbyConfig.MODE_PARTICLES_CLOCK) activeColor else inactiveColor
        )
        binding.btnHudModeUltraDim.setTextColor(
            if (effectiveMode == StandbyConfig.MODE_ULTRA_DIM) activeColor else inactiveColor
        )

        val isNews = effectiveMode == StandbyConfig.MODE_NEWS_PARTICLES
        binding.btnHudNextNews.isVisible = isNews
        binding.btnHudRefreshNews.isVisible = isNews
        val shownPct = if (effectiveMode == StandbyConfig.MODE_ULTRA_DIM) 3 else standbyConfig.brightnessPercent
        binding.tvHudBrightness.text = "$shownPct%"
    }

    private fun observeBotTelemetryAndNews() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    combine(
                        WeChatNotificationService.isConnected,
                        WeChatAccessibilityService.isConnected,
                        WeChatNotificationService.totalRepliesSent
                    ) { notifOk, a11yOk, replies ->
                        Triple(notifOk, a11yOk, replies)
                    }.collect { (notifOk, a11yOk, replies) ->
                        renderBotStatusLine(notifOk, a11yOk, replies)
                    }
                }

                // Periodic clock update every 10s + strict 30-min fresh news collection.
                // Anchors to real feed.fetchedAtMs so brief WeChat-reply pauses never reset the 30-min clock!
                launch {
                    while (isActive) {
                        renderClockText()
                        val hourNow = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
                        if (lastCheckedHourOfDay != hourNow) {
                            lastCheckedHourOfDay = hourNow
                            applyEffectiveModeAndBrightness()
                        }

                        val now = System.currentTimeMillis()
                        val knownFetchedAt = maxOf(
                            lastFeedFetchedAtMs,
                            StandbyNewsRepository.lastFetchedAtMs(standbyConfig)
                        )
                        val feedExpired = knownFetchedAt == 0L ||
                            now - knownFetchedAt >= NEWS_REFRESH_INTERVAL_MS
                        val retryCooldownElapsed = lastNewsAttemptAtMs == 0L ||
                            now - lastNewsAttemptAtMs >= NEWS_RETRY_AFTER_FAILURE_MS

                        if (effectiveMode == StandbyConfig.MODE_NEWS_PARTICLES && !isFetchingNews) {
                            if (headlines.isEmpty() && retryCooldownElapsed) {
                                refreshNewsNow(force = feedExpired)
                            } else if (feedExpired && retryCooldownElapsed) {
                                refreshNewsNow(force = true)
                            }
                        }
                        delay(10_000L)
                    }
                }
            }
        }
    }

    private fun refreshNewsNow(force: Boolean) {
        if (isFetchingNews) return
        isFetchingNews = true
        lastNewsAttemptAtMs = System.currentTimeMillis()
        if (headlines.isEmpty()) {
            renderCurrentContent()
        }
        lifecycleScope.launch {
            try {
                val res = StandbyNewsRepository.getHeadlines(standbyConfig, forceRefresh = force)
                res.onSuccess { feed ->
                    val gotBrandNewBatch = !feed.fromCache && !feed.isStaleFallback
                    headlines = feed.headlines
                    lastFeedFetchedAtMs = feed.fetchedAtMs
                    lastNewsError = if (feed.isStaleFallback) "网络波动，3 分钟后自动重试" else null
                    if (gotBrandNewBatch || currentHeadlineIndex >= headlines.size) {
                        currentHeadlineIndex = 0
                    }
                    renderCurrentContent()
                    binding.standbyContentGroup.post {
                        applyPixelShiftPosition(animated = true)
                    }
                    if (gotBrandNewBatch) {
                        val newest = headlines.firstOrNull()?.publishedDisplay.orEmpty()
                        val newestNote = if (newest.isNotEmpty()) " · 最新 $newest" else ""
                        LogRepository.info(
                            "OLED 待机新闻已刷新（共 ${headlines.size} 条$newestNote · 下次 30 分钟后收集）"
                        )
                    } else if (feed.isStaleFallback) {
                        LogRepository.skip("OLED 待机新闻拉取暂失败，保留旧缓存并于 3 分钟后重试")
                    }
                }.onFailure { err ->
                    lastNewsError = err.message ?: "网络暂不可用，3 分钟后重试"
                    renderCurrentContent()
                    LogRepository.skip("OLED 待机新闻刷新失败：${err.message ?: err.javaClass.simpleName}（3 分钟后重试）")
                }
            } finally {
                isFetchingNews = false
            }
        }
    }

    private fun startSlideChoreographer() {
        slideLoopJob?.cancel()
        slideLoopJob = lifecycleScope.launch {
            while (isActive) {
                val dwellMs = if (effectiveMode == StandbyConfig.MODE_NEWS_PARTICLES) {
                    standbyConfig.slideIntervalSec.coerceIn(8, 60) * 1000L
                } else {
                    CLOCK_DRIFT_INTERVAL_MS
                }
                delay(dwellMs)
                performAntiBurnInTransition(advanceNews = effectiveMode == StandbyConfig.MODE_NEWS_PARTICLES)
            }
        }
    }

    private fun advanceSlideImmediately() {
        slideLoopJob?.cancel()
        lifecycleScope.launch {
            performAntiBurnInTransition(advanceNews = true, allowBlackoutRest = false)
            startSlideChoreographer()
        }
    }

    private suspend fun performAntiBurnInTransition(
        advanceNews: Boolean,
        allowBlackoutRest: Boolean = true
    ) {
        // 1. Fade foreground text out to true black.
        binding.standbyContentGroup.animate().cancel()
        binding.standbyContentGroup.animate()
            .alpha(0f)
            .setDuration(520L)
            .start()
        delay(560L)

        cycleIndex++

        // 2. Periodic 4-second pure-black particle-only rest to zero out subpixel duty cycle.
        if (allowBlackoutRest && StandbyPolicy.shouldRunBlackoutRest(cycleIndex)) {
            delay(BLACKOUT_REST_MS)
        } else {
            delay(260L)
        }

        // 3. Re-evaluate night ultra-dim schedule & advance headline.
        applyEffectiveModeAndBrightness()
        if (advanceNews && headlines.isNotEmpty()) {
            currentHeadlineIndex = (currentHeadlineIndex + 1) % headlines.size
        }
        renderCurrentContent()

        // 4. Relocate content to a fresh spatial OLED zone before fading back in.
        applyPixelShiftPosition(animated = false)
        binding.standbyContentGroup.animate()
            .alpha(1f)
            .setDuration(680L)
            .start()
    }

    private fun applyPixelShiftPosition(animated: Boolean) {
        val vw = binding.standbyRoot.width
        val vh = binding.standbyRoot.height
        val cw = binding.standbyContentGroup.width
        val ch = binding.standbyContentGroup.height
        if (vw <= 0 || vh <= 0 || cw <= 0 || ch <= 0) return

        val marginPx = (24f * resources.displayMetrics.density).toInt()
        val (tx, ty) = StandbyPolicy.computeSafeTranslation(
            cycleIndex = cycleIndex,
            viewportWidth = vw,
            viewportHeight = vh,
            contentWidth = cw,
            contentHeight = ch,
            safeMarginPx = marginPx
        )

        if (animated) {
            binding.standbyContentGroup.animate()
                .translationX(tx)
                .translationY(ty)
                .setDuration(500L)
                .start()
        } else {
            binding.standbyContentGroup.translationX = tx
            binding.standbyContentGroup.translationY = ty
        }
    }

    private fun renderCurrentContent() {
        renderClockText()
        renderBotStatusLine(
            notifOk = WeChatNotificationService.isConnected.value,
            a11yOk = WeChatAccessibilityService.isConnected.value,
            replies = WeChatNotificationService.totalRepliesSent.value
        )

        if (effectiveMode != StandbyConfig.MODE_NEWS_PARTICLES) return

        val list = headlines
        if (list.isEmpty()) {
            binding.tvNewsChannelBadge.text = "● ${standbyConfig.channelsDisplaySummary()}"
            binding.tvNewsHeadline.text = if (lastNewsError != null) {
                getString(R.string.standby_news_retry_hint)
            } else {
                getString(R.string.standby_news_loading)
            }
            binding.tvNewsSnippet.isVisible = false
            binding.tvNewsMeta.text = lastNewsError ?: "OLED 防烧屏粒子护屏已开启 · 实时聚合中"
            return
        }

        val item = list[currentHeadlineIndex % list.size]
        binding.tvNewsChannelBadge.text = "● ${item.channelTag}"
        binding.tvNewsHeadline.text = item.title
        if (item.snippet.isNotBlank()) {
            binding.tvNewsSnippet.text = item.snippet
            binding.tvNewsSnippet.isVisible = true
        } else {
            binding.tvNewsSnippet.isVisible = false
        }

        val metaParts = buildList {
            if (item.source.isNotBlank()) add(item.source)
            if (item.publishedDisplay.isNotBlank()) add(item.publishedDisplay)
            add("${(currentHeadlineIndex % list.size) + 1} / ${list.size}")
            if (lastFeedFetchedAtMs > 0L) {
                add("更新 ${clockFormat.format(Date(lastFeedFetchedAtMs))}")
            }
        }
        binding.tvNewsMeta.text = metaParts.joinToString("  ·  ")
    }

    private fun renderClockText() {
        val now = Date()
        val hhmm = clockFormat.format(now)
        binding.tvNewsClock.text = hhmm
        binding.tvBigClock.text = hhmm
        binding.tvBigDate.text = dateFormat.format(now)
    }

    private fun renderBotStatusLine(notifOk: Boolean, a11yOk: Boolean, replies: Int) {
        val statusText = when {
            notifOk && a11yOk -> "● 监听在线"
            notifOk -> "● 通知在线"
            else -> "○ 待授权监听"
        }
        val autoNightActive = effectiveMode == StandbyConfig.MODE_ULTRA_DIM &&
            standbyConfig.normalizedMode() != StandbyConfig.MODE_ULTRA_DIM &&
            sessionManualMode == null
        binding.tvStandbyBotStatus.text = when {
            autoNightActive -> "$statusText · 深夜极暗 · 单击切换 / 双击退出"
            effectiveMode == StandbyConfig.MODE_ULTRA_DIM -> "$statusText · 已回复 $replies"
            else -> "$statusText · 已回复 $replies · 单击切换 / 双击退出"
        }
    }

    private fun toggleHudOverlay() {
        if (binding.standbyHudOverlay.isVisible) {
            hideHudOverlay()
        } else {
            binding.standbyHudOverlay.alpha = 0f
            binding.standbyHudOverlay.isVisible = true
            binding.standbyHudOverlay.animate().alpha(1f).setDuration(220L).start()
            updateHudVisualState()
            scheduleHudAutoHide()
        }
    }

    private fun scheduleHudAutoHide() {
        hudHideJob?.cancel()
        hudHideJob = lifecycleScope.launch {
            delay(HUD_AUTO_HIDE_MS)
            hideHudOverlay()
        }
    }

    private fun hideHudOverlay() {
        hudHideJob?.cancel()
        if (!binding.standbyHudOverlay.isVisible) return
        binding.standbyHudOverlay.animate()
            .alpha(0f)
            .setDuration(220L)
            .withEndAction {
                binding.standbyHudOverlay.isVisible = false
            }
            .start()
    }

    private fun exitStandbyExplicitly() {
        StandbySessionController.markUserExitedStandby()
        finish()
    }

    companion object {
        private const val KEY_MANUAL_MODE = "standby_manual_mode"
        private const val KEY_HEADLINE_INDEX = "standby_headline_index"
        private const val KEY_CYCLE_INDEX = "standby_cycle_index"

        private const val NEWS_REFRESH_INTERVAL_MS = StandbyNewsRepository.REFRESH_INTERVAL_MS
        private const val NEWS_RETRY_AFTER_FAILURE_MS = 3 * 60_000L
        private const val CLOCK_DRIFT_INTERVAL_MS = 30_000L
        private const val BLACKOUT_REST_MS = 4_000L
        private const val HUD_AUTO_HIDE_MS = 4_500L

        fun createLaunchIntent(context: Context): Intent {
            return Intent(context, StandbyActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
        }

        fun createRestoreIntent(context: Context): Intent {
            return Intent(context, StandbyActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION
                )
            }
        }
    }
}
