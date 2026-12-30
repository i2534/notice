package com.notice.android.service

import android.app.job.JobParameters
import android.app.job.JobService
import com.notice.android.NoticeApp
import com.notice.android.data.PrefsFreezeStats
import com.notice.android.util.NoticeLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 第二唤醒路径(R12 F2/F6):与 5min alarm 互补的唤醒尝试 —— 15min 周期、持久化(重启后仍生效)。
 *
 * **不保证能拉起前台服务**:Android 12+ 后台从 JobService 起 FGS 不在豁免清单里,常被拒;
 * 被拒时改为"只做一次 HTTP 补洞"(`[com.notice.android.data.NoticeRepository.historySync]` 不需要 FGS,也不依赖 MQTT 连接)
 * —— 这才是这条路径的真实价值:进程被杀期间漏掉的消息能被补回来,而"拉起服务"只是尽力而为。
 *
 * 调度侧见 [KeepAliveScheduler.scheduleJob];分支判定抽成纯函数 [KeepAliveScheduler.jobActionFor]。
 */
class KeepAliveJobService : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        val app = applicationContext as NoticeApp
        NoticeLog.i("KEEPALIVE", "job tick id=" + params?.jobId)
        val started = FgsStartGuard.start(applicationContext, NoticeService::class.java)
        // 复用进程级 scope(不新建 CoroutineScope,否则 job 结束即泄漏一个无人取消的作用域)。
        app.appScope.launch {
            try {
                when (KeepAliveScheduler.jobActionFor(started)) {
                    KeepAliveScheduler.JobAction.KEEPALIVE ->
                        KeepAliveScheduler.handleKeepAlive(app, app.repository, app.appScope)
                    KeepAliveScheduler.JobAction.BACKFILL_ONLY -> {
                        NoticeLog.i("KEEPALIVE", "job 未能起 FGS,退化为仅补洞")
                        // Task 7(G1):本分支原来**直连 historySync**(无挂起判定、无限流、无打点);
                        // 改走 watchdog.runner 后与其它入口共享同一套判定/限流/打点,且仍在 job 结束前
                        // await 完成(不用 hook.dispatch,因为它是 fire-and-forget,会让 jobFinished 早于补洞)。
                        // **必须切 IO**:appScope = SupervisorJob() + Dispatchers.Main,而 recoverAfterSuspend 的
                        // 补洞是阻塞 HttpURLConnection,且内层 catch (e: Exception) 会把 NetworkOnMainThreadException
                        // 吞成 null ⇒ 在主线程调用会变成**静默 no-op**(补洞不执行、无任何日志,这条唤醒路径价值归零)。
                        // 仓库约定是"调用方自己切 IO"。
                        val store = PrefsFreezeStats(applicationContext)
                        val r = withContext(Dispatchers.IO) {
                            runCatching { SuspendWatchdogHook.runner(app.repository, store, true) }
                        }
                        r.onFailure { NoticeLog.w("KEEPALIVE", "job 补洞失败: " + it.javaClass.simpleName) }
                        NoticeLog.i("KEEPALIVE", "job 补洞结束")
                    }
                }
            } finally {
                jobFinished(params, false) // 必须回调,否则系统认为本次 job 未结束
            }
        }
        return true // 仍有异步工作在进行
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}
