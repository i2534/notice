package com.notice.android.data

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.notice.android.BuildConfig
import com.notice.android.util.E2eTrustRoot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [NoticeRepository.connect] 的宿主层契约测试(内存 Room + 假内核客户端,不连 MQTT、不触达 native)。
 *
 * 覆盖此前无自动化测试的三条(spec §4.3 / §4.4):
 *  (a) 传输选择:[NoticeConfig.brokerUrl] 的 scheme 正确映射到 connectWith(transport/host/port);
 *  (b) 非法 brokerUrl **降级不抛、不拨号**(connectCalls 不增加);
 *  (c) caPem **仅 debug** 消费:debug 构建下把 [E2eTrustRoot.pem] 透传给内核,未设置则传 null。
 *
 * 构造依赖与 [NoticeRepositoryIncomingTest] 完全一致(Robolectric + 内存 Room + FakeConfigCipher);
 * 本次运行在 `testDebugUnitTest`(debug 变体),故 [BuildConfig.DEBUG] 恒为 true —— release 分支
 * (忽略 E2eTrustRoot.pem)无法在 JVM 单测里直接覆盖,只能靠 debug/release 的编译期常量保证。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NoticeRepositoryConnectTest {

    private lateinit var ctx: Application
    private lateinit var db: NoticeDatabase
    private lateinit var client: NoopKernelClient
    private lateinit var repo: NoticeRepository
    private var previousPem: String? = null
    private lateinit var repoScope: CoroutineScope

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, NoticeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        client = NoopKernelClient()
        repoScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        repo = NoticeRepository(
            dao = db.dao(),
            cfg = NoticeConfigStore(ctx, FakeConfigCipher()),
            scope = repoScope,
            context = ctx,
            client = client,
            publisher = { _, _ -> },
            validator = { true },
        )
        previousPem = E2eTrustRoot.pem
    }

    @After
    fun tearDown() {
        E2eTrustRoot.pem = previousPem
        // 先取消注入 scope(停止 unread 的 Eagerly 收集),再关库,避免 db.close() 死锁 flake。
        repoScope.cancel()
        db.close()
    }

    // ---------- (a) 传输选择 ----------

    @Test
    fun connectWssSelectsWssTransportWithParsedHostAndPort() {
        runBlocking {
            repo.connect(NoticeConfig("wss://h:443", "https://h:443", "tok", "notice/#", false))
        }
        assertEquals("wss", client.lastTransport)
        assertEquals("h", client.lastHost)
        assertEquals(443.toUShort(), client.lastPort)
        assertEquals(1, client.connectCalls)
    }

    @Test
    fun connectWssWithoutPortUsesSchemeDefault443() {
        runBlocking {
            repo.connect(NoticeConfig("wss://h", "https://h", "tok", "notice/#", false))
        }
        assertEquals("wss", client.lastTransport)
        assertEquals("h", client.lastHost)
        assertEquals("省略端口时 wss 应取默认 443", 443.toUShort(), client.lastPort)
    }

    @Test
    fun connectTlsMapsToTlsTransportAndDefaultPort8883() {
        runBlocking {
            repo.connect(NoticeConfig("tls://h", "https://h", "tok", "notice/#", false))
        }
        assertEquals("tls", client.lastTransport)
        assertEquals(8883.toUShort(), client.lastPort)
    }

    // ---------- (b) 非法 brokerUrl 降级 ----------

    @Test
    fun connectInvalidBrokerDegradesWithoutThrowingOrDialing() {
        runBlocking {
            // 空串、白名单外 scheme(含 "://")、HTTP scheme 混入 broker 字段:三类都必须降级不拨号。
            repo.connect(NoticeConfig("", "https://h:443", "tok", "notice/#", false))
            repo.connect(NoticeConfig("mqtt://host:1883", "https://h:443", "tok", "notice/#", false))
            repo.connect(NoticeConfig("https://host:443", "https://h:443", "tok", "notice/#", false))
        }
        // 能跑到这里即证明未抛异常(runBlocking 会向上传播)。
        assertEquals("非法 brokerUrl 必须降级不拨号(spec §4.3)", 0, client.connectCalls)
        assertNull(client.lastTransport)
    }

    // ---------- (c) caPem 仅 debug ----------

    @Test
    fun connectDebugForwardsE2eTrustRootPemToKernel() {
        assertTrue("testDebugUnitTest 跑 debug 变体,BuildConfig.DEBUG 必须为 true", BuildConfig.DEBUG)
        val pem = "-----BEGIN CERTIFICATE-----\ntest-worldline-ca\n-----END CERTIFICATE-----"
        E2eTrustRoot.pem = pem
        runBlocking {
            repo.connect(NoticeConfig("wss://h:443", "https://h:443", "tok", "notice/#", false))
        }
        assertEquals(1, client.connectCalls)
        assertEquals("debug 构建下应把 E2eTrustRoot.pem 透传给内核", pem, client.lastCaPem)
    }

    @Test
    fun connectWithoutE2eTrustRootPassesNullCaPem() {
        E2eTrustRoot.pem = null
        runBlocking {
            repo.connect(NoticeConfig("wss://h:443", "https://h:443", "tok", "notice/#", false))
        }
        assertEquals(1, client.connectCalls)
        assertNull("未设置 E2eTrustRoot.pem 时应传 null", client.lastCaPem)
    }
}
