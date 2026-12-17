package com.wechatbot.local.tools

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.wechatbot.local.storage.BotDatabaseHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

object TodoAndToolsRepository {

    private val lock = Any()
    @Volatile
    private var dbHelper: BotDatabaseHelper? = null

    private val _scheduledJobs = MutableStateFlow<List<ScheduledJob>>(emptyList())
    val scheduledJobs: StateFlow<List<ScheduledJob>> = _scheduledJobs.asStateFlow()

    private val _webhooks = MutableStateFlow<List<WebhookConfig>>(emptyList())
    val webhooks: StateFlow<List<WebhookConfig>> = _webhooks.asStateFlow()

    fun init(context: Context) {
        synchronized(lock) {
            if (dbHelper == null) {
                dbHelper = BotDatabaseHelper(context.applicationContext)
                refreshFlowsLocked(dbHelper!!.readableDatabase)
            }
        }
    }

    private fun requireHelper(): BotDatabaseHelper {
        return dbHelper ?: throw IllegalStateException("TodoAndToolsRepository.init(context) must be called first")
    }

    // ---- Scheduled Jobs ----

    fun getAllJobs(): List<ScheduledJob> {
        synchronized(lock) {
            return loadAllJobsLocked(requireHelper().readableDatabase)
        }
    }

    fun getJob(jobId: Long): ScheduledJob? {
        synchronized(lock) {
            val db = requireHelper().readableDatabase
            return getJobLocked(db, jobId)
        }
    }

    fun getPendingJobsForGroup(groupId: String): List<ScheduledJob> {
        synchronized(lock) {
            val db = requireHelper().readableDatabase
            val list = ArrayList<ScheduledJob>()
            db.rawQuery(
                """
                SELECT $JOB_SELECT_COLUMNS
                FROM ${BotDatabaseHelper.TABLE_SCHEDULED_JOBS}
                WHERE group_id = ? AND approval_status = ?
                ORDER BY id DESC
                """.trimIndent(),
                arrayOf(groupId, ScheduledJob.APPROVAL_PENDING)
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    list.add(cursor.toScheduledJob())
                }
            }
            return list
        }
    }

    fun approveJob(jobId: Long, nowMs: Long = System.currentTimeMillis()): ScheduledJob? {
        synchronized(lock) {
            val db = requireHelper().writableDatabase
            val existing = getJobLocked(db, jobId) ?: return null
            val nextRun = if (existing.scheduleType.equals(ScheduledJob.SCHEDULE_ONCE, ignoreCase = true) &&
                existing.nextRunAt > nowMs
            ) {
                existing.nextRunAt
            } else {
                computeNextRunAt(
                    scheduleType = existing.scheduleType,
                    hour = existing.hour,
                    minute = existing.minute,
                    daysOfWeek = existing.daysOfWeek,
                    nowMs = nowMs
                )
            }
            val cv = ContentValues().apply {
                put("approval_status", ScheduledJob.APPROVAL_APPROVED)
                put("enabled", 1)
                put("retry_count", 0)
                put("next_run_at", nextRun)
            }
            db.update(
                BotDatabaseHelper.TABLE_SCHEDULED_JOBS,
                cv,
                "id = ?",
                arrayOf(jobId.toString())
            )
            refreshFlowsLocked(db)
            return existing.copy(
                approvalStatus = ScheduledJob.APPROVAL_APPROVED,
                enabled = true,
                nextRunAt = nextRun
            )
        }
    }

    fun rejectPendingJob(jobId: Long): ScheduledJob? {
        synchronized(lock) {
            val db = requireHelper().writableDatabase
            val existing = getJobLocked(db, jobId) ?: return null
            db.delete(BotDatabaseHelper.TABLE_SCHEDULED_JOBS, "id = ?", arrayOf(jobId.toString()))
            refreshFlowsLocked(db)
            return existing
        }
    }

    fun getDueJobs(nowMs: Long = System.currentTimeMillis()): List<ScheduledJob> {
        synchronized(lock) {
            val db = requireHelper().readableDatabase
            val list = ArrayList<ScheduledJob>()
            db.rawQuery(
                """
                SELECT $JOB_SELECT_COLUMNS
                FROM ${BotDatabaseHelper.TABLE_SCHEDULED_JOBS}
                WHERE enabled = 1 AND approval_status = 'APPROVED' AND next_run_at > 0 AND next_run_at <= ?
                ORDER BY next_run_at ASC
                """.trimIndent(),
                arrayOf(nowMs.toString())
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    list.add(cursor.toScheduledJob())
                }
            }
            return list
        }
    }

    fun getEarliestNextRunAt(): Long? {
        synchronized(lock) {
            val db = requireHelper().readableDatabase
            db.rawQuery(
                """
                SELECT MIN(next_run_at)
                FROM ${BotDatabaseHelper.TABLE_SCHEDULED_JOBS}
                WHERE enabled = 1 AND approval_status = 'APPROVED' AND next_run_at > 0
                """.trimIndent(),
                null
            ).use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) {
                    val v = cursor.getLong(0)
                    return if (v > 0L) v else null
                }
                return null
            }
        }
    }

    fun saveJob(job: ScheduledJob, nowMs: Long = System.currentTimeMillis()): ScheduledJob {
        val normalizedType = job.scheduleType.trim().uppercase(Locale.US).let {
            if (it in setOf(ScheduledJob.SCHEDULE_ONCE, ScheduledJob.SCHEDULE_DAILY, ScheduledJob.SCHEDULE_WEEKLY)) {
                it
            } else {
                ScheduledJob.SCHEDULE_DAILY
            }
        }
        val normalizedApproval = if (job.approvalStatus.equals(ScheduledJob.APPROVAL_PENDING, ignoreCase = true)) {
            ScheduledJob.APPROVAL_PENDING
        } else {
            ScheduledJob.APPROVAL_APPROVED
        }
        val effectiveEnabled = if (normalizedApproval == ScheduledJob.APPROVAL_PENDING) false else job.enabled
        val hour = job.hour.coerceIn(0, 23)
        val minute = job.minute.coerceIn(0, 59)
        val computedNext = when {
            normalizedApproval == ScheduledJob.APPROVAL_PENDING &&
                normalizedType == ScheduledJob.SCHEDULE_ONCE &&
                job.nextRunAt > nowMs -> job.nextRunAt
            !effectiveEnabled -> 0L
            normalizedType == ScheduledJob.SCHEDULE_ONCE && job.nextRunAt > nowMs -> job.nextRunAt
            else -> computeNextRunAt(
                scheduleType = normalizedType,
                hour = hour,
                minute = minute,
                daysOfWeek = job.daysOfWeek,
                nowMs = nowMs
            )
        }

        val sanitized = job.copy(
            name = job.name.trim().ifEmpty { "定时任务" },
            groupId = job.groupId.trim(),
            groupName = job.groupName.trim(),
            scheduleType = normalizedType,
            hour = hour,
            minute = minute,
            daysOfWeek = job.daysOfWeek.trim(),
            nextRunAt = computedNext,
            actionType = job.actionType.trim().uppercase(Locale.US).ifEmpty { ScheduledJob.ACTION_LLM_PROMPT },
            payload = job.payload.trim(),
            alsoSendEmailTo = job.alsoSendEmailTo.trim(),
            enabled = effectiveEnabled,
            approvalStatus = normalizedApproval,
            requestedBy = job.requestedBy.trim(),
            createdAt = if (job.createdAt > 0L) job.createdAt else nowMs
        )

        synchronized(lock) {
            val db = requireHelper().writableDatabase
            val cv = sanitized.toContentValues()
            val finalId = if (sanitized.id > 0L) {
                db.update(
                    BotDatabaseHelper.TABLE_SCHEDULED_JOBS,
                    cv,
                    "id = ?",
                    arrayOf(sanitized.id.toString())
                )
                sanitized.id
            } else {
                db.insert(BotDatabaseHelper.TABLE_SCHEDULED_JOBS, null, cv)
            }
            refreshFlowsLocked(db)
            return sanitized.copy(id = finalId)
        }
    }

    fun setJobEnabled(jobId: Long, enabled: Boolean, nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            val db = requireHelper().writableDatabase
            val existing = getJobLocked(db, jobId) ?: return
            val nextRun = if (enabled) {
                computeNextRunAt(
                    scheduleType = existing.scheduleType,
                    hour = existing.hour,
                    minute = existing.minute,
                    daysOfWeek = existing.daysOfWeek,
                    nowMs = nowMs
                )
            } else {
                0L
            }
            val cv = ContentValues().apply {
                put("enabled", if (enabled) 1 else 0)
                if (enabled) {
                    put("approval_status", ScheduledJob.APPROVAL_APPROVED)
                    put("retry_count", 0)
                }
                put("next_run_at", nextRun)
            }
            db.update(
                BotDatabaseHelper.TABLE_SCHEDULED_JOBS,
                cv,
                "id = ?",
                arrayOf(jobId.toString())
            )
            refreshFlowsLocked(db)
        }
    }

    fun markJobExecuted(
        jobId: Long,
        resultSummary: String,
        nowMs: Long = System.currentTimeMillis()
    ) {
        synchronized(lock) {
            val db = requireHelper().writableDatabase
            val job = getJobLocked(db, jobId) ?: return
            val isOnce = job.scheduleType.equals(ScheduledJob.SCHEDULE_ONCE, ignoreCase = true)
            val nextEnabled = !isOnce && job.enabled
            val nextRun = if (nextEnabled) {
                computeNextRunAt(
                    scheduleType = job.scheduleType,
                    hour = job.hour,
                    minute = job.minute,
                    daysOfWeek = job.daysOfWeek,
                    nowMs = nowMs + 60_000L
                )
            } else {
                0L
            }
            val cv = ContentValues().apply {
                put("enabled", if (nextEnabled) 1 else 0)
                put("retry_count", 0)
                put("next_run_at", nextRun)
                put("last_run_at", nowMs)
                put("last_result", resultSummary.trim().take(160))
            }
            db.update(
                BotDatabaseHelper.TABLE_SCHEDULED_JOBS,
                cv,
                "id = ?",
                arrayOf(jobId.toString())
            )
            refreshFlowsLocked(db)
        }
    }

    fun computeFailureRetryDelayMinutes(currentRetryCount: Int): Int? {
        return RETRY_DELAY_MINUTES.getOrNull(currentRetryCount.coerceAtLeast(0))
    }

    /**
     * Records a transient execution failure and schedules a delayed retry (+5m -> +15m -> +30m)
     * instead of discarding today's run until tomorrow.
     *
     * @return retry timestamp (epoch ms) when a delayed retry is scheduled, or null when retries
     *         are exhausted and the job has been advanced to its next regular schedule.
     */
    fun markJobFailedWithRetry(
        jobId: Long,
        errorSummary: String,
        nowMs: Long = System.currentTimeMillis()
    ): Long? {
        synchronized(lock) {
            val db = requireHelper().writableDatabase
            val job = getJobLocked(db, jobId) ?: return null
            val delayMin = computeFailureRetryDelayMinutes(job.retryCount)
            val cleanErr = errorSummary.trim().take(110)

            if (delayMin != null && job.enabled) {
                val nextRetryCount = job.retryCount + 1
                val retryAt = nowMs + delayMin * 60_000L
                val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
                val statusMsg = "待第${nextRetryCount}次补跑(${fmt.format(java.util.Date(retryAt))})：$cleanErr"
                val cv = ContentValues().apply {
                    put("retry_count", nextRetryCount)
                    put("next_run_at", retryAt)
                    put("last_run_at", nowMs)
                    put("last_result", statusMsg.take(160))
                }
                db.update(
                    BotDatabaseHelper.TABLE_SCHEDULED_JOBS,
                    cv,
                    "id = ?",
                    arrayOf(jobId.toString())
                )
                refreshFlowsLocked(db)
                return retryAt
            }

            // Exhausted retries: advance to next normal cycle (or disable if ONCE).
            val isOnce = job.scheduleType.equals(ScheduledJob.SCHEDULE_ONCE, ignoreCase = true)
            val nextEnabled = !isOnce && job.enabled
            val nextRun = if (nextEnabled) {
                computeNextRunAt(
                    scheduleType = job.scheduleType,
                    hour = job.hour,
                    minute = job.minute,
                    daysOfWeek = job.daysOfWeek,
                    nowMs = nowMs + 60_000L
                )
            } else {
                0L
            }
            val cv = ContentValues().apply {
                put("enabled", if (nextEnabled) 1 else 0)
                put("retry_count", 0)
                put("next_run_at", nextRun)
                put("last_run_at", nowMs)
                put("last_result", "补跑${RETRY_DELAY_MINUTES.size}次仍失败：$cleanErr".take(160))
            }
            db.update(
                BotDatabaseHelper.TABLE_SCHEDULED_JOBS,
                cv,
                "id = ?",
                arrayOf(jobId.toString())
            )
            refreshFlowsLocked(db)
            return null
        }
    }

    fun getJobsForGroup(groupId: String): List<ScheduledJob> {
        synchronized(lock) {
            val db = requireHelper().readableDatabase
            val list = ArrayList<ScheduledJob>()
            db.rawQuery(
                """
                SELECT $JOB_SELECT_COLUMNS
                FROM ${BotDatabaseHelper.TABLE_SCHEDULED_JOBS}
                WHERE group_id = ?
                ORDER BY CASE WHEN approval_status = 'PENDING' THEN 0 ELSE 1 END ASC, enabled DESC, id ASC
                """.trimIndent(),
                arrayOf(groupId)
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    list.add(cursor.toScheduledJob())
                }
            }
            return list
        }
    }

    fun findMatchingApprovedJob(
        groupId: String,
        scheduleType: String,
        hour: Int,
        minute: Int,
        daysOfWeek: String = ""
    ): ScheduledJob? {
        val normType = scheduleType.trim().uppercase(Locale.US)
        val normDays = daysOfWeek.trim()
        return getJobsForGroup(groupId).firstOrNull { job ->
            !job.isPendingApproval() &&
                job.enabled &&
                job.scheduleType.equals(normType, ignoreCase = true) &&
                job.hour == hour &&
                job.minute == minute &&
                job.daysOfWeek.trim() == normDays
        }
    }

    fun formatGroupJobsSummary(groupId: String, groupName: String): String {
        return formatJobsSummary(getJobsForGroup(groupId), groupName)
    }

    fun formatJobsSummary(jobs: List<ScheduledJob>, groupName: String): String {
        if (jobs.isEmpty()) {
            return "群「$groupName」当前没有任何已配置或待确认的定时任务。"
        }
        val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        return buildString {
            append("【").append(groupName).append("】定时任务列表（共 ").append(jobs.size).append(" 项）：\n")
            for (job in jobs) {
                val stateTag = when {
                    job.isPendingApproval() -> "待机主确认"
                    job.enabled && job.retryCount > 0 -> "已生效（等待第${job.retryCount}次补跑）"
                    job.enabled -> "已生效"
                    else -> "已停用"
                }
                append("• #").append(job.id).append(" ").append(job.name)
                    .append("（").append(job.formatScheduleLabel()).append(" · ").append(stateTag).append("）")
                if (job.enabled && !job.isPendingApproval() && job.nextRunAt > 0L) {
                    append("\n  下次执行：").append(fmt.format(java.util.Date(job.nextRunAt)))
                }
                if (job.lastRunAt > 0L || job.lastResult.isNotBlank()) {
                    val lastAt = if (job.lastRunAt > 0L) fmt.format(java.util.Date(job.lastRunAt)) else "未知"
                    val lastRes = job.lastResult.ifBlank { "无记录" }
                    append("\n  上次执行（").append(lastAt).append("）：").append(lastRes)
                }
                if (job.isPendingApproval() && job.requestedBy.isNotBlank()) {
                    append("\n  发起人：").append(job.requestedBy).append("（等待机主引用回复「确认」）")
                }
                append('\n')
            }
        }.trim()
    }

    fun deleteJob(jobId: Long) {
        synchronized(lock) {
            val db = requireHelper().writableDatabase
            db.delete(BotDatabaseHelper.TABLE_SCHEDULED_JOBS, "id = ?", arrayOf(jobId.toString()))
            refreshFlowsLocked(db)
        }
    }

    // ---- Group Todos ----

    fun addTodo(
        groupId: String,
        content: String,
        creator: String = "",
        dueText: String = "",
        nowMs: Long = System.currentTimeMillis()
    ): GroupTodoItem {
        val cleanContent = content.trim().take(240)
        synchronized(lock) {
            val db = requireHelper().writableDatabase
            val cv = ContentValues().apply {
                put("group_id", groupId)
                put("content", cleanContent)
                put("creator", creator.trim())
                put("due_text", dueText.trim().take(60))
                put("done", 0)
                put("created_at", nowMs)
                put("completed_at", 0L)
            }
            val id = db.insert(BotDatabaseHelper.TABLE_GROUP_TODOS, null, cv)
            return GroupTodoItem(
                id = id,
                groupId = groupId,
                content = cleanContent,
                creator = creator.trim(),
                dueText = dueText.trim().take(60),
                done = false,
                createdAt = nowMs
            )
        }
    }

    fun listTodos(groupId: String, includeDone: Boolean = false): List<GroupTodoItem> {
        synchronized(lock) {
            val db = requireHelper().readableDatabase
            val sql = if (includeDone) {
                """
                SELECT id, group_id, content, creator, due_text, done, created_at, completed_at
                FROM ${BotDatabaseHelper.TABLE_GROUP_TODOS}
                WHERE group_id = ?
                ORDER BY done ASC, id ASC
                LIMIT 30
                """.trimIndent()
            } else {
                """
                SELECT id, group_id, content, creator, due_text, done, created_at, completed_at
                FROM ${BotDatabaseHelper.TABLE_GROUP_TODOS}
                WHERE group_id = ? AND done = 0
                ORDER BY id ASC
                LIMIT 30
                """.trimIndent()
            }
            val list = ArrayList<GroupTodoItem>()
            db.rawQuery(sql, arrayOf(groupId)).use { cursor ->
                while (cursor.moveToNext()) {
                    list.add(
                        GroupTodoItem(
                            id = cursor.getLong(0),
                            groupId = cursor.getString(1),
                            content = cursor.getString(2),
                            creator = cursor.getString(3).orEmpty(),
                            dueText = cursor.getString(4).orEmpty(),
                            done = cursor.getInt(5) != 0,
                            createdAt = cursor.getLong(6),
                            completedAt = cursor.getLong(7)
                        )
                    )
                }
            }
            return list
        }
    }

    fun completeTodo(
        groupId: String,
        targetIdOrIndexOrKeyword: String,
        nowMs: Long = System.currentTimeMillis()
    ): GroupTodoItem? {
        val clean = targetIdOrIndexOrKeyword.trim().removePrefix("#")
        if (clean.isEmpty()) return null

        synchronized(lock) {
            val db = requireHelper().writableDatabase
            val openItems = listOpenTodosLocked(db, groupId)
            if (openItems.isEmpty()) return null

            val num = clean.toLongOrNull()
            val matched = when {
                num != null -> openItems.firstOrNull { it.id == num }
                    ?: openItems.getOrNull((num - 1L).toInt())

                else -> openItems.firstOrNull { it.content.contains(clean, ignoreCase = true) }
            } ?: return null

            val cv = ContentValues().apply {
                put("done", 1)
                put("completed_at", nowMs)
            }
            db.update(
                BotDatabaseHelper.TABLE_GROUP_TODOS,
                cv,
                "id = ?",
                arrayOf(matched.id.toString())
            )
            return matched.copy(done = true, completedAt = nowMs)
        }
    }

    fun formatTodoDigest(groupId: String, groupName: String): String {
        val open = listTodos(groupId, includeDone = false)
        if (open.isEmpty()) {
            return "【$groupName】当前没有未完成的待办事项。"
        }
        return buildString {
            append("【").append(groupName).append("】未完成待办（共 ").append(open.size).append(" 项）\n")
            open.forEachIndexed { idx, item ->
                append(idx + 1).append(". ").append(item.content)
                if (item.dueText.isNotBlank()) {
                    append("（截止：").append(item.dueText).append("）")
                }
                if (item.creator.isNotBlank()) {
                    append(" [").append(item.creator).append("]")
                }
                append('\n')
            }
        }.trimEnd()
    }

    // ---- Webhooks ----

    fun getAllWebhooks(): List<WebhookConfig> {
        synchronized(lock) {
            return loadAllWebhooksLocked(requireHelper().readableDatabase)
        }
    }

    fun getEnabledWebhooks(): List<WebhookConfig> {
        return getAllWebhooks().filter { it.enabled }
    }

    fun findEnabledWebhookByName(name: String): WebhookConfig? {
        val clean = name.trim().lowercase(Locale.ROOT)
        if (clean.isEmpty()) return null
        return getEnabledWebhooks().firstOrNull { it.name.equals(clean, ignoreCase = true) }
    }

    fun saveWebhook(webhook: WebhookConfig, nowMs: Long = System.currentTimeMillis()): WebhookConfig {
        val sanitized = webhook.copy(
            name = webhook.name.trim().lowercase(Locale.ROOT).replace(Regex("""[^a-z0-9_\-]"""), "_"),
            description = webhook.description.trim(),
            url = webhook.url.trim(),
            method = if (webhook.method.equals("GET", ignoreCase = true)) "GET" else "POST",
            authHeaderName = webhook.authHeaderName.trim(),
            authHeaderValue = webhook.authHeaderValue.trim(),
            createdAt = if (webhook.createdAt > 0L) webhook.createdAt else nowMs
        )
        require(sanitized.name.isNotEmpty()) { "Webhook 名称不能为空（建议使用英文/数字/下划线）" }

        synchronized(lock) {
            val db = requireHelper().writableDatabase
            val cv = ContentValues().apply {
                put("name", sanitized.name)
                put("description", sanitized.description)
                put("url", sanitized.url)
                put("method", sanitized.method)
                put("auth_header_name", sanitized.authHeaderName)
                put("auth_header_value", sanitized.authHeaderValue)
                put("enabled", if (sanitized.enabled) 1 else 0)
                put("created_at", sanitized.createdAt)
            }
            val finalId = if (sanitized.id > 0L) {
                db.update(
                    BotDatabaseHelper.TABLE_WEBHOOK_CONFIGS,
                    cv,
                    "id = ?",
                    arrayOf(sanitized.id.toString())
                )
                sanitized.id
            } else {
                db.insertWithOnConflict(
                    BotDatabaseHelper.TABLE_WEBHOOK_CONFIGS,
                    null,
                    cv,
                    SQLiteDatabase.CONFLICT_REPLACE
                )
            }
            refreshFlowsLocked(db)
            return sanitized.copy(id = finalId)
        }
    }

    fun deleteWebhook(id: Long) {
        synchronized(lock) {
            val db = requireHelper().writableDatabase
            db.delete(BotDatabaseHelper.TABLE_WEBHOOK_CONFIGS, "id = ?", arrayOf(id.toString()))
            refreshFlowsLocked(db)
        }
    }

    // ---- Pure Schedule Time Calculations (JVM testable) ----

    fun computeNextRunAt(
        scheduleType: String,
        hour: Int,
        minute: Int,
        daysOfWeek: String = "",
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long {
        val h = hour.coerceIn(0, 23)
        val m = minute.coerceIn(0, 59)
        val cal = Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, h)
            set(Calendar.MINUTE, m)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }

        return when (scheduleType.uppercase(Locale.US)) {
            ScheduledJob.SCHEDULE_WEEKLY -> {
                val targetDays = daysOfWeek
                    .split(',', '，', ' ')
                    .mapNotNull { it.trim().toIntOrNull() }
                    .filter { it in 1..7 }
                    .toSet()
                    .ifEmpty { setOf(1, 2, 3, 4, 5) }

                for (offset in 0..7) {
                    val candidate = (cal.clone() as Calendar).apply {
                        add(Calendar.DAY_OF_MONTH, offset)
                    }
                    val isoDay = calendarToIsoDayOfWeek(candidate)
                    if (isoDay in targetDays && candidate.timeInMillis > nowMs) {
                        return candidate.timeInMillis
                    }
                }
                cal.add(Calendar.DAY_OF_MONTH, 7)
                cal.timeInMillis
            }

            else -> {
                if (cal.timeInMillis <= nowMs) {
                    cal.add(Calendar.DAY_OF_MONTH, 1)
                }
                cal.timeInMillis
            }
        }
    }

    fun parseOnceDateTime(
        dateTimeText: String,
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long? {
        val clean = dateTimeText.trim().replace('/', '-')
        val fullPatterns = listOf("yyyy-MM-dd HH:mm", "yyyy-MM-dd H:mm")
        for (pattern in fullPatterns) {
            try {
                val fmt = SimpleDateFormat(pattern, Locale.US).apply {
                    isLenient = false
                    this.timeZone = timeZone
                }
                val parsed = fmt.parse(clean)
                if (parsed != null) return parsed.time
            } catch (_: Exception) {
            }
        }

        val timeMatch = Regex("""^(\d{1,2}):(\d{2})$""").matchEntire(clean)
        if (timeMatch != null) {
            val h = timeMatch.groupValues[1].toIntOrNull() ?: return null
            val m = timeMatch.groupValues[2].toIntOrNull() ?: return null
            if (h in 0..23 && m in 0..59) {
                return computeNextRunAt(ScheduledJob.SCHEDULE_ONCE, h, m, "", nowMs, timeZone)
            }
        }
        return null
    }

    private fun calendarToIsoDayOfWeek(cal: Calendar): Int {
        return when (cal.get(Calendar.DAY_OF_WEEK)) {
            Calendar.SUNDAY -> 7
            else -> cal.get(Calendar.DAY_OF_WEEK) - 1
        }
    }

    // ---- Internal Helpers ----

    private fun refreshFlowsLocked(db: SQLiteDatabase) {
        _scheduledJobs.value = loadAllJobsLocked(db)
        _webhooks.value = loadAllWebhooksLocked(db)
    }

    private fun getJobLocked(db: SQLiteDatabase, jobId: Long): ScheduledJob? {
        db.rawQuery(
            """
            SELECT $JOB_SELECT_COLUMNS
            FROM ${BotDatabaseHelper.TABLE_SCHEDULED_JOBS}
            WHERE id = ?
            LIMIT 1
            """.trimIndent(),
            arrayOf(jobId.toString())
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.toScheduledJob() else null
        }
    }

    private fun loadAllJobsLocked(db: SQLiteDatabase): List<ScheduledJob> {
        val list = ArrayList<ScheduledJob>()
        db.rawQuery(
            """
            SELECT $JOB_SELECT_COLUMNS
            FROM ${BotDatabaseHelper.TABLE_SCHEDULED_JOBS}
            ORDER BY CASE WHEN approval_status = 'PENDING' THEN 0 ELSE 1 END ASC, enabled DESC, next_run_at ASC, id DESC
            """.trimIndent(),
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(cursor.toScheduledJob())
            }
        }
        return list
    }

    private fun listOpenTodosLocked(db: SQLiteDatabase, groupId: String): List<GroupTodoItem> {
        val list = ArrayList<GroupTodoItem>()
        db.rawQuery(
            """
            SELECT id, group_id, content, creator, due_text, done, created_at, completed_at
            FROM ${BotDatabaseHelper.TABLE_GROUP_TODOS}
            WHERE group_id = ? AND done = 0
            ORDER BY id ASC
            """.trimIndent(),
            arrayOf(groupId)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(
                    GroupTodoItem(
                        id = cursor.getLong(0),
                        groupId = cursor.getString(1),
                        content = cursor.getString(2),
                        creator = cursor.getString(3).orEmpty(),
                        dueText = cursor.getString(4).orEmpty(),
                        done = cursor.getInt(5) != 0,
                        createdAt = cursor.getLong(6),
                        completedAt = cursor.getLong(7)
                    )
                )
            }
        }
        return list
    }

    private fun loadAllWebhooksLocked(db: SQLiteDatabase): List<WebhookConfig> {
        val list = ArrayList<WebhookConfig>()
        db.rawQuery(
            """
            SELECT id, name, description, url, method, auth_header_name, auth_header_value, enabled, created_at
            FROM ${BotDatabaseHelper.TABLE_WEBHOOK_CONFIGS}
            ORDER BY enabled DESC, name ASC
            """.trimIndent(),
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(
                    WebhookConfig(
                        id = cursor.getLong(0),
                        name = cursor.getString(1),
                        description = cursor.getString(2).orEmpty(),
                        url = cursor.getString(3),
                        method = cursor.getString(4).orEmpty().ifEmpty { "POST" },
                        authHeaderName = cursor.getString(5).orEmpty(),
                        authHeaderValue = cursor.getString(6).orEmpty(),
                        enabled = cursor.getInt(7) != 0,
                        createdAt = cursor.getLong(8)
                    )
                )
            }
        }
        return list
    }

    private fun Cursor.toScheduledJob(): ScheduledJob {
        return ScheduledJob(
            id = getLong(0),
            name = getString(1),
            groupId = getString(2),
            groupName = getString(3),
            scheduleType = getString(4),
            hour = getInt(5),
            minute = getInt(6),
            daysOfWeek = getString(7).orEmpty(),
            nextRunAt = getLong(8),
            actionType = getString(9),
            payload = getString(10),
            alsoSendEmailTo = getString(11).orEmpty(),
            enabled = getInt(12) != 0,
            approvalStatus = getString(13).orEmpty().ifEmpty { ScheduledJob.APPROVAL_APPROVED },
            requestedBy = getString(14).orEmpty(),
            retryCount = getInt(15),
            lastRunAt = getLong(16),
            lastResult = getString(17).orEmpty(),
            createdAt = getLong(18)
        )
    }

    private fun ScheduledJob.toContentValues(): ContentValues {
        return ContentValues().apply {
            put("name", name)
            put("group_id", groupId)
            put("group_name", groupName)
            put("schedule_type", scheduleType)
            put("hour", hour)
            put("minute", minute)
            put("days_of_week", daysOfWeek)
            put("next_run_at", nextRunAt)
            put("action_type", actionType)
            put("payload", payload)
            put("also_send_email_to", alsoSendEmailTo)
            put("enabled", if (enabled) 1 else 0)
            put("approval_status", approvalStatus)
            put("requested_by", requestedBy)
            put("retry_count", retryCount)
            put("last_run_at", lastRunAt)
            put("last_result", lastResult)
            put("created_at", createdAt)
        }
    }

    private val RETRY_DELAY_MINUTES = listOf(5, 15, 30)

    private const val JOB_SELECT_COLUMNS =
        "id, name, group_id, group_name, schedule_type, hour, minute, days_of_week, " +
            "next_run_at, action_type, payload, also_send_email_to, enabled, " +
            "approval_status, requested_by, retry_count, last_run_at, last_result, created_at"
}
