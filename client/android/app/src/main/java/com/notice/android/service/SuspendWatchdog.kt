package com.notice.android.service

import android.content.Context
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import com.notice.android.data.FreezeStats
import com.notice.android.data.NoticeRepository
import com.notice.android.data.PrefsFreezeStats
import com.notice.android.data.SuspendKind
import com.notice.android.util.NoticeLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 挂起判定纯函数与常量(Task 1 / spec §5.1、D1/D2/D6)。
 *
 * 本文件只做两件事:① 定义裁定固化的常量;② 用两个时钟把「多久算挂起」变成可测纯函数。
 * 不碰任何 Android API,可在纯 JVM 测试里跑。
 *
 * **kind 仅提示,判据以两个原始数字为准** —— 两钟同步推进不能证明进程被冻,
 * 深睡与冻结也可同时发生;日志必须同时写 `gapElapsedMs` 与 `gapUptimeMs`。
 */

/** 挂起阈值 = 2 × 5min alarm(10 分钟)。刻意取舍:Doze 下 alarm 单次实测可推迟 +240s,阈值过低会把正常推迟误判为挂起。 */
const val SUSPEND_THRESHOLD_MS = 2 * KeepAliveScheduler.ALARM_INTERVAL_MS

/** 两钟差 ≤ 5s 视为「设备没睡」(可能进程被冻/被饿死)。 */
const val FREEZE_SLACK_MS = 5_000L

/** D1 的 T:兜底分量 —— 距上次补洞**尝试** ≥ 5 分钟即强制补一次。 */
const val BACKFILL_FALLBACK_MS = 5 * 60 * 1000L

/** D2 的全局「同一分钟最多一次」(在 watchdog 层判定并打点)。 */
const val RECOVER_MIN_INTERVAL_MS = 60_000L

/** D1 的页数令牌桶:≤20 页/小时。 */
const val PAGE_BUDGET_PER_HOUR = 20

/** D6 的页数上限(取代既有 `MAX_PAGES = 5`,Task 5 生效)。 */
const val BACKFILL_MAX_PAGES = 20

/** D6 的时间上限(7 天,先到者为准)。 */
const val BACKFILL_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

/**
 * 用两个时钟对一次「断档」做粗标。
 *
 * - `gapElapsedMs` < [thresholdMs] ⇒ [SuspendKind.NONE](没到阈值,不算挂起);
 * - `gapUptimeMs == null`(进程重建/重启,无联立证据)⇒ [SuspendKind.FREEZE_HINT]
 *   —— **不得按 0 处理**:0 会让 `sleepMs = gapElapsed` 而一律判成 SLEEP,把日志读歪;
 * - 否则 `sleepMs = gapElapsedMs - gapUptimeMs`(`uptimeMillis` 不含深睡):
 *   `sleepMs <= FREEZE_SLACK_MS` ⇒ FREEZE_HINT;深睡占一半以上 ⇒ SLEEP_HINT;其余 ⇒ MIXED。
 *
 * **kind 仅提示,判据以两个原始数字为准。**
 *
 * @param gapElapsedMs 两次「跑到代码」之间的 `elapsedRealtime` 差(含深睡,单调)
 * @param gapUptimeMs  同一区间的 `uptimeMillis` 差(不含深睡);null = 无进程内证据
 */
fun suspendKind(
    gapElapsedMs: Long,
    gapUptimeMs: Long?,
    thresholdMs: Long = SUSPEND_THRESHOLD_MS,
): SuspendKind {
    if (gapElapsedMs < thresholdMs) return SuspendKind.NONE
    if (gapUptimeMs == null) return SuspendKind.FREEZE_HINT
    val sleepMs = gapElapsedMs - gapUptimeMs
    return when {
        sleepMs <= FREEZE_SLACK_MS -> SuspendKind.FREEZE_HINT
        sleepMs >= gapElapsedMs / 2 -> SuspendKind.SLEEP_HINT
        else -> SuspendKind.MIXED
    }
}

/**
 * 同进程判定:用**单调时钟** `elapsedRealtime`(免疫 NTP / 用户改时间)。
 *
 * ⚠️ 判据只能是 elapsedRealtime,**不要**用 `gapUptime >= threshold` ——
 * 设备深睡时 `uptimeMillis` 不推进 ⇒ 整夜深睡(同样要补)会被漏判。
 *
 * @param lastSeenElapsedMs 上次「真的跑到代码」的 elapsedRealtime;0 = 本进程还没记录过
 */
fun shouldRecoverInProcess(
    lastSeenElapsedMs: Long,
    nowElapsedMs: Long,
    thresholdMs: Long = SUSPEND_THRESHOLD_MS,
): Boolean = lastSeenElapsedMs > 0 && nowElapsedMs - lastSeenElapsedMs >= thresholdMs

/**
 * 跨进程/重启判定:只能用墙钟(前跳按「多补一次」容忍,受 D2 限流约束)。
 *
 * @param lastSeenAtMs 持久化的上次存活墙钟时刻;0 = 无记录(全新安装/数据被清)
 */
fun shouldRecoverAcrossRestart(
    lastSeenAtMs: Long,
    nowMs: Long,
    thresholdMs: Long = SUSPEND_THRESHOLD_MS,
): Boolean = lastSeenAtMs > 0 && nowMs - lastSeenAtMs >= thresholdMs

// ============================================================
// Task 6:两分量调度(单飞 + D2 限流 + 打点)
// ============================================================

/**
 * 一次挂起恢复调度的结果。
 *
 * - [triggered] 本次是否**真的做过** recover 动作(false = 未命中 / 兜底未到点 / 被 D2 限流);
 * - [inserted] 本次补洞真正入库的条数(仅 [triggered] 时有意义);
 * - [reconnected] 是否真的调过 forceReconnect(repo 条件性自愈连接的读数);
 * - [kind] 本次断档的粗标(仅提示,判据以日志里的两个原始数字为准)。
 */
data class RecoverResult(
    val triggered: Boolean,
    val inserted: Int,
    val reconnected: Boolean,
    val kind: SuspendKind,
)

/**
 * watchdog 的**进程内记忆**(不落盘;进程重启即归零,自然落到跨进程分支)。
 *
 * - [mutex] **单飞**:同一挂起窗口内多入口并发时把「判定 -> 限流 -> 动作」串行化 ——
 *   这是「恰好一行 [RECOVER]」的第一道闸;第二道是 [lastRecoverAtMs] 的「同一分钟一次」。
 * - [lastSeenElapsedMs]/[lastSeenUptimeMs] 上次「真的跑到代码」的两个时钟读数(同进程判定用);
 * - [lastRecoverAtMs] 上次**发起**整次 recover 的墙钟时刻(D2 限流窗口 + B 兜底「上次补洞尝试」同口径);
 * - [lastKind]/[lastKindHourMs] kind=NONE 的低频打点(状态变化 / 整点后首次)。
 *
 * ⚠️ 为什么不放进 [FreezeStats]:它是**进程内**状态,落盘反而会让「进程刚起」误走同进程分支。
 */
@VisibleForTesting
internal object SuspendWatchdogMemory {
    val mutex = Mutex()

    @Volatile var lastSeenElapsedMs: Long = 0L
    @Volatile var lastSeenUptimeMs: Long = 0L
    @Volatile var lastRecoverAtMs: Long = 0L
    @Volatile var lastKind: SuspendKind = SuspendKind.NONE
    @Volatile var lastKindHourMs: Long = Long.MIN_VALUE

    /** 测试钩子:清空进程内记忆(模拟「进程刚起」/隔离用例)。 */
    fun reset() {
        lastSeenElapsedMs = 0L
        lastSeenUptimeMs = 0L
        lastRecoverAtMs = 0L
        lastKind = SuspendKind.NONE
        lastKindHourMs = Long.MIN_VALUE
    }
}

private const val HOUR_MS = 3_600_000L

/** kind=NONE 的低频打点:只在状态变化或整点后首次打(绝不每 tick)。 */
private fun logNoneIfDue(due: Boolean, nowMs: Long, gapElapsedMs: Long, gapUptimeMs: Long?) {
    if (!due) return
    NoticeLog.i("SUSPEND", "kind=NONE gapElapsedMs=" + gapElapsedMs + " gapUptimeMs=" + gapUptimeMs)
    SuspendWatchdogMemory.lastKindHourMs = nowMs / HOUR_MS
}

/** 记账:我们确实「跑到了代码」(不是恢复动作,限流/未触发也要记)。 */
private fun markSeen(nowElapsedMs: Long, nowUptimeMs: Long) {
    SuspendWatchdogMemory.lastSeenElapsedMs = nowElapsedMs
    SuspendWatchdogMemory.lastSeenUptimeMs = nowUptimeMs
}

/**
 * 挂起恢复的**唯一入口**(Task 6 / G1):所有「进程拿到 CPU」的入口都调它,内部**单飞 + D2 限流**。
 *
 * 判定二选一(spec 5.1):
 * - 同进程有内存态([SuspendWatchdogMemory.lastSeenElapsedMs] > 0)⇒ [shouldRecoverInProcess](单调钟,免疫改时间);
 * - 进程刚起/重启(内存态为空)⇒ [shouldRecoverAcrossRestart]([FreezeStats.readLastSeenAtMs] 的墙钟)。
 *
 * 两分量(D1):
 * - **A**:判定命中 ⇒ **立即** recover(不等 5 分钟);
 * - **B**:无论是否命中,距上次补洞**尝试** >= [BACKFILL_FALLBACK_MS] ⇒ 也触发一次 force 补洞 ——
 *   正确性由它保证,不依赖判定。口径与 repo 的 lastHistorySyncAt 一致(发起即刷新、失败也算),
 *   只是落点在 watchdog 自己(repo 的 lastHistorySyncAt 是 private,读不到)。
 *
 * D2「同一分钟一次」限的是**整次 recover 动作**(补洞 + 重连一起):命中限流即打
 * [RECOVER] throttled=true 后**什么都不做**。注意 —— reconnect 的抑制是**另外一回事**
 * (只看 state()/probeAlive(),在 [NoticeRepository.recoverAfterSuspend] 里)。
 *
 * 全程 [Dispatchers.IO];调用方只 scope.launch,**禁止快调**。
 *
 * @param clock 墙钟注入点(默认 System.currentTimeMillis);进程内 gap 另用 SystemClock 单调钟。
 * @param allowReconnect 透传给 [NoticeRepository.recoverAfterSuspend];false = **只补洞、不碰连接**
 *   (冷启动/被拒降级入口 —— 此刻可能尚未 connect / 无用户配置,见 Task 7)。
 */
suspend fun suspendWatchdog(
    repo: NoticeRepository,
    store: FreezeStats,
    clock: () -> Long = System::currentTimeMillis,
    allowReconnect: Boolean = true,
): RecoverResult = withContext(Dispatchers.IO) {
    val now = clock()
    // 判定输入在**进入临界区之前**取快照:同一挂起窗口内的并发入口看到同一个 gap ⇒ 都判「该恢复」,
    // 再由临界区里的「同一分钟一次」把多余的挡掉(留下 throttled 证据)。
    // 若把快照读放进临界区,第一个入口会先刷新 lastSeen,后面的入口判 NONE,风暴用例会失真。
    val seenElapsed = SuspendWatchdogMemory.lastSeenElapsedMs
    val seenUptime = SuspendWatchdogMemory.lastSeenUptimeMs
    val nowElapsed = SystemClock.elapsedRealtime()
    val nowUptime = SystemClock.uptimeMillis()

    SuspendWatchdogMemory.mutex.withLock {
        // (1) 先读旧 lastSeenAtMs(判定证据);新值留到最后写 —— 写早了会把证据覆盖掉。
        val prevLastSeenAtMs = store.readLastSeenAtMs()
        val hasMemory = seenElapsed > 0L

        val gapElapsedMs: Long
        val gapUptimeMs: Long?
        val judged: Boolean
        if (hasMemory) {
            gapElapsedMs = nowElapsed - seenElapsed
            gapUptimeMs = nowUptime - seenUptime
            judged = shouldRecoverInProcess(seenElapsed, nowElapsed)
        } else {
            gapElapsedMs = if (prevLastSeenAtMs > 0L) now - prevLastSeenAtMs else 0L
            gapUptimeMs = null
            judged = shouldRecoverAcrossRestart(prevLastSeenAtMs, now)
        }
        val kind = suspendKind(gapElapsedMs, gapUptimeMs)
        val prevKind = SuspendWatchdogMemory.lastKind
        SuspendWatchdogMemory.lastKind = kind
        val noneDue = kind == SuspendKind.NONE &&
            (prevKind != SuspendKind.NONE || SuspendWatchdogMemory.lastKindHourMs != now / HOUR_MS)

        // (2) B 兜底 = 距上次补洞**尝试** >= 5 分钟(发起即刷新,失败也算 —— 与 lastHistorySyncAt 同口径)。
        val lastAttempt = SuspendWatchdogMemory.lastRecoverAtMs
        val fallbackDue = lastAttempt != 0L && now - lastAttempt >= BACKFILL_FALLBACK_MS
        val wanted = judged || fallbackDue

        // (3) D2:整次 recover 同一分钟最多一次 —— 命中即什么都不做(不补洞也不重连)。
        if (lastAttempt != 0L && now - lastAttempt < RECOVER_MIN_INTERVAL_MS) {
            if (wanted) NoticeLog.i("RECOVER", "throttled=true")
            logNoneIfDue(noneDue, now, gapElapsedMs, gapUptimeMs)
            store.writeLastSeenAtMs(now)
            markSeen(nowElapsed, nowUptime)
            return@withLock RecoverResult(triggered = false, inserted = 0, reconnected = false, kind = kind)
        }

        // (4) 未命中 A、兜底也没到点:只建/维护兜底基座,不动作。
        //     进程首 tick 把 lastAttempt 置为 now(冷启动的补洞由 A 判定 / 连接回调的常规补洞承担),
        //     否则「上次尝试 = 0」会让每个新进程的首 tick 都被当兜底到点。
        if (!wanted) {
            if (lastAttempt == 0L) SuspendWatchdogMemory.lastRecoverAtMs = now
            logNoneIfDue(noneDue, now, gapElapsedMs, gapUptimeMs)
            store.writeLastSeenAtMs(now)
            markSeen(nowElapsed, nowUptime)
            return@withLock RecoverResult(triggered = false, inserted = 0, reconnected = false, kind = kind)
        }

        // (5) 触发:先记「尝试时刻」(D2 窗口与 B 口径都是「发起即刷新」),再补洞/重连。
        SuspendWatchdogMemory.lastRecoverAtMs = now
        if (kind != SuspendKind.NONE) {
            store.markSuspend(gapElapsedMs, kind, now)
            NoticeLog.i("SUSPEND", "kind=" + kind + " gapElapsedMs=" + gapElapsedMs + " gapUptimeMs=" + gapUptimeMs)
            NoticeLog.i("RESUME", "kind=" + kind + " gapElapsedMs=" + gapElapsedMs)
            store.noteResume(now)
        } else {
            logNoneIfDue(noneDue, now, gapElapsedMs, gapUptimeMs)
        }
        val (inserted, reconnected) = repo.recoverAfterSuspend(allowReconnect = allowReconnect)
        store.noteBackfillInserted(inserted, now)
        store.writeLastSeenAtMs(now)
        markSeen(nowElapsed, nowUptime)
        NoticeLog.i("RECOVER", "force=true inserted=" + inserted + " reconnected=" + reconnected)
        RecoverResult(triggered = true, inserted = inserted, reconnected = reconnected, kind = kind)
    }
}

// ============================================================
// Task 7:入口接线缝(G1)
// ============================================================

/**
 * 所有「进程拿到 CPU」的入口**一律**调它,而不是直接调 [suspendWatchdog]。
 *
 * **为什么需要这道缝**:[suspendWatchdog] 需要 (repo, store, clock) 这些可注入依赖,而入口
 * (广播接收器 / JobService / Service / 10s 心跳)手里只有 Context;若入口直接调它,单测就无法断言
 * 「入口真的调到了 watchdog」—— 漏接一个入口就漏一类恢复场景(原设计就漏了 10s 心跳与 FGS 降级路径)。
 * 测试把 [runner] 换成计数 fake,即可逐入口守护。
 *
 * **明确不接**(注释即理由):
 * - NoticeRepository.onMessage(消息到达路径):收到消息 = 进程本来就在跑,接上只会把每条消息
 *   变成一次额外的判定 + 双份 IO,无收益;
 * - NoticeRepository.sendReplyTo(用户主动发送路径):同理,用户交互本身就证明进程在跑,且发送失败有既有错误提示。
 *   进程被冻的场景一律由「时间驱动 / 生命周期 / 连接回调」类入口覆盖。[suspendWatchdog] 内部的
 *   单飞 + 同一分钟限流保证多入口并发不会造成风暴。
 */
internal object SuspendWatchdogHook {

    /**
     * 可注入 runner(默认即真实 [suspendWatchdog])。
     * ⚠️ 用例替换后**必须**在 @After 还原(见 SuspendWatchdogWiringTest),否则污染同 sandbox 的其它用例。
     */
    var runner: suspend (NoticeRepository, FreezeStats, Boolean) -> RecoverResult =
        { repo, store, allowReconnect ->
            suspendWatchdog(repo, store, allowReconnect = allowReconnect)
        }

    /**
     * 入口统一调用点:现取 [PrefsFreezeStats](同一 prefs 文件,与仓库侧共享同一份统计),
     * 然后在 [scope] 上 launch —— **绝不阻塞调用线程**(心跳/广播/主线程入口都会调它);
     * 切 IO 由 [suspendWatchdog] 自己的 withContext(Dispatchers.IO) 负责。
     *
     * @param allowReconnect false = 只补洞、不碰连接(冷启动 / FGS 被拒降级入口)。
     */
    fun dispatch(
        context: Context,
        repo: NoticeRepository,
        scope: CoroutineScope,
        allowReconnect: Boolean = true,
    ) {
        val store = PrefsFreezeStats(context.applicationContext)
        scope.launch {
            runCatching { runner(repo, store, allowReconnect) }
                .onFailure { NoticeLog.w("RECOVER", "watchdog 入口异常: " + it.javaClass.simpleName) }
        }
    }
}
