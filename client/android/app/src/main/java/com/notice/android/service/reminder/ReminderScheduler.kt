package com.notice.android.service.reminder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.notice.android.util.NoticeLog

/**
 * 提醒的一次性 alarm 调度(spec §3.4)。
 *
 * - **内存态** `scheduledAtMs`:`AlarmManager` 没有"读当前 pending `triggerAtMs`"的公开 API,不要去读;
 *   进程重建后重排是**幂等**的(PendingIntent 同 requestCode + FLAG_UPDATE_CURRENT 会覆盖),见不变量⑤。
 * - 只做一次到点检查,**不自我续排**(不变量④);重复提醒由检查器按 `repeatIntervalMs` 决定。
 */
object ReminderScheduler {

    /** F12:过去时刻的最小推迟量(也是唤醒频率上限:最快 1 次/分钟)。 */
    const val MIN_DELAY_MS = 60_000L

    /** 与保活 alarm 隔离的 requestCode("RE" = 0x5245)。 */
    const val REQUEST_CODE_REMIND = 0x5245
    const val ACTION_REMIND_CHECK = "com.notice.android.action.REMIND_CHECK"

    @Volatile
    private var scheduledAtMs: Long? = null

    /**
     * 排下一次检查。**不变量①**:已排的触发时刻更早(或相同)时不重排 —— 否则每条新消息都会把更早的闹钟推后。
     */
    fun ensureScheduled(context: Context, nextCheckAtMs: Long) {
        // F12(真机发现):到期行被免打扰/其它原因跳过时,nextReminderAtMs 仍会返回它的**过去**到期时刻;
        // 原样排给 AlarmManager 就是「排→立即响→再排」的 5 秒级唤醒循环(实测连续 11:28:43/48/49)。
        // 这里是唯一出口 ⇒ 统一把过去时刻钳到「至少 60s 后」,把唤醒频率钉死在上限。
        val now = System.currentTimeMillis()
        val triggerAt = if (nextCheckAtMs <= now) now + MIN_DELAY_MS else nextCheckAtMs
        val prev = scheduledAtMs
        if (prev != null && prev <= triggerAt) return
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = pendingIntent(context)
        // API31+ 精确闹钟需 SCHEDULE_EXACT_ALARM 授权;未授权降级 setAndAllowWhileIdle(Doze 下会被推迟)。
        val canExact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
        if (canExact) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        }
        scheduledAtMs = triggerAt
        NoticeLog.i(
            "REMIND",
            "alarm scheduled at=" + triggerAt + " exact=" + canExact +
                (if (triggerAt != nextCheckAtMs) " clampedFrom=" + nextCheckAtMs else ""),
        )
    }

    /** 撤排(开关关闭 / 没有待到期行 / 全部读掉):清内存态 + 取消 PendingIntent。 */
    fun cancel(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(pendingIntent(context))
        scheduledAtMs = null
        NoticeLog.i("REMIND", "alarm cancelled")
    }

    /**
     * alarm **已触发**(由 [ReminderReceiver] 在 onReceive 开头调用)。
     *
     * 为什么必须清:内存态 scheduledAtMs 表示"已排但还没到点";到点后不清的话,
     * 下一次 ensureScheduled(next) 会因为"已排的更早"被直接 return ⇒ 本进程内再也不会重排,
     * 后续提醒只能靠 keepalive tick 兜(spec §3.4① 的"尚未排"分支)。
     */
    fun onAlarmFired() {
        scheduledAtMs = null
    }

    /** 测试注入:内存态在进程重建时本来就是 null,只有测试需要显式清。 */
    internal fun resetForTest() {
        scheduledAtMs = null
    }

    private fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        REQUEST_CODE_REMIND,
        Intent(context, ReminderReceiver::class.java).setAction(ACTION_REMIND_CHECK),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}