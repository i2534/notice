package com.notice.android.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** NoticeConfigStore token 加密/迁移/容错(Robolectric + FakeConfigCipher)。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NoticeConfigStoreTest {

    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val prefs get() = ctx.getSharedPreferences("notice_cfg", Context.MODE_PRIVATE)

    @Test fun saveStoresCiphertextAndLoadRoundTrips() {
        val store = NoticeConfigStore(ctx, FakeConfigCipher())
        store.save(NoticeConfig("tcp://10.0.0.1:9091", "http://10.0.0.1:9090", "tok-123", "notice/#", false))

        val stored = prefs.getString("token_enc", null)
        assertTrue("密文应写入 token_enc", stored != null && stored.startsWith("enc:"))
        assertFalse("不得出现明文", stored!!.contains("tok-123"))
        assertFalse("旧明文 key 应被移除", prefs.contains("token"))
        assertEquals("tok-123", store.load().token)
    }

    @Test fun migratesLegacyPlaintextOnLoad() {
        prefs.edit().putString("token", "legacy-tok").apply()
        val store = NoticeConfigStore(ctx, FakeConfigCipher())

        assertEquals("legacy-tok", store.load().token)
        assertTrue("应写出密文", prefs.getString("token_enc", null)!!.startsWith("enc:"))
        assertFalse("应删除明文", prefs.contains("token"))
    }

    @Test fun corruptedCiphertextFallsBackToDefaultWithoutCrash() {
        prefs.edit().putString("token_enc", "not-a-blob").apply()
        val store = NoticeConfigStore(ctx, FakeConfigCipher())
        assertEquals(NoticeConfigStore.DEFAULT_TOKEN, store.load().token)
    }

    @Test fun emptyStoreUsesDefaultToken() {
        assertEquals(NoticeConfigStore.DEFAULT_TOKEN, NoticeConfigStore(ctx, FakeConfigCipher()).load().token)
    }

    @Test fun autoConnectDefaultsFalseAndRoundTrips() {
        val store = NoticeConfigStore(ctx, FakeConfigCipher())
        assertFalse("默认关闭(不影响手动开 App 时连接)", store.loadAutoConnect())

        store.saveAutoConnect(true)
        assertTrue("写入后应为开启", store.loadAutoConnect())
        assertTrue("load() 必须读到同一来源", store.load().autoConnect)

        store.saveAutoConnect(false)
        assertFalse("可再关回去", store.loadAutoConnect())
    }

    @Test fun saveKeepsAutoConnectFlag() {
        val store = NoticeConfigStore(ctx, FakeConfigCipher())
        store.saveAutoConnect(true)
        store.save(NoticeConfig("tcp://10.0.0.1:9091", "http://10.0.0.1:9090", "tok", "notice/#", store.loadAutoConnect()))
        assertTrue("保存连接配置不应清掉开机自连开关", store.loadAutoConnect())
    }

    @Test fun hasUserConfigFalseOnFreshInstall() {
        assertFalse(
            "全新安装没有任何配置键 → 应判为未配置(NoticeService 据此不自动拨号)",
            NoticeConfigStore(ctx, FakeConfigCipher()).hasUserConfig(),
        )
    }

    @Test fun hasUserConfigTrueAfterSave() {
        val store = NoticeConfigStore(ctx, FakeConfigCipher())
        store.save(NoticeConfig("tcp://10.0.0.1:9091", "http://10.0.0.1:9090", "tok-123", "notice/#", false))
        assertTrue("save() 会写新键 brokerUrl(与旧键 host 镜像)→ 之后应判为已配置", store.hasUserConfig())
    }

    // ---- Task 11:K6 迁移 / 哨兵 / 非法降级 / 旧键镜像 ----

    /** 仅旧键存在(升级安装)→ 哨兵仍 true、内存只读迁移出新 URL,且**不落盘**新键。 */
    @Test fun legacyKeysMigrateInMemoryAndKeepSentinel() {
        prefs.edit().putString("host", "10.0.0.1").putInt("port", 9091).putInt("httpPort", 9090)
            .putString("token_enc", "enc:legacy").apply()
        val store = NoticeConfigStore(ctx, FakeConfigCipher())
        assertTrue("仅旧键存在也算已配置(否则升级后不拨号)", store.hasUserConfig())
        assertEquals("tcp://10.0.0.1:9091", store.load().brokerUrl)
        assertEquals("http://10.0.0.1:9090", store.load().httpUrl)
        assertFalse("迁移不得落盘新键(brokerUrl)", prefs.contains("brokerUrl"))
        assertFalse("迁移不得落盘新键(httpUrl;只读迁移只在内存推导)", prefs.contains("httpUrl"))
    }

    /** 非法/损坏 URL 在 load() 降级为空串(spec §4.3),绝不抛。 */
    @Test fun corruptedUrlDegradesToUnconfigured() {
        prefs.edit().putString("brokerUrl", "mqtt://host:1883").putString("httpUrl", "junk").apply()
        val cfg = NoticeConfigStore(ctx, FakeConfigCipher()).load()
        assertEquals("非法值在 load() 降级为空串(spec §4.3),不抛", "", cfg.brokerUrl)
        assertEquals("http 非法值同样降级为空串", "", cfg.httpUrl)
    }

    /** save() 写新键 + 旧键镜像(host/port/httpPort),回滚兼容。 */
    @Test fun saveWritesNewKeysPlusLegacyMirror() {
        NoticeConfigStore(ctx, FakeConfigCipher())
            .save(NoticeConfig("wss://9e6.myds.me:7777", "https://9e6.myds.me:7777", "tok", "notice/#", false))
        assertEquals("wss://9e6.myds.me:7777", prefs.getString("brokerUrl", null))
        assertEquals("https://9e6.myds.me:7777", prefs.getString("httpUrl", null))
        assertEquals("9e6.myds.me", prefs.getString("host", null))
        assertEquals(7777, prefs.getInt("port", 0))
        assertEquals(7777, prefs.getInt("httpPort", 0))
    }

    /** save() 校验非法 URL → IllegalArgumentException(不是 `!!` 的 NPE),且不落盘。 */
    @Test fun saveRejectsInvalidUrlWithIllegalArgument() {
        val store = NoticeConfigStore(ctx, FakeConfigCipher())
        val thrown = runCatching {
            store.save(NoticeConfig("mqtt://host:1883", "http://h:80", "tok", "notice/#", false))
        }.exceptionOrNull()
        assertTrue("非法 brokerUrl 应抛 IllegalArgumentException 而非 NPE", thrown is IllegalArgumentException)
        assertFalse("非法配置不得落盘", prefs.contains("brokerUrl"))
    }

    /** save() 校验非法 httpUrl → IllegalArgumentException(与 brokerUrl 对称),且不落盘。 */
    @Test fun saveRejectsInvalidHttpUrlWithIllegalArgument() {
        val store = NoticeConfigStore(ctx, FakeConfigCipher())
        val thrown = runCatching {
            store.save(NoticeConfig("tcp://10.0.0.1:9091", "junk", "tok", "notice/#", false))
        }.exceptionOrNull()
        assertTrue("非法 httpUrl 应抛 IllegalArgumentException 而非 NPE", thrown is IllegalArgumentException)
        assertFalse("非法配置不得落盘", prefs.contains("brokerUrl"))
        assertFalse("非法 httpUrl 同样不得落盘(与 brokerUrl 对称;只断 brokerUrl 会漏掉半落盘)", prefs.contains("httpUrl"))
    }

    // ---- G6 消息通知开关(应用内偏好) ----

    @Test fun notifyEnabledDefaultsToTrueOnFreshInstall() {
        assertTrue(
            "全新安装应默认开启消息通知",
            NoticeConfigStore(ctx, FakeConfigCipher()).loadNotifyEnabled(),
        )
    }

    @Test fun notifyEnabledRoundTrips() {
        val store = NoticeConfigStore(ctx, FakeConfigCipher())
        store.saveNotifyEnabled(false)
        assertFalse("关闭后应持久化为 false", store.loadNotifyEnabled())
        assertFalse("应落盘到 notifyEnabled 键", prefs.getBoolean("notifyEnabled", true))
        store.saveNotifyEnabled(true)
        assertTrue("再次打开应恢复 true", store.loadNotifyEnabled())
    }

    @Test fun notifyEnabledIsIndependentOfConnectionConfig() {
        // 开关不应被 save(config) 覆盖, 也不应影响连接配置读写。
        val store = NoticeConfigStore(ctx, FakeConfigCipher())
        store.saveNotifyEnabled(false)
        store.save(NoticeConfig("tcp://10.0.0.1:9091", "http://10.0.0.1:9090", "tok-123", "notice/#", false))
        assertFalse("save(config) 不应重置通知开关", store.loadNotifyEnabled())
        assertEquals("通知开关不应影响连接配置", "tcp://10.0.0.1:9091", store.load().brokerUrl)
    }

    @Test fun ciphertextBranchDropsLeftoverPlaintext() {
        // 混合状态(历史迁移中断):token_enc 与明文 token 同时存在 → 读取时应清掉明文。
        prefs.edit().putString("token_enc", FakeConfigCipher().encrypt("enc-tok")).putString("token", "plain-tok").apply()
        val store = NoticeConfigStore(ctx, FakeConfigCipher())
        assertEquals("enc-tok", store.load().token)
        assertFalse("密文分支应顺手清掉残留明文", prefs.contains("token"))
    }
}
