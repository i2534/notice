package com.notice.android.data

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Notice 客户端本地消息库。
 *
 * 单例实例由宿主层创建(如 NoticeApp 中经 Room.databaseBuilder 构建),
 * 测试用 Room.inMemoryDatabaseBuilder 构建内存实例。
 *
 * **迁移的注册清单见 [NoticeMigrations.ALL]** —— 生产 builder 必须整份注册
 * (`addMigrations(*NoticeMigrations.ALL)`);本 companion 只保留 v1→v2 / v2→v3 的实现,
 * v3→v4 / v4→v5 的实现在 [NoticeMigrations] 里。
 */
@Database(
    entities = [NoticeMessageEntity::class, DeletedMsgEntity::class],
    version = 5,
    exportSchema = false,
)
abstract class NoticeDatabase : RoomDatabase() {

    abstract fun dao(): MessageDao

    companion object {
        /** v1 → v2: 新增 messages.isRead 列(默认 0=未读)。 */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN isRead INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * v2 → v3(重要消息提醒 Task 2,spec §3.2):新增档位与提醒状态 4 列。
         *
         * - 三个非空列**必须** `DEFAULT 0`,与实体侧 `@ColumnInfo(defaultValue = "0")` **逐字对齐**;
         *   不对齐 ⇒ Room 迁移校验抛 IllegalStateException("Migration didn't properly handle …"),用户库打不开。
         * - `priority` 可空且**不给默认值**:迁移前的老行"不知道档位" ⇒ `null`(与实体 `String? = null` 对应),
         *   而 `null` 永不参与提醒(spec §3.1)。
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN priority TEXT")
                db.execSQL("ALTER TABLE messages ADD COLUMN firstUnreadAtMs INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE messages ADD COLUMN remindCount INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE messages ADD COLUMN lastRemindAtMs INTEGER NOT NULL DEFAULT 0")
            }
        }
    }
}
