package com.notice.android.service.reminder

import kotlinx.coroutines.CoroutineScope

/**
 * 进程内检查器的持有者(T11 由 NoticeApp 注入)**必须唯一**:
 * 单飞 `AtomicBoolean` 与 60s 限流都是实例态,各入口各 new 一个会让两者同时失效(spec §3.4⑧)。
 */
object ReminderRuntime {
    /**
     * **按需构造**单例(生产由 NoticeApp 安装为 `{ ensureReminderRuntime() }`)。
     *
     * 为什么需要:后台冷启动(开机 / keepalive alarm / job / 网络变化)没有 Activity 进前台,
     * ProcessLifecycleOwner 的 ON_START 不会派发 ⇒ 只靠"Service ON_START 初始化"会让检查器**永不就绪**,
     * 违反 spec §3.4⑤(任一入口进入都要按 DB 重算并重排)。
     */
    @Volatile
    var provider: (() -> ReminderChecker)? = null

    @Volatile
    var checker: ReminderChecker? = null

    /** 取(必要时构造)检查器与其 scope;任缺则 null。 */
    fun resolve(): Pair<ReminderChecker, CoroutineScope>? {
        val c = checker ?: provider?.invoke() ?: return null
        val s = scope ?: return null
        return c to s
    }

    @Volatile
    var scope: CoroutineScope? = null
}