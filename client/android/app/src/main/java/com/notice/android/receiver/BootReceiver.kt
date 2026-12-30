package com.notice.android.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.notice.android.data.NoticeConfigStore
import com.notice.android.service.FgsStartGuard
import com.notice.android.service.NoticeService

/**
 * 开机自启(Task 7):收到 `BOOT_COMPLETED` 后,若配置 [com.notice.android.data.NoticeConfig.autoConnect]
 * 为 true,则启动前台服务 [NoticeService](由 Service 自身 connect + 挂保活调度)。
 *
 * - manifest 以 `exported=true` 注册(需接收系统广播),`RECEIVE_BOOT_COMPLETED` 权限已声明;
 * - R12 F4:启动一律经 [FgsStartGuard] —— Android 15+ **禁止**从 `BOOT_COMPLETED` 启动 `dataSync` FGS,
 *   且被系统拒绝时不得崩溃(本服务已改 `remoteMessaging`,但兜底仍需留着);
 * - 未开启 autoConnect 时直接返回,不打扰用户。
 *
 * Task 7(G1)接线说明:**本类刻意不直接接 watchdog** —— 它只负责拉起 [NoticeService],
 * 冷启动入口在 [NoticeService.onCreate](allowReconnect = false)。先 A 后 B 两处判定会把
 * 同一次开机唤醒变成两次独立判定(虽有 watchdog 限流兜底),且这里没有 repo/store 装配点。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val cfg = NoticeConfigStore(context).load()
        if (!cfg.autoConnect) return
        FgsStartGuard.start(context, NoticeService::class.java)
    }
}
