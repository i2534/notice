package com.notice.android.service

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Looper
import android.os.PowerManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.notice.android.NoticeApp
import com.notice.android.data.FakeConfigCipher
import com.notice.android.data.NoopKernelClient
import com.notice.android.data.NoticeConfig
import com.notice.android.data.NoticeConfigStore
import com.notice.android.data.NoticeDatabase
import com.notice.android.data.NoticeRepository
import com.notice.android.data.SuspendKind
import com.notice.android.receiver.BootReceiver
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork

/**
 * Task 7(G1)— watchdog 接入**所有**「进程获得 CPU」的入口。
 *
 * 口径(plan Task 7 全文 + 验收判据):**漏一个入口,就漏一类恢复场景**。
 * 因此本类把 [SuspendWatchdogHook.runner] 换成计数 fake,逐入口断言「入口被调用后 runner 被调到」;
 * 不断言任何网络/重连行为(那是 Task 6 与仓库层用例的职责),只钉**接线**。
 *
 * 覆盖的入口(与计划清单逐条对应):
 * 1. [KeepAliveScheduler.handleKeepAlive](NetworkCallback/Doze/回前台共用);
 * 2. 10s 心跳 heartbeatJob(thaw 后最先跑到的协程,ShadowLooper 推进 [KeepAliveScheduler.HEARTBEAT_INTERVAL_MS]);
 * 3. [KeepAliveScheduler.onAlarm];
 * 4. [KeepAliveJobService] 的 KEEPALIVE **与** BACKFILL_ONLY 两分支(后者原来直连 historySync);
 * 5. NetworkCallback 与 Doze receiver;
 * 6. [NoticeService.onCreate] / onStartCommand(FGS 被拒也必须有)⇒ 冷启动 allowReconnect=false;
 * 7. [NoticeApp] 的进程级 ON_START 入口(FGS 降级路径专用)⇒ allowReconnect=false;
 * 8. [BootReceiver](经 [NoticeService] 冷启动入口,本身不重复判定)。
 *
 * **明确不接**:NoticeRepository.onMessage / sendReplyTo —— 注释理由在 [SuspendWatchdogHook] 的 KDoc。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SuspendWatchdogWiringTest {

    private lateinit var app: NoticeApp
    private lateinit var db: NoticeDatabase
    private lateinit var repo: NoticeRepository

    /** 入口侧协程作用域(Dispatchers.Main ⇒ 可用 ShadowLooper 排空,断言确定)。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var keepAlive: KeepAliveHandle? = null
    private val services = mutableListOf<ServiceController<*>>()

    private val lock = Any()

    /** 每次 runner 调用记录:allowReconnect 实参。 */
    private val calls = mutableListOf<Boolean>()

    private val count: Int get() = synchronized(lock) { calls.size }

    private fun callsSnapshot(): List<Boolean> = synchronized(lock) { calls.toList() }

    private fun clearCalls() = synchronized(lock) { calls.clear() }

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(app, NoticeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = NoticeRepository(
            dao = db.dao(),
            cfg = NoticeConfigStore(app, FakeConfigCipher()),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
            context = app,
            client = NoopKernelClient(),
            publisher = { _, _ -> },
            validator = { true },
        )
        app.overrideRepositoryForTest(repo)
        SuspendWatchdogMemory.reset()
        clearCalls()
        SuspendWatchdogHook.runner = { _, _, allowReconnect ->
            synchronized(lock) { calls += allowReconnect }
            RecoverResult(triggered = false, inserted = 0, reconnected = false, kind = SuspendKind.NONE)
        }
    }

    @After
    fun tearDown() {
        services.forEach { c -> runCatching { c.destroy() } }
        services.clear()
        keepAlive?.close()
        keepAlive = null
        scope.cancel()
        SuspendWatchdogHook.runner = defaultRunner
        app.resetRepositoryForTest()
        // **刻意不 db.close()**:本类每个用例都建一个内存 Room,而 Room 的 close() 在 Robolectric 下
        // 有已知 ProcessLock 死锁 flake(client/AGENTS §11,NoticeRepositoryConnectTest.tearDown 同款;
        // 死锁一发生主线程就卡住,后面的用例永远不开始 ⇒ 整条测试任务被 6 分钟看门狗判超时)。
        // 内存库随测试 JVM/sandbox 回收,不关闭不影响任何断言。
        SuspendWatchdogMemory.reset()
        FgsStartGuard.starter = FgsStartGuard.defaultStarter
        FgsStartGuard.foregroundStarter = FgsStartGuard.defaultForegroundStarter
        // 本类有用例手动把进程生命周期推到 STARTED;还原,别污染同 sandbox 的 Activity 用例。
        val lifecycle = ProcessLifecycleOwner.get().lifecycle as LifecycleRegistry
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        }
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    // ---------------- 1) KeepAliveScheduler.handleKeepAlive ----------------

    @Test
    fun handleKeepAliveEntryRunsWatchdog() {
        KeepAliveScheduler.handleKeepAlive(app, repo, scope)
        idle()
        assertEquals("handleKeepAlive 必须过 watchdog", 1, count)
        assertTrue("保活检查入口允许条件性重连", callsSnapshot()[0])
    }

    // ---------------- 2) NetworkCallback ----------------

    @Test
    fun networkCallbackEntryRunsWatchdog() {
        val handle = KeepAliveScheduler.register(app, repo, scope)
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val callback = shadowOf(cm).networkCallbacks.first()
        // 停掉心跳(它的首 tick 会立即过 watchdog),避免混入计数;回调对象仍可手动触发。
        handle.close()
        idle()
        clearCalls()

        callback.onAvailable(ShadowNetwork.newInstance(1))
        idle()

        assertEquals("NetworkCallback 入口必须过 watchdog", 1, count)
    }

    // ---------------- 3) Doze receiver ----------------

    @Test
    fun dozeReceiverEntryRunsWatchdog() {
        keepAlive = KeepAliveScheduler.register(app, repo, scope)
        idle()
        clearCalls() // 丢掉 10s 心跳首 tick

        app.sendBroadcast(Intent(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED))
        idle()

        assertEquals("退出 Doze 广播入口必须过 watchdog", 1, count)
    }

    // ---------------- 4) 10s 心跳 ----------------

    @Test
    fun heartbeatEntryRunsWatchdogAfterInterval() {
        keepAlive = KeepAliveScheduler.register(app, repo, scope)
        idle()
        clearCalls() // 丢掉注册后的首 tick

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(KeepAliveScheduler.HEARTBEAT_INTERVAL_MS))
        idle()

        assertTrue("推进 HEARTBEAT_INTERVAL_MS 后心跳必须过 watchdog", count >= 1)
    }

    // ---------------- 5) onAlarm ----------------

    @Test
    fun onAlarmEntryRunsWatchdog() {
        KeepAliveScheduler.onAlarm(app)
        idle()
        assertTrue("5min alarm 入口必须过 watchdog", count >= 1)
    }

    // ---------------- 6) KeepAliveJobService:KEEPALIVE 分支 ----------------

    @Test
    fun keepAliveJobKeepaliveBranchRunsWatchdog() {
        FgsStartGuard.starter = { _, _ -> } // 假装 FGS 起来了
        val service = Robolectric.buildService(KeepAliveJobService::class.java).create()
        services += service

        service.get().onStartJob(null)
        idle()

        assertTrue("job KEEPALIVE 分支必须过 watchdog", count >= 1)
        assertTrue("KEEPALIVE 分支允许条件性重连", callsSnapshot().first())
    }

    // ---------------- 7) KeepAliveJobService:BACKFILL_ONLY 分支 ----------------

    @Test
    fun backfillOnlyJobBranchRunsWatchdog() {
        FgsStartGuard.starter = { _, _ -> throw IllegalStateException("ForegroundServiceStartNotAllowedException") }
        // BACKFILL_ONLY 在 Dispatchers.IO 上 await runner,用 latch 等待(不靠 Looper)。
        val latch = CountDownLatch(1)
        SuspendWatchdogHook.runner = { _, _, allowReconnect ->
            synchronized(lock) { calls += allowReconnect }
            latch.countDown()
            RecoverResult(triggered = false, inserted = 0, reconnected = false, kind = SuspendKind.NONE)
        }
        val service = Robolectric.buildService(KeepAliveJobService::class.java).create()
        services += service

        service.get().onStartJob(null)
        idle()

        assertTrue("BACKFILL_ONLY 分支必须过 watchdog(原来直连 historySync)", latch.await(5, TimeUnit.SECONDS))
        assertEquals(1, count)
        assertTrue("job 分支走 recoverAfterSuspend 语义(允许条件性重连)", callsSnapshot()[0])
    }

    // ---------------- 8) NoticeService 冷启动(onCreate / onStartCommand) ----------------

    @Test
    fun noticeServiceOnCreateRunsWatchdogWithColdStartAllowReconnectFalse() {
        val service = Robolectric.buildService(NoticeService::class.java).create()
        services += service

        idle()

        assertEquals("冷启动 onCreate 必须过 watchdog", 1, count)
        assertFalse("冷启动只补洞、不重连", callsSnapshot()[0])
    }

    @Test
    fun noticeServiceOnStartCommandRunsWatchdogWithColdStartAllowReconnectFalse() {
        val service = Robolectric.buildService(NoticeService::class.java).create()
        services += service
        idle()
        clearCalls() // 丢掉 onCreate 的一次

        service.startCommand(0, 0)
        idle()

        assertTrue("冷启动 onStartCommand 必须过 watchdog", count >= 1)
        // 注意:register() 的 10s 心跳跑在 lifecycleScope(= Dispatchers.Main.immediate)上,其首 tick
        // 会在 startKeepAliveHook 里**内联**先跑一次(allowReconnect=true)⇒ 不能按调用顺序断言。
        // 本方法只钉「冷启动入口自己传了 false」:调用集合里必须出现 false。
        assertTrue(
            "冷启动 onStartCommand 必须以 allowReconnect=false 调 watchdog;实际=" + callsSnapshot(),
            callsSnapshot().contains(false),
        )
    }

    @Test
    fun noticeServiceOnCreateStillRunsWatchdogWhenFgsStartIsRejected() {
        // FGS 被拒时 onCreate 会 stopSelf 提前返回 —— 冷启动入口仍必须在返回前跑到。
        FgsStartGuard.foregroundStarter = { _, _, _, _ ->
            throw IllegalStateException("ForegroundServiceStartNotAllowedException")
        }
        val service = Robolectric.buildService(NoticeService::class.java).create()
        services += service

        idle()

        assertTrue("FGS 被拒时冷启动入口也必须过 watchdog", count >= 1)
        assertFalse(callsSnapshot()[0])
    }

    // ---------------- 9) NoticeApp 进程级 ON_START(FGS 降级路径) ----------------

    @Test
    fun processLifecycleOnStartRunsWatchdogWithColdStartAllowReconnectFalse() {
        val lifecycle = ProcessLifecycleOwner.get().lifecycle as LifecycleRegistry
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        }
        clearCalls()

        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
        idle()

        assertTrue("FGS 降级路径的进程级 ON_START 必须过 watchdog", count >= 1)
        assertFalse("进程级 ON_START 只补洞、不重连", callsSnapshot()[0])
    }

    // ---------------- 10) BootReceiver(经 Service 冷启动入口) ----------------

    @Test
    fun bootReceiverRoutesThroughNoticeServiceColdStartEntry() {
        var target: Class<*>? = null
        FgsStartGuard.starter = { _, k -> target = k }
        NoticeConfigStore(app, FakeConfigCipher()).save(
            NoticeConfig(
                brokerUrl = "tcp://127.0.0.1:9091",
                httpUrl = "http://127.0.0.1:9090",
                token = "t",
                subscribeTopic = "notice/#",
                autoConnect = true,
            ),
        )

        BootReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))

        assertEquals(
            "BootReceiver 经 NoticeService 冷启动入口(其 onCreate 已接 watchdog),自身不重复判定",
            NoticeService::class.java,
            target,
        )
    }

    private companion object {
        /** 类加载时(任何用例替换 runner 之前)抓一份默认实现,供 @After 还原。 */
        val defaultRunner = SuspendWatchdogHook.runner
    }
}
