package com.notice.android.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationManagerCompat
import com.notice.android.NoticeApp
import com.notice.android.data.NoticeRepository
import com.notice.android.service.reminder.ReminderRuntime
import com.notice.android.ffi.ConnectionState
import com.notice.android.notify.NotificationHelper
import com.notice.android.util.NoticeLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 保活/重连调度器(Task 7):宿主管"何时检查",内核管"动作"(client/AGENTS §8)。
 *
 * 检查逻辑([shouldForce],纯函数便于 JVM 单测):
 * - CONNECTED → `!alive`(僵尸连接:状态说连着但探活失败 → 强制重连);
 * - DISCONNECTED → true(断开了直接重建);
 * - CONNECTING → false(正在过渡,不强断);
 * - RECONNECTING → 持续超过 [RECONNECTING_FORCE_MS] ⇒ true(R12 F7:否则连接卡在"重连中"永远不自愈)。
 *
 * [register] 挂接触发源:
 * 1. [ConnectivityManager.registerDefaultNetworkCallback]——默认网络可用/丢失 → 立即检查;
 * 2. Alarm 周期 5min(一次性 + receiver 内重排,避免 setRepeating 漂移):
 *    API31+ 需 [android.Manifest.permission.SCHEDULE_EXACT_ALARM],`canScheduleExactAlarms()==false`
 *    时降级 [AlarmManager.setAndAllowWhileIdle];深 Doze 下 while-idle alarm 会被系统推迟
 *    (**实测单次推迟 +240s**;"周期 ≈9min"是**按挂起 alarm 的 expectedWhenElapsed 推算**,非第二次实测;注释留痕);
 * 3. 动态注册 [PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED]——退出 Doze → 立即检查;
 * 4. 前台 10s 心跳(coroutine loop):轻量读 [NoticeRepository.state] + 状态变化时刷新前台服务通知打点
 *    (非 log),顺带执行 12h 风控;
 * 5. 12h 风控:记录 lastConnectedAt,连接持续 Connected 超 12h → 无条件 forceReconnect
 *    (刷新会话,兜底 probe 不可靠的场景——恢复会话时 probe 直接返回 true,见 client/AGENTS §5);
 * 6. 第二唤醒路径([scheduleJob]):15min 周期、`setPersisted(true)` 的 JobScheduler job(R12 F2/F6),
 *    与 5min alarm 互补 —— 进程被杀后 **AM 通常会重启 sticky 服务**;若该重启被抑制
 *    (OEM 强杀/系统停服),manifest 注册的 alarm/job 才是主要唤醒手段(**此情形未实测**)。
 *
 * [handleKeepAlive] 在 IO 线程:
 * `st = repo.state(); if (shouldForce(st, repo.probeAlive(), reconnectingMs)) repo.forceReconnect()`。
 */
object KeepAliveScheduler {

    const val ALARM_INTERVAL_MS = 5 * 60 * 1000L
    const val HEARTBEAT_INTERVAL_MS = 10 * 1000L
    const val STALE_CONNECTION_MS = 12 * 60 * 60 * 1000L
    const val ACTION_KEEP_ALIVE = "com.notice.android.action.KEEP_ALIVE"

    /** RECONNECTING 持续超过该时长 ⇒ 无条件 forceReconnect(避免卡死在"重连中",见 R12 F7)。 */
    const val RECONNECTING_FORCE_MS = 3 * 60 * 1000L

    private const val REQUEST_CODE_KEEP_ALIVE = 0x4B41 // "KA"

    /**
     * 探活/重连互斥:Alarm/Network/Doze/心跳/ON_START/job 多触发源并发时避免重复 probe。
     * 用 [AtomicBoolean.compareAndSet] 而非 `@Volatile` + check-then-set —— 后者在多线程下仍会双发
     * (新增的触发源会放大该窗口)。
     */
    private val probing = AtomicBoolean(false)

    /** 最近一次进入 CONNECTED 的时刻(12h 风控基准;未连接过为 0)。 */
    @Volatile private var lastConnectedAt = 0L

    /**
     * 最近一次进入 RECONNECTING 的时刻(0 = 当前不在该态)。
     *
     * 诚实边界:这只是 [KeepAliveScheduler] 的**对象态**,只在本进程内有效 ——
     * **进程重建后归 0** ⇒ 新进程里本兜底要等到该进程内第一次观察到 RECONNECTING 才开始计时。
     * 跨进程持久化不在本任务范围(不写 SP/DB)。
     */
    @Volatile private var reconnectingSince = 0L

    /** 前台服务通知最近一次打点的状态(仅状态变化才刷新,避免 10s 一次无谓 notify)。 */
    @Volatile private var lastRefreshState: ConnectionState? = null

    /** 10s 心跳里最近一次打 tick 日志的时刻(0 = 本进程内还没打过);用于把 tick 日志限流到 5min 一行。 */
    @Volatile private var lastTickLogAt = 0L

    /**
     * 最近一次 [handleKeepAlive] 的探活结果(null = 本进程内尚未探活过)。
     * **只供 5min 心跳 tick 打点观测,不参与任何决策** —— 心跳里**不额外发 probe**(避免每 5min 多打一次
     * MQTT QoS1 ping、并与 handleKeepAlive 的探活并发),因此 tick 行的 `alive=` 是"最近一次探活的读数"。
     */
    @Volatile private var lastProbeAlive: Boolean? = null

    /** 最近一次 register 的 scope(Alarm receiver 兜底用;宿主 Service 存活时即其 lifecycleScope)。 */
    @Volatile private var activeScope: CoroutineScope? = null

    /**
     * 保活检查决策(纯函数):
     * CONNECTED → `!alive`;DISCONNECTED → true;CONNECTING → false;
     * RECONNECTING → 仅当已持续 [reconnectingMs] ≥ [RECONNECTING_FORCE_MS] 时 true
     * (R12 F7:否则连接卡在"重连中"会永远不自愈)。
     */
    fun shouldForce(st: ConnectionState, alive: Boolean, reconnectingMs: Long): Boolean = when (st) {
        ConnectionState.CONNECTED -> !alive
        ConnectionState.DISCONNECTED -> true
        ConnectionState.RECONNECTING -> reconnectingMs >= RECONNECTING_FORCE_MS
        else -> false
    }

    /** job 醒来后可执行的动作。 */
    enum class JobAction { KEEPALIVE, BACKFILL_ONLY }

    /**
     * job 醒来后的动作:能起 FGS 就走常规保活,否则只补洞(不依赖 FGS)。
     * 纯函数便于 JVM 单测(AOSP 限制见 [KeepAliveJobService] 说明)。
     */
    fun jobActionFor(fgsStarted: Boolean): JobAction =
        if (fgsStarted) JobAction.KEEPALIVE else JobAction.BACKFILL_ONLY

    /**
     * 精确闹钟可用性(API31+ 需 SCHEDULE_EXACT_ALARM 授权,Android 14+ 默认不授予)。
     * **inline + lambda 是刻意的**:`AlarmManager.canScheduleExactAlarms()` since=31,
     * minSdk=29 上"先求值再传参"会 NoSuchMethodError ⇒ 必须靠 `||` 短路,API<31 一律不调用 lambda。
     */
    inline fun canScheduleExact(sdkInt: Int, canExact: () -> Boolean): Boolean =
        sdkInt < Build.VERSION_CODES.S || canExact()

    /** 第二唤醒路径的 job id(与 Alarm 的 requestCode 区分);`internal` 以便单测读取。 */
    internal const val JOB_ID_KEEP_ALIVE = 0x4B42 // "KB"

    /** 注册 15min 周期、持久化的保活 job(幂等);异常与返回值都要留日志,否则第二路径会静默缺席。 */
    fun scheduleJob(context: Context) {
        val app = context.applicationContext
        val js = app.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        val job = JobInfo.Builder(
            JOB_ID_KEEP_ALIVE,
            ComponentName(app, KeepAliveJobService::class.java),
        )
            .setPeriodic(15 * 60 * 1000L)
            .setPersisted(true)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_NONE)
            .build()
        val result = runCatching { js.schedule(job) }
            .onFailure { NoticeLog.w("KEEPALIVE", "job 注册异常: " + it.javaClass.simpleName) }
            .getOrDefault(JobScheduler.RESULT_FAILURE)
        // schedule() 失败**不抛异常**只返回 RESULT_FAILURE ⇒ 必须显式判返回值
        if (result == JobScheduler.RESULT_SUCCESS) {
            NoticeLog.i("KEEPALIVE", "job 注册成功 id=" + JOB_ID_KEEP_ALIVE)
        } else {
            NoticeLog.w("KEEPALIVE", "job 注册失败 result=" + result)
        }
    }

    /**
     * 注册全部保活触发源。
     *
     * @param scope 宿主协程作用域(Service 的 lifecycleScope):心跳/状态观察/探活任务跑在它上面,
     *              宿主销毁即取消;但 NetworkCallback/Doze receiver 需显式注销,故返回句柄。
     * @return [KeepAliveHandle],宿主 onDestroy 调 [KeepAliveHandle.close] 注销全部触发源。
     */
    fun register(context: Context, repo: NoticeRepository, scope: CoroutineScope): KeepAliveHandle {
        val app = context.applicationContext
        activeScope = scope

        // 1) 默认网络变化 → 立即检查(内核不感知网络,宿主决定"何时",见 client/AGENTS §5/§8)。
        val connectivity = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { handleKeepAlive(app, repo, scope) }
            override fun onLost(network: Network) { handleKeepAlive(app, repo, scope) }
        }
        connectivity.registerDefaultNetworkCallback(networkCallback)

        // 2) Alarm 周期 5min(一次性,receiver 收到后重排;深 Doze 下 setAndAllowWhileIdle 会被推迟 ——
        //    实测单次推迟 +240s,"周期 ≈9min"是按挂起 alarm 的 expectedWhenElapsed 推算)。
        val alarmManager = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        scheduleAlarm(app, alarmManager)

        // 2b) 第二唤醒路径(R12 F2/F6):15min 周期、setPersisted(true) 的 job,与 alarm 互补。
        scheduleJob(app)

        // 3) Doze 广播(动态注册;退出 Doze → 立即检查——设备刚交还,网络/后台配额恢复)。
        val dozeReceiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                if (intent?.action != PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED) return
                val pm = c?.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
                if (!pm.isDeviceIdleMode) handleKeepAlive(app, repo, scope)
            }
        }
        app.registerReceiver(dozeReceiver, IntentFilter(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED))

        // 4) 记录连接态时刻:进入 CONNECTED → 12h 风控基准;进入/离开 RECONNECTING → 兜底计时(经 connection Flow
        //    观察,与内核回调解耦)。reconnectingSince 只在本进程有效(见其 KDoc)。
        val stateObserver = scope.launch {
            repo.connection.collect { st ->
                if (st == ConnectionState.CONNECTED) lastConnectedAt = System.currentTimeMillis()
                reconnectingSince = if (st == ConnectionState.RECONNECTING) {
                    reconnectingSince.takeIf { it != 0L } ?: System.currentTimeMillis()
                } else 0L
            }
        }

        // 5) 前台 10s 心跳:轻量读 state(非阻塞)+ 状态变化刷新服务通知打点 + 12h 风控检查
        //    + 每 5min 一行 tick 打点(不改行为,只观测:state 与最近一次探活读数)。
        val heartbeatJob = scope.launch {
            while (isActive) {
                runCatching {
                    // Task 7(G1):thaw 后**最先可能跑到**的就是这条 10s 心跳 ⇒ 必须过 watchdog。
                    SuspendWatchdogHook.dispatch(app, repo, scope)
                    val st = repo.state()
                    checkStaleConnection(repo, scope, st)
                    refreshServiceNotification(app, st)
                    val now = System.currentTimeMillis()
                    if (now - lastTickLogAt >= 5 * 60 * 1000L) {
                        lastTickLogAt = now
                        NoticeLog.i("KEEPALIVE", "tick state=" + st + " alive=" + (lastProbeAlive?.toString() ?: "?"))
                    }
                }
                delay(HEARTBEAT_INTERVAL_MS)
            }
        }

        return KeepAliveHandle {
            runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
            runCatching { app.unregisterReceiver(dozeReceiver) }
            stateObserver.cancel()
            heartbeatJob.cancel()
            if (activeScope === scope) activeScope = null
        }
    }

    /**
     * 保活检查(核心):在 IO 线程执行
     * `st = repo.state(); if (shouldForce(st, repo.probeAlive(), reconnectingMs)) repo.forceReconnect()`。
     * 可被任意线程(NetworkCallback binder 线程/Doze receiver 主线程/job)安全调用。
     */
    fun handleKeepAlive(context: Context, repo: NoticeRepository, scope: CoroutineScope): Job? {
        // Task 7(G1):所有「进程拿到 CPU」的入口(NetworkCallback / Doze / 回前台 / alarm / job / 心跳)
        // 一律先过 watchdog。dispatch 自己 scope.launch、内部再切 IO ⇒ 绝不阻塞本线程
        // (本方法会被 NetworkCallback 的 binder 线程、Doze receiver 主线程、JobService 调用)。
        // **放在 probing CAS 之前**:探活去重不该顺带吞掉「挂起恢复」这条独立链路。
        SuspendWatchdogHook.dispatch(context, repo, scope)
        // T11:重要消息再提醒检查 —— 与 watchdog 同理放在 probing 早退**之前**,
        // 否则探活并发时会被连带跳过;单飞与 60s 限流都在检查器内部(进程内单例)。
        ReminderRuntime.resolve()?.let { (checker, reminderScope) -> checker.check(reminderScope) }
        if (!probing.compareAndSet(false, true)) return null
        return scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    runCatching {
                        val st = repo.state()
                        val alive = repo.probeAlive()
                        lastProbeAlive = alive
                        val reconnectingMs = reconnectingSince.let { s ->
                            if (s == 0L) 0L else System.currentTimeMillis() - s
                        }
                        val force = shouldForce(st, alive, reconnectingMs)
                        NoticeLog.i(
                            "KEEPALIVE",
                            "state=" + st + " alive=" + alive + " reconnectingMs=" + reconnectingMs + " force=" + force,
                        )
                        if (force) repo.forceReconnect()
                    }
                }
            } finally {
                probing.set(false)
            }
        }
    }

    /**
     * Alarm 广播入口(由 manifest 注册的 [KeepAliveReceiver] 调用):
     * 重排下一周期 → 兜底拉起前台服务(进程被杀后 **AM 通常会重启 sticky 服务**;若该重启被抑制
     * (OEM 强杀/系统停服),manifest 注册的 alarm 才是主要唤醒手段,**此情形未实测**;Service 已运行则幂等)
     * → 立即保活检查。
     */
    fun onAlarm(context: Context): Job? {
        val app = context.applicationContext
        scheduleAlarm(app, app.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        // 兜底拉起前台服务:Alarm 在"AM 未重启/服务未运行"时唤醒进程(该情形未实测),由 Service connect + 重新挂保活。
        // R12 F3/F4:经 FgsStartGuard(被系统拒绝时记日志并降级),不得让异常逃逸。
        FgsStartGuard.start(app, NoticeService::class.java)
        val repo = (app as NoticeApp).repository
        // 不再为 activeScope == null 新建孤儿 CoroutineScope(泄漏且无人取消):
        // 复用进程级 appScope(与 register 时宿主 scope 同生命周期)。
        val scope = activeScope ?: app.appScope
        return handleKeepAlive(app, repo, scope)
    }

    // ------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------

    /** 调度下一个 5min 周期 Alarm;API31+ 无精确闹钟授权时降级非精确。 */
    private fun scheduleAlarm(app: Context, am: AlarmManager) {
        val triggerAt = System.currentTimeMillis() + ALARM_INTERVAL_MS
        val pi = PendingIntent.getBroadcast(
            app,
            REQUEST_CODE_KEEP_ALIVE,
            Intent(app, KeepAliveReceiver::class.java).setAction(ACTION_KEEP_ALIVE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // API31+ 精确闹钟需 SCHEDULE_EXACT_ALARM 且用户授权(canScheduleExactAlarms);
        // 未授权 → 降级 setAndAllowWhileIdle(深 Doze 下系统会推迟唤醒 —— 实测单次推迟 +240s,
        // "周期 ≈9min"是按挂起 alarm 的 expectedWhenElapsed 推算,不视为故障;注释留痕)。
        // 注意:授权只解决"降级为非精确闹钟"这一层,**不能**恢复 Doze 下的 5min 节奏(那是系统节流)。
        val canExact = canScheduleExact(Build.VERSION.SDK_INT) { am.canScheduleExactAlarms() }
        if (!canExact) NoticeLog.w("KEEPALIVE", "无精确闹钟权限,降级 setAndAllowWhileIdle(Doze 下会被推迟)")
        if (canExact) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        }
        // R12 打点:每次调度一行(`exact=` 复用上面已求值的 canExact,不重复调 canScheduleExactAlarms())。
        NoticeLog.i("KEEPALIVE", "alarm scheduled at=" + triggerAt + " exact=" + canExact)
    }

    /** 12h 风控:连接持续 Connected 超 12h → 无条件 forceReconnect(刷新会话,防僵尸长连接)。 */
    private fun checkStaleConnection(repo: NoticeRepository, scope: CoroutineScope, st: ConnectionState) {
        if (st != ConnectionState.CONNECTED) return
        val connectedAt = lastConnectedAt
        if (connectedAt == 0L) return
        if (System.currentTimeMillis() - connectedAt < STALE_CONNECTION_MS) return
        // 立即重置基准,避免每 10s 心跳重复 force 直到重连成功。
        lastConnectedAt = System.currentTimeMillis()
        scope.launch {
            withContext(Dispatchers.IO) { runCatching { repo.forceReconnect() } }
        }
    }

    /** 前台服务通知打点:仅状态变化时刷新(轻量;非 log)。 */
    private fun refreshServiceNotification(app: Context, st: ConnectionState) {
        if (lastRefreshState == st) return
        lastRefreshState = st
        runCatching {
            NotificationManagerCompat.from(app).notify(
                NotificationHelper.NOTIFICATION_ID_SERVICE,
                NotificationHelper.serviceNotification(app, statusText(st)),
            )
        }
    }

    private fun statusText(st: ConnectionState): String = when (st) {
        ConnectionState.CONNECTED -> "正在后台监听消息"
        ConnectionState.CONNECTING -> "正在连接…"
        ConnectionState.RECONNECTING -> "网络异常,重连中…"
        ConnectionState.DISCONNECTED -> "已断开,等待重连"
    }
}

/**
 * 保活调度句柄:宿主 onDestroy 时调 [close] 注销 NetworkCallback / Doze receiver 并取消协程。
 */
class KeepAliveHandle(private val cleanup: () -> Unit) {
    private var closed = false

    fun close() {
        if (closed) return
        closed = true
        runCatching { cleanup() }
    }
}

/**
 * Alarm 广播接收(manifest 注册,`exported=false` 仅由本 App 的 PendingIntent 触发):
 * 收到即重排下一周期并执行保活检查(见 [KeepAliveScheduler.onAlarm])。
 */
class KeepAliveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != KeepAliveScheduler.ACTION_KEEP_ALIVE) return
        val pending = goAsync()
        val app = context.applicationContext
        // 优先复用进程级 appScope;测试无 NoticeApp 时回落局部受控 scope。
        val scope = (app as? NoticeApp)?.appScope
            ?: CoroutineScope(SupervisorJob() + Dispatchers.Main)
        scope.launch {
            try {
                withTimeoutOrNull(8_000L) {
                    // 等待 handleKeepAlive 的探测/重连协程完成后再 pending.finish()，防止 Doze 提前冻结进程。
                    runCatching { KeepAliveScheduler.onAlarm(app)?.join() }
                }
            } finally {
                // Robolectric 下 goAsync() 可能返回 null,空安全处理。
                pending?.finish()
            }
        }
    }
}
