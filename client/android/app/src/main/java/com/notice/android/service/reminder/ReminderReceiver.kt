package com.notice.android.service.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.notice.android.NoticeApp
import com.notice.android.util.NoticeLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 一次性提醒 alarm 的接收者。
 *
 * **只做一次到点检查,绝不自我续排**(spec §3.4④):否则闹钟会堆积,且与检查器内部的排期逻辑打架。
 * 检查器未就绪(进程冷启动那一刻)时**静默放弃** —— 下一次 tick/ON_START 会恢复排期(不变量⑤)。
 */
class ReminderReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ReminderScheduler.ACTION_REMIND_CHECK) return
        // F1:**先把内存态复位**(纯内存操作,同步执行) —— 否则本进程内再也不会重排下一次
        // (spec §3.4① 的"尚未排"分支);即使后续协程被取消/超时,到点事实也不能丢。
        ReminderScheduler.onAlarmFired()
        val pending = goAsync()
        val app = context.applicationContext
        // 优先复用进程级 appScope;测试无 NoticeApp 时回落局部受控 scope。
        val scope = (app as? NoticeApp)?.appScope
            ?: CoroutineScope(SupervisorJob() + Dispatchers.Main)
        scope.launch {
            try {
                withTimeoutOrNull(8_000L) {
                    // 进程可能刚被这条 alarm 唤醒:走 provider 按需构造(NoticeApp.onCreate 已安装)。
                    val resolved = ReminderRuntime.resolve()
                    if (resolved == null) {
                        NoticeLog.w("REMIND", "alarm 到点但检查器未就绪,本次放弃(不自我续排)")
                        return@withTimeoutOrNull
                    }
                    // force=true:alarm 到点必检(F11:不能被 60s 限流吞掉,否则要等下一次 tick 才补响)。
                    // 必须 await suspend 版 checkNow(而非 fire-and-forget 的 check),否则 pending.finish() 会提前放行。
                    withContext(Dispatchers.IO) {
                        resolved.first.checkNow(force = true)
                    }
                }
            } finally {
                // Robolectric 下 goAsync() 可能返回 null,空安全处理。
                pending?.finish()
            }
        }
    }
}
