package com.wechatbot.local.storage

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class BotDatabaseHelper(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DATABASE_NAME, null, DATABASE_VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_GROUP_PROFILES (
                group_id TEXT PRIMARY KEY,
                notification_id INTEGER,
                display_name TEXT NOT NULL,
                aliases TEXT NOT NULL DEFAULT '',
                enabled INTEGER NOT NULL DEFAULT 1,
                system_prompt_override TEXT NOT NULL DEFAULT '',
                model_override TEXT NOT NULL DEFAULT '',
                trigger_keywords_override TEXT NOT NULL DEFAULT '',
                ambient_enabled INTEGER NOT NULL DEFAULT 1,
                ambient_max_messages INTEGER NOT NULL DEFAULT 20,
                short_term_max_rounds INTEGER NOT NULL DEFAULT 40,
                session_max_tokens INTEGER NOT NULL DEFAULT 24000,
                long_term_enabled INTEGER NOT NULL DEFAULT 1,
                long_term_memory TEXT NOT NULL DEFAULT '',
                pending_handoff_summary TEXT NOT NULL DEFAULT '',
                max_reply_chars INTEGER NOT NULL DEFAULT 0,
                turns_since_summary INTEGER NOT NULL DEFAULT 0,
                last_active_at INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX idx_profiles_notif_id ON $TABLE_GROUP_PROFILES(notification_id)"
        )
        db.execSQL(
            "CREATE INDEX idx_profiles_display_name ON $TABLE_GROUP_PROFILES(display_name)"
        )

        db.execSQL(
            """
            CREATE TABLE $TABLE_AMBIENT_MESSAGES (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                group_id TEXT NOT NULL,
                sender TEXT NOT NULL,
                content TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX idx_ambient_group_time ON $TABLE_AMBIENT_MESSAGES(group_id, created_at DESC)"
        )

        db.execSQL(
            """
            CREATE TABLE $TABLE_CHAT_TURNS (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                group_id TEXT NOT NULL,
                sender TEXT NOT NULL,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX idx_turns_group_id ON $TABLE_CHAT_TURNS(group_id, id DESC)"
        )

        createSessionTables(db)
        createAutomationToolTables(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createSessionTables(db)
        }
        if (oldVersion < 3) {
            addColumnIfMissing(
                db,
                TABLE_GROUP_PROFILES,
                "session_max_tokens",
                "INTEGER NOT NULL DEFAULT 24000"
            )
            addColumnIfMissing(
                db,
                TABLE_GROUP_PROFILES,
                "pending_handoff_summary",
                "TEXT NOT NULL DEFAULT ''"
            )
            addColumnIfMissing(
                db,
                TABLE_GROUP_SESSIONS,
                "handoff_summary",
                "TEXT NOT NULL DEFAULT ''"
            )
            addColumnIfMissing(
                db,
                TABLE_GROUP_SESSIONS,
                "estimated_tokens",
                "INTEGER NOT NULL DEFAULT 0"
            )
        }
        if (oldVersion < 4) {
            createAutomationToolTables(db)
        }
        if (oldVersion < 5) {
            addColumnIfMissing(
                db,
                TABLE_SCHEDULED_JOBS,
                "approval_status",
                "TEXT NOT NULL DEFAULT 'APPROVED'"
            )
            addColumnIfMissing(
                db,
                TABLE_SCHEDULED_JOBS,
                "requested_by",
                "TEXT NOT NULL DEFAULT ''"
            )
        }
        if (oldVersion < 6) {
            addColumnIfMissing(
                db,
                TABLE_SCHEDULED_JOBS,
                "retry_count",
                "INTEGER NOT NULL DEFAULT 0"
            )
        }
    }

    private fun createSessionTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_GROUP_SESSIONS (
                session_id TEXT PRIMARY KEY,
                group_id TEXT NOT NULL,
                epoch INTEGER NOT NULL,
                is_active INTEGER NOT NULL DEFAULT 1,
                model_name TEXT NOT NULL DEFAULT '',
                profile_fingerprint TEXT NOT NULL DEFAULT '',
                frozen_system_prompt TEXT NOT NULL,
                handoff_summary TEXT NOT NULL DEFAULT '',
                disclosed_docs TEXT NOT NULL DEFAULT '',
                last_ambient_id INTEGER NOT NULL DEFAULT 0,
                turn_count INTEGER NOT NULL DEFAULT 0,
                estimated_tokens INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                last_active_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_sessions_group_active ON $TABLE_GROUP_SESSIONS(group_id, is_active, epoch DESC)"
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_SESSION_MESSAGES (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id TEXT NOT NULL,
                group_id TEXT NOT NULL,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_session_msgs_sid ON $TABLE_SESSION_MESSAGES(session_id, id ASC)"
        )
    }

    private fun createAutomationToolTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_SCHEDULED_JOBS (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                group_id TEXT NOT NULL,
                group_name TEXT NOT NULL,
                schedule_type TEXT NOT NULL,
                hour INTEGER NOT NULL DEFAULT 8,
                minute INTEGER NOT NULL DEFAULT 30,
                days_of_week TEXT NOT NULL DEFAULT '',
                next_run_at INTEGER NOT NULL,
                action_type TEXT NOT NULL DEFAULT 'LLM_PROMPT',
                payload TEXT NOT NULL,
                also_send_email_to TEXT NOT NULL DEFAULT '',
                enabled INTEGER NOT NULL DEFAULT 1,
                approval_status TEXT NOT NULL DEFAULT 'APPROVED',
                requested_by TEXT NOT NULL DEFAULT '',
                retry_count INTEGER NOT NULL DEFAULT 0,
                last_run_at INTEGER NOT NULL DEFAULT 0,
                last_result TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_jobs_enabled_next ON $TABLE_SCHEDULED_JOBS(enabled, next_run_at ASC)"
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_GROUP_TODOS (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                group_id TEXT NOT NULL,
                content TEXT NOT NULL,
                creator TEXT NOT NULL DEFAULT '',
                due_text TEXT NOT NULL DEFAULT '',
                done INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                completed_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS idx_todos_group_done ON $TABLE_GROUP_TODOS(group_id, done, id ASC)"
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_WEBHOOK_CONFIGS (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL UNIQUE,
                description TEXT NOT NULL DEFAULT '',
                url TEXT NOT NULL,
                method TEXT NOT NULL DEFAULT 'POST',
                auth_header_name TEXT NOT NULL DEFAULT '',
                auth_header_value TEXT NOT NULL DEFAULT '',
                enabled INTEGER NOT NULL DEFAULT 1,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    private fun addColumnIfMissing(
        db: SQLiteDatabase,
        table: String,
        column: String,
        definition: String
    ) {
        var exists = false
        db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            val nameIdx = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                if (nameIdx >= 0 && cursor.getString(nameIdx).equals(column, ignoreCase = true)) {
                    exists = true
                    break
                }
            }
        }
        if (!exists) {
            db.execSQL("ALTER TABLE $table ADD COLUMN $column $definition")
        }
    }

    companion object {
        private const val DATABASE_NAME = "wechatbot_memory.db"
        private const val DATABASE_VERSION = 6

        const val TABLE_GROUP_PROFILES = "group_profiles"
        const val TABLE_AMBIENT_MESSAGES = "ambient_messages"
        const val TABLE_CHAT_TURNS = "chat_turns"
        const val TABLE_GROUP_SESSIONS = "group_sessions"
        const val TABLE_SESSION_MESSAGES = "session_messages"
        const val TABLE_SCHEDULED_JOBS = "scheduled_jobs"
        const val TABLE_GROUP_TODOS = "group_todos"
        const val TABLE_WEBHOOK_CONFIGS = "webhook_configs"
    }
}
