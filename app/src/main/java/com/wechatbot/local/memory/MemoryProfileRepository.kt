package com.wechatbot.local.memory

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.wechatbot.local.config.BotConfig
import com.wechatbot.local.profile.GroupProfile
import com.wechatbot.local.storage.BotDatabaseHelper
import com.wechatbot.local.wiki.WikiRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object MemoryProfileRepository {

    const val DEFAULT_AMBIENT_TTL_MS = 45L * 60L * 1000L
    const val DEFAULT_SHORT_TERM_TTL_MS = 12L * 60L * 60L * 1000L
    const val WARM_SESSION_TTL_MS = 5L * 60L * 1000L
    const val FOLLOW_UP_REVIVE_TTL_MS = 24L * 60L * 60L * 1000L
    const val COLD_IDLE_TTL_MS = WARM_SESSION_TTL_MS
    const val COLD_IDLE_MIN_TOKENS = 0
    const val HARD_IDLE_TTL_MS = FOLLOW_UP_REVIVE_TTL_MS
    private const val MAX_ARCHIVED_SESSIONS_PER_GROUP = 8

    private const val AMBIENT_DEDUP_WINDOW_MS = 10_000L
    private const val MIN_AMBIENT_STORAGE_KEEP = 30
    private const val MIN_TURNS_STORAGE_KEEP_ROUNDS = 24
    private const val LAST_ACTIVE_TOUCH_INTERVAL_MS = 30_000L

    private val lock = Any()
    @Volatile
    private var dbHelper: BotDatabaseHelper? = null

    private val _profiles = MutableStateFlow<List<GroupProfile>>(emptyList())
    val profiles: StateFlow<List<GroupProfile>> = _profiles.asStateFlow()

    private val _memoryStatsMap = MutableStateFlow<Map<String, GroupMemoryStats>>(emptyMap())
    val memoryStatsMap: StateFlow<Map<String, GroupMemoryStats>> = _memoryStatsMap.asStateFlow()

    private val _activeMemoryGroupCount = MutableStateFlow(0)
    val activeMemoryGroupCount: StateFlow<Int> = _activeMemoryGroupCount.asStateFlow()

    fun init(context: Context) {
        synchronized(lock) {
            if (dbHelper == null) {
                dbHelper = BotDatabaseHelper(context.applicationContext)
                refreshFlowsLocked(dbHelper!!.readableDatabase)
            }
        }
    }

    private fun requireHelper(): BotDatabaseHelper {
        return dbHelper ?: throw IllegalStateException("MemoryProfileRepository.init(context) must be called first")
    }

    fun migrateLegacyWhitelistIfNeeded(config: BotConfig) {
        val whitelist = config.groupWhitelist()
        if (whitelist.isEmpty()) return

        synchronized(lock) {
            val db = requireHelper().writableDatabase
            val now = System.currentTimeMillis()
            val existing = loadAllProfilesLocked(db)
            var insertedAny = false

            for (groupName in whitelist) {
                val alreadyExists = existing.any { profile ->
                    profile.displayName == groupName ||
                        profile.groupId == GroupProfile.idFromName(groupName) ||
                        groupName in profile.aliasList()
                }
                if (!alreadyExists) {
                    val profile = GroupProfile(
                        groupId = GroupProfile.idFromName(groupName),
                        notificationId = null,
                        displayName = groupName,
                        enabled = true,
                        lastActiveAt = now,
                        createdAt = now
                    )
                    db.insertWithOnConflict(
                        BotDatabaseHelper.TABLE_GROUP_PROFILES,
                        null,
                        profile.toContentValues(),
                        SQLiteDatabase.CONFLICT_IGNORE
                    )
                    insertedAny = true
                }
            }

            if (insertedAny) {
                refreshFlowsLocked(db)
            }
        }
    }

    fun resolveOrDiscoverProfile(
        notificationId: Int?,
        groupName: String,
        defaultEnabled: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): GroupProfile {
        val cleanName = groupName.trim()
        synchronized(lock) {
            val db = requireHelper().writableDatabase

            // 1. Exact lookup by stable notification ID ("notif:<sbn.id>").
            if (notificationId != null) {
                val notifKey = GroupProfile.idFromNotification(notificationId)
                val byNotif = queryProfileByIdLocked(db, notifKey)
                if (byNotif != null) {
                    val renamed = cleanName.isNotEmpty() && byNotif.displayName != cleanName
                    val shouldTouch = (nowMs - byNotif.lastActiveAt) >= LAST_ACTIVE_TOUCH_INTERVAL_MS
                    if (renamed || shouldTouch) {
                        val updatedAliases = if (renamed) {
                            mergeAlias(byNotif.aliases, byNotif.displayName, cleanName)
                        } else {
                            byNotif.aliases
                        }
                        val updated = byNotif.copy(
                            displayName = if (renamed) cleanName else byNotif.displayName,
                            aliases = updatedAliases,
                            lastActiveAt = nowMs
                        )
                        val cv = ContentValues().apply {
                            put("display_name", updated.displayName)
                            put("aliases", updated.aliases)
                            put("last_active_at", updated.lastActiveAt)
                        }
                        db.update(
                            BotDatabaseHelper.TABLE_GROUP_PROFILES,
                            cv,
                            "group_id = ?",
                            arrayOf(updated.groupId)
                        )
                        if (renamed) {
                            refreshFlowsLocked(db)
                        }
                        return updated
                    }
                    return byNotif
                }
            }

            // 2. Fallback lookup by display name or alias (unbound profiles only when notificationId != null).
            val allProfiles = loadAllProfilesLocked(db)
            val matchedByName = allProfiles.firstOrNull { candidate ->
                val nameMatch = candidate.displayName == cleanName || cleanName in candidate.aliasList()
                if (!nameMatch) {
                    false
                } else if (notificationId != null) {
                    candidate.notificationId == null
                } else {
                    true
                }
            }

            if (matchedByName != null) {
                if (notificationId != null && matchedByName.notificationId == null) {
                    val newGroupId = GroupProfile.idFromNotification(notificationId)
                    val renamed = cleanName.isNotEmpty() && matchedByName.displayName != cleanName
                    val updatedAliases = if (renamed) {
                        mergeAlias(matchedByName.aliases, matchedByName.displayName, cleanName)
                    } else {
                        matchedByName.aliases
                    }
                    val migrated = matchedByName.copy(
                        groupId = newGroupId,
                        notificationId = notificationId,
                        displayName = if (renamed) cleanName else matchedByName.displayName,
                        aliases = updatedAliases,
                        lastActiveAt = nowMs
                    )

                    db.beginTransaction()
                    try {
                        val cvProfile = ContentValues().apply {
                            put("group_id", migrated.groupId)
                            put("notification_id", notificationId)
                            put("display_name", migrated.displayName)
                            put("aliases", migrated.aliases)
                            put("last_active_at", nowMs)
                        }
                        db.update(
                            BotDatabaseHelper.TABLE_GROUP_PROFILES,
                            cvProfile,
                            "group_id = ?",
                            arrayOf(matchedByName.groupId)
                        )
                        val cvRelink = ContentValues().apply { put("group_id", migrated.groupId) }
                        db.update(BotDatabaseHelper.TABLE_AMBIENT_MESSAGES, cvRelink, "group_id = ?", arrayOf(matchedByName.groupId))
                        db.update(BotDatabaseHelper.TABLE_CHAT_TURNS, cvRelink, "group_id = ?", arrayOf(matchedByName.groupId))
                        db.update(BotDatabaseHelper.TABLE_GROUP_SESSIONS, cvRelink, "group_id = ?", arrayOf(matchedByName.groupId))
                        db.update(BotDatabaseHelper.TABLE_SESSION_MESSAGES, cvRelink, "group_id = ?", arrayOf(matchedByName.groupId))
                        db.setTransactionSuccessful()
                    } finally {
                        db.endTransaction()
                    }
                    refreshFlowsLocked(db)
                    return migrated
                }

                if ((nowMs - matchedByName.lastActiveAt) >= LAST_ACTIVE_TOUCH_INTERVAL_MS) {
                    val cv = ContentValues().apply { put("last_active_at", nowMs) }
                    db.update(
                        BotDatabaseHelper.TABLE_GROUP_PROFILES,
                        cv,
                        "group_id = ?",
                        arrayOf(matchedByName.groupId)
                    )
                    return matchedByName.copy(lastActiveAt = nowMs)
                }
                return matchedByName
            }

            // 3. Auto-discover new group.
            val newId = notificationId?.let { GroupProfile.idFromNotification(it) }
                ?: GroupProfile.idFromName(cleanName)
            val discovered = GroupProfile(
                groupId = newId,
                notificationId = notificationId,
                displayName = cleanName,
                enabled = defaultEnabled,
                lastActiveAt = nowMs,
                createdAt = nowMs
            )
            db.insertWithOnConflict(
                BotDatabaseHelper.TABLE_GROUP_PROFILES,
                null,
                discovered.toContentValues(),
                SQLiteDatabase.CONFLICT_REPLACE
            )
            refreshFlowsLocked(db)
            return discovered
        }
    }

    fun getAllProfiles(): List<GroupProfile> {
        synchronized(lock) {
            return loadAllProfilesLocked(requireHelper().readableDatabase)
        }
    }

    fun getProfile(groupId: String): GroupProfile? {
        synchronized(lock) {
            return queryProfileByIdLocked(requireHelper().readableDatabase, groupId)
        }
    }

    fun createManualProfile(groupName: String, enabled: Boolean = true): Pair<GroupProfile, Boolean> {
        val cleanName = groupName.trim()
        require(cleanName.isNotEmpty()) { "群名不能为空" }

        synchronized(lock) {
            val db = requireHelper().writableDatabase
            val existing = loadAllProfilesLocked(db).firstOrNull {
                it.displayName == cleanName || it.groupId == GroupProfile.idFromName(cleanName)
            }
            if (existing != null) {
                return existing to false
            }

            val now = System.currentTimeMillis()
            val profile = GroupProfile(
                groupId = GroupProfile.idFromName(cleanName),
                notificationId = null,
                displayName = cleanName,
                enabled = enabled,
                lastActiveAt = now,
                createdAt = now
            )
            db.insertWithOnConflict(
                BotDatabaseHelper.TABLE_GROUP_PROFILES,
                null,
                profile.toContentValues(),
                SQLiteDatabase.CONFLICT_REPLACE
            )
            refreshFlowsLocked(db)
            return profile to true
        }
    }

    fun saveProfile(profile: GroupProfile): GroupProfile {
        val sanitized = profile.copy(
            displayName = profile.displayName.trim().ifEmpty { profile.groupId },
            aliases = profile.aliases.trim(),
            systemPromptOverride = profile.systemPromptOverride.trim(),
            modelOverride = profile.modelOverride.trim(),
            triggerKeywordsOverride = profile.triggerKeywordsOverride.trim(),
            ambientMaxMessages = profile.ambientMaxMessages.coerceIn(0, 50),
            shortTermMaxRounds = profile.shortTermMaxRounds.coerceIn(0, 100),
            sessionMaxTokens = profile.sessionMaxTokens.coerceIn(
                GroupProfile.MIN_SESSION_MAX_TOKENS,
                GroupProfile.MAX_SESSION_MAX_TOKENS
            ),
            longTermMemory = profile.longTermMemory.trim().take(GroupProfile.MAX_LONG_TERM_CHARS),
            pendingHandoffSummary = profile.pendingHandoffSummary.trim().take(GroupProfile.MAX_HANDOFF_CHARS),
            maxReplyChars = profile.maxReplyChars.coerceIn(0, 1800)
        )

        synchronized(lock) {
            val db = requireHelper().writableDatabase
            val updated = db.update(
                BotDatabaseHelper.TABLE_GROUP_PROFILES,
                sanitized.toContentValues(),
                "group_id = ?",
                arrayOf(sanitized.groupId)
            )
            if (updated == 0) {
                db.insertWithOnConflict(
                    BotDatabaseHelper.TABLE_GROUP_PROFILES,
                    null,
                    sanitized.toContentValues(),
                    SQLiteDatabase.CONFLICT_REPLACE
                )
            }
            removeDisclosedDocFromActiveSessionLocked(db, sanitized.groupId, WikiRepository.DOC_GROUP_MEMORY)
            refreshFlowsLocked(db)
            return sanitized
        }
    }

    fun setGroupEnabled(groupId: String, enabled: Boolean) {
        synchronized(lock) {
            val db = requireHelper().writableDatabase
            val cv = ContentValues().apply {
                put("enabled", if (enabled) 1 else 0)
            }
            db.update(
                BotDatabaseHelper.TABLE_GROUP_PROFILES,
                cv,
                "group_id = ?",
                arrayOf(groupId)
            )
            refreshFlowsLocked(db)
        }
    }

    fun deleteProfile(groupId: String) {
        synchronized(lock) {
            val db = requireHelper().writableDatabase
            db.beginTransaction()
            try {
                db.delete(BotDatabaseHelper.TABLE_AMBIENT_MESSAGES, "group_id = ?", arrayOf(groupId))
                db.delete(BotDatabaseHelper.TABLE_CHAT_TURNS, "group_id = ?", arrayOf(groupId))
                db.delete(BotDatabaseHelper.TABLE_SESSION_MESSAGES, "group_id = ?", arrayOf(groupId))
                db.delete(BotDatabaseHelper.TABLE_GROUP_SESSIONS, "group_id = ?", arrayOf(groupId))
                db.delete(BotDatabaseHelper.TABLE_GROUP_PROFILES, "group_id = ?", arrayOf(groupId))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            refreshFlowsLocked(db)
        }
    }

    // ---- Per-Group Session Lifecycle APIs (Token Budget + Cold-Idle Compaction + Prefix KV Cache) ----

    fun getActiveSession(groupId: String): GroupSession? {
        synchronized(lock) {
            return queryActiveSessionLocked(requireHelper().readableDatabase, groupId)
        }
    }

    fun getSessionMessages(sessionId: String): List<ChatMessage> {
        synchronized(lock) {
            return loadSessionMessagesLocked(requireHelper().readableDatabase, sessionId)
        }
    }

    fun isGroupSessionCooledDown(
        groupId: String,
        warmIdleTtlMs: Long = WARM_SESSION_TTL_MS,
        reviveTtlMs: Long = FOLLOW_UP_REVIVE_TTL_MS,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (groupId.isBlank()) return false
        synchronized(lock) {
            val db = requireHelper().readableDatabase
            val active = queryActiveSessionLocked(db, groupId)
            if (active != null && active.turnCount > 0) {
                val idleMs = (nowMs - active.lastActiveAt).coerceAtLeast(0L)
                return idleMs > warmIdleTtlMs && idleMs <= reviveTtlMs
            }
            val latestArchived = queryLatestRevivableSessionLocked(db, groupId, reviveTtlMs, nowMs)
            return latestArchived != null
        }
    }

    fun hasAnyRevivableSession(
        groupId: String,
        reviveTtlMs: Long = FOLLOW_UP_REVIVE_TTL_MS,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (groupId.isBlank()) return false
        synchronized(lock) {
            val db = requireHelper().readableDatabase
            val active = queryActiveSessionLocked(db, groupId)
            if (active != null && active.turnCount > 0 && (nowMs - active.lastActiveAt) <= reviveTtlMs) {
                return true
            }
            return queryLatestRevivableSessionLocked(db, groupId, reviveTtlMs, nowMs) != null
        }
    }

    /**
     * Searches recent assistant replies across active and archived sessions of [groupId]
     * to determine whether [quotedText] is quoting one of our own bot messages, and if so
     * returns the exact [BotReplySessionMatch] whose session should be revived.
     */
    fun findSessionMatchingBotReply(
        groupId: String,
        quotedText: String,
        reviveTtlMs: Long = FOLLOW_UP_REVIVE_TTL_MS,
        nowMs: Long = System.currentTimeMillis()
    ): BotReplySessionMatch? {
        if (groupId.isBlank() || quotedText.isBlank()) return null
        val cutoff = nowMs - reviveTtlMs
        val candidates = synchronized(lock) {
            val db = requireHelper().readableDatabase
            val list = ArrayList<Triple<String, Int, String>>()
            db.rawQuery(
                """
                SELECT m.session_id, s.epoch, m.content
                FROM ${BotDatabaseHelper.TABLE_SESSION_MESSAGES} m
                INNER JOIN ${BotDatabaseHelper.TABLE_GROUP_SESSIONS} s
                    ON m.session_id = s.session_id
                WHERE m.group_id = ?
                  AND m.role = 'assistant'
                  AND s.last_active_at >= ?
                ORDER BY m.id DESC
                LIMIT 40
                """.trimIndent(),
                arrayOf(groupId, cutoff.toString())
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    list.add(
                        Triple(
                            cursor.getString(0),
                            cursor.getInt(1),
                            cursor.getString(2).orEmpty()
                        )
                    )
                }
            }
            list
        }
        return matchBotReplyCandidate(quotedText, candidates)
    }

    internal fun matchBotReplyCandidate(
        rawQuotedText: String,
        candidates: List<Triple<String, Int, String>>
    ): BotReplySessionMatch? {
        if (rawQuotedText.isBlank() || candidates.isEmpty()) return null
        val strippedAuthor = stripOptionalQuotedAuthorPrefix(rawQuotedText)
        val normalizedQuote = normalizeMatchText(strippedAuthor)
        if (normalizedQuote.length < 4) return null
        val probe = normalizedQuote.take(40)

        for ((sessionId, epoch, replyContent) in candidates) {
            val normalizedReply = normalizeMatchText(replyContent)
            if (normalizedReply.length < 4) continue
            val directHit = normalizedReply.contains(probe) ||
                (normalizedReply.length >= 8 && normalizedQuote.contains(normalizedReply.take(28)))
            if (directHit) {
                return BotReplySessionMatch(
                    sessionId = sessionId,
                    epoch = epoch,
                    matchedReplyPreview = replyContent.trim().take(48)
                )
            }
            // Fuzzy fallback for slightly OCR-truncated quote pills (e.g. missing 1-2 chars).
            if (probe.length >= 8 && bigramOverlapRatio(probe, normalizedReply) >= 0.72) {
                return BotReplySessionMatch(
                    sessionId = sessionId,
                    epoch = epoch,
                    matchedReplyPreview = replyContent.trim().take(48)
                )
            }
        }
        return null
    }

    private fun stripOptionalQuotedAuthorPrefix(text: String): String {
        val trimmed = text.trim()
        val colonIdx = trimmed.indexOfAny(charArrayOf(':', '：'))
        if (colonIdx in 1..28) {
            val prefix = trimmed.substring(0, colonIdx).trim()
            if (!prefix.equals("http", ignoreCase = true) &&
                !prefix.equals("https", ignoreCase = true) &&
                !prefix.contains('\n')
            ) {
                val rest = trimmed.substring(colonIdx + 1).trim()
                if (rest.length >= 4) return rest
            }
        }
        return trimmed
    }

    private fun normalizeMatchText(text: String): String {
        return text
            .replace(Regex("""[…\.]{2,}$"""), "")
            .replace(Regex("""[\s「」『』“”"'‘’【】\[\]（）()·•,，。!！?？:：;；\-—]+"""), "")
            .lowercase()
    }

    private fun bigramOverlapRatio(needle: String, haystack: String): Double {
        if (needle.length < 2 || haystack.length < 2) return 0.0
        var hits = 0
        val total = needle.length - 1
        for (i in 0 until total) {
            val bg = needle.substring(i, i + 2)
            if (haystack.contains(bg)) hits++
        }
        return hits.toDouble() / total.toDouble()
    }

    fun acquireOrRotateSession(
        groupId: String,
        modelName: String,
        profileFingerprint: String,
        maxTokens: Int,
        maxRounds: Int,
        buildFrozenSystemPrompt: (nextEpoch: Int, handoffSummary: String) -> String,
        isFollowUpToBot: Boolean = false,
        reviveSessionId: String? = null,
        coldIdleTtlMs: Long = WARM_SESSION_TTL_MS,
        coldIdleMinTokens: Int = COLD_IDLE_MIN_TOKENS,
        hardIdleTtlMs: Long = FOLLOW_UP_REVIVE_TTL_MS,
        nowMs: Long = System.currentTimeMillis()
    ): SessionAcquireResult {
        synchronized(lock) {
            val db = requireHelper().writableDatabase
            val active = queryActiveSessionLocked(db, groupId)

            // 1. Follow-up targeting a specific archived/cooled session (e.g. quoting a specific bot reply):
            if (!reviveSessionId.isNullOrBlank()) {
                val target = querySessionByIdLocked(db, reviveSessionId)
                if (target != null &&
                    target.groupId == groupId &&
                    target.turnCount > 0 &&
                    (nowMs - target.lastActiveAt).coerceAtLeast(0L) <= hardIdleTtlMs &&
                    (maxTokens <= 0 || target.estimatedTokens < maxTokens) &&
                    (maxRounds <= 0 || target.turnCount < maxRounds)
                ) {
                    val idleMs = (nowMs - target.lastActiveAt).coerceAtLeast(0L)
                    val wasCooledOrInactive = !target.isActive || idleMs > coldIdleTtlMs
                    val revived = reactivateSessionLocked(
                        db = db,
                        target = target,
                        modelName = modelName,
                        profileFingerprint = profileFingerprint,
                        buildFrozenSystemPrompt = buildFrozenSystemPrompt,
                        nowMs = nowMs
                    )
                    val history = if (maxRounds > 0) loadSessionMessagesLocked(db, revived.sessionId) else emptyList()
                    val idleMin = (idleMs / 60_000L).coerceAtLeast(1L)
                    return SessionAcquireResult(
                        session = revived,
                        historyMessages = history,
                        rotatedFromPrevious = false,
                        rotationReason = null,
                        previousSessionId = null,
                        revivedFromCooldown = wasCooledOrInactive,
                        revivalReason = if (wasCooledOrInactive) {
                            "引用机器人回复，已复用冷却会话 Session#e${revived.epoch}（空闲${idleMin}分钟）"
                        } else {
                            null
                        }
                    )
                }
            }

            // 2. Follow-up without an explicit session ID: revive active cooled session or latest archived session.
            if (isFollowUpToBot) {
                val candidate = if (active != null && active.turnCount > 0) {
                    active
                } else {
                    queryLatestRevivableSessionLocked(db, groupId, hardIdleTtlMs, nowMs)
                }
                if (candidate != null &&
                    (nowMs - candidate.lastActiveAt).coerceAtLeast(0L) <= hardIdleTtlMs &&
                    (maxTokens <= 0 || candidate.estimatedTokens < maxTokens) &&
                    (maxRounds <= 0 || candidate.turnCount < maxRounds)
                ) {
                    val idleMs = (nowMs - candidate.lastActiveAt).coerceAtLeast(0L)
                    val wasCooledOrInactive = !candidate.isActive || idleMs > coldIdleTtlMs
                    val revived = reactivateSessionLocked(
                        db = db,
                        target = candidate,
                        modelName = modelName,
                        profileFingerprint = profileFingerprint,
                        buildFrozenSystemPrompt = buildFrozenSystemPrompt,
                        nowMs = nowMs
                    )
                    val history = if (maxRounds > 0) loadSessionMessagesLocked(db, revived.sessionId) else emptyList()
                    val idleMin = (idleMs / 60_000L).coerceAtLeast(1L)
                    return SessionAcquireResult(
                        session = revived,
                        historyMessages = history,
                        rotatedFromPrevious = false,
                        rotationReason = null,
                        previousSessionId = null,
                        revivedFromCooldown = wasCooledOrInactive,
                        revivalReason = if (wasCooledOrInactive) {
                            "追问复活冷却会话 Session#e${revived.epoch}（空闲${idleMin}分钟）"
                        } else {
                            null
                        }
                    )
                }
            }

            val rotationReason = evaluateSessionRotationReason(
                active = active,
                profileFingerprint = profileFingerprint,
                maxTokens = maxTokens,
                maxRounds = maxRounds,
                isFollowUpToBot = isFollowUpToBot,
                coldIdleTtlMs = coldIdleTtlMs,
                coldIdleMinTokens = coldIdleMinTokens,
                hardIdleTtlMs = hardIdleTtlMs,
                nowMs = nowMs
            )

            if (active != null && rotationReason == null) {
                val history = if (maxRounds > 0) {
                    loadSessionMessagesLocked(db, active.sessionId)
                } else {
                    emptyList()
                }
                return SessionAcquireResult(
                    session = active,
                    historyMessages = history,
                    rotatedFromPrevious = false,
                    rotationReason = null,
                    previousSessionId = null
                )
            }

            val profile = queryProfileByIdLocked(db, groupId)
            val isCooldownRotation = rotationReason?.contains("会话已冷却") == true
            // When rotating due to 5-minute idle cooldown, start a truly clean fresh session
            // without injecting the previous unrelated topic's handoff summary (the cooled session
            // stays archived in SQLite so quoting our reply revives it cleanly on demand).
            val handoffSummary = if (isCooldownRotation) {
                ""
            } else {
                profile?.pendingHandoffSummary?.trim().orEmpty()
            }
            val nextEpoch = queryMaxEpochLocked(db, groupId) + 1
            val frozenPrompt = buildFrozenSystemPrompt(nextEpoch, handoffSummary)
            val initialTokens = TokenEstimator.estimateText(frozenPrompt)
            val newSessionId = "$groupId#e$nextEpoch"
            val newSession = GroupSession(
                sessionId = newSessionId,
                groupId = groupId,
                epoch = nextEpoch,
                isActive = true,
                modelName = modelName,
                profileFingerprint = profileFingerprint,
                frozenSystemPrompt = frozenPrompt,
                handoffSummary = handoffSummary,
                disclosedDocs = emptySet(),
                lastAmbientId = 0L,
                turnCount = 0,
                estimatedTokens = initialTokens,
                createdAt = nowMs,
                lastActiveAt = nowMs
            )

            db.beginTransaction()
            try {
                deactivateSessionsLocked(db, groupId)
                db.insertWithOnConflict(
                    BotDatabaseHelper.TABLE_GROUP_SESSIONS,
                    null,
                    newSession.toContentValues(),
                    SQLiteDatabase.CONFLICT_REPLACE
                )
                if (handoffSummary.isNotEmpty()) {
                    val cvClearHandoff = ContentValues().apply { put("pending_handoff_summary", "") }
                    db.update(
                        BotDatabaseHelper.TABLE_GROUP_PROFILES,
                        cvClearHandoff,
                        "group_id = ?",
                        arrayOf(groupId)
                    )
                }
                pruneOldInactiveSessionsLocked(db, groupId)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            refreshFlowsLocked(db)

            return SessionAcquireResult(
                session = newSession,
                historyMessages = emptyList(),
                rotatedFromPrevious = active != null,
                rotationReason = rotationReason,
                previousSessionId = active?.sessionId
            )
        }
    }

    internal fun evaluateSessionRotationReason(
        active: GroupSession?,
        profileFingerprint: String,
        maxTokens: Int,
        maxRounds: Int,
        isFollowUpToBot: Boolean = false,
        coldIdleTtlMs: Long = WARM_SESSION_TTL_MS,
        coldIdleMinTokens: Int = COLD_IDLE_MIN_TOKENS,
        hardIdleTtlMs: Long = FOLLOW_UP_REVIVE_TTL_MS,
        nowMs: Long = System.currentTimeMillis()
    ): String? {
        if (active == null) return "首次创建会话"
        if (active.profileFingerprint != profileFingerprint) return "群配置/模型变更"

        val idleMs = (nowMs - active.lastActiveAt).coerceAtLeast(0L)
        if (idleMs > hardIdleTtlMs) {
            val hours = (hardIdleTtlMs / (60L * 60L * 1000L)).coerceAtLeast(1L)
            return "会话空闲超${hours}小时"
        }
        if (!isFollowUpToBot && idleMs > coldIdleTtlMs && active.estimatedTokens >= coldIdleMinTokens) {
            val mins = (coldIdleTtlMs / 60_000L).coerceAtLeast(1L)
            return "会话已冷却（空闲超${mins}分钟，新开轻量会话）"
        }
        if (maxTokens > 0 && active.estimatedTokens >= maxTokens) {
            return "达到Token预算上限(${TokenEstimator.formatCompact(active.estimatedTokens)}/${TokenEstimator.formatCompact(maxTokens)})"
        }
        if (maxRounds > 0 && active.turnCount >= maxRounds) {
            return "达到单会话最大轮数(${active.turnCount}/$maxRounds)"
        }
        return null
    }

    private fun reactivateSessionLocked(
        db: SQLiteDatabase,
        target: GroupSession,
        modelName: String,
        profileFingerprint: String,
        buildFrozenSystemPrompt: (nextEpoch: Int, handoffSummary: String) -> String,
        nowMs: Long
    ): GroupSession {
        val fingerprintChanged = target.profileFingerprint != profileFingerprint
        val updatedPrompt = if (fingerprintChanged) {
            buildFrozenSystemPrompt(target.epoch, target.handoffSummary)
        } else {
            target.frozenSystemPrompt
        }
        val revived = target.copy(
            isActive = true,
            modelName = if (fingerprintChanged) modelName else target.modelName,
            profileFingerprint = profileFingerprint,
            frozenSystemPrompt = updatedPrompt,
            lastActiveAt = nowMs
        )
        db.beginTransaction()
        try {
            deactivateSessionsLocked(db, target.groupId)
            val cv = ContentValues().apply {
                put("is_active", 1)
                put("last_active_at", nowMs)
                if (fingerprintChanged) {
                    put("model_name", revived.modelName)
                    put("profile_fingerprint", revived.profileFingerprint)
                    put("frozen_system_prompt", revived.frozenSystemPrompt)
                }
            }
            db.update(
                BotDatabaseHelper.TABLE_GROUP_SESSIONS,
                cv,
                "session_id = ?",
                arrayOf(target.sessionId)
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        refreshFlowsLocked(db)
        return revived
    }

    private fun queryLatestRevivableSessionLocked(
        db: SQLiteDatabase,
        groupId: String,
        reviveTtlMs: Long,
        nowMs: Long
    ): GroupSession? {
        val cutoff = nowMs - reviveTtlMs
        db.rawQuery(
            """
            SELECT session_id, group_id, epoch, is_active, model_name, profile_fingerprint,
                   frozen_system_prompt, handoff_summary, disclosed_docs, last_ambient_id,
                   turn_count, estimated_tokens, created_at, last_active_at
            FROM ${BotDatabaseHelper.TABLE_GROUP_SESSIONS}
            WHERE group_id = ? AND turn_count > 0 AND last_active_at >= ?
            ORDER BY last_active_at DESC
            LIMIT 1
            """.trimIndent(),
            arrayOf(groupId, cutoff.toString())
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.toGroupSession() else null
        }
    }

    fun recordSessionRound(
        sessionId: String,
        groupId: String,
        sender: String,
        storedUserText: String,
        assistantText: String,
        verbatimTurnMessages: List<ChatMessage>,
        newlyDisclosedDocs: Collection<String>,
        newLastAmbientId: Long,
        actualTotalTokens: Int,
        maxRounds: Int,
        nowMs: Long = System.currentTimeMillis()
    ): Pair<GroupProfile?, GroupSession?> {
        val cleanUser = storedUserText.trim()
        val cleanAssistant = assistantText.trim()
        val cleanSender = sender.trim()

        val keepTurnRows = maxOf(maxRounds.coerceAtLeast(1), MIN_TURNS_STORAGE_KEEP_ROUNDS) * 2
        synchronized(lock) {
            val db = requireHelper().writableDatabase
            val currentSession = querySessionByIdLocked(db, sessionId)

            db.beginTransaction()
            try {
                if (maxRounds > 0 && currentSession != null && verbatimTurnMessages.isNotEmpty()) {
                    var offset = 0L
                    for (msg in verbatimTurnMessages) {
                        val cv = ContentValues().apply {
                            put("session_id", sessionId)
                            put("group_id", groupId)
                            put("role", msg.role)
                            put("content", msg.content)
                            put("created_at", nowMs + offset)
                        }
                        db.insert(BotDatabaseHelper.TABLE_SESSION_MESSAGES, null, cv)
                        offset++
                    }
                }

                if (currentSession != null) {
                    val mergedDocs = LinkedHashSet(currentSession.disclosedDocs)
                    for (doc in newlyDisclosedDocs) {
                        val cleanDoc = doc.trim().lowercase()
                        if (cleanDoc.isNotEmpty()) mergedDocs.add(cleanDoc)
                    }
                    val updatedAmbientId = maxOf(currentSession.lastAmbientId, newLastAmbientId)
                    val updatedTokens = if (actualTotalTokens > 0) {
                        actualTotalTokens
                    } else {
                        currentSession.estimatedTokens + TokenEstimator.estimateMessages(verbatimTurnMessages)
                    }
                    val cvSession = ContentValues().apply {
                        put("disclosed_docs", mergedDocs.joinToString(","))
                        put("last_ambient_id", updatedAmbientId)
                        put("turn_count", currentSession.turnCount + 1)
                        put("estimated_tokens", updatedTokens)
                        put("last_active_at", nowMs)
                    }
                    db.update(
                        BotDatabaseHelper.TABLE_GROUP_SESSIONS,
                        cvSession,
                        "session_id = ?",
                        arrayOf(sessionId)
                    )
                }

                if (cleanUser.isNotEmpty() && cleanAssistant.isNotEmpty()) {
                    val userCv = ContentValues().apply {
                        put("group_id", groupId)
                        put("sender", cleanSender)
                        put("role", "user")
                        put("content", cleanUser)
                        put("created_at", nowMs)
                    }
                    db.insert(BotDatabaseHelper.TABLE_CHAT_TURNS, null, userCv)

                    val assistantCv = ContentValues().apply {
                        put("group_id", groupId)
                        put("sender", "")
                        put("role", "assistant")
                        put("content", cleanAssistant)
                        put("created_at", nowMs + 1L)
                    }
                    db.insert(BotDatabaseHelper.TABLE_CHAT_TURNS, null, assistantCv)

                    db.execSQL(
                        """
                        DELETE FROM ${BotDatabaseHelper.TABLE_CHAT_TURNS}
                        WHERE group_id = ?
                          AND id NOT IN (
                            SELECT id FROM ${BotDatabaseHelper.TABLE_CHAT_TURNS}
                            WHERE group_id = ?
                            ORDER BY id DESC
                            LIMIT ?
                          )
                        """.trimIndent(),
                        arrayOf(groupId, groupId, keepTurnRows)
                    )
                }

                db.execSQL(
                    """
                    UPDATE ${BotDatabaseHelper.TABLE_GROUP_PROFILES}
                    SET turns_since_summary = turns_since_summary + 1,
                        last_active_at = ?
                    WHERE group_id = ?
                    """.trimIndent(),
                    arrayOf(nowMs, groupId)
                )

                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }

            val updatedProfile = queryProfileByIdLocked(db, groupId)
            val updatedSession = querySessionByIdLocked(db, sessionId)
            refreshFlowsLocked(db)
            return updatedProfile to updatedSession
        }
    }

    /**
     * Applies background session compaction: updates L3 long-term memory, stages a compact
     * handoff summary for the next epoch, and closes the compacted session so the next turn
     * seamlessly starts a fresh low-token KV-cached Session Epoch.
     */
    fun applySessionCompaction(
        groupId: String,
        closingSessionId: String?,
        updatedLongTermMemory: String?,
        handoffSummary: String,
        closeSession: Boolean = true
    ): GroupProfile? {
        val cleanHandoff = handoffSummary.trim().take(GroupProfile.MAX_HANDOFF_CHARS)
        synchronized(lock) {
            val db = requireHelper().writableDatabase
            val profile = queryProfileByIdLocked(db, groupId) ?: return null

            db.beginTransaction()
            try {
                val cvProfile = ContentValues().apply {
                    if (profile.longTermEnabled && !updatedLongTermMemory.isNullOrBlank()) {
                        put("long_term_memory", updatedLongTermMemory.trim().take(GroupProfile.MAX_LONG_TERM_CHARS))
                        put("turns_since_summary", 0)
                    }
                    if (cleanHandoff.isNotEmpty() && closeSession) {
                        put("pending_handoff_summary", cleanHandoff)
                    }
                }
                if (cvProfile.size() > 0) {
                    db.update(
                        BotDatabaseHelper.TABLE_GROUP_PROFILES,
                        cvProfile,
                        "group_id = ?",
                        arrayOf(groupId)
                    )
                }

                if (closeSession && !closingSessionId.isNullOrBlank()) {
                    val cvSession = ContentValues().apply { put("is_active", 0) }
                    db.update(
                        BotDatabaseHelper.TABLE_GROUP_SESSIONS,
                        cvSession,
                        "session_id = ? AND is_active = 1",
                        arrayOf(closingSessionId)
                    )
                } else {
                    removeDisclosedDocFromActiveSessionLocked(db, groupId, WikiRepository.DOC_GROUP_MEMORY)
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }

            val updated = queryProfileByIdLocked(db, groupId)
            refreshFlowsLocked(db)
            return updated
        }
    }

    fun closeActiveSession(groupId: String): String? {
        synchronized(lock) {
            val db = requireHelper().writableDatabase
            val active = queryActiveSessionLocked(db, groupId) ?: return null
            deactivateSessionsLocked(db, groupId)
            refreshFlowsLocked(db)
            return active.sessionId
        }
    }

    // ---- L1 Ambient Buffer APIs ----

    fun appendAmbientMessage(
        groupId: String,
        sender: String,
        content: String,
        maxKeep: Int = GroupProfile.DEFAULT_AMBIENT_MAX_MESSAGES,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        val cleanContent = content.trim()
        val cleanSender = sender.trim()
        if (groupId.isBlank() || cleanContent.isEmpty()) return false

        synchronized(lock) {
            val db = requireHelper().writableDatabase

            db.rawQuery(
                """
                SELECT sender, content, created_at
                FROM ${BotDatabaseHelper.TABLE_AMBIENT_MESSAGES}
                WHERE group_id = ?
                ORDER BY id DESC
                LIMIT 1
                """.trimIndent(),
                arrayOf(groupId)
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    val prevSender = cursor.getString(0)
                    val prevContent = cursor.getString(1)
                    val prevTime = cursor.getLong(2)
                    if (prevSender == cleanSender &&
                        prevContent == cleanContent &&
                        (nowMs - prevTime) <= AMBIENT_DEDUP_WINDOW_MS
                    ) {
                        return false
                    }
                }
            }

            val keepCount = maxOf(maxKeep.coerceAtLeast(1), MIN_AMBIENT_STORAGE_KEEP)
            db.beginTransaction()
            try {
                val cv = ContentValues().apply {
                    put("group_id", groupId)
                    put("sender", cleanSender)
                    put("content", cleanContent)
                    put("created_at", nowMs)
                }
                db.insert(BotDatabaseHelper.TABLE_AMBIENT_MESSAGES, null, cv)

                db.execSQL(
                    """
                    DELETE FROM ${BotDatabaseHelper.TABLE_AMBIENT_MESSAGES}
                    WHERE group_id = ?
                      AND id NOT IN (
                        SELECT id FROM ${BotDatabaseHelper.TABLE_AMBIENT_MESSAGES}
                        WHERE group_id = ?
                        ORDER BY id DESC
                        LIMIT ?
                      )
                    """.trimIndent(),
                    arrayOf(groupId, groupId, keepCount)
                )
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            refreshFlowsLocked(db)
            return true
        }
    }

    fun getRecentAmbientMessages(
        groupId: String,
        limit: Int,
        ttlMs: Long = DEFAULT_AMBIENT_TTL_MS,
        nowMs: Long = System.currentTimeMillis()
    ): List<AmbientMessage> {
        return getAmbientMessagesAfter(
            groupId = groupId,
            afterId = 0L,
            limit = limit,
            ttlMs = ttlMs,
            nowMs = nowMs
        )
    }

    fun getAmbientMessagesAfter(
        groupId: String,
        afterId: Long,
        limit: Int,
        ttlMs: Long = DEFAULT_AMBIENT_TTL_MS,
        nowMs: Long = System.currentTimeMillis()
    ): List<AmbientMessage> {
        if (groupId.isBlank() || limit <= 0) return emptyList()
        val cutoff = nowMs - ttlMs

        synchronized(lock) {
            val db = requireHelper().readableDatabase
            val list = ArrayList<AmbientMessage>()
            db.rawQuery(
                """
                SELECT id, group_id, sender, content, created_at
                FROM ${BotDatabaseHelper.TABLE_AMBIENT_MESSAGES}
                WHERE group_id = ? AND id > ? AND created_at >= ?
                ORDER BY id DESC
                LIMIT ?
                """.trimIndent(),
                arrayOf(groupId, afterId.toString(), cutoff.toString(), limit.toString())
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    list.add(
                        AmbientMessage(
                            id = cursor.getLong(0),
                            groupId = cursor.getString(1),
                            sender = cursor.getString(2),
                            content = cursor.getString(3),
                            createdAt = cursor.getLong(4)
                        )
                    )
                }
            }
            list.reverse()
            return list
        }
    }

    fun getRecentShortTermTurns(
        groupId: String,
        maxRounds: Int,
        ttlMs: Long = DEFAULT_SHORT_TERM_TTL_MS,
        nowMs: Long = System.currentTimeMillis()
    ): List<StoredChatTurn> {
        if (groupId.isBlank() || maxRounds <= 0) return emptyList()
        val cutoff = nowMs - ttlMs
        val maxRows = maxRounds * 2

        synchronized(lock) {
            val db = requireHelper().readableDatabase
            val list = ArrayList<StoredChatTurn>()
            db.rawQuery(
                """
                SELECT id, group_id, sender, role, content, created_at
                FROM ${BotDatabaseHelper.TABLE_CHAT_TURNS}
                WHERE group_id = ? AND created_at >= ?
                ORDER BY id DESC
                LIMIT ?
                """.trimIndent(),
                arrayOf(groupId, cutoff.toString(), maxRows.toString())
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    list.add(
                        StoredChatTurn(
                            id = cursor.getLong(0),
                            groupId = cursor.getString(1),
                            sender = cursor.getString(2),
                            role = cursor.getString(3),
                            content = cursor.getString(4),
                            createdAt = cursor.getLong(5)
                        )
                    )
                }
            }
            list.reverse()
            while (list.isNotEmpty() && list.first().role != "user") {
                list.removeAt(0)
            }
            return list
        }
    }

    // ---- L3 Long-Term Memory APIs ----

    fun appendLongTermFact(groupId: String, fact: String): GroupProfile? {
        val cleanFact = fact.trim().replace("\r\n", "\n").replace("\n", " ")
        if (groupId.isBlank() || cleanFact.isEmpty()) return getProfile(groupId)

        synchronized(lock) {
            val db = requireHelper().writableDatabase
            val profile = queryProfileByIdLocked(db, groupId) ?: return null
            val bullet = if (cleanFact.startsWith("- ") || cleanFact.startsWith("• ")) {
                cleanFact
            } else {
                "- $cleanFact"
            }

            val existingLines = profile.longTermMemory
                .lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toMutableList()

            val duplicate = existingLines.any {
                it.removePrefix("- ").removePrefix("• ").trim().equals(
                    cleanFact.removePrefix("- ").removePrefix("• ").trim(),
                    ignoreCase = true
                )
            }
            if (!duplicate) {
                existingLines.add(bullet)
            }

            while (existingLines.size > 1 && existingLines.joinToString("\n").length > GroupProfile.MAX_LONG_TERM_CHARS) {
                existingLines.removeAt(0)
            }
            val merged = existingLines.joinToString("\n").take(GroupProfile.MAX_LONG_TERM_CHARS)

            val cv = ContentValues().apply {
                put("long_term_memory", merged)
                put("last_active_at", System.currentTimeMillis())
            }
            db.update(
                BotDatabaseHelper.TABLE_GROUP_PROFILES,
                cv,
                "group_id = ?",
                arrayOf(groupId)
            )
            removeDisclosedDocFromActiveSessionLocked(db, groupId, WikiRepository.DOC_GROUP_MEMORY)
            val updated = queryProfileByIdLocked(db, groupId)
            refreshFlowsLocked(db)
            return updated
        }
    }

    fun updateLongTermMemory(
        groupId: String,
        newMemory: String,
        resetSummaryCounter: Boolean = true
    ): GroupProfile? {
        val sanitized = newMemory.trim().take(GroupProfile.MAX_LONG_TERM_CHARS)
        synchronized(lock) {
            val db = requireHelper().writableDatabase
            val cv = ContentValues().apply {
                put("long_term_memory", sanitized)
                if (resetSummaryCounter) {
                    put("turns_since_summary", 0)
                }
            }
            db.update(
                BotDatabaseHelper.TABLE_GROUP_PROFILES,
                cv,
                "group_id = ?",
                arrayOf(groupId)
            )
            removeDisclosedDocFromActiveSessionLocked(db, groupId, WikiRepository.DOC_GROUP_MEMORY)
            val updated = queryProfileByIdLocked(db, groupId)
            refreshFlowsLocked(db)
            return updated
        }
    }

    fun getMemoryStats(groupId: String): GroupMemoryStats {
        synchronized(lock) {
            val db = requireHelper().readableDatabase
            val ambientCount = queryCountLocked(
                db,
                "SELECT COUNT(*) FROM ${BotDatabaseHelper.TABLE_AMBIENT_MESSAGES} WHERE group_id = ?",
                arrayOf(groupId)
            )
            val turnRows = queryCountLocked(
                db,
                "SELECT COUNT(*) FROM ${BotDatabaseHelper.TABLE_CHAT_TURNS} WHERE group_id = ?",
                arrayOf(groupId)
            )
            val profile = queryProfileByIdLocked(db, groupId)
            val activeSession = queryActiveSessionLocked(db, groupId)
            return GroupMemoryStats(
                ambientCount = ambientCount,
                shortTermRounds = turnRows / 2,
                longTermChars = profile?.longTermMemory?.trim()?.length ?: 0,
                activeSessionEpoch = activeSession?.epoch ?: 0,
                activeSessionTurns = activeSession?.turnCount ?: 0,
                activeSessionTokens = activeSession?.estimatedTokens ?: 0
            )
        }
    }

    fun clearRecentMemory(groupId: String): Boolean {
        synchronized(lock) {
            val db = requireHelper().writableDatabase
            var removed = 0
            db.beginTransaction()
            try {
                removed += db.delete(BotDatabaseHelper.TABLE_AMBIENT_MESSAGES, "group_id = ?", arrayOf(groupId))
                removed += db.delete(BotDatabaseHelper.TABLE_CHAT_TURNS, "group_id = ?", arrayOf(groupId))
                removed += db.delete(BotDatabaseHelper.TABLE_SESSION_MESSAGES, "group_id = ?", arrayOf(groupId))
                removed += deactivateSessionsLocked(db, groupId)
                val cvHandoff = ContentValues().apply { put("pending_handoff_summary", "") }
                db.update(BotDatabaseHelper.TABLE_GROUP_PROFILES, cvHandoff, "group_id = ?", arrayOf(groupId))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            refreshFlowsLocked(db)
            return removed > 0
        }
    }

    fun clearAllMemory(groupId: String): Boolean {
        synchronized(lock) {
            val db = requireHelper().writableDatabase
            val hadLongTerm = queryProfileByIdLocked(db, groupId)?.longTermMemory?.isNotBlank() == true
            var removed = 0
            db.beginTransaction()
            try {
                removed += db.delete(BotDatabaseHelper.TABLE_AMBIENT_MESSAGES, "group_id = ?", arrayOf(groupId))
                removed += db.delete(BotDatabaseHelper.TABLE_CHAT_TURNS, "group_id = ?", arrayOf(groupId))
                removed += db.delete(BotDatabaseHelper.TABLE_SESSION_MESSAGES, "group_id = ?", arrayOf(groupId))
                removed += deactivateSessionsLocked(db, groupId)
                val cv = ContentValues().apply {
                    put("long_term_memory", "")
                    put("pending_handoff_summary", "")
                    put("turns_since_summary", 0)
                }
                db.update(BotDatabaseHelper.TABLE_GROUP_PROFILES, cv, "group_id = ?", arrayOf(groupId))
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            refreshFlowsLocked(db)
            return removed > 0 || hadLongTerm
        }
    }

    fun clearAllGroupsRecentMemory(): Int {
        synchronized(lock) {
            val db = requireHelper().writableDatabase
            var removed = 0
            db.beginTransaction()
            try {
                removed += db.delete(BotDatabaseHelper.TABLE_AMBIENT_MESSAGES, null, null)
                removed += db.delete(BotDatabaseHelper.TABLE_CHAT_TURNS, null, null)
                removed += db.delete(BotDatabaseHelper.TABLE_SESSION_MESSAGES, null, null)
                val cvSession = ContentValues().apply { put("is_active", 0) }
                removed += db.update(BotDatabaseHelper.TABLE_GROUP_SESSIONS, cvSession, "is_active = 1", null)
                val cvHandoff = ContentValues().apply { put("pending_handoff_summary", "") }
                db.update(BotDatabaseHelper.TABLE_GROUP_PROFILES, cvHandoff, null, null)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            refreshFlowsLocked(db)
            return removed
        }
    }

    // ---- Internal Helpers ----

    private data class ActiveSessionBrief(
        val epoch: Int,
        val turns: Int,
        val tokens: Int
    )

    private fun refreshFlowsLocked(db: SQLiteDatabase) {
        val allProfiles = loadAllProfilesLocked(db)
        val ambientCounts = queryGroupedCountsLocked(
            db,
            "SELECT group_id, COUNT(*) FROM ${BotDatabaseHelper.TABLE_AMBIENT_MESSAGES} GROUP BY group_id"
        )
        val turnCounts = queryGroupedCountsLocked(
            db,
            "SELECT group_id, COUNT(*) FROM ${BotDatabaseHelper.TABLE_CHAT_TURNS} GROUP BY group_id"
        )
        val activeSessions = queryActiveSessionMapLocked(db)

        val statsMap = LinkedHashMap<String, GroupMemoryStats>(allProfiles.size)
        var activeCount = 0
        for (profile in allProfiles) {
            val ambient = ambientCounts[profile.groupId] ?: 0
            val rounds = (turnCounts[profile.groupId] ?: 0) / 2
            val longChars = profile.longTermMemory.trim().length
            val brief = activeSessions[profile.groupId]
            val stats = GroupMemoryStats(
                ambientCount = ambient,
                shortTermRounds = rounds,
                longTermChars = longChars,
                activeSessionEpoch = brief?.epoch ?: 0,
                activeSessionTurns = brief?.turns ?: 0,
                activeSessionTokens = brief?.tokens ?: 0
            )
            statsMap[profile.groupId] = stats
            if (ambient > 0 || rounds > 0 || longChars > 0 || (brief?.turns ?: 0) > 0) {
                activeCount++
            }
        }

        _profiles.value = allProfiles
        _memoryStatsMap.value = statsMap
        _activeMemoryGroupCount.value = activeCount
    }

    private fun queryActiveSessionLocked(db: SQLiteDatabase, groupId: String): GroupSession? {
        db.rawQuery(
            """
            SELECT session_id, group_id, epoch, is_active, model_name, profile_fingerprint,
                   frozen_system_prompt, handoff_summary, disclosed_docs, last_ambient_id,
                   turn_count, estimated_tokens, created_at, last_active_at
            FROM ${BotDatabaseHelper.TABLE_GROUP_SESSIONS}
            WHERE group_id = ? AND is_active = 1
            ORDER BY epoch DESC
            LIMIT 1
            """.trimIndent(),
            arrayOf(groupId)
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.toGroupSession() else null
        }
    }

    private fun querySessionByIdLocked(db: SQLiteDatabase, sessionId: String): GroupSession? {
        db.rawQuery(
            """
            SELECT session_id, group_id, epoch, is_active, model_name, profile_fingerprint,
                   frozen_system_prompt, handoff_summary, disclosed_docs, last_ambient_id,
                   turn_count, estimated_tokens, created_at, last_active_at
            FROM ${BotDatabaseHelper.TABLE_GROUP_SESSIONS}
            WHERE session_id = ?
            LIMIT 1
            """.trimIndent(),
            arrayOf(sessionId)
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.toGroupSession() else null
        }
    }

    private fun queryMaxEpochLocked(db: SQLiteDatabase, groupId: String): Int {
        db.rawQuery(
            "SELECT COALESCE(MAX(epoch), 0) FROM ${BotDatabaseHelper.TABLE_GROUP_SESSIONS} WHERE group_id = ?",
            arrayOf(groupId)
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    private fun loadSessionMessagesLocked(db: SQLiteDatabase, sessionId: String): List<ChatMessage> {
        val list = ArrayList<ChatMessage>()
        db.rawQuery(
            """
            SELECT role, content
            FROM ${BotDatabaseHelper.TABLE_SESSION_MESSAGES}
            WHERE session_id = ?
            ORDER BY id ASC
            """.trimIndent(),
            arrayOf(sessionId)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(ChatMessage(role = cursor.getString(0), content = cursor.getString(1)))
            }
        }
        return list
    }

    private fun deactivateSessionsLocked(db: SQLiteDatabase, groupId: String): Int {
        val cv = ContentValues().apply { put("is_active", 0) }
        return db.update(
            BotDatabaseHelper.TABLE_GROUP_SESSIONS,
            cv,
            "group_id = ? AND is_active = 1",
            arrayOf(groupId)
        )
    }

    private fun pruneOldInactiveSessionsLocked(db: SQLiteDatabase, groupId: String) {
        db.execSQL(
            """
            DELETE FROM ${BotDatabaseHelper.TABLE_SESSION_MESSAGES}
            WHERE group_id = ?
              AND session_id NOT IN (
                SELECT session_id FROM ${BotDatabaseHelper.TABLE_GROUP_SESSIONS}
                WHERE group_id = ?
                ORDER BY last_active_at DESC
                LIMIT $MAX_ARCHIVED_SESSIONS_PER_GROUP
              )
            """.trimIndent(),
            arrayOf(groupId, groupId)
        )
        db.execSQL(
            """
            DELETE FROM ${BotDatabaseHelper.TABLE_GROUP_SESSIONS}
            WHERE group_id = ?
              AND session_id NOT IN (
                SELECT session_id FROM ${BotDatabaseHelper.TABLE_GROUP_SESSIONS}
                WHERE group_id = ?
                ORDER BY last_active_at DESC
                LIMIT $MAX_ARCHIVED_SESSIONS_PER_GROUP
              )
            """.trimIndent(),
            arrayOf(groupId, groupId)
        )
    }

    private fun removeDisclosedDocFromActiveSessionLocked(db: SQLiteDatabase, groupId: String, docId: String) {
        val active = queryActiveSessionLocked(db, groupId) ?: return
        if (docId !in active.disclosedDocs) return
        val remaining = active.disclosedDocs.filterNot { it == docId }
        val cv = ContentValues().apply {
            put("disclosed_docs", remaining.joinToString(","))
        }
        db.update(
            BotDatabaseHelper.TABLE_GROUP_SESSIONS,
            cv,
            "session_id = ?",
            arrayOf(active.sessionId)
        )
    }

    private fun queryActiveSessionMapLocked(db: SQLiteDatabase): Map<String, ActiveSessionBrief> {
        val map = HashMap<String, ActiveSessionBrief>()
        db.rawQuery(
            """
            SELECT group_id, epoch, turn_count, estimated_tokens
            FROM ${BotDatabaseHelper.TABLE_GROUP_SESSIONS}
            WHERE is_active = 1
            """.trimIndent(),
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                map[cursor.getString(0)] = ActiveSessionBrief(
                    epoch = cursor.getInt(1),
                    turns = cursor.getInt(2),
                    tokens = cursor.getInt(3)
                )
            }
        }
        return map
    }

    private fun loadAllProfilesLocked(db: SQLiteDatabase): List<GroupProfile> {
        val list = ArrayList<GroupProfile>()
        db.rawQuery(
            """
            SELECT group_id, notification_id, display_name, aliases, enabled,
                   system_prompt_override, model_override, trigger_keywords_override,
                   ambient_enabled, ambient_max_messages, short_term_max_rounds,
                   session_max_tokens, long_term_enabled, long_term_memory,
                   pending_handoff_summary, max_reply_chars, turns_since_summary,
                   last_active_at, created_at
            FROM ${BotDatabaseHelper.TABLE_GROUP_PROFILES}
            ORDER BY enabled DESC, last_active_at DESC, created_at DESC
            """.trimIndent(),
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(cursor.toGroupProfile())
            }
        }
        return list
    }

    private fun queryProfileByIdLocked(db: SQLiteDatabase, groupId: String): GroupProfile? {
        db.rawQuery(
            """
            SELECT group_id, notification_id, display_name, aliases, enabled,
                   system_prompt_override, model_override, trigger_keywords_override,
                   ambient_enabled, ambient_max_messages, short_term_max_rounds,
                   session_max_tokens, long_term_enabled, long_term_memory,
                   pending_handoff_summary, max_reply_chars, turns_since_summary,
                   last_active_at, created_at
            FROM ${BotDatabaseHelper.TABLE_GROUP_PROFILES}
            WHERE group_id = ?
            LIMIT 1
            """.trimIndent(),
            arrayOf(groupId)
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.toGroupProfile() else null
        }
    }

    private fun queryCountLocked(db: SQLiteDatabase, sql: String, args: Array<String>): Int {
        db.rawQuery(sql, args).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    private fun queryGroupedCountsLocked(db: SQLiteDatabase, sql: String): Map<String, Int> {
        val map = HashMap<String, Int>()
        db.rawQuery(sql, null).use { cursor ->
            while (cursor.moveToNext()) {
                map[cursor.getString(0)] = cursor.getInt(1)
            }
        }
        return map
    }

    private fun mergeAlias(existingAliases: String, oldName: String, newName: String): String {
        val list = existingAliases
            .split(',', '，')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != newName }
            .toMutableList()
        val cleanOld = oldName.trim()
        if (cleanOld.isNotEmpty() && cleanOld != newName && cleanOld !in list) {
            list.add(cleanOld)
        }
        return list.takeLast(8).joinToString(", ")
    }

    private fun Cursor.toGroupProfile(): GroupProfile {
        return GroupProfile(
            groupId = getString(0),
            notificationId = if (isNull(1)) null else getInt(1),
            displayName = getString(2),
            aliases = getString(3).orEmpty(),
            enabled = getInt(4) != 0,
            systemPromptOverride = getString(5).orEmpty(),
            modelOverride = getString(6).orEmpty(),
            triggerKeywordsOverride = getString(7).orEmpty(),
            ambientEnabled = getInt(8) != 0,
            ambientMaxMessages = getInt(9),
            shortTermMaxRounds = getInt(10),
            sessionMaxTokens = getInt(11).coerceIn(
                GroupProfile.MIN_SESSION_MAX_TOKENS,
                GroupProfile.MAX_SESSION_MAX_TOKENS
            ),
            longTermEnabled = getInt(12) != 0,
            longTermMemory = getString(13).orEmpty(),
            pendingHandoffSummary = getString(14).orEmpty(),
            maxReplyChars = getInt(15),
            turnsSinceSummary = getInt(16),
            lastActiveAt = getLong(17),
            createdAt = getLong(18)
        )
    }

    private fun Cursor.toGroupSession(): GroupSession {
        val docsRaw = getString(8).orEmpty()
        val docsSet = docsRaw.split(',')
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
        return GroupSession(
            sessionId = getString(0),
            groupId = getString(1),
            epoch = getInt(2),
            isActive = getInt(3) != 0,
            modelName = getString(4).orEmpty(),
            profileFingerprint = getString(5).orEmpty(),
            frozenSystemPrompt = getString(6).orEmpty(),
            handoffSummary = getString(7).orEmpty(),
            disclosedDocs = docsSet,
            lastAmbientId = getLong(9),
            turnCount = getInt(10),
            estimatedTokens = getInt(11),
            createdAt = getLong(12),
            lastActiveAt = getLong(13)
        )
    }

    private fun GroupProfile.toContentValues(): ContentValues {
        return ContentValues().apply {
            put("group_id", groupId)
            if (notificationId == null) {
                putNull("notification_id")
            } else {
                put("notification_id", notificationId)
            }
            put("display_name", displayName)
            put("aliases", aliases)
            put("enabled", if (enabled) 1 else 0)
            put("system_prompt_override", systemPromptOverride)
            put("model_override", modelOverride)
            put("trigger_keywords_override", triggerKeywordsOverride)
            put("ambient_enabled", if (ambientEnabled) 1 else 0)
            put("ambient_max_messages", ambientMaxMessages)
            put("short_term_max_rounds", shortTermMaxRounds)
            put("session_max_tokens", sessionMaxTokens)
            put("long_term_enabled", if (longTermEnabled) 1 else 0)
            put("long_term_memory", longTermMemory)
            put("pending_handoff_summary", pendingHandoffSummary)
            put("max_reply_chars", maxReplyChars)
            put("turns_since_summary", turnsSinceSummary)
            put("last_active_at", lastActiveAt)
            put("created_at", createdAt)
        }
    }

    private fun GroupSession.toContentValues(): ContentValues {
        return ContentValues().apply {
            put("session_id", sessionId)
            put("group_id", groupId)
            put("epoch", epoch)
            put("is_active", if (isActive) 1 else 0)
            put("model_name", modelName)
            put("profile_fingerprint", profileFingerprint)
            put("frozen_system_prompt", frozenSystemPrompt)
            put("handoff_summary", handoffSummary)
            put("disclosed_docs", disclosedDocs.joinToString(","))
            put("last_ambient_id", lastAmbientId)
            put("turn_count", turnCount)
            put("estimated_tokens", estimatedTokens)
            put("created_at", createdAt)
            put("last_active_at", lastActiveAt)
        }
    }
}
