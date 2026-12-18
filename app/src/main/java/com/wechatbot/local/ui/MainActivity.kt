package com.wechatbot.local.ui

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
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
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.tabs.TabLayout
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.wechatbot.local.R
import com.wechatbot.local.config.BotConfig
import com.wechatbot.local.config.ConfigRepository
import com.wechatbot.local.config.EmailConfig
import com.wechatbot.local.config.StandbyConfig
import com.wechatbot.local.databinding.ActivityMainBinding
import com.wechatbot.local.llm.LlmApiClient
import com.wechatbot.local.log.LogRepository
import com.wechatbot.local.memory.GroupMemoryStats
import com.wechatbot.local.memory.MemoryProfileRepository
import com.wechatbot.local.service.KeepAliveForegroundService
import com.wechatbot.local.standby.StandbyActivity
import com.wechatbot.local.standby.StandbyNewsRepository
import com.wechatbot.local.standby.StandbySessionController
import com.wechatbot.local.tools.EmailSender
import com.wechatbot.local.tools.ScheduledJob
import com.wechatbot.local.tools.ScheduledJobRunner
import com.wechatbot.local.tools.ScheduledJobScheduler
import com.wechatbot.local.tools.TodoAndToolsRepository
import com.wechatbot.local.tools.WebhookConfig
import com.wechatbot.local.wechat.GlobalReplyCoordinator
import com.wechatbot.local.wechat.WeChatAccessibilityService
import com.wechatbot.local.wechat.WeChatMediaStoreReader
import com.wechatbot.local.wechat.WeChatNotificationService
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var configRepository: ConfigRepository
    private val logAdapter = LogAdapter()
    private lateinit var groupsAdapter: GroupProfilesAdapter
    private var suppressSwitchCallback = false
    private var userManuallyToggledPermActions = false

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

    private val readMediaImagesLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val messageRes = if (granted) {
            R.string.toast_photo_perm_granted
        } else {
            R.string.toast_photo_perm_denied
        }
        Toast.makeText(this, messageRes, Toast.LENGTH_SHORT).show()
        refreshPermissionAndServiceStatus()
        refreshOverviewSummaries()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        configRepository = ConfigRepository(this)
        MemoryProfileRepository.init(this)
        TodoAndToolsRepository.init(this)
        MemoryProfileRepository.migrateLegacyWhitelistIfNeeded(configRepository.load())

        setupWindowInsets()
        setupBottomNavigation(savedInstanceState)
        setupSubTabs(savedInstanceState)
        setupGroupsRecyclerView()
        setupLogsRecyclerView()
        populateForms(configRepository.load())
        setupClickListeners()
        observeStates()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_SELECTED_NAV_ID, binding.bottomNav.selectedItemId)
        outState.putInt(KEY_TOOLS_SUB_TAB, binding.tabTools.toolsSubTabs.selectedTabPosition.coerceAtLeast(0))
        outState.putInt(KEY_CONFIG_SUB_TAB, binding.tabConfig.configSubTabs.selectedTabPosition.coerceAtLeast(0))
    }

    override fun onResume() {
        super.onResume()
        StandbySessionController.recordUserActivity()
        populateStandbyForm(configRepository.load().standbyConfig)
        refreshPermissionAndServiceStatus()
        refreshOverviewSummaries()
        val listenerGranted = isNotificationListenerEnabled()
        if (listenerGranted && configRepository.load().botEnabled && !KeepAliveForegroundService.isRunning.value) {
            KeepAliveForegroundService.start(this)
        }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        StandbySessionController.recordUserActivity()
    }

    private fun setupWindowInsets() {
        val headerBaseTop = binding.topHeaderBar.paddingTop
        val headerBaseLeft = binding.topHeaderBar.paddingLeft
        val headerBaseRight = binding.topHeaderBar.paddingRight
        val hostBaseLeft = binding.tabContentHost.paddingLeft
        val hostBaseRight = binding.tabContentHost.paddingRight

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())

            binding.topHeaderBar.setPadding(
                headerBaseLeft + bars.left,
                headerBaseTop + bars.top,
                headerBaseRight + bars.right,
                binding.topHeaderBar.paddingBottom
            )
            binding.tabContentHost.setPadding(
                hostBaseLeft + bars.left,
                binding.tabContentHost.paddingTop,
                hostBaseRight + bars.right,
                binding.tabContentHost.paddingBottom
            )
            binding.bottomNav.isVisible = !imeVisible
            binding.rootContainer.setPadding(
                0,
                0,
                0,
                if (imeVisible) ime.bottom else 0
            )
            insets
        }
    }

    private fun setupBottomNavigation(savedInstanceState: Bundle?) {
        binding.bottomNav.setOnItemSelectedListener { item ->
            showMainTab(item.itemId)
            true
        }
        val restoredNavId = savedInstanceState?.getInt(KEY_SELECTED_NAV_ID, R.id.nav_overview)
            ?: R.id.nav_overview
        if (binding.bottomNav.selectedItemId != restoredNavId) {
            binding.bottomNav.selectedItemId = restoredNavId
        }
        showMainTab(restoredNavId)
    }

    private fun showMainTab(tabId: Int) {
        binding.tabOverview.root.isVisible = tabId == R.id.nav_overview
        binding.tabGroups.root.isVisible = tabId == R.id.nav_groups
        binding.tabTools.root.isVisible = tabId == R.id.nav_tools
        binding.tabConfig.root.isVisible = tabId == R.id.nav_config
        binding.tabLogs.root.isVisible = tabId == R.id.nav_logs

        if (tabId == R.id.nav_logs && logAdapter.itemCount > 0) {
            binding.tabLogs.rvLogs.scrollToPosition(logAdapter.itemCount - 1)
        }
    }

    private fun setupSubTabs(savedInstanceState: Bundle?) {
        binding.tabTools.toolsSubTabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                val pos = tab.position
                binding.tabTools.paneToolSchedules.isVisible = pos == 0
                binding.tabTools.paneToolEmail.isVisible = pos == 1
                binding.tabTools.paneToolWebhooks.isVisible = pos == 2
            }

            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })

        binding.tabConfig.configSubTabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                val pos = tab.position
                binding.tabConfig.paneConfigModel.isVisible = pos == 0
                binding.tabConfig.paneConfigTriggerSearch.isVisible = pos == 1
                binding.tabConfig.paneConfigPersona.isVisible = pos == 2
                binding.tabConfig.paneConfigStandby.isVisible = pos == 3
            }

            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })

        val restoredToolsSub = savedInstanceState?.getInt(KEY_TOOLS_SUB_TAB, 0) ?: 0
        binding.tabTools.toolsSubTabs.getTabAt(restoredToolsSub)?.select()
        val restoredConfigSub = savedInstanceState?.getInt(KEY_CONFIG_SUB_TAB, 0) ?: 0
        binding.tabConfig.configSubTabs.getTabAt(restoredConfigSub)?.select()
    }

    private fun setupGroupsRecyclerView() {
        groupsAdapter = GroupProfilesAdapter(
            onClick = { profile ->
                openProfileDetail(profile.groupId)
            },
            onToggleEnabled = { profile, enabled ->
                MemoryProfileRepository.setGroupEnabled(profile.groupId, enabled)
                LogRepository.info(
                    if (enabled) {
                        "已启用群 [${profile.displayName}] 自动回复与旁听"
                    } else {
                        "已停用群 [${profile.displayName}] 自动回复"
                    }
                )
            }
        )

        binding.tabGroups.rvGroups.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = groupsAdapter
        }
    }

    private fun setupLogsRecyclerView() {
        binding.tabLogs.rvLogs.apply {
            layoutManager = LinearLayoutManager(this@MainActivity).apply {
                stackFromEnd = true
            }
            adapter = logAdapter
            itemAnimator = null
        }
    }

    private fun populateForms(config: BotConfig) {
        suppressSwitchCallback = true
        binding.switchBotEnabled.isChecked = config.botEnabled
        binding.tabGroups.switchAllowNewGroups.isChecked = config.defaultAllowNewGroups
        binding.tabConfig.switchWebSearchEnabled.isChecked = config.webSearchEnabled
        binding.tabConfig.switchQuotedImageVisionEnabled.isChecked = config.quotedImageVisionEnabled
        binding.tabConfig.switchRequireOwnerConfirmJobs.isChecked = config.requireOwnerConfirmForScheduledJobs
        binding.tabConfig.switchSmartRoutingEnabled.isChecked = config.smartRoutingEnabled
        binding.tabConfig.switchAckBeforeDeepEnabled.isChecked = config.ackBeforeDeepEnabled
        suppressSwitchCallback = false

        binding.tabConfig.etApiBaseUrl.setText(config.apiBaseUrl)
        binding.tabConfig.etApiKey.setText(config.apiKey)
        binding.tabConfig.etModelName.setText(config.modelName)
        binding.tabConfig.etFastModelName.setText(config.fastModelName)
        binding.tabConfig.etSummaryModelName.setText(config.summaryModelName)
        binding.tabConfig.etTriggerKeywords.setText(config.triggerKeywordsRaw)
        binding.tabConfig.etSearchApiKey.setText(config.searchApiKey)
        binding.tabConfig.etOwnerNames.setText(config.ownerNamesRaw)
        binding.tabConfig.etSystemPrompt.setText(config.systemPrompt)

        populateStandbyForm(config.standbyConfig)
        populateEmailForm(config.emailConfig)
        refreshOverviewSummaries()
    }

    private fun populateStandbyForm(standby: StandbyConfig) {
        binding.tabConfig.etStandbyIdleMinutes.setText(standby.idleTimeoutMinutes.toString())
        when (standby.normalizedMode()) {
            StandbyConfig.MODE_PARTICLES_CLOCK -> binding.tabConfig.rgStandbyMode.check(R.id.rbStandbyClock)
            StandbyConfig.MODE_ULTRA_DIM -> binding.tabConfig.rgStandbyMode.check(R.id.rbStandbyUltraDim)
            else -> binding.tabConfig.rgStandbyMode.check(R.id.rbStandbyNews)
        }
        val channels = standby.channels()
        binding.tabConfig.cbStandbyAiTech.isChecked = StandbyConfig.CHANNEL_AI_TECH in channels
        binding.tabConfig.cbStandbyFinance.isChecked = StandbyConfig.CHANNEL_FINANCE in channels
        binding.tabConfig.cbStandbyWorld.isChecked = StandbyConfig.CHANNEL_WORLD in channels
        binding.tabConfig.etStandbyCustomKeywords.setText(standby.customKeywords)
        binding.tabConfig.etStandbySlideInterval.setText(standby.slideIntervalSec.toString())
        binding.tabConfig.etStandbyBrightness.setText(standby.brightnessPercent.toString())
        binding.tabConfig.switchStandbyAutoReturn.isChecked = standby.autoReturnAfterReply
        binding.tabConfig.switchStandbyNightDim.isChecked = standby.nightAutoUltraDim
    }

    private fun populateEmailForm(email: EmailConfig) {
        binding.tabTools.switchEmailEnabled.isChecked = email.enabled
        val isResend = email.provider.equals(EmailConfig.PROVIDER_RESEND, ignoreCase = true)
        binding.tabTools.switchEmailUseResend.isChecked = isResend
        binding.tabTools.llSmtpFields.isVisible = !isResend

        binding.tabTools.etSmtpHost.setText(email.smtpHost)
        binding.tabTools.etSmtpPort.setText(email.smtpPort.toString())
        binding.tabTools.switchSmtpSsl.isChecked = email.smtpUseSsl
        binding.tabTools.etEmailUsername.setText(email.username)
        binding.tabTools.etEmailSecret.setText(email.passwordOrApiKey)
        binding.tabTools.etEmailFrom.setText(email.fromAddress)
        binding.tabTools.etEmailDefaultTo.setText(email.defaultRecipient)
    }

    private fun setupClickListeners() {
        // Header master switch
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

        // Overview tab
        binding.tabOverview.btnTogglePermActions.setOnClickListener {
            userManuallyToggledPermActions = true
            val nextVisible = !binding.tabOverview.llPermissionActions.isVisible
            setPermActionsVisible(nextVisible)
        }
        binding.tabOverview.btnNotificationSettings.setOnClickListener {
            openSettingsSafely(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        binding.tabOverview.btnAccessibilitySettings.setOnClickListener {
            openSettingsSafely(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        binding.tabOverview.btnRequestPostNotif.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                postNotificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                Toast.makeText(this, R.string.toast_post_notif_granted, Toast.LENGTH_SHORT).show()
                refreshPermissionAndServiceStatus()
            }
        }
        binding.tabOverview.btnBatterySettings.setOnClickListener {
            val batteryIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            if (!openSettingsSafely(batteryIntent, showToastOnFail = false)) {
                val appDetailsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", packageName, null)
                }
                openSettingsSafely(appDetailsIntent)
            }
        }
        binding.tabOverview.btnToggleKeepAlive.setOnClickListener {
            if (KeepAliveForegroundService.isRunning.value) {
                KeepAliveForegroundService.stop(this)
                LogRepository.info("已手动停止前台保活服务")
            } else {
                KeepAliveForegroundService.start(this)
            }
        }
        binding.tabOverview.btnQuickGoGroups.setOnClickListener {
            binding.bottomNav.selectedItemId = R.id.nav_groups
        }
        binding.tabOverview.btnQuickGoTools.setOnClickListener {
            binding.bottomNav.selectedItemId = R.id.nav_tools
        }
        binding.tabOverview.btnQuickGoLogs.setOnClickListener {
            binding.bottomNav.selectedItemId = R.id.nav_logs
        }
        binding.tabConfig.btnEnterStandby.setOnClickListener {
            val savedStandby = readStandbyConfigFromInputs()
            configRepository.saveStandbyConfig(savedStandby)
            StandbyNewsRepository.clearCache()
            startActivity(StandbyActivity.createLaunchIntent(this))
        }

        // Groups tab
        binding.tabGroups.switchAllowNewGroups.setOnCheckedChangeListener { _, isChecked ->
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
        binding.tabGroups.btnAddGroup.setOnClickListener {
            showAddGroupDialog()
        }

        // Tools tab
        binding.tabTools.btnAddJob.setOnClickListener {
            showAddScheduledJobDialog()
        }
        binding.tabTools.switchEmailUseResend.setOnCheckedChangeListener { _, isResend ->
            binding.tabTools.llSmtpFields.isVisible = !isResend
        }
        binding.tabTools.btnSaveEmail.setOnClickListener {
            val saved = saveEmailFromInputs()
            refreshOverviewSummaries()
            Toast.makeText(this, R.string.toast_email_saved, Toast.LENGTH_SHORT).show()
            LogRepository.info("已保存邮件配置：enabled=${saved.enabled}, provider=${saved.provider}")
        }
        binding.tabTools.btnTestEmail.setOnClickListener {
            sendTestEmail()
        }
        binding.tabTools.btnAddWebhook.setOnClickListener {
            showAddWebhookDialog()
        }

        // Config tab
        binding.tabConfig.switchWebSearchEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchCallback) return@setOnCheckedChangeListener
            configRepository.setWebSearchEnabled(isChecked)
            refreshOverviewSummaries()
            LogRepository.info(
                if (isChecked) "已开启实时联网搜索（Web Search）" else "已关闭实时联网搜索（Web Search）"
            )
        }
        binding.tabConfig.switchQuotedImageVisionEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (suppressSwitchCallback) return@setOnCheckedChangeListener
            configRepository.setQuotedImageVisionEnabled(isChecked)
            refreshOverviewSummaries()
            LogRepository.info(
                if (isChecked) "已开启引用图片识别（无障碍保存 + MediaStore 读取）" else "已关闭引用图片识别"
            )
        }
        binding.tabConfig.btnGrantPhotoPermission.setOnClickListener {
            if (WeChatMediaStoreReader.hasReadMediaPermission(this)) {
                Toast.makeText(this, R.string.toast_photo_perm_granted, Toast.LENGTH_SHORT).show()
            } else {
                readMediaImagesLauncher.launch(WeChatMediaStoreReader.requiredPermission())
            }
        }
        binding.tabConfig.btnFetchModels.setOnClickListener {
            fetchModelsFromInputs(forFastModel = false)
        }
        binding.tabConfig.btnFetchFastModels.setOnClickListener {
            fetchModelsFromInputs(forFastModel = true)
        }
        binding.tabConfig.btnSaveConfig.setOnClickListener {
            saveConfigFromInputs()
        }
        binding.tabConfig.btnResetDefaults.setOnClickListener {
            val defaults = configRepository.resetDefaults()
            populateForms(defaults)
            binding.tabConfig.etApiBaseUrl.error = null
            binding.tabConfig.etModelName.error = null
            Toast.makeText(this, R.string.toast_config_reset, Toast.LENGTH_SHORT).show()
            LogRepository.info("已恢复默认全局配置")
        }

        // Logs tab
        binding.tabLogs.btnClearMemory.setOnClickListener {
            MemoryProfileRepository.clearAllGroupsRecentMemory()
            Toast.makeText(this, R.string.toast_memory_cleared, Toast.LENGTH_SHORT).show()
            LogRepository.info("已手动清空全部群的近期对话和旁听记忆（长期记忆保留）")
        }
        binding.tabLogs.btnClearLogs.setOnClickListener {
            LogRepository.clear()
        }
    }

    private fun saveConfigFromInputs() {
        val rawUrl = binding.tabConfig.etApiBaseUrl.text?.toString()?.trim().orEmpty()
        val normalizedUrl = LlmApiClient.normalizeEndpointUrl(rawUrl)
        if (!normalizedUrl.startsWith("https://", ignoreCase = true) ||
            normalizedUrl.toHttpUrlOrNull() == null
        ) {
            binding.tabConfig.etApiBaseUrl.error = getString(R.string.toast_invalid_url)
            binding.tabConfig.configSubTabs.getTabAt(0)?.select()
            Toast.makeText(this, R.string.toast_invalid_url, Toast.LENGTH_SHORT).show()
            return
        }
        binding.tabConfig.etApiBaseUrl.error = null

        val modelName = binding.tabConfig.etModelName.text?.toString()?.trim().orEmpty()
        if (modelName.isEmpty()) {
            binding.tabConfig.etModelName.error = getString(R.string.toast_empty_model)
            binding.tabConfig.configSubTabs.getTabAt(0)?.select()
            Toast.makeText(this, R.string.toast_empty_model, Toast.LENGTH_SHORT).show()
            return
        }
        binding.tabConfig.etModelName.error = null

        val triggerKeywordsRaw = binding.tabConfig.etTriggerKeywords.text?.toString()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: BotConfig.DEFAULT_TRIGGER_KEYWORDS
        binding.tabConfig.etTriggerKeywords.setText(triggerKeywordsRaw)

        val existing = configRepository.load()
        val updatedStandby = readStandbyConfigFromInputs()
        val newConfig = BotConfig(
            apiBaseUrl = rawUrl,
            apiKey = binding.tabConfig.etApiKey.text?.toString()?.trim().orEmpty(),
            modelName = modelName,
            fastModelName = binding.tabConfig.etFastModelName.text?.toString()?.trim().orEmpty(),
            smartRoutingEnabled = binding.tabConfig.switchSmartRoutingEnabled.isChecked,
            ackBeforeDeepEnabled = binding.tabConfig.switchAckBeforeDeepEnabled.isChecked,
            summaryModelName = binding.tabConfig.etSummaryModelName.text?.toString()?.trim().orEmpty(),
            triggerKeywordsRaw = triggerKeywordsRaw,
            ownerNamesRaw = binding.tabConfig.etOwnerNames.text?.toString()?.trim().orEmpty(),
            requireOwnerConfirmForScheduledJobs = binding.tabConfig.switchRequireOwnerConfirmJobs.isChecked,
            groupWhitelistRaw = existing.groupWhitelistRaw,
            systemPrompt = binding.tabConfig.etSystemPrompt.text?.toString()?.trim().orEmpty(),
            botEnabled = binding.switchBotEnabled.isChecked,
            defaultAllowNewGroups = binding.tabGroups.switchAllowNewGroups.isChecked,
            webSearchEnabled = binding.tabConfig.switchWebSearchEnabled.isChecked,
            quotedImageVisionEnabled = binding.tabConfig.switchQuotedImageVisionEnabled.isChecked,
            searchApiKey = binding.tabConfig.etSearchApiKey.text?.toString()?.trim().orEmpty(),
            urlFetchEnabled = existing.urlFetchEnabled,
            emailConfig = existing.emailConfig,
            standbyConfig = updatedStandby
        )
        configRepository.save(newConfig)
        StandbyNewsRepository.clearCache()
        populateStandbyForm(updatedStandby)
        refreshOverviewSummaries()

        Toast.makeText(this, R.string.toast_config_saved, Toast.LENGTH_SHORT).show()
        val fastNote = if (newConfig.isDualModelOrchestrationActive(newConfig.modelName)) {
            "，快模=${newConfig.fastModelName}(分流=${if (newConfig.smartRoutingEnabled) "开" else "关"}/5s安抚=${if (newConfig.ackBeforeDeepEnabled) "开" else "关"})"
        } else {
            ""
        }
        LogRepository.info(
            "已保存配置：model=${newConfig.modelName}$fastNote，触发词=${newConfig.triggerKeywords().joinToString("、")}，待机无操作=${updatedStandby.idleTimeoutMinutes}分钟"
        )
    }

    private fun readStandbyConfigFromInputs(): StandbyConfig {
        val mode = when (binding.tabConfig.rgStandbyMode.checkedRadioButtonId) {
            R.id.rbStandbyClock -> StandbyConfig.MODE_PARTICLES_CLOCK
            R.id.rbStandbyUltraDim -> StandbyConfig.MODE_ULTRA_DIM
            else -> StandbyConfig.MODE_NEWS_PARTICLES
        }
        val channels = buildList {
            if (binding.tabConfig.cbStandbyAiTech.isChecked) add(StandbyConfig.CHANNEL_AI_TECH)
            if (binding.tabConfig.cbStandbyFinance.isChecked) add(StandbyConfig.CHANNEL_FINANCE)
            if (binding.tabConfig.cbStandbyWorld.isChecked) add(StandbyConfig.CHANNEL_WORLD)
        }.ifEmpty { listOf(StandbyConfig.CHANNEL_AI_TECH, StandbyConfig.CHANNEL_FINANCE) }

        val idleMinutes = binding.tabConfig.etStandbyIdleMinutes.text?.toString()?.trim()?.toIntOrNull()
            ?.coerceIn(0, 120) ?: StandbyConfig.DEFAULT_IDLE_TIMEOUT_MINUTES
        val intervalSec = binding.tabConfig.etStandbySlideInterval.text?.toString()?.trim()?.toIntOrNull()
            ?.coerceIn(8, 60) ?: StandbyConfig.DEFAULT_SLIDE_INTERVAL_SEC
        val brightnessPct = binding.tabConfig.etStandbyBrightness.text?.toString()?.trim()?.toIntOrNull()
            ?.coerceIn(3, 45) ?: StandbyConfig.DEFAULT_BRIGHTNESS_PERCENT

        return StandbyConfig(
            mode = mode,
            autoReturnAfterReply = binding.tabConfig.switchStandbyAutoReturn.isChecked,
            idleTimeoutMinutes = idleMinutes,
            brightnessPercent = brightnessPct,
            nightAutoUltraDim = binding.tabConfig.switchStandbyNightDim.isChecked,
            channelsCsv = channels.joinToString(","),
            customKeywords = binding.tabConfig.etStandbyCustomKeywords.text?.toString()?.trim().orEmpty(),
            slideIntervalSec = intervalSec
        )
    }

    private fun saveEmailFromInputs(): EmailConfig {
        val useResend = binding.tabTools.switchEmailUseResend.isChecked
        val port = binding.tabTools.etSmtpPort.text?.toString()?.trim()?.toIntOrNull() ?: 465
        val emailConfig = EmailConfig(
            enabled = binding.tabTools.switchEmailEnabled.isChecked,
            provider = if (useResend) EmailConfig.PROVIDER_RESEND else EmailConfig.PROVIDER_SMTP,
            smtpHost = binding.tabTools.etSmtpHost.text?.toString()?.trim().orEmpty(),
            smtpPort = port.coerceIn(1, 65535),
            smtpUseSsl = binding.tabTools.switchSmtpSsl.isChecked,
            username = binding.tabTools.etEmailUsername.text?.toString()?.trim().orEmpty(),
            passwordOrApiKey = binding.tabTools.etEmailSecret.text?.toString()?.trim().orEmpty(),
            fromAddress = binding.tabTools.etEmailFrom.text?.toString()?.trim().orEmpty(),
            defaultRecipient = binding.tabTools.etEmailDefaultTo.text?.toString()?.trim().orEmpty()
        )
        configRepository.saveEmailConfig(emailConfig)
        return emailConfig
    }

    private fun sendTestEmail() {
        val emailConfig = saveEmailFromInputs()
        val targetTo = emailConfig.defaultRecipient.ifBlank { emailConfig.effectiveFromAddress() }
        if (targetTo.isBlank()) {
            Toast.makeText(this, R.string.toast_email_missing_recipient, Toast.LENGTH_SHORT).show()
            return
        }

        binding.tabTools.btnTestEmail.isEnabled = false
        binding.tabTools.btnTestEmail.setText(R.string.btn_testing_email)
        lifecycleScope.launch {
            try {
                val res = EmailSender.sendEmail(
                    config = emailConfig.copy(enabled = true),
                    to = targetTo,
                    subject = "[WePiBridge] 测试邮件",
                    bodyText = "这是一封来自 Pixel 本地 WePiBridge 的测试邮件。收到此邮件说明发件通道已正常工作。"
                )
                res.onSuccess { msg ->
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                    LogRepository.success("测试邮件发送成功：$msg")
                }.onFailure { err ->
                    val reason = err.message ?: err.javaClass.simpleName
                    Toast.makeText(this@MainActivity, "测试失败：$reason", Toast.LENGTH_LONG).show()
                    LogRepository.error("测试邮件失败：$reason")
                }
            } finally {
                binding.tabTools.btnTestEmail.isEnabled = true
                binding.tabTools.btnTestEmail.setText(R.string.btn_test_email)
            }
        }
    }

    private fun fetchModelsFromInputs(forFastModel: Boolean = false) {
        val rawUrl = binding.tabConfig.etApiBaseUrl.text?.toString()?.trim().orEmpty()
        val modelsUrl = LlmApiClient.deriveModelsUrl(rawUrl)
        if (!modelsUrl.startsWith("https://", ignoreCase = true) ||
            modelsUrl.toHttpUrlOrNull() == null
        ) {
            binding.tabConfig.etApiBaseUrl.error = getString(R.string.toast_invalid_url)
            Toast.makeText(this, R.string.toast_invalid_url, Toast.LENGTH_SHORT).show()
            return
        }
        binding.tabConfig.etApiBaseUrl.error = null

        val apiKey = binding.tabConfig.etApiKey.text?.toString()?.trim().orEmpty()
        if (apiKey.isEmpty()) {
            binding.tabConfig.etApiKey.error = getString(R.string.toast_missing_api_key)
            Toast.makeText(this, R.string.toast_missing_api_key, Toast.LENGTH_SHORT).show()
            return
        }
        binding.tabConfig.etApiKey.error = null

        val targetBtn = if (forFastModel) binding.tabConfig.btnFetchFastModels else binding.tabConfig.btnFetchModels
        val idleLabelRes = if (forFastModel) R.string.btn_fetch_fast_models else R.string.btn_fetch_models
        targetBtn.isEnabled = false
        targetBtn.setText(R.string.btn_fetching_models)
        LogRepository.info("正在拉取模型列表：$modelsUrl")

        lifecycleScope.launch {
            try {
                val result = LlmApiClient.fetchModels(rawUrl, apiKey)
                result.onSuccess { models ->
                    LogRepository.success(
                        "拉取模型列表成功（共 ${models.size} 个）：${models.joinToString(", ")}"
                    )
                    showModelPickerDialog(models, forFastModel)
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
                targetBtn.isEnabled = true
                targetBtn.setText(idleLabelRes)
            }
        }
    }

    private fun showModelPickerDialog(models: List<String>, forFastModel: Boolean = false) {
        if (isFinishing || isDestroyed) return
        val targetField = if (forFastModel) binding.tabConfig.etFastModelName else binding.tabConfig.etModelName
        val currentModel = targetField.text?.toString()?.trim().orEmpty()
        val checkedIndex = models.indexOfFirst { it.equals(currentModel, ignoreCase = true) }
        val items = models.toTypedArray()
        val titleRes = if (forFastModel) R.string.dialog_pick_fast_model_title else R.string.dialog_pick_model_title

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(getString(titleRes, models.size))
            .setSingleChoiceItems(items, checkedIndex) { dialog, which ->
                val selected = models[which]
                targetField.setText(selected)
                targetField.error = null
                saveConfigFromInputs()
                val toastRes = if (forFastModel) R.string.toast_fast_model_selected else R.string.toast_model_selected
                Toast.makeText(
                    this,
                    getString(toastRes, selected),
                    Toast.LENGTH_SHORT
                ).show()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)

        if (forFastModel) {
            builder.setNeutralButton(R.string.btn_clear_fast_model) { _, _ ->
                binding.tabConfig.etFastModelName.setText("")
                saveConfigFromInputs()
                Toast.makeText(this, R.string.toast_fast_model_cleared, Toast.LENGTH_SHORT).show()
            }
        }
        builder.show()
    }

    private fun observeStates() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    LogRepository.logs.collect { entries ->
                        logAdapter.submitList(entries) {
                            if (entries.isNotEmpty() && binding.tabLogs.root.isVisible) {
                                binding.tabLogs.rvLogs.scrollToPosition(entries.size - 1)
                            }
                        }
                        binding.tabLogs.tvEmptyLogs.isVisible = entries.isEmpty()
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
                        updateProgressivePermActionsDefault()
                    }
                }

                launch {
                    KeepAliveForegroundService.isRunning.collect { running ->
                        applyKeepAliveStatus(running)
                        updateProgressivePermActionsDefault()
                    }
                }

                launch {
                    WeChatNotificationService.totalRepliesSent.collect {
                        refreshOverviewSummaries()
                    }
                }

                launch {
                    combine(
                        MemoryProfileRepository.profiles,
                        MemoryProfileRepository.memoryStatsMap
                    ) { profiles, statsMap ->
                        profiles.map { profile ->
                            GroupProfileItem(
                                profile = profile,
                                stats = statsMap[profile.groupId]
                                    ?: GroupMemoryStats(0, 0, profile.longTermMemory.length)
                            )
                        }
                    }.collect { items ->
                        groupsAdapter.submitList(items)
                        binding.tabGroups.tvEmptyGroups.isVisible = items.isEmpty()
                        refreshOverviewSummaries()
                    }
                }

                launch {
                    MemoryProfileRepository.activeMemoryGroupCount.collect { count ->
                        binding.tabLogs.tvMemoryCount.text = getString(R.string.memory_count_format, count)
                    }
                }

                launch {
                    TodoAndToolsRepository.scheduledJobs.collect { jobs ->
                        renderScheduledJobs(jobs)
                        refreshOverviewSummaries()
                    }
                }

                launch {
                    TodoAndToolsRepository.webhooks.collect { hooks ->
                        renderWebhooks(hooks)
                        refreshOverviewSummaries()
                    }
                }
            }
        }

        // Foreground in-app inactivity monitor: auto-enter OLED Standby after configured idle minutes.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (isActive) {
                    delay(10_000L)
                    val standbyCfg = configRepository.load().standbyConfig
                    if (GlobalReplyCoordinator.dispatchQueue.pendingCount.value == 0 &&
                        StandbySessionController.isIdleTimeoutReached(standbyCfg)
                    ) {
                        LogRepository.info(
                            "无操作满 ${standbyCfg.idleTimeoutMinutes} 分钟，自动进入 OLED 防烧屏待机台"
                        )
                        startActivity(StandbyActivity.createLaunchIntent(this@MainActivity))
                    }
                }
            }
        }
    }

    private fun refreshOverviewSummaries() {
        val config = configRepository.load()
        val profiles = MemoryProfileRepository.profiles.value
        val enabledGroups = profiles.count { it.enabled }
        val longTermGroups = profiles.count { it.longTermMemory.isNotBlank() }
        val allJobs = TodoAndToolsRepository.scheduledJobs.value
        val enabledJobs = allJobs.count { it.enabled && !it.isPendingApproval() }
        val pendingJobs = allJobs.count { it.isPendingApproval() }
        val enabledHooks = TodoAndToolsRepository.webhooks.value.count { it.enabled }
        val emailStatus = if (config.emailConfig.isConfigured()) "已就绪" else "未配置"
        val searchLabel = if (config.webSearchEnabled) "开" else "关"
        val visionLabel = when {
            !config.quotedImageVisionEnabled -> "关"
            WeChatMediaStoreReader.hasReadMediaPermission(this) -> "开"
            else -> "缺相册权限"
        }
        val sentCount = WeChatNotificationService.totalRepliesSent.value

        val fastSegment = if (config.isDualModelOrchestrationActive(config.modelName)) {
            " · 快模：${config.fastModelName.trim()}"
        } else {
            ""
        }
        binding.tabOverview.tvOverviewModel.text =
            "主模型：${config.modelName}$fastSegment · 联网：$searchLabel · 引用识图：$visionLabel · 已回复：$sentCount 条"
        binding.tabOverview.tvGroupsSummary.text = getString(
            R.string.groups_summary_format,
            profiles.size,
            enabledGroups,
            longTermGroups
        )
        val pendingSuffix = if (pendingJobs > 0) " · 待确认 $pendingJobs 个" else ""
        binding.tabOverview.tvToolsSummary.text = getString(
            R.string.tools_summary_format,
            enabledJobs,
            emailStatus,
            enabledHooks
        ) + pendingSuffix
    }

    private fun refreshPermissionAndServiceStatus() {
        val listenerGranted = isNotificationListenerEnabled()
        val listenerConnected = WeChatNotificationService.isConnected.value

        when {
            listenerConnected -> applyStatusPill(
                textView = binding.tabOverview.tvListenerStatus,
                textRes = R.string.status_listener_connected,
                textColorRes = R.color.status_ok,
                bgColorRes = R.color.status_ok_bg
            )

            listenerGranted -> {
                applyStatusPill(
                    textView = binding.tabOverview.tvListenerStatus,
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
                textView = binding.tabOverview.tvListenerStatus,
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
                textView = binding.tabOverview.tvPostNotifStatus,
                textRes = R.string.status_post_notif_granted,
                textColorRes = R.color.status_ok,
                bgColorRes = R.color.status_ok_bg
            )
        } else {
            applyStatusPill(
                textView = binding.tabOverview.tvPostNotifStatus,
                textRes = R.string.status_post_notif_missing,
                textColorRes = R.color.status_warn,
                bgColorRes = R.color.status_warn_bg
            )
        }
        binding.tabOverview.btnRequestPostNotif.isEnabled = !postNotifGranted

        val photoGranted = WeChatMediaStoreReader.hasReadMediaPermission(this)
        binding.tabConfig.btnGrantPhotoPermission.setText(
            if (photoGranted) R.string.btn_photo_permission_granted else R.string.btn_grant_photo_permission
        )
        binding.tabConfig.btnGrantPhotoPermission.isEnabled = !photoGranted

        updateProgressivePermActionsDefault()
    }

    private fun updateProgressivePermActionsDefault() {
        if (userManuallyToggledPermActions) return
        val allReady = WeChatNotificationService.isConnected.value &&
            WeChatAccessibilityService.isConnected.value &&
            KeepAliveForegroundService.isRunning.value &&
            isPostNotificationsGranted()
        setPermActionsVisible(!allReady)
    }

    private fun setPermActionsVisible(visible: Boolean) {
        binding.tabOverview.llPermissionActions.isVisible = visible
        binding.tabOverview.btnTogglePermActions.setText(
            if (visible) R.string.btn_perm_actions_hide else R.string.btn_perm_actions_show
        )
    }

    private fun applyAccessibilityStatus(connected: Boolean) {
        if (connected) {
            applyStatusPill(
                textView = binding.tabOverview.tvAccessibilityStatus,
                textRes = R.string.status_accessibility_connected,
                textColorRes = R.color.status_ok,
                bgColorRes = R.color.status_ok_bg
            )
        } else {
            applyStatusPill(
                textView = binding.tabOverview.tvAccessibilityStatus,
                textRes = R.string.status_accessibility_missing,
                textColorRes = R.color.status_warn,
                bgColorRes = R.color.status_warn_bg
            )
        }
    }

    private fun applyKeepAliveStatus(running: Boolean) {
        if (running) {
            applyStatusPill(
                textView = binding.tabOverview.tvKeepAliveStatus,
                textRes = R.string.status_keepalive_running,
                textColorRes = R.color.status_ok,
                bgColorRes = R.color.status_ok_bg
            )
            binding.tabOverview.btnToggleKeepAlive.setText(R.string.btn_stop_keepalive)
        } else {
            applyStatusPill(
                textView = binding.tabOverview.tvKeepAliveStatus,
                textRes = R.string.status_keepalive_stopped,
                textColorRes = R.color.status_warn,
                bgColorRes = R.color.status_warn_bg
            )
            binding.tabOverview.btnToggleKeepAlive.setText(R.string.btn_start_keepalive)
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

    // ---- Groups Dialog & Detail Navigation ----

    private fun showAddGroupDialog() {
        val inputLayout = TextInputLayout(
            this,
            null,
            com.google.android.material.R.attr.textInputOutlinedStyle
        ).apply {
            hint = getString(R.string.dialog_add_group_hint)
        }
        val editText = TextInputEditText(inputLayout.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            isSingleLine = true
        }
        inputLayout.addView(editText)

        val dp = resources.displayMetrics.density
        val container = FrameLayout(this).apply {
            setPadding((20 * dp).toInt(), (12 * dp).toInt(), (20 * dp).toInt(), (4 * dp).toInt())
            addView(inputLayout)
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_add_group_title)
            .setView(container)
            .setPositiveButton(R.string.btn_confirm_add) { _, _ ->
                val name = editText.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) {
                    Toast.makeText(this, R.string.toast_group_name_empty, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val (profile, created) = MemoryProfileRepository.createManualProfile(name, enabled = true)
                if (!created) {
                    Toast.makeText(this, R.string.toast_group_exists_opened, Toast.LENGTH_SHORT).show()
                } else {
                    LogRepository.info("手动添加群 Profile：[$name]")
                }
                openProfileDetail(profile.groupId)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openProfileDetail(groupId: String) {
        startActivity(
            Intent(this, GroupProfileDetailActivity::class.java).apply {
                putExtra(GroupProfileDetailActivity.EXTRA_GROUP_ID, groupId)
            }
        )
    }

    // ---- Tools Rendering & Dialogs (Inline inside Tools Tab) ----

    private fun renderScheduledJobs(jobs: List<ScheduledJob>) {
        binding.tabTools.tvEmptyJobs.isVisible = jobs.isEmpty()
        binding.tabTools.llScheduledJobsContainer.removeAllViews()
        val dp = resources.displayMetrics.density

        for (job in jobs) {
            val card = MaterialCardView(this).apply {
                radius = 12 * dp
                strokeWidth = (1 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * dp).toInt() }
            }

            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val isPending = job.isPendingApproval()
            val pendingPrefix = if (isPending) "[待机主确认 #${job.id}] " else ""
            val tvTitle = TextView(this).apply {
                text = "$pendingPrefix${job.name}（${job.formatScheduleLabel()}）"
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                if (isPending) {
                    setTextColor(getColor(R.color.status_warn))
                }
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val sw = MaterialSwitch(this).apply {
                isChecked = job.enabled && !isPending
                setOnCheckedChangeListener { _, checked ->
                    if (checked && isPending) {
                        TodoAndToolsRepository.approveJob(job.id)
                    } else {
                        TodoAndToolsRepository.setJobEnabled(job.id, checked)
                    }
                    ScheduledJobScheduler.scheduleNextAlarm(this@MainActivity)
                }
            }
            topRow.addView(tvTitle)
            topRow.addView(sw)

            val actionLabel = when (job.actionType) {
                ScheduledJob.ACTION_DIRECT_TEXT -> "纯文本提醒"
                ScheduledJob.ACTION_TODO_DIGEST -> "群待办播报"
                else -> "AI 调研/生成"
            }
            val requesterNote = if (job.requestedBy.isNotBlank()) " · 发起人:${job.requestedBy}" else ""
            val emailNote = if (job.alsoSendEmailTo.isNotBlank()) " · 抄送:${job.alsoSendEmailTo}" else ""
            val lastNote = if (job.lastResult.isNotBlank()) "\n上次结果：${job.lastResult}" else ""
            val tvMeta = TextView(this).apply {
                text = "目标群：${job.groupName} · 类型：$actionLabel$requesterNote$emailNote\n内容：${job.payload.take(70)}$lastNote"
                textSize = 12f
                setPadding(0, (4 * dp).toInt(), 0, (6 * dp).toInt())
            }

            val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            if (isPending) {
                val btnApprove = MaterialButton(this).apply {
                    text = getString(R.string.btn_approve_job)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = (8 * dp).toInt() }
                    setOnClickListener {
                        TodoAndToolsRepository.approveJob(job.id)
                        ScheduledJobScheduler.scheduleNextAlarm(this@MainActivity)
                        Toast.makeText(this@MainActivity, R.string.toast_job_approved, Toast.LENGTH_SHORT).show()
                        LogRepository.success("机主已在 App 中批准并挂起定时任务 #${job.id}: ${job.name}")
                    }
                }
                btnRow.addView(btnApprove)
            }
            val btnRunNow = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = getString(R.string.btn_run_job_now)
                setOnClickListener {
                    isEnabled = false
                    lifecycleScope.launch {
                        try {
                            val res = ScheduledJobRunner.runJobNow(this@MainActivity, job.id)
                            res.onSuccess { msg ->
                                Toast.makeText(this@MainActivity, "试跑完成：$msg", Toast.LENGTH_LONG).show()
                            }.onFailure { err ->
                                Toast.makeText(this@MainActivity, "试跑失败：${err.message}", Toast.LENGTH_LONG).show()
                            }
                        } finally {
                            isEnabled = true
                        }
                    }
                }
            }
            val btnDelete = MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                text = getString(R.string.btn_delete)
                setTextColor(getColor(R.color.status_error))
                setOnClickListener {
                    TodoAndToolsRepository.deleteJob(job.id)
                    ScheduledJobScheduler.scheduleNextAlarm(this@MainActivity)
                    Toast.makeText(this@MainActivity, R.string.toast_job_deleted, Toast.LENGTH_SHORT).show()
                }
            }
            btnRow.addView(btnRunNow)
            btnRow.addView(btnDelete)

            box.addView(topRow)
            box.addView(tvMeta)
            box.addView(btnRow)
            card.addView(box)
            binding.tabTools.llScheduledJobsContainer.addView(card)
        }
    }

    private fun renderWebhooks(hooks: List<WebhookConfig>) {
        binding.tabTools.tvEmptyWebhooks.isVisible = hooks.isEmpty()
        binding.tabTools.llWebhooksContainer.removeAllViews()
        val dp = resources.displayMetrics.density

        for (hook in hooks) {
            val card = MaterialCardView(this).apply {
                radius = 12 * dp
                strokeWidth = (1 * dp).toInt()
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * dp).toInt() }
            }

            val box = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
            }
            val tvTitle = TextView(this).apply {
                text = "${hook.name} [${hook.method}]"
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            val tvDesc = TextView(this).apply {
                val desc = hook.description.ifBlank { "无描述" }
                text = "$desc\n${hook.url.take(70)}"
                textSize = 12f
                setPadding(0, (4 * dp).toInt(), 0, (4 * dp).toInt())
            }
            val btnDel = MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                text = getString(R.string.btn_delete)
                setTextColor(getColor(R.color.status_error))
                setOnClickListener {
                    TodoAndToolsRepository.deleteWebhook(hook.id)
                    Toast.makeText(this@MainActivity, R.string.toast_webhook_deleted, Toast.LENGTH_SHORT).show()
                }
            }
            box.addView(tvTitle)
            box.addView(tvDesc)
            box.addView(btnDel)
            card.addView(box)
            binding.tabTools.llWebhooksContainer.addView(card)
        }
    }

    private fun showAddScheduledJobDialog() {
        val dp = resources.displayMetrics.density
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (10 * dp).toInt(), (20 * dp).toInt(), (4 * dp).toInt())
        }

        val profiles = MemoryProfileRepository.getAllProfiles()
        val defaultGroupName = profiles.firstOrNull { it.enabled }?.displayName
            ?: profiles.firstOrNull()?.displayName.orEmpty()

        val etName = addDialogInput(container, "任务名称（如：AI早报）", "每日调研简报")
        val etGroup = addDialogInput(container, "目标微信群名称（留空则只发邮件）", defaultGroupName)
        val etSchedule = addDialogInput(container, "频率：DAILY / WEEKLY / ONCE", "DAILY")
        val etTime = addDialogInput(container, "执行时间（HH:mm，如 08:30）", "08:30")
        val etDays = addDialogInput(container, "周几（仅 WEEKLY 填写，如 1,3,5 表示一三五）", "")
        val etAction = addDialogInput(container, "动作：LLM_PROMPT / DIRECT_TEXT / TODO_DIGEST", "LLM_PROMPT")
        val etPayload = addDialogInput(
            container,
            "任务提示词或提醒正文",
            "联网搜索今天最重要的3条AI与科技行业动态，用微信纯文本简明总结发到群里。"
        )
        val etEmailTo = addDialogInput(container, "同步抄送邮箱（可选，留空不发邮件）", "")

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_add_job_title)
            .setView(container)
            .setPositiveButton(R.string.btn_confirm) { _, _ ->
                val name = etName.text?.toString()?.trim().orEmpty()
                val groupName = etGroup.text?.toString()?.trim().orEmpty()
                val scheduleType = etSchedule.text?.toString()?.trim()?.uppercase().orEmpty()
                val timeStr = etTime.text?.toString()?.trim().orEmpty()
                val days = etDays.text?.toString()?.trim().orEmpty()
                val action = etAction.text?.toString()?.trim()?.uppercase().orEmpty()
                val payload = etPayload.text?.toString()?.trim().orEmpty()
                val emailTo = etEmailTo.text?.toString()?.trim().orEmpty()

                val timeMatch = Regex("""^(\d{1,2}):(\d{2})$""").matchEntire(timeStr)
                val h = timeMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
                val m = timeMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
                if (h == null || m == null || h !in 0..23 || m !in 0..59) {
                    Toast.makeText(this, R.string.toast_invalid_time_format, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                if (payload.isEmpty() && action != ScheduledJob.ACTION_TODO_DIGEST) {
                    Toast.makeText(this, R.string.toast_empty_job_payload, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }

                val matchedProfile = profiles.firstOrNull { it.displayName == groupName }
                val groupId = matchedProfile?.groupId ?: if (groupName.isNotEmpty()) "name:$groupName" else ""

                TodoAndToolsRepository.saveJob(
                    ScheduledJob(
                        name = name.ifEmpty { "定时任务" },
                        groupId = groupId,
                        groupName = groupName,
                        scheduleType = scheduleType.ifEmpty { ScheduledJob.SCHEDULE_DAILY },
                        hour = h,
                        minute = m,
                        daysOfWeek = days,
                        actionType = action.ifEmpty { ScheduledJob.ACTION_LLM_PROMPT },
                        payload = payload.ifEmpty { "播报当前未完成待办" },
                        alsoSendEmailTo = emailTo,
                        enabled = true
                    )
                )
                ScheduledJobScheduler.scheduleNextAlarm(this)
                Toast.makeText(this, R.string.toast_job_saved, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showAddWebhookDialog() {
        val dp = resources.displayMetrics.density
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * dp).toInt(), (10 * dp).toInt(), (20 * dp).toInt(), (4 * dp).toInt())
        }

        val etName = addDialogInput(container, "Webhook 英文短名（如 feishu / notion）", "")
        val etDesc = addDialogInput(container, "用途说明（供模型按需识别）", "")
        val etUrl = addDialogInput(container, "Webhook URL（必须 https://）", "https://")
        val etHeaderName = addDialogInput(container, "鉴权 Header 名（可选，如 Authorization）", "")
        val etHeaderVal = addDialogInput(container, "鉴权 Header 值（可选）", "", isPassword = true)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_add_webhook_title)
            .setView(container)
            .setPositiveButton(R.string.btn_confirm) { _, _ ->
                val name = etName.text?.toString()?.trim().orEmpty()
                val url = etUrl.text?.toString()?.trim().orEmpty()
                if (name.isEmpty() || !url.startsWith("https://", ignoreCase = true)) {
                    Toast.makeText(this, R.string.toast_invalid_webhook, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                TodoAndToolsRepository.saveWebhook(
                    WebhookConfig(
                        name = name,
                        description = etDesc.text?.toString()?.trim().orEmpty(),
                        url = url,
                        method = "POST",
                        authHeaderName = etHeaderName.text?.toString()?.trim().orEmpty(),
                        authHeaderValue = etHeaderVal.text?.toString()?.trim().orEmpty(),
                        enabled = true
                    )
                )
                Toast.makeText(this, R.string.toast_webhook_saved, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun addDialogInput(
        parent: LinearLayout,
        hintText: String,
        initialValue: String,
        isPassword: Boolean = false
    ): TextInputEditText {
        val dp = resources.displayMetrics.density
        val layout = TextInputLayout(
            this,
            null,
            com.google.android.material.R.attr.textInputOutlinedStyle
        ).apply {
            hint = hintText
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (8 * dp).toInt() }
        }
        val edit = TextInputEditText(layout.context).apply {
            setText(initialValue)
            inputType = if (isPassword) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT
            }
        }
        layout.addView(edit)
        parent.addView(layout)
        return edit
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

    companion object {
        private const val KEY_SELECTED_NAV_ID = "selected_nav_id"
        private const val KEY_TOOLS_SUB_TAB = "tools_sub_tab"
        private const val KEY_CONFIG_SUB_TAB = "config_sub_tab"
    }
}
