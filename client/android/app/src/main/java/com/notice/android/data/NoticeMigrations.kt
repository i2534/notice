package com.notice.android.data

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * 全部 DB 迁移的**唯一清单**:`NoticeDatabase.version` 走到哪,这里就必须覆盖到哪。
 *
 * **生产 builder 必须注册整份清单** —— `NoticeApp` 里 `.addMigrations(*NoticeMigrations.ALL)`。
 * 漏一条 ⇒ 老库升级时直接抛 "A migration from X to Y was required but not found",消息库打不开;
 * 而各 Robolectric 迁移用例都自己 `addMigrations`,**测试全绿也发现不了漏注册** ——
 * 这层由 `MigrationRegistryTest`(扫源码断言)兜住。
 */
object NoticeMigrations {

    /**
     * v3 → v4(消息删除 Task 1):新增墓碑表 `deleted_msgs`。
     *
     * SQL 必须与 [DeletedMsgEntity] **逐列对齐**(Room 迁移校验会逐字比对):
     * 复合主键 `(key_kind, key_value)`、`fp` 可空、`deleted_at` 非空**无默认值**。
     * 只建表,不动 `messages`(老消息必须原样保留)。
     */
    val MIGRATION_3_4: Migration = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `deleted_msgs` (" +
                    "`key_kind` TEXT NOT NULL, `key_value` TEXT NOT NULL, " +
                    "`fp` TEXT, `deleted_at` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`key_kind`, `key_value`))",
            )
        }
    }

    /**
     * v4 → v5:为高频查询列补二级索引(不改表结构、不动任何行)。
     *
     * 索引名必须与 [NoticeMessageEntity]/[DeletedMsgEntity] 的 `@Index` 按 Room 命名规则
     * (`index_<表>_<列1>_<列2>…`)**逐字对齐** —— Room 迁移校验会比对索引集合,
     * 名字/列序不合 ⇒ 打开库时抛 IllegalStateException。`CREATE INDEX IF NOT EXISTS`
     * 保证重复执行幂等。
     */
    val MIGRATION_4_5: Migration = object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_messages_fingerprint` ON `messages` (`fingerprint`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_messages_timestamp` ON `messages` (`timestamp`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_messages_topic` ON `messages` (`topic`)")
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_messages_isRead_isOutgoing_priority` " +
                    "ON `messages` (`isRead`, `isOutgoing`, `priority`)",
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_deleted_msgs_deleted_at` ON `deleted_msgs` (`deleted_at`)")
        }
    }

    /** 按版本升序;v1→v2 / v2→v3 的实现在 [NoticeDatabase] 的 companion 里(历史位置不搬)。 */
    val ALL: Array<Migration> = arrayOf(
        NoticeDatabase.MIGRATION_1_2,
        NoticeDatabase.MIGRATION_2_3,
        MIGRATION_3_4,
        MIGRATION_4_5,
    )
}
