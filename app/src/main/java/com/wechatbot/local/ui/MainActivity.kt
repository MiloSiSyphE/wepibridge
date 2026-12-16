package com.wechatbot.local.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wechatbot.local.R
import com.wechatbot.local.config.BotConfig
import com.wechatbot.local.config.ConfigRepository
import com.wechatbot.local.databinding.ActivityMainBinding
import com.wechatbot.local.llm.LlmApiClient
import com.wechatbot.local.log.LogRepository
import com.wechatbot.local.memory.MemoryProfileRepository
import com.wechatbot.local.service.KeepAliveForegroundService
import com.wechatbot.local.wechat.WeChatAccessibilityService
import com.wechatbot.local.wechat.WeChatNotificationService
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var configRepository: ConfigRepository
    private val logAdapter = LogAdapter()
    private var suppressSwitchCallback = false

    private val postNotificationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val messageRes = if (granted) {
            R.string.toast_post_notif_granted
        } else {
            R.string.toast_post_notif_denied
        }
        Toast.makeText(this, messageRes, Toast.LENGTH_SHORT).show()
        refreshPermissionAndServiceStatus()
        if (granted && configRepository.load().botEnabled) {
            KeepAliveForegroundService.start(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        configRepository = ConfigRepository(this)
        MemoryProfileRepository.init(this)
        MemoryProfileRepository.migrateLegacyWhitelistIfNeeded(configRepository.load())

        setupWindowInsets()
        setupLogsRecyclerView()
        populateForm(configRepository.load())
        setupClickListeners()
        observeStates()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionAndServiceStatus()
        val listenerGranted = isNotificationListenerEnabled()
        if (listenerGranted && configRepository.load().botEnabled && !KeepAliveForegroundService.isRunning.value) {
            KeepAliveForegroundService.start(this)
        }
    }

    private fun setupWindowInsets() {
        val baseLeft = binding.contentContainer.paddingLeft
        val baseTop = binding.contentContainer.paddingTop
        val baseRight = binding.contentContainer.paddingRight
        val baseBottom = binding.contentContainer.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootScrollView) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            binding.contentContainer.setPadding(
                baseLeft + bars.left,
                baseTop + bars.top,
                baseRight + bars.right,
                baseBottom + bars.bottom
            )
            insets
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupLogsRecyclerView() {
        binding.rvLogs.apply {
            layoutManager = LinearLayoutManager(this@MainActivity).apply {
                stackFromEnd = true
            }
            adapter = logAdapter
            itemAnimator = null
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                        if (view.canScrollVertically(-1) || view.canScrollVertically(1)) {
                            view.parent?.requestDisallowInterceptTouchEvent(true)
                        }
                    }

                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        view.parent?.requestDisallowInterceptTouchEvent(false)
                    }
                }
                false
            }
        }
    }

    private fun populateForm(config: BotConfig) {
        suppressSwitchCallback = true
        binding.switchBotEnabled.isChecked = config.botEnabled
        binding.switchAllowNewGroups.isChecked = config.defaultAllowNewGroups
        binding.switchWebSearchEnabled.isChecked = config.webSearchEnabled
        suppressSwitchCallback = false

        binding.etApiBaseUrl.setText(config.apiBaseUrl)
        binding.etApiKey.setText(config.apiKey)
        binding.etModelName.setText(config.modelName)
        binding.etSummaryModelName.setText(config.summaryModelName)
        binding.etTriggerKeywords.setText(config.triggerKeywordsRaw)
        binding.etSearchApiKey.setText(config.searchApiKey)
        binding.etSystemPrompt.setText(config.systemPrompt)
    }

    private fun setupClickListeners() {
        binding.switchBotEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchCallback) return@setOnCheckedChangeListener
            configRepository.setBotEnabled(isChecked)
            if (isChecked) {
                LogRepository.info("已开启微信自动回复总开关")
                KeepAliveForegroundService.start(this)
            } else {
                LogRepository.info("已暂停微信自动回复总开关")
                if (KeepAliveForegroundService.isRunning.value) {
                    KeepAliveForegroundService.start(this)
                }
            }
        }

        binding.switchAllowNewGroups.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchCallback) return@setOnCheckedChangeListener
            configRepository.setDefaultAllowNewGroups(isChecked)
            LogRepository.info(
                if (isChecked) {
                    "新发现的群策略已切换为：默认允许自动回复"
                } else {
                    "新发现的群策略已切换为：白名单模式（仅已启用的群生效）"
                }
            )
        }

        binding.switchWebSearchEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchCallback) return@setOnCheckedChangeListener
            configRepository.setWebSearchEnabled(isChecked)
            LogRepository.info(
                if (isChecked) {
                    "已开启实时联网搜索（Web Search）"
                } else {
                    "已关闭实时联网搜索（Web Search）"
                }
            )
        }

        binding.btnManageGroups.setOnClickListener {
            startActivity(Intent(this, GroupProfilesActivity::class.java))
        }

        binding.btnNotificationSettings.setOnClickListener {
            openSettingsSafely(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        binding.btnAccessibilitySettings.setOnClickListener {
            openSettingsSafely(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.btnRequestPostNotif.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                postNotificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                Toast.makeText(this, R.string.toast_post_notif_granted, Toast.LENGTH_SHORT).show()
                refreshPermissionAndServiceStatus()
            }
        }

        binding.btnBatterySettings.setOnClickListener {
            val batteryIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            if (!openSettingsSafely(batteryIntent, showToastOnFail = false)) {
                val appDetailsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", packageName, null)
                }
                openSettingsSafely(appDetailsIntent)
            }
        }

        binding.btnToggleKeepAlive.setOnClickListener {
            if (KeepAliveForegroundService.isRunning.value) {
                KeepAliveForegroundService.stop(this)
                LogRepository.info("已手动停止前台保活服务")
            } else {
                KeepAliveForegroundService.start(this)
            }
        }

        binding.btnSaveConfig.setOnClickListener {
            saveConfigFromInputs()
        }

        binding.btnFetchModels.setOnClickListener {
            fetchModelsFromInputs()
        }

        binding.btnResetDefaults.setOnClickListener {
            val defaults = configRepository.resetDefaults()
            populateForm(defaults)
            binding.etApiBaseUrl.error = null
            binding.etModelName.error = null
            Toast.makeText(this, R.string.toast_config_reset, Toast.LENGTH_SHORT).show()
            LogRepository.info("已恢复默认配置")
        }

        binding.btnClearMemory.setOnClickListener {
            MemoryProfileRepository.clearAllGroupsRecentMemory()
            Toast.makeText(this, R.string.toast_memory_cleared, Toast.LENGTH_SHORT).show()
            LogRepository.info("已手动清空全部群的近期对话和旁听记忆（长期记忆保留）")
        }

        binding.btnClearLogs.setOnClickListener {
            LogRepository.clear()
        }
    }

    private fun saveConfigFromInputs() {
        val rawUrl = binding.etApiBaseUrl.text?.toString()?.trim().orEmpty()
        val normalizedUrl = LlmApiClient.normalizeEndpointUrl(rawUrl)
        if (!normalizedUrl.startsWith("https://", ignoreCase = true) ||
            normalizedUrl.toHttpUrlOrNull() == null
        ) {
            binding.etApiBaseUrl.error = getString(R.string.toast_invalid_url)
            Toast.makeText(this, R.string.toast_invalid_url, Toast.LENGTH_SHORT).show()
            return
        }
        binding.etApiBaseUrl.error = null

        val modelName = binding.etModelName.text?.toString()?.trim().orEmpty()
        if (modelName.isEmpty()) {
            binding.etModelName.error = getString(R.string.toast_empty_model)
            Toast.makeText(this, R.string.toast_empty_model, Toast.LENGTH_SHORT).show()
            return
        }
        binding.etModelName.error = null

        val triggerKeywordsRaw = binding.etTriggerKeywords.text?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: BotConfig.DEFAULT_TRIGGER_KEYWORDS
        binding.etTriggerKeywords.setText(triggerKeywordsRaw)

        val existing = configRepository.load()
        val newConfig = BotConfig(
            apiBaseUrl = rawUrl,
            apiKey = binding.etApiKey.text?.toString()?.trim().orEmpty(),
            modelName = modelName,
            summaryModelName = binding.etSummaryModelName.text?.toString()?.trim().orEmpty(),
            triggerKeywordsRaw = triggerKeywordsRaw,
            groupWhitelistRaw = existing.groupWhitelistRaw,
            systemPrompt = binding.etSystemPrompt.text?.toString()?.trim().orEmpty(),
            botEnabled = binding.switchBotEnabled.isChecked,
            defaultAllowNewGroups = binding.switchAllowNewGroups.isChecked,
            webSearchEnabled = binding.switchWebSearchEnabled.isChecked,
            searchApiKey = binding.etSearchApiKey.text?.toString()?.trim().orEmpty()
        )
        configRepository.save(newConfig)

        Toast.makeText(this, R.string.toast_config_saved, Toast.LENGTH_SHORT).show()
        LogRepository.info(
            "已保存配置：model=${newConfig.modelName}，触发词=${newConfig.triggerKeywords().joinToString("、")}"
        )
    }

    private fun fetchModelsFromInputs() {
        val rawUrl = binding.etApiBaseUrl.text?.toString()?.trim().orEmpty()
        val modelsUrl = LlmApiClient.deriveModelsUrl(rawUrl)
        if (!modelsUrl.startsWith("https://", ignoreCase = true) ||
            modelsUrl.toHttpUrlOrNull() == null
        ) {
            binding.etApiBaseUrl.error = getString(R.string.toast_invalid_url)
            Toast.makeText(this, R.string.toast_invalid_url, Toast.LENGTH_SHORT).show()
            return
        }
        binding.etApiBaseUrl.error = null

        val apiKey = binding.etApiKey.text?.toString()?.trim().orEmpty()
        if (apiKey.isEmpty()) {
            binding.etApiKey.error = getString(R.string.toast_missing_api_key)
            Toast.makeText(this, R.string.toast_missing_api_key, Toast.LENGTH_SHORT).show()
            return
        }
        binding.etApiKey.error = null

        binding.btnFetchModels.isEnabled = false
        binding.btnFetchModels.setText(R.string.btn_fetching_models)
        LogRepository.info("正在拉取模型列表：$modelsUrl")

        lifecycleScope.launch {
            try {
                val result = LlmApiClient.fetchModels(rawUrl, apiKey)
                result.onSuccess { models ->
                    LogRepository.success(
                        "拉取模型列表成功（共 ${models.size} 个）：${models.joinToString(", ")}"
                    )
                    showModelPickerDialog(models)
                }.onFailure { err ->
                    val reason = err.message ?: err.javaClass.simpleName
                    LogRepository.error("拉取模型列表失败：$reason")
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.toast_fetch_models_failed, reason),
                        Toast.LENGTH_LONG
                    ).show()
                }
            } finally {
                binding.btnFetchModels.isEnabled = true
                binding.btnFetchModels.setText(R.string.btn_fetch_models)
            }
        }
    }

    private fun showModelPickerDialog(models: List<String>) {
        if (isFinishing || isDestroyed) return
        val currentModel = binding.etModelName.text?.toString()?.trim().orEmpty()
        val checkedIndex = models.indexOfFirst { it.equals(currentModel, ignoreCase = true) }
        val items = models.toTypedArray()

        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.dialog_pick_model_title, models.size))
            .setSingleChoiceItems(items, checkedIndex) { dialog, which ->
                val selected = models[which]
                binding.etModelName.setText(selected)
                binding.etModelName.error = null
                saveConfigFromInputs()
                Toast.makeText(
                    this,
                    getString(R.string.toast_model_selected, selected),
                    Toast.LENGTH_SHORT
                ).show()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun observeStates() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    LogRepository.logs.collect { entries ->
                        logAdapter.submitList(entries) {
                            if (entries.isNotEmpty()) {
                                binding.rvLogs.scrollToPosition(entries.size - 1)
                            }
                        }
                        binding.tvEmptyLogs.isVisible = entries.isEmpty()
                    }
                }

                launch {
                    WeChatNotificationService.isConnected.collect {
                        refreshPermissionAndServiceStatus()
                    }
                }

                launch {
                    WeChatAccessibilityService.isConnected.collect { connected ->
                        applyAccessibilityStatus(connected)
                    }
                }

                launch {
                    KeepAliveForegroundService.isRunning.collect { running ->
                        applyKeepAliveStatus(running)
                    }
                }

                launch {
                    MemoryProfileRepository.profiles.collect { profiles ->
                        val enabledCount = profiles.count { it.enabled }
                        val longTermCount = profiles.count { it.longTermMemory.isNotBlank() }
                        binding.tvGroupsSummary.text = getString(
                            R.string.groups_summary_format,
                            profiles.size,
                            enabledCount,
                            longTermCount
                        )
                    }
                }

                launch {
                    MemoryProfileRepository.activeMemoryGroupCount.collect { count ->
                        binding.tvMemoryCount.text = getString(R.string.memory_count_format, count)
                    }
                }
            }
        }
    }

    private fun refreshPermissionAndServiceStatus() {
        val listenerGranted = isNotificationListenerEnabled()
        val listenerConnected = WeChatNotificationService.isConnected.value

        when {
            listenerConnected -> applyStatusPill(
                textView = binding.tvListenerStatus,
                textRes = R.string.status_listener_connected,
                textColorRes = R.color.status_ok,
                bgColorRes = R.color.status_ok_bg
            )

            listenerGranted -> {
                applyStatusPill(
                    textView = binding.tvListenerStatus,
                    textRes = R.string.status_listener_granted_reconnecting,
                    textColorRes = R.color.status_warn,
                    bgColorRes = R.color.status_warn_bg
                )
                try {
                    NotificationListenerService.requestRebind(
                        ComponentName(this, WeChatNotificationService::class.java)
                    )
                } catch (_: Exception) {
                }
            }

            else -> applyStatusPill(
                textView = binding.tvListenerStatus,
                textRes = R.string.status_listener_missing,
                textColorRes = R.color.status_error,
                bgColorRes = R.color.status_error_bg
            )
        }

        applyAccessibilityStatus(WeChatAccessibilityService.isConnected.value)
        applyKeepAliveStatus(KeepAliveForegroundService.isRunning.value)

        val postNotifGranted = isPostNotificationsGranted()
        if (postNotifGranted) {
            applyStatusPill(
                textView = binding.tvPostNotifStatus,
                textRes = R.string.status_post_notif_granted,
                textColorRes = R.color.status_ok,
                bgColorRes = R.color.status_ok_bg
            )
        } else {
            applyStatusPill(
                textView = binding.tvPostNotifStatus,
                textRes = R.string.status_post_notif_missing,
                textColorRes = R.color.status_warn,
                bgColorRes = R.color.status_warn_bg
            )
        }
        binding.btnRequestPostNotif.isEnabled = !postNotifGranted
    }

    private fun applyAccessibilityStatus(connected: Boolean) {
        if (connected) {
            applyStatusPill(
                textView = binding.tvAccessibilityStatus,
                textRes = R.string.status_accessibility_connected,
                textColorRes = R.color.status_ok,
                bgColorRes = R.color.status_ok_bg
            )
        } else {
            applyStatusPill(
                textView = binding.tvAccessibilityStatus,
                textRes = R.string.status_accessibility_missing,
                textColorRes = R.color.status_warn,
                bgColorRes = R.color.status_warn_bg
            )
        }
    }

    private fun applyKeepAliveStatus(running: Boolean) {
        if (running) {
            applyStatusPill(
                textView = binding.tvKeepAliveStatus,
                textRes = R.string.status_keepalive_running,
                textColorRes = R.color.status_ok,
                bgColorRes = R.color.status_ok_bg
            )
            binding.btnToggleKeepAlive.setText(R.string.btn_stop_keepalive)
        } else {
            applyStatusPill(
                textView = binding.tvKeepAliveStatus,
                textRes = R.string.status_keepalive_stopped,
                textColorRes = R.color.status_warn,
                bgColorRes = R.color.status_warn_bg
            )
            binding.btnToggleKeepAlive.setText(R.string.btn_start_keepalive)
        }
    }

    private fun applyStatusPill(
        textView: TextView,
        textRes: Int,
        textColorRes: Int,
        bgColorRes: Int
    ) {
        textView.setText(textRes)
        textView.setTextColor(ContextCompat.getColor(this, textColorRes))
        ViewCompat.setBackgroundTintList(
            textView,
            ColorStateList.valueOf(ContextCompat.getColor(this, bgColorRes))
        )
    }

    private fun isNotificationListenerEnabled(): Boolean {
        return NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)
    }

    private fun isPostNotificationsGranted(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun openSettingsSafely(intent: Intent, showToastOnFail: Boolean = true): Boolean {
        return try {
            startActivity(intent)
            true
        } catch (_: Exception) {
            if (showToastOnFail) {
                Toast.makeText(this, R.string.toast_cannot_open_settings, Toast.LENGTH_SHORT).show()
            }
            false
        }
    }
}
