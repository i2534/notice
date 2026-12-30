package com.notice.android.service

import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.notice.android.NoticeApp
import com.notice.android.data.NoticeConfigStore
import com.notice.android.data.NoticeRepository
import com.notice.android.notify.NotificationHelper
import com.notice.android.util.NoticeLog
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 前台服务 NoticeService(宿主层通知/连接常驻入口):
 * - `startForeground` 常驻通知(`foregroundServiceType="remoteMessaging"`,`START_STICKY`);
 *   R12 F3/F4:`remoteMessaging` 既无 Android 15+ 的 6h 预算(预算耗尽会被系统抛
 *   `ForegroundServiceDidNotStopInTimeException` 杀进程),也不受「禁止从 BOOT_COMPLETED 启动
 *   dataSync FGS」的限制;启动一律经 [FgsStartGuard] 兜底,任何同步拒绝都不崩溃。
 * - 持有 [NoticeApp.repository](Application 级单例),启动后 `connect(configStore.load())`;
 * - 监听 [NoticeRepository.newMessages](后台单条新消息)→ 弹 CH_MESSAGE 单条通知;
 *   监听 [NoticeRepository.backfillBatches](后台批量补回 N>1)→ 弹一条**汇总**通知(固定 id,D7②)
 *   ——**通知发射集中在 Service**,repository 只负责数据/未读(避免双弹);
 * - `ProcessLifecycleOwner` ON_START/ON_STOP → `repository.setForeground(true/false)`;
 *   进前台未读清零并清空消息通知;
 * - `onDestroy` → `stopForeground`;`disconnect` **仅当本次实例确实接管过 FGS**(`fgsAvailable`)时才执行
 *   (被拒而降级的实例不得拆掉 MainActivity 直连建立的连接)。
 *
 * 保活调度(NetworkCallback/Alarm/Doze/10s 心跳/12h 风控)由 [KeepAliveScheduler] 接管:
 * [onStartCommand] 幂等注册,onDestroy 注销(见 [startKeepAliveHook])。
 */
/**
 * [NoticeService] 的进程内运行态(仅一个布尔):`onCreate` 成功接管前台服务并注册
 * `ProcessLifecycleOwner` 观察者时置 true,`onDestroy` 复位。
 *
 * [com.notice.android.NoticeApp] 的进程级 ON_START 兜底观察者据此去重 —— 服务存活时
 * 其 ON_START 已负责 setForeground + handleKeepAlive(内含 watchdog),兜底不再重复派发。
 * FGS 被拒而提前退出的实例不置 true,兜底路径保持可用。
 */
object NoticeServiceState {
    @Volatile var isRunning: Boolean = false
}

class NoticeService : LifecycleService() {

    private lateinit var repository: NoticeRepository

    /** 前台服务是否可用(false = 本次启动被系统拒绝,服务须立即退出,不得继续跑半个服务)。 */
    @Volatile private var fgsAvailable = false

    /** 消息事件收集协程(幂等启动守卫)。 */
    private var messageJob: Job? = null

    /** 后台批量补回事件收集协程(D7②汇总通知;与 [messageJob] 同生共死)。 */
    private var batchJob: Job? = null

    /** 保活调度句柄(Task 7):onDestroy 注销 NetworkCallback/Doze receiver 并取消心跳协程。 */
    private var keepAliveHandle: KeepAliveHandle? = null

    /** 进程前后台观察(进程级单例,Service 销毁时移除)。 */
    private val foregroundObserver = object : LifecycleEventObserver {
        override fun onStateChanged(source: LifecycleOwner, event: Lifecycle.Event) {
            when (event) {
                Lifecycle.Event.ON_START -> {
                    // 回到前台:未读清零 + 清空消息通知(用户已看到 App,通知无意义)
                    repository.setForeground(true)
                    NotificationHelper.clearMessage(this@NoticeService)
                    // 回前台立即自愈(R12 F7/F8):不再等 5min alarm —— 状态由 handleKeepAlive 探活决定。
                    KeepAliveScheduler.handleKeepAlive(this@NoticeService, repository, lifecycleScope)
                    // T11:提醒运行时(进程内单例)就绪 + 立即检查一次(不变量⑤:进程重建/回前台即恢复排期)。
                    (application as NoticeApp).ensureReminderRuntime().check(lifecycleScope)
                }
                Lifecycle.Event.ON_STOP -> repository.setForeground(false)
                else -> Unit
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        NoticeLog.i("SVC", "onCreate")
        val app = application as NoticeApp
        repository = app.repository
        // Task 7(G1,冷启动入口):进程刚起 ⇒ allowReconnect = **false** —— 此刻可能尚未 connect /
        // 无用户配置,只补洞、不拆建连接(条件性重连交给 keepAlive/网络/心跳入口)。
        // 放在 FGS 尝试**之前**:被系统拒绝而降级退出时也必须走到这一入口。
        // 用进程级 appScope 而非 lifecycleScope:被拒时 onCreate 紧接着 stopSelf,
        // destroy 会取消 lifecycleScope,刚 launch 的 watchdog 可能还没跑就被取消。
        SuspendWatchdogHook.dispatch(this, repository, app.appScope, allowReconnect = false)
        // 尽早 startForeground(Android 14+/targetSdk 35 下 FGS 必须带 foregroundServiceType —— 由 [FgsTypes]
        // 按 SDK 选择,API34 以下传 0,避免传平台不认识的类型位;否则抛 MissingForegroundServiceTypeException)。
        // R12 F3/F4:启动被系统拒绝时**不得崩溃**(同步异常由 FgsStartGuard 吞掉),降级为立即退出。
        val started = FgsStartGuard.startForegroundSafely(
            this,
            NotificationHelper.NOTIFICATION_ID_SERVICE,
            NotificationHelper.serviceNotification(this),
            FgsTypes.forSdk(Build.VERSION.SDK_INT),
        )
        if (!started) {
            // 降级:不继续跑(否则系统会在 ~10s 后按"未调用 startForeground"处理)。
            // Ruling 23:本路径下 `KeepAliveScheduler.register()` **从未执行**(它只在服务成功起来后的
            // `onStartCommand` → `startKeepAliveHook` 里调用),所以必须自己补排一次 job 才能形成重试链,
            // 否则"稍后由保活重试"是空话(冷启动被拒时既无连接、也无任何重试链)。
            // `JobScheduler` 不依赖前台态;alarm 也可补排,但 job 已足以形成重试链。
            NoticeLog.w("SVC", "前台服务启动失败,本次不启动并退出 (已补排 job,由保活重试)")
            KeepAliveScheduler.scheduleJob(applicationContext)
            stopSelf()
            return
        }
        fgsAvailable = true
        ProcessLifecycleOwner.get().lifecycle.addObserver(foregroundObserver)
        // Wave 2 Batch 3:标记服务已接管 ON_START(NoticeApp 的进程级兜底观察者据此去重,
        // 避免同一 ON_START 被两处重复派发 watchdog;服务销毁时在 onDestroy 复位)。
        NoticeServiceState.isRunning = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        // onCreate 已 stopSelf 时仍可能被投递一次(被拒而降级的实例不得继续跑半个服务)。
        if (!fgsAvailable) {
            NoticeLog.w("SVC", "onStartCommand 但前台服务不可用,直接退出")
            stopSelf()
            return START_NOT_STICKY
        }
        NoticeLog.i("SVC", "onStartCommand")
        // Task 7(G1):onStartCommand 同为冷启动语义的「进程拿到 CPU」入口
        // (BOOT_COMPLETED / alarm 经 startForegroundService 拉起时先到这里)⇒ 只补洞、不重连;
        // 条件性重连由下面的 keepAlive hook(register → 心跳/网络回调)承担,与 onCreate 保持同一口径。
        SuspendWatchdogHook.dispatch(
            this, repository, (application as NoticeApp).appScope, allowReconnect = false,
        )
        startListening()
        // 保活调度入口:Task 7 由 KeepAliveScheduler 接管(NetworkCallback/Alarm/Doze/10s 心跳/12h 风控)。
        startKeepAliveHook()
        return START_STICKY
    }

    /**
     * Android 15+ 的 FGS 超时回调(R12 F3):系统只给几秒。**必须 `stopSelf()`(无参)** ——
     * `stopSelf(startId)` 只在"最近一次 startId 恰好等于传入值"时才停,而本服务每 5min 就被 alarm
     * `startForegroundService` 刷一次 startId,极易停不掉 → 系统照抛内部异常杀进程。
     * 诚实说明:**换成 remoteMessaging 后,系统不会因 6h 再调用本回调**(该超时只作用于
     * dataSync / mediaProcessing / shortService)。保留它是保险,不要把它写成"本次修复的兜底"。
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        NoticeLog.w("SVC", "onTimeout startId=" + startId + " fgsType=" + fgsType)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // 注意:LifecycleService 的 onBind 参数为 Kotlin 非空 Intent(字节码含 checkNotNullParameter),override 须一致。
    override fun onBind(intent: Intent): IBinder? = null

    /** 幂等启动:发起连接 + 订阅「后台新消息」与「后台批量补回」两类事件弹通知。 */
    private fun startListening() {
        if (messageJob != null) return
        connectIfConfigured()
        // G6: 开关必须**每条事件现读** —— Service 常驻且 startListening 有 messageJob != null 幂等守卫,
        // 不会因设置页改动而重建; 若在 onCreate/onStartCommand 缓存开关值, 打开开关将永不生效。
        val cfg = NoticeConfigStore(this@NoticeService)
        // 注意:事件收集**不**受"是否已配置"影响 —— 首启(未配置)时用户随后在设置页保存会直接 connect,
        // 若这里一并跳过,后台通知在该路径上会永久缺席(服务不重启就没有第二次订阅机会)。
        //
        // ① 后台单条新消息(N==1 的补回也走这里,D7②)⇒ CH_MESSAGE 单条通知(setNumber 取当前未读)。
        messageJob = lifecycleScope.launch {
            repository.newMessages.collect { entity ->
                if (!cfg.loadNotifyEnabled()) return@collect
                runCatching {
                    NotificationManagerCompat.from(this@NoticeService)
                        .notify(
                            NotificationHelper.messageIdFor(entity),
                            NotificationHelper.messageNotification(this@NoticeService, entity),
                        )
                }
            }
        }
        // ② 后台批量补回(D7②):N>1 只弹**一条汇总通知**(固定 id [NotificationHelper.NOTIFICATION_ID_SUMMARY],
        // 多次触发只覆盖自身)。事件由 NoticeRepository 一次补洞发一个(BackfillBatch)⇒ **逐事件处理**,
        // 这里**不引入任何去抖批窗口**;N==1 由仓库侧继续走 ①,故此处只接受 N>1(防御性兜底)。
        batchJob = lifecycleScope.launch {
            repository.backfillBatches.collect { batch ->
                if (batch.count <= 1) return@collect
                if (!cfg.loadNotifyEnabled()) return@collect
                runCatching {
                    NotificationManagerCompat.from(this@NoticeService)
                        .notify(
                            NotificationHelper.NOTIFICATION_ID_SUMMARY,
                            NotificationHelper.summaryNotification(
                                this@NoticeService, batch.count, batch.topics,
                            ),
                        )
                }
            }
        }
    }

    /**
     * 自动连接守卫:**未配置**时记日志并 return;哨兵现口径 = `brokerUrl || host`
     * (`notice_cfg` 无新键 `brokerUrl` 且无旧键 `host` 才算全新安装,与 [NoticeConfigStore.hasUserConfig] 一致),
     * 不得用 [NoticeConfigStore.load] 的默认 `127.0.0.1:9091` + 空凭证主动 connect
     * (会以空凭证反复重连,触发服务端按 IP 限流 —— 见 core 修复报告)。
     *
     * 用户保存设置(MainActivity.saveConnection)与 E2E 注入(走 configStore.save)都会显式 connect,
     * 不受本守卫影响。
     */
    private fun connectIfConfigured() {
        val configStore = NoticeConfigStore(this)
        if (!configStore.hasUserConfig()) {
            NoticeLog.i("SVC", "未配置,跳过自动连接")
            return
        }
        // 发起连接(失败静默;连接/探活/重连调度由 Task 7 兜底)。
        lifecycleScope.launch { runCatching { repository.connect(configStore.load()) } }
    }

    /** 保活调度钩子(Task 7 已挂载):注册 KeepAliveScheduler(幂等,onDestroy 时 close 注销)。 */
    private fun startKeepAliveHook() {
        if (keepAliveHandle != null) return
        keepAliveHandle = KeepAliveScheduler.register(this, repository, lifecycleScope)
    }

    override fun onDestroy() {
        NoticeLog.i("SVC", "onDestroy")
        NoticeServiceState.isRunning = false
        // 注销保活触发源(NetworkCallback/Doze receiver + 心跳/状态观察协程)。
        keepAliveHandle?.close()
        keepAliveHandle = null
        ProcessLifecycleOwner.get().lifecycle.removeObserver(foregroundObserver)
        messageJob?.cancel()
        messageJob = null
        batchJob?.cancel()
        batchJob = null
        // 用进程级 scope 断开(避免被本 Service 即将销毁的 lifecycleScope 取消)。
        // 只有本次实例确实接管过前台服务/连接时才断开;被拒而降级的实例不得拆别人的连接
        // (MainActivity 保存设置时会直接 connect,拆掉它会让「前台服务起不来」连带断掉可用连接)。
        if (fgsAvailable) {
            (application as NoticeApp).appScope.launch { runCatching { repository.disconnect() } }
        } else {
            NoticeLog.i("SVC", "本次实例未接管连接,onDestroy 不断开")
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}
