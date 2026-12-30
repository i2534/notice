package com.notice.android.service.reminder

import com.notice.android.data.NoticeRepository
import com.notice.android.data.ReminderConfigStore
import com.notice.android.data.allowedPriorities
import com.notice.android.util.NoticeLog
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** 通知出口接缝(生产实现 = `NotificationHelper.postReminder`/`cancelReminder`;测试注入 fake)。 */
interface ReminderNotifier {
    /** **返回值 = 这次通知真的发出去了**(false ⇒ 检查器不写回计数,避免静默失败仍消耗提醒次数)。 */
    fun post(count: Int, lines: List<String>, unread: Int, messageId: String? = null): Boolean

    fun cancel()
}

/**
 * 重要消息再提醒检查器(spec §3.4/§3.5)。
 *
 * **必须是进程内单例**(NoticeApp 持有并注入所有入口):[running] 单飞与 [lastCheckAtMs] 限流都是**实例态**,
 * 各入口各 `new` 一个会让两者同时失效。
 *
 * 一次 [check] 的顺序(与打点理由一一对应):
 * 限流 → 单飞抢占 → 载配置 → 读候选 → 逐行判定 → post(**成功才写回**) → 退场 → 排期 → 打点一行。
 */
class ReminderChecker(
    private val repo: NoticeRepository,
    private val configStore: ReminderConfigStore,
    private val notifier: ReminderNotifier,
    /** 排期接缝:收到"下一次最早到期"时刻;null = 取消 alarm。 */
    private val applySchedule: (Long?) -> Unit,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val tzOffsetMin: () -> Int = { TimeZone.getDefault().getOffset(nowMs()) / 60_000 },
    private val log: (String) -> Unit = { NoticeLog.i("REMIND", it) },
) {

    private val running = AtomicBoolean(false)

    @Volatile
    private var lastCheckAtMs = 0L

    /** 生产入口:异步跑完一次检查(调用方给一个有生命周期的 scope)。 */
    /** @param force alarm 到点入口传 true:**无视 60s 限流**(单飞仍生效)—— 见 F11。 */
    fun check(scope: CoroutineScope, force: Boolean = false) {
        if (!beginCheck(force)) return
        scope.launch {
            try {
                runCheck()
            } finally {
                running.set(false)
            }
        }
    }

    /** 同步跑完一次检查(测试用;生产走 [check] 的异步路径,别在主线程调这个)。 */
    internal suspend fun checkNow(force: Boolean = false) {
        if (!beginCheck(force)) return
        try {
            runCheck()
        } finally {
            running.set(false)
        }
    }

    /** 限流 + 单飞抢占;false = 这次不查。 */
    private fun beginCheck(force: Boolean): Boolean {
        val now = nowMs()
        // ① 限流:触发源含 NetworkCallback 抖动/Doze 变化,可能远密于 5min。
        // force 只跳过限流;单飞(CAS)不跳过 —— 并发的第二次仍要放弃。
        if (!force && lastCheckAtMs != 0L && now - lastCheckAtMs < MIN_CHECK_INTERVAL_MS) {
            log("skip=throttled")
            return false
        }
        // ② 单飞:并发的第二次直接放弃(与限流同属"这次不查",打同一个 skip 值)。
        if (!running.compareAndSet(false, true)) {
            log("skip=throttled")
            return false
        }
        lastCheckAtMs = now
        return true
    }

    private suspend fun runCheck() {
        val now = nowMs()
        try {
            val cfg = configStore.load()
            // F3:开关关闭必须**持续**生效 —— 直接撤通知 + 撤排期返回(否则下一次 tick 又把 alarm 排回来)。
            if (!cfg.enabled) {
                notifier.cancel()
                applySchedule(null)
                log("check due=0 fire=first:0,repeat:0 post=0 next=null quiet=false skip=threshold")
                return
            }
            val allowed = allowedPriorities(cfg.priorityThreshold)
            val tz = tzOffsetMin()
            val rows = repo.dueReminderCandidates(
                now, allowed, cfg.firstDelayMs, cfg.repeatIntervalMs, cfg.maxReminders,
            )
            val quiet = isQuiet(now, cfg, tz)
            val fire = rows.filter { shouldRemind(it.toReminderState(), now, cfg, tz) != ReminderAction.NONE }
            val first = fire.count { it.remindCount == 0 }

            var posted = 0
            if (fire.isNotEmpty()) {
                val ok = runCatching {
                    notifier.post(
                        count = fire.size,
                        lines = fire.map { it.topic }.distinct(),
                        unread = repo.unread.value,
                        messageId = fire.maxByOrNull { it.timestamp }?.id,
                    )
                }.onFailure { log("skip=notify_failed (" + it.javaClass.simpleName + ")") }.getOrDefault(false)
                // 先 post 成功再写回:失败则本次**不消耗**次数(该行下个 tick 仍到期,自愈)。
                if (ok) {
                    repo.markReminded(fire.map { it.id }, now)
                    posted = 1
                }
            }

            // 退场条件只看"有没有未读重要行"(与次数/时间无关)。
            if (repo.unreadImportantCount(allowed) == 0) notifier.cancel()

            // 排期必须在写回**之后**算:否则刚响过的行还会算成"已到期",next 落在过去。
            val next = repo.nextReminderAtMs(allowed, cfg.firstDelayMs, cfg.repeatIntervalMs, cfg.maxReminders)
            applySchedule(next)

            log(
                "check due=" + rows.size + " fire=first:" + first + ",repeat:" + (fire.size - first) +
                    " post=" + posted + " next=" + next + " quiet=" + quiet +
                    " skip=" + skipReason(cfg, rows, fire, quiet),
            )
        } catch (t: Throwable) {
            log("skip=notify_failed (" + t.javaClass.simpleName + ": " + t.message + ")")
        }
    }

    /** 打点里的 skip 值域固定为 spec §3.4 那 6 个;这里只在"没响"时给出最贴近的理由。 */
    private fun skipReason(
        cfg: ReminderConfig,
        rows: List<com.notice.android.data.NoticeMessageEntity>,
        fire: List<com.notice.android.data.NoticeMessageEntity>,
        quiet: Boolean,
    ): String = when {
        !cfg.enabled -> "threshold"
        fire.isNotEmpty() -> "-"
        quiet -> "quiet"
        rows.isNotEmpty() -> "notdue"
        else -> "maxed"
    }

    companion object {
        /** 两次检查的最小间隔(不依赖 alarm 精度;见 spec §3.4⑦)。 */
        const val MIN_CHECK_INTERVAL_MS = 60_000L
    }
}
