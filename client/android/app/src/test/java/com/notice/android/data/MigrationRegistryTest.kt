package com.notice.android.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * B1 守卫:迁移清单 + **生产注册**。
 *
 * Robolectric 覆盖不到生产 builder(它在 `NoticeApp.lazyRepository` 里,构造会碰 JNA native),
 * 而"漏注册"的后果是**真机升级直接抛** "A migration from 3 to 4 was required but not found"
 * ⇒ 消息库打不开(Robolectric 用例照样全绿)。故这里三重守卫:
 * 1. 清单本身连续覆盖 1→2→3→4;
 * 2. 清单最高版本 == `NoticeDatabase` 实际版本,且墓碑表真由实体建出;
 * 3. 扫源码断言生产 builder 用的是**整份清单**,而不是逐个 `addMigrations`(逐个注册最容易漏)。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MigrationRegistryTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    /** 清单必须连续:每一步都不能缺,否则跨版本升级抛 "A migration from X to Y was required". */
    @Test
    fun listCoversEveryStepFromOneToLatest() {
        assertEquals(
            "迁移清单必须连续覆盖 1→2→3→4→5",
            listOf(1 to 2, 2 to 3, 3 to 4, 4 to 5),
            NoticeMigrations.ALL.map { it.startVersion to it.endVersion },
        )
    }

    /** 清单最高版本必须等于 @Database(version = 5),且 v4 的新表真的由实体建出来。 */
    @Test
    fun databaseVersionIsTheTopOfTheList() {
        val db = Room.inMemoryDatabaseBuilder(ctx, NoticeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val writable = db.openHelper.writableDatabase
            assertEquals(
                "NoticeMigrations.ALL 必须覆盖到 NoticeDatabase.version(升了版本却没加迁移 ⇒ 老库打不开)",
                NoticeMigrations.ALL.maxOf { it.endVersion },
                writable.version,
            )
            assertEquals("DB 版本必须是 5", 5, writable.version)
            writable.query("SELECT name FROM sqlite_master WHERE type = 'table' AND name = 'deleted_msgs'").use { c ->
                assertTrue("DeletedMsgEntity 必须加进 @Database(entities = [...])", c.moveToFirst())
            }
        } finally {
            db.close()
        }
    }

    /** B1:生产 builder 必须注册整份清单 —— 这是唯一能拦住"漏注册"的守卫。 */
    @Test
    fun productionBuilderRegistersTheWholeList() {
        val src = File("src/main/java/com/notice/android/NoticeApp.kt").readText()
        assertTrue(
            "NoticeApp 必须用 .addMigrations(*NoticeMigrations.ALL)(漏注册 ⇒ 真机升级打不开消息库)",
            src.contains("addMigrations(*NoticeMigrations.ALL)"),
        )
        assertFalse(
            "不得绕过清单逐个注册迁移(逐个注册容易漏一条)",
            src.contains("addMigrations(NoticeDatabase.MIGRATION"),
        )
    }
}
