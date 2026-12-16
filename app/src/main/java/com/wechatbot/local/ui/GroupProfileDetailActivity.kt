package com.wechatbot.local.ui

import android.os.Bundle
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.wechatbot.local.R
import com.wechatbot.local.config.ConfigRepository
import com.wechatbot.local.databinding.ActivityGroupProfileDetailBinding
import com.wechatbot.local.llm.LlmApiClient
import com.wechatbot.local.log.LogRepository
import com.wechatbot.local.memory.MemoryProfileRepository
import com.wechatbot.local.memory.MemorySummarizer
import com.wechatbot.local.memory.TokenEstimator
import com.wechatbot.local.profile.GroupProfile
import com.wechatbot.local.standby.StandbySessionController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class GroupProfileDetailActivity : AppCompatActivity() {

    private lateinit var binding: ActivityGroupProfileDetailBinding
    private lateinit var configRepository: ConfigRepository
    private var currentProfile: GroupProfile? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityGroupProfileDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)

        MemoryProfileRepository.init(this)
        configRepository = ConfigRepository(this)

        val groupId = intent.getStringExtra(EXTRA_GROUP_ID)
        val profile = groupId?.let { MemoryProfileRepository.getProfile(it) }
        if (profile == null) {
            finish()
            return
        }
        currentProfile = profile

        setupWindowInsets()
        populateForm(profile)
        refreshStats(profile.groupId)
        setupClickListeners()
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        StandbySessionController.recordUserActivity()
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

    private fun populateForm(profile: GroupProfile) {
        binding.tvHeaderTitle.text = profile.displayName

        val idStatus = if (profile.notificationId != null) {
            getString(R.string.group_id_bound)
        } else {
            getString(R.string.group_id_pending)
        }
        val aliasPart = profile.aliasList().takeIf { it.isNotEmpty() }
            ?.joinToString("、")
            ?.let { " · 曾用名：$it" }
            .orEmpty()
        binding.tvGroupIdentityInfo.text = "群 ID：${profile.groupId}（$idStatus）$aliasPart"

        binding.switchGroupEnabled.isChecked = profile.enabled
        binding.etTriggerOverride.setText(profile.triggerKeywordsOverride)
        binding.etModelOverride.setText(profile.modelOverride)
        binding.etSystemPromptOverride.setText(profile.systemPromptOverride)
        binding.etMaxReplyChars.setText(profile.maxReplyChars.toString())

        binding.switchAmbientEnabled.isChecked = profile.ambientEnabled
        binding.etAmbientMaxMessages.setText(profile.ambientMaxMessages.toString())
        binding.etSessionMaxTokens.setText(profile.sessionMaxTokens.toString())
        binding.etShortTermMaxRounds.setText(profile.shortTermMaxRounds.toString())
        binding.switchLongTermEnabled.isChecked = profile.longTermEnabled
        binding.etLongTermMemory.setText(profile.longTermMemory)
    }

    private fun refreshStats(groupId: String) {
        val stats = MemoryProfileRepository.getMemoryStats(groupId)
        val maxTokens = currentProfile?.sessionMaxTokens ?: GroupProfile.DEFAULT_SESSION_MAX_TOKENS
        val sessionText = if (stats.activeSessionEpoch > 0) {
            "Session#e${stats.activeSessionEpoch}(${stats.activeSessionTurns}轮 · ${TokenEstimator.formatCompact(stats.activeSessionTokens)}/${TokenEstimator.formatCompact(maxTokens)})"
        } else {
            "待建会话(上限${TokenEstimator.formatCompact(maxTokens)})"
        }
        binding.tvMemoryStats.text = getString(
            R.string.group_memory_stats_format,
            sessionText,
            stats.ambientCount,
            stats.longTermChars
        )
    }

    private fun setupClickListeners() {
        binding.btnBack.setOnClickListener { finish() }

        binding.btnPickGroupModel.setOnClickListener {
            fetchModelsForGroup()
        }

        binding.btnSummarizeNow.setOnClickListener {
            summarizeLongTermMemoryNow()
        }

        binding.btnClearRecentMemory.setOnClickListener {
            val profile = currentProfile ?: return@setOnClickListener
            MemoryProfileRepository.clearRecentMemory(profile.groupId)
            refreshStats(profile.groupId)
            Toast.makeText(this, R.string.toast_group_recent_cleared, Toast.LENGTH_SHORT).show()
            LogRepository.info("已清空群 [${profile.displayName}] 的近期对话与旁听记忆")
        }

        binding.btnClearAllMemory.setOnClickListener {
            val profile = currentProfile ?: return@setOnClickListener
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dialog_clear_all_title)
                .setMessage(getString(R.string.dialog_clear_all_msg, profile.displayName))
                .setPositiveButton(R.string.btn_confirm) { _, _ ->
                    MemoryProfileRepository.clearAllMemory(profile.groupId)
                    currentProfile = MemoryProfileRepository.getProfile(profile.groupId) ?: profile.copy(
                        longTermMemory = "",
                        turnsSinceSummary = 0
                    )
                    binding.etLongTermMemory.setText("")
                    refreshStats(profile.groupId)
                    Toast.makeText(this, R.string.toast_group_all_cleared, Toast.LENGTH_SHORT).show()
                    LogRepository.info("已清空群 [${profile.displayName}] 的全部记忆")
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        binding.btnSaveProfile.setOnClickListener {
            saveCurrentProfile(showToast = true)
        }

        binding.btnDeleteProfile.setOnClickListener {
            val profile = currentProfile ?: return@setOnClickListener
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dialog_delete_group_title)
                .setMessage(getString(R.string.dialog_delete_group_msg, profile.displayName))
                .setPositiveButton(R.string.btn_confirm) { _, _ ->
                    MemoryProfileRepository.deleteProfile(profile.groupId)
                    Toast.makeText(this, R.string.toast_profile_deleted, Toast.LENGTH_SHORT).show()
                    LogRepository.info("已删除群 Profile：[${profile.displayName}]")
                    finish()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun buildEditedProfile(base: GroupProfile): GroupProfile {
        val ambientMax = binding.etAmbientMaxMessages.text?.toString()?.trim()?.toIntOrNull()
            ?: GroupProfile.DEFAULT_AMBIENT_MAX_MESSAGES
        val sessionMaxTokens = binding.etSessionMaxTokens.text?.toString()?.trim()?.toIntOrNull()
            ?: GroupProfile.DEFAULT_SESSION_MAX_TOKENS
        val shortTermRounds = binding.etShortTermMaxRounds.text?.toString()?.trim()?.toIntOrNull()
            ?: GroupProfile.DEFAULT_SHORT_TERM_MAX_ROUNDS
        val maxReplyChars = binding.etMaxReplyChars.text?.toString()?.trim()?.toIntOrNull() ?: 0

        return base.copy(
            enabled = binding.switchGroupEnabled.isChecked,
            triggerKeywordsOverride = binding.etTriggerOverride.text?.toString()?.trim().orEmpty(),
            modelOverride = binding.etModelOverride.text?.toString()?.trim().orEmpty(),
            systemPromptOverride = binding.etSystemPromptOverride.text?.toString()?.trim().orEmpty(),
            maxReplyChars = maxReplyChars.coerceIn(0, 1800),
            ambientEnabled = binding.switchAmbientEnabled.isChecked,
            ambientMaxMessages = ambientMax.coerceIn(0, 50),
            sessionMaxTokens = sessionMaxTokens.coerceIn(
                GroupProfile.MIN_SESSION_MAX_TOKENS,
                GroupProfile.MAX_SESSION_MAX_TOKENS
            ),
            shortTermMaxRounds = shortTermRounds.coerceIn(0, 100),
            longTermEnabled = binding.switchLongTermEnabled.isChecked,
            longTermMemory = binding.etLongTermMemory.text?.toString()?.trim().orEmpty()
                .take(GroupProfile.MAX_LONG_TERM_CHARS)
        )
    }

    private fun saveCurrentProfile(showToast: Boolean): GroupProfile? {
        val base = currentProfile ?: return null
        val saved = MemoryProfileRepository.saveProfile(buildEditedProfile(base))
        currentProfile = saved
        refreshStats(saved.groupId)
        if (showToast) {
            Toast.makeText(this, R.string.toast_profile_saved, Toast.LENGTH_SHORT).show()
            LogRepository.info(
                "已保存群 Profile [${saved.displayName}]：enabled=${saved.enabled}, model=${saved.modelOverride.ifBlank { "继承全局" }}"
            )
        }
        return saved
    }

    private fun fetchModelsForGroup() {
        val config = configRepository.load()
        if (config.apiKey.isBlank()) {
            Toast.makeText(this, R.string.toast_missing_api_key, Toast.LENGTH_SHORT).show()
            return
        }

        binding.btnPickGroupModel.isEnabled = false
        binding.btnPickGroupModel.setText(R.string.btn_fetching_models)

        lifecycleScope.launch {
            try {
                val result = LlmApiClient.fetchModels(config.apiBaseUrl, config.apiKey)
                result.onSuccess { models ->
                    showModelPickerDialog(models)
                }.onFailure { err ->
                    val reason = err.message ?: err.javaClass.simpleName
                    Toast.makeText(
                        this@GroupProfileDetailActivity,
                        getString(R.string.toast_fetch_models_failed, reason),
                        Toast.LENGTH_LONG
                    ).show()
                }
            } finally {
                binding.btnPickGroupModel.isEnabled = true
                binding.btnPickGroupModel.setText(R.string.btn_fetch_models)
            }
        }
    }

    private fun showModelPickerDialog(models: List<String>) {
        if (isFinishing || isDestroyed) return
        val inheritOption = "（留空，继承全局模型）"
        val items = arrayOf(inheritOption) + models.toTypedArray()
        val currentModel = binding.etModelOverride.text?.toString()?.trim().orEmpty()
        val checkedIndex = if (currentModel.isEmpty()) {
            0
        } else {
            val found = models.indexOfFirst { it.equals(currentModel, ignoreCase = true) }
            if (found >= 0) found + 1 else -1
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.dialog_pick_model_title, models.size))
            .setSingleChoiceItems(items, checkedIndex) { dialog, which ->
                if (which == 0) {
                    binding.etModelOverride.setText("")
                } else {
                    binding.etModelOverride.setText(models[which - 1])
                }
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun summarizeLongTermMemoryNow() {
        val saved = saveCurrentProfile(showToast = false) ?: return
        val config = configRepository.load()
        if (config.apiKey.isBlank()) {
            Toast.makeText(this, R.string.toast_missing_api_key, Toast.LENGTH_SHORT).show()
            return
        }

        binding.btnSummarizeNow.isEnabled = false
        binding.btnSummarizeNow.setText(R.string.btn_summarizing_now)

        lifecycleScope.launch {
            try {
                val (turns, ambient) = withContext(Dispatchers.IO) {
                    val t = MemoryProfileRepository.getRecentShortTermTurns(
                        groupId = saved.groupId,
                        maxRounds = maxOf(saved.shortTermMaxRounds, 10)
                    )
                    val a = MemoryProfileRepository.getRecentAmbientMessages(
                        groupId = saved.groupId,
                        limit = maxOf(saved.ambientMaxMessages, 20)
                    )
                    t to a
                }

                val result = MemorySummarizer.summarizeGroup(
                    config = config,
                    profile = saved,
                    recentTurns = turns,
                    recentAmbient = ambient
                )

                result.onSuccess { summary ->
                    val updated = MemoryProfileRepository.updateLongTermMemory(
                        groupId = saved.groupId,
                        newMemory = summary,
                        resetSummaryCounter = true
                    )
                    if (updated != null) {
                        currentProfile = updated
                    }
                    binding.etLongTermMemory.setText(summary)
                    refreshStats(saved.groupId)
                    Toast.makeText(
                        this@GroupProfileDetailActivity,
                        R.string.toast_summary_success,
                        Toast.LENGTH_SHORT
                    ).show()
                    LogRepository.success("手动提炼长期记忆成功 [${saved.displayName}]（${summary.length} 字）")
                }.onFailure { err ->
                    val reason = err.message ?: err.javaClass.simpleName
                    Toast.makeText(
                        this@GroupProfileDetailActivity,
                        getString(R.string.toast_summary_failed, reason),
                        Toast.LENGTH_LONG
                    ).show()
                    LogRepository.error("手动提炼长期记忆失败 [${saved.displayName}]: $reason")
                }
            } finally {
                binding.btnSummarizeNow.isEnabled = true
                binding.btnSummarizeNow.setText(R.string.btn_summarize_now)
            }
        }
    }

    companion object {
        const val EXTRA_GROUP_ID = "extra_group_id"
    }
}
