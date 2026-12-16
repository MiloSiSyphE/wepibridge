package com.wechatbot.local.ui

import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.wechatbot.local.R
import com.wechatbot.local.config.ConfigRepository
import com.wechatbot.local.config.EmailConfig
import com.wechatbot.local.databinding.ActivityToolsHubBinding
import com.wechatbot.local.log.LogRepository
import com.wechatbot.local.memory.MemoryProfileRepository
import com.wechatbot.local.tools.EmailSender
import com.wechatbot.local.tools.ScheduledJob
import com.wechatbot.local.tools.ScheduledJobRunner
import com.wechatbot.local.tools.ScheduledJobScheduler
import com.wechatbot.local.tools.TodoAndToolsRepository
import com.wechatbot.local.tools.WebhookConfig
import kotlinx.coroutines.launch

class ToolsHubActivity : AppCompatActivity() {

    private lateinit var binding: ActivityToolsHubBinding
    private lateinit var configRepository: ConfigRepository

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityToolsHubBinding.inflate(layoutInflater)
        setContentView(binding.root)

        configRepository = ConfigRepository(this)
        MemoryProfileRepository.init(this)
        TodoAndToolsRepository.init(this)

        setupWindowInsets()
        populateEmailForm(configRepository.load().emailConfig)
        setupListeners()
        observeRepositories()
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

    private fun populateEmailForm(email: EmailConfig) {
        binding.switchEmailEnabled.isChecked = email.enabled
        val isResend = email.provider.equals(EmailConfig.PROVIDER_RESEND, ignoreCase = true)
        binding.switchEmailUseResend.isChecked = isResend
        binding.llSmtpFields.isVisible = !isResend

        binding.etSmtpHost.setText(email.smtpHost)
        binding.etSmtpPort.setText(email.smtpPort.toString())
        binding.switchSmtpSsl.isChecked = email.smtpUseSsl
        binding.etEmailUsername.setText(email.username)
        binding.etEmailSecret.setText(email.passwordOrApiKey)
        binding.etEmailFrom.setText(email.fromAddress)
        binding.etEmailDefaultTo.setText(email.defaultRecipient)
    }

    private fun setupListeners() {
        binding.btnBack.setOnClickListener { finish() }

        binding.btnAddJob.setOnClickListener {
            showAddScheduledJobDialog()
        }

        binding.switchEmailUseResend.setOnCheckedChangeListener { _, isResend ->
            binding.llSmtpFields.isVisible = !isResend
        }

        binding.btnSaveEmail.setOnClickListener {
            val saved = saveEmailFromInputs()
            Toast.makeText(this, R.string.toast_email_saved, Toast.LENGTH_SHORT).show()
            LogRepository.info("已保存邮件配置：enabled=${saved.enabled}, provider=${saved.provider}")
        }

        binding.btnTestEmail.setOnClickListener {
            val emailConfig = saveEmailFromInputs()
            val targetTo = emailConfig.defaultRecipient.ifBlank { emailConfig.effectiveFromAddress() }
            if (targetTo.isBlank()) {
                Toast.makeText(this, R.string.toast_email_missing_recipient, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            binding.btnTestEmail.isEnabled = false
            binding.btnTestEmail.setText(R.string.btn_testing_email)
            lifecycleScope.launch {
                try {
                    val res = EmailSender.sendEmail(
                        config = emailConfig.copy(enabled = true),
                        to = targetTo,
                        subject = "[WePiBridge] 测试邮件",
                        bodyText = "这是一封来自 Pixel 本地 WePiBridge 的测试邮件。收到此邮件说明发件通道已正常工作。"
                    )
                    res.onSuccess { msg ->
                        Toast.makeText(this@ToolsHubActivity, msg, Toast.LENGTH_LONG).show()
                        LogRepository.success("测试邮件发送成功：$msg")
                    }.onFailure { err ->
                        val reason = err.message ?: err.javaClass.simpleName
                        Toast.makeText(this@ToolsHubActivity, "测试失败：$reason", Toast.LENGTH_LONG).show()
                        LogRepository.error("测试邮件失败：$reason")
                    }
                } finally {
                    binding.btnTestEmail.isEnabled = true
                    binding.btnTestEmail.setText(R.string.btn_test_email)
                }
            }
        }

        binding.btnAddWebhook.setOnClickListener {
            showAddWebhookDialog()
        }
    }

    private fun saveEmailFromInputs(): EmailConfig {
        val useResend = binding.switchEmailUseResend.isChecked
        val port = binding.etSmtpPort.text?.toString()?.trim()?.toIntOrNull() ?: 465
        val emailConfig = EmailConfig(
            enabled = binding.switchEmailEnabled.isChecked,
            provider = if (useResend) EmailConfig.PROVIDER_RESEND else EmailConfig.PROVIDER_SMTP,
            smtpHost = binding.etSmtpHost.text?.toString()?.trim().orEmpty(),
            smtpPort = port.coerceIn(1, 65535),
            smtpUseSsl = binding.switchSmtpSsl.isChecked,
            username = binding.etEmailUsername.text?.toString()?.trim().orEmpty(),
            passwordOrApiKey = binding.etEmailSecret.text?.toString()?.trim().orEmpty(),
            fromAddress = binding.etEmailFrom.text?.toString()?.trim().orEmpty(),
            defaultRecipient = binding.etEmailDefaultTo.text?.toString()?.trim().orEmpty()
        )
        configRepository.saveEmailConfig(emailConfig)
        return emailConfig
    }

    private fun observeRepositories() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    TodoAndToolsRepository.scheduledJobs.collect { jobs ->
                        renderScheduledJobs(jobs)
                    }
                }
                launch {
                    TodoAndToolsRepository.webhooks.collect { hooks ->
                        renderWebhooks(hooks)
                    }
                }
            }
        }
    }

    private fun renderScheduledJobs(jobs: List<ScheduledJob>) {
        binding.tvEmptyJobs.isVisible = jobs.isEmpty()
        binding.llScheduledJobsContainer.removeAllViews()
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
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            val tvTitle = TextView(this).apply {
                text = "${job.name}（${job.formatScheduleLabel()}）"
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val sw = MaterialSwitch(this).apply {
                isChecked = job.enabled
                setOnCheckedChangeListener { _, checked ->
                    TodoAndToolsRepository.setJobEnabled(job.id, checked)
                    ScheduledJobScheduler.scheduleNextAlarm(this@ToolsHubActivity)
                }
            }
            topRow.addView(tvTitle)
            topRow.addView(sw)

            val actionLabel = when (job.actionType) {
                ScheduledJob.ACTION_DIRECT_TEXT -> "纯文本提醒"
                ScheduledJob.ACTION_TODO_DIGEST -> "群待办播报"
                else -> "AI 调研/生成"
            }
            val emailNote = if (job.alsoSendEmailTo.isNotBlank()) " · 抄送:${job.alsoSendEmailTo}" else ""
            val lastNote = if (job.lastResult.isNotBlank()) "\n上次结果：${job.lastResult}" else ""
            val tvMeta = TextView(this).apply {
                text = "目标群：${job.groupName} · 类型：$actionLabel$emailNote\n内容：${job.payload.take(70)}$lastNote"
                textSize = 12f
                setPadding(0, (4 * dp).toInt(), 0, (6 * dp).toInt())
            }

            val btnRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val btnRunNow = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = getString(R.string.btn_run_job_now)
                setOnClickListener {
                    isEnabled = false
                    lifecycleScope.launch {
                        try {
                            val res = ScheduledJobRunner.runJobNow(this@ToolsHubActivity, job.id)
                            res.onSuccess { msg ->
                                Toast.makeText(this@ToolsHubActivity, "试跑完成：$msg", Toast.LENGTH_LONG).show()
                            }.onFailure { err ->
                                Toast.makeText(this@ToolsHubActivity, "试跑失败：${err.message}", Toast.LENGTH_LONG).show()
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
                    ScheduledJobScheduler.scheduleNextAlarm(this@ToolsHubActivity)
                    Toast.makeText(this@ToolsHubActivity, R.string.toast_job_deleted, Toast.LENGTH_SHORT).show()
                }
            }
            btnRow.addView(btnRunNow)
            btnRow.addView(btnDelete)

            box.addView(topRow)
            box.addView(tvMeta)
            box.addView(btnRow)
            card.addView(box)
            binding.llScheduledJobsContainer.addView(card)
        }
    }

    private fun renderWebhooks(hooks: List<WebhookConfig>) {
        binding.tvEmptyWebhooks.isVisible = hooks.isEmpty()
        binding.llWebhooksContainer.removeAllViews()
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
                    Toast.makeText(this@ToolsHubActivity, R.string.toast_webhook_deleted, Toast.LENGTH_SHORT).show()
                }
            }
            box.addView(tvTitle)
            box.addView(tvDesc)
            box.addView(btnDel)
            card.addView(box)
            binding.llWebhooksContainer.addView(card)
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
}
