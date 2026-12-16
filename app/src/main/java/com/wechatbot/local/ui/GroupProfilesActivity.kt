package com.wechatbot.local.ui

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.wechatbot.local.R
import com.wechatbot.local.databinding.ActivityGroupProfilesBinding
import com.wechatbot.local.log.LogRepository
import com.wechatbot.local.memory.GroupMemoryStats
import com.wechatbot.local.memory.MemoryProfileRepository
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class GroupProfilesActivity : AppCompatActivity() {

    private lateinit var binding: ActivityGroupProfilesBinding
    private lateinit var adapter: GroupProfilesAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityGroupProfilesBinding.inflate(layoutInflater)
        setContentView(binding.root)

        MemoryProfileRepository.init(this)

        setupWindowInsets()
        setupRecyclerView()
        setupClickListeners()
        observeProfiles()
    }

    private fun setupWindowInsets() {
        val baseLeft = binding.rootContainer.paddingLeft
        val baseTop = binding.rootContainer.paddingTop
        val baseRight = binding.rootContainer.paddingRight
        val baseBottom = binding.rootContainer.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            view.setPadding(
                baseLeft + bars.left,
                baseTop + bars.top,
                baseRight + bars.right,
                baseBottom + bars.bottom
            )
            insets
        }
    }

    private fun setupRecyclerView() {
        adapter = GroupProfilesAdapter(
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

        binding.rvGroups.apply {
            layoutManager = LinearLayoutManager(this@GroupProfilesActivity)
            adapter = this@GroupProfilesActivity.adapter
        }
    }

    private fun setupClickListeners() {
        binding.btnBack.setOnClickListener {
            finish()
        }

        binding.btnAddGroup.setOnClickListener {
            showAddGroupDialog()
        }
    }

    private fun observeProfiles() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(
                    MemoryProfileRepository.profiles,
                    MemoryProfileRepository.memoryStatsMap
                ) { profiles, statsMap ->
                    profiles.map { profile ->
                        GroupProfileItem(
                            profile = profile,
                            stats = statsMap[profile.groupId] ?: GroupMemoryStats(0, 0, profile.longTermMemory.length)
                        )
                    }
                }.collect { items ->
                    adapter.submitList(items)
                    binding.tvEmptyGroups.isVisible = items.isEmpty()
                }
            }
        }
    }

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
}
