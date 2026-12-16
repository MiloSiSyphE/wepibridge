package com.wechatbot.local.wechat

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput as CompatRemoteInput

object RemoteInputSender {

    sealed class ReplyAction {
        abstract val source: String

        class FrameworkAction(
            val pendingIntent: PendingIntent,
            val remoteInputs: Array<RemoteInput>,
            val primaryResultKey: String,
            override val source: String
        ) : ReplyAction()

        class CarExtenderAction(
            val pendingIntent: PendingIntent,
            val remoteInput: CompatRemoteInput,
            override val source: String = "CarExtender"
        ) : ReplyAction()
    }

    fun extractReplyAction(notification: Notification): ReplyAction? {
        extractFromActions(notification.actions?.toList().orEmpty(), "Action")?.let { return it }

        val wearableActions = Notification.WearableExtender(notification).actions
        extractFromActions(wearableActions, "WearableExtender")?.let { return it }

        return extractFromCarExtender(notification)
    }

    @Suppress("DEPRECATION")
    fun describeReplySurface(notification: Notification): String {
        val actionCount = notification.actions?.size ?: 0
        val wearableCount = Notification.WearableExtender(notification).actions.size
        val unreadConv = NotificationCompat.CarExtender(notification).unreadConversation
        val hasCarReply = unreadConv?.replyPendingIntent != null && unreadConv.remoteInput != null
        return "actions=$actionCount, wearable=$wearableCount, carExtender=$hasCarReply"
    }

    fun sendReply(
        context: Context,
        replyAction: ReplyAction,
        replyText: String
    ): Result<Unit> {
        return try {
            val fillInIntent = Intent()
            when (replyAction) {
                is ReplyAction.FrameworkAction -> {
                    val resultsBundle = Bundle().apply {
                        putCharSequence(replyAction.primaryResultKey, replyText)
                    }
                    RemoteInput.addResultsToIntent(replyAction.remoteInputs, fillInIntent, resultsBundle)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        RemoteInput.setResultsSource(fillInIntent, RemoteInput.SOURCE_FREE_FORM_INPUT)
                    }
                    replyAction.pendingIntent.send(context, 0, fillInIntent)
                }

                is ReplyAction.CarExtenderAction -> {
                    val resultsBundle = Bundle().apply {
                        putCharSequence(replyAction.remoteInput.resultKey, replyText)
                    }
                    CompatRemoteInput.addResultsToIntent(
                        arrayOf(replyAction.remoteInput),
                        fillInIntent,
                        resultsBundle
                    )
                    CompatRemoteInput.setResultsSource(
                        fillInIntent,
                        CompatRemoteInput.SOURCE_FREE_FORM_INPUT
                    )
                    replyAction.pendingIntent.send(context, 0, fillInIntent)
                }
            }
            Result.success(Unit)
        } catch (e: PendingIntent.CanceledException) {
            Result.failure(IllegalStateException("通知快捷回复通道已失效 (PendingIntent canceled)", e))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun extractFromActions(
        actions: List<Notification.Action>,
        source: String
    ): ReplyAction.FrameworkAction? {
        val replyActions = actions.filter { action ->
            action.actionIntent != null && !action.remoteInputs.isNullOrEmpty()
        }
        if (replyActions.isEmpty()) return null

        val preferredAction = selectBestAction(replyActions)
        val pendingIntent = preferredAction.actionIntent ?: return null
        val remoteInputs = preferredAction.remoteInputs ?: return null
        if (remoteInputs.isEmpty()) return null

        val primaryInput = remoteInputs.firstOrNull { it.allowFreeFormInput } ?: remoteInputs.first()
        return ReplyAction.FrameworkAction(
            pendingIntent = pendingIntent,
            remoteInputs = remoteInputs,
            primaryResultKey = primaryInput.resultKey,
            source = source
        )
    }

    @Suppress("DEPRECATION")
    private fun extractFromCarExtender(notification: Notification): ReplyAction.CarExtenderAction? {
        val unreadConversation = NotificationCompat.CarExtender(notification).unreadConversation ?: return null
        val pendingIntent = unreadConversation.replyPendingIntent ?: return null
        val remoteInput = unreadConversation.remoteInput ?: return null
        return ReplyAction.CarExtenderAction(
            pendingIntent = pendingIntent,
            remoteInput = remoteInput
        )
    }

    private fun selectBestAction(actions: List<Notification.Action>): Notification.Action {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val semanticReply = actions.firstOrNull {
                it.semanticAction == Notification.Action.SEMANTIC_ACTION_REPLY
            }
            if (semanticReply != null) return semanticReply
        }

        val freeFormAction = actions.firstOrNull { action ->
            action.remoteInputs?.any { it.allowFreeFormInput } == true
        }
        return freeFormAction ?: actions.first()
    }
}
