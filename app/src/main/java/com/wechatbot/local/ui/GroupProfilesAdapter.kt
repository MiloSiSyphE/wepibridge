package com.wechatbot.local.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.wechatbot.local.R
import com.wechatbot.local.databinding.ItemGroupProfileBinding
import com.wechatbot.local.memory.GroupMemoryStats
import com.wechatbot.local.memory.TokenEstimator
import com.wechatbot.local.profile.GroupProfile

data class GroupProfileItem(
    val profile: GroupProfile,
    val stats: GroupMemoryStats
)

class GroupProfilesAdapter(
    private val onClick: (GroupProfile) -> Unit,
    private val onToggleEnabled: (GroupProfile, Boolean) -> Unit
) : ListAdapter<GroupProfileItem, GroupProfilesAdapter.ViewHolder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemGroupProfileBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding, onClick, onToggleEnabled)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class ViewHolder(
        private val binding: ItemGroupProfileBinding,
        private val onClick: (GroupProfile) -> Unit,
        private val onToggleEnabled: (GroupProfile, Boolean) -> Unit
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: GroupProfileItem) {
            val context = binding.root.context
            val profile = item.profile
            val stats = item.stats

            binding.tvGroupName.text = profile.displayName

            val aliases = profile.aliasList()
            binding.tvGroupAliases.isVisible = aliases.isNotEmpty()
            if (aliases.isNotEmpty()) {
                binding.tvGroupAliases.text =
                    context.getString(R.string.group_aliases_format, aliases.joinToString("、"))
            }

            val modelLabel = profile.modelOverride.ifBlank { "继承全局" }
            val triggerLabel = profile.triggerKeywordsOverride.ifBlank { "继承全局" }
            val personaLabel = if (profile.systemPromptOverride.isNotBlank()) "自定义" else "继承全局"
            binding.tvGroupProfileMeta.text =
                "模型：$modelLabel · 触发词：$triggerLabel · 人设：$personaLabel"

            val bindState = if (profile.notificationId != null) {
                context.getString(R.string.group_id_bound)
            } else {
                context.getString(R.string.group_id_pending)
            }
            val sessionLabel = if (stats.activeSessionEpoch > 0) {
                "Session#e${stats.activeSessionEpoch}(${stats.activeSessionTurns}轮·${TokenEstimator.formatCompact(stats.activeSessionTokens)}/${TokenEstimator.formatCompact(profile.sessionMaxTokens)})"
            } else {
                "待建会话(${TokenEstimator.formatCompact(profile.sessionMaxTokens)})"
            }
            binding.tvGroupMemorySummary.text =
                "$sessionLabel · 旁听(L1)：${stats.ambientCount}条 · 长期(L3)：${stats.longTermChars}字 · $bindState"

            binding.switchGroupEnabled.setOnCheckedChangeListener(null)
            binding.switchGroupEnabled.isChecked = profile.enabled
            binding.switchGroupEnabled.setOnCheckedChangeListener { _, isChecked ->
                onToggleEnabled(profile, isChecked)
            }

            binding.root.setOnClickListener {
                onClick(profile)
            }
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<GroupProfileItem>() {
        override fun areItemsTheSame(oldItem: GroupProfileItem, newItem: GroupProfileItem): Boolean =
            oldItem.profile.groupId == newItem.profile.groupId

        override fun areContentsTheSame(oldItem: GroupProfileItem, newItem: GroupProfileItem): Boolean =
            oldItem == newItem
    }
}
