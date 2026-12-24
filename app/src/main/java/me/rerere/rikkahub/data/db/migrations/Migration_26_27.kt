package me.rerere.rikkahub.data.db.migrations

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * 从版本26升级到27：conversationentity 加 task_timer（会话级任务计时状态，JSON）。
 */
val Migration_26_27 = object : Migration(26, 27) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "ALTER TABLE `ConversationEntity` ADD COLUMN `task_timer` TEXT NOT NULL DEFAULT ''"
        )
    }
}
