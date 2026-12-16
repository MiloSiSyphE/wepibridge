package com.wechatbot.local.ui

import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.wechatbot.local.R
import com.wechatbot.local.databinding.ItemLogBinding
import com.wechatbot.local.log.LogEntry
import com.wechatbot.local.log.LogLevel

class LogAdapter : ListAdapter<LogEntry, LogAdapter.LogViewHolder>(LogDiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LogViewHolder {
        val binding = ItemLogBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return LogViewHolder(binding)
    }

    override fun onBindViewHolder(holder: LogViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class LogViewHolder(
        private val binding: ItemLogBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(entry: LogEntry) {
            val context = binding.root.context
            val (tag, tagColorRes) = when (entry.level) {
                LogLevel.INFO -> "INFO" to R.color.log_info
                LogLevel.SKIP -> "SKIP" to R.color.log_skip
                LogLevel.SUCCESS -> "OK" to R.color.log_success
                LogLevel.ERROR -> "ERR" to R.color.log_error
            }

            val prefix = "[${entry.timestamp}] [$tag] "
            val tagColor = ContextCompat.getColor(context, tagColorRes)
            val bodyColor = if (entry.level == LogLevel.ERROR) {
                tagColor
            } else {
                ContextCompat.getColor(context, R.color.log_text)
            }

            val builder = SpannableStringBuilder(prefix).apply {
                setSpan(
                    ForegroundColorSpan(tagColor),
                    0,
                    length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            val msgStart = builder.length
            builder.append(entry.message)
            builder.setSpan(
                ForegroundColorSpan(bodyColor),
                msgStart,
                builder.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )

            binding.tvLogLine.text = builder
        }
    }

    private object LogDiffCallback : DiffUtil.ItemCallback<LogEntry>() {
        override fun areItemsTheSame(oldItem: LogEntry, newItem: LogEntry): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: LogEntry, newItem: LogEntry): Boolean =
            oldItem == newItem
    }
}
