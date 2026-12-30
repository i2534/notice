package com.notice.android

import android.app.Application
import android.content.pm.ApplicationInfo
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.room.Room
import com.notice.android.data.NoticeConfigStore
import com.notice.android.data.ReminderConfigStore
import com.notice.android.service.reminder.ReminderChecker
import com.notice.android.service.reminder.ReminderNotifier
import com.notice.android.service.reminder.ReminderRuntime
import com.notice.android.service.reminder.ReminderScheduler
import com.notice.android.service.reminder.ReminderWiring
import com.notice.android.data.NoticeDatabase
import com.notice.android.data.NoticeMigrations
import com.notice.android.data.NoticeRepository
import com.notice.android.notify.NotificationHelper
import com.notice.android.service.SuspendWatchdogHook
import com.notice.android.service.NoticeServiceState
import com.notice.android.util.NoticeLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * App 入口:
 * - onCreate 创建通知双 channel;
 * - 持有进程级 [NoticeRepository] 单例(前台服务 NoticeService / UI 共享);
 * - 注意:POST_NOTIFICATIONS 运行时权限不能在 Application 请求,由 MainActivity(首启)触发。
 */
class NoticeApp : Application() {

    /** 进程级协程作用域(repository 内部调度 + Service onDestroy 断开连接等后台任务)。 */
    internal val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /**
     * 进程级唯一 repository(懒加载)。
     * 不在 onCreate 创建:Robolectric 单测(MessageDaoTest)会启动 manifest 声明的 Application,
     * 若此时构造 repository 会实例化 NoticeClient → JNA 加载 native(测试 JVM 为桌面 x86-64,
     * 而 jna 是 @aar 仅含 Android 库)导致测试失败。真机上由 NoticeService 首次访问触发。
     */
    private val lazyRepository: NoticeRepository by lazy {
        NoticeRepository(
            dao = Room.databaseBuilder(this, NoticeDatabase::class.java, "notice.db")
                // 每条迁移都必须注册到生产 builder:漏一条 ⇒ 真机升级直接抛
                // "A migration from 3 to 4 was required but not found",消息库不可用。
                // 整份清单的唯一来源 = NoticeMigrations.ALL(漏注册的守卫见 MigrationRegistryTest)。
                .addMigrations(*NoticeMigrations.ALL)
                .build().dao(),
            cfg = NoticeConfigStore(this),
            scope = appScope,
            context = this,
            // T11:入库/置读/清空后重算排期(检查器负责"响不响",这里只管"alarm 排在哪")。
            onReminderStateChanged = { reminderWiring.recompute() },
        )
    }

    /**
     * 提醒接线(T11):排期重算(入库/置读/清空/设置变更后调用)。
     *
     * 为什么 lazy:构造它会触碰 [lazyRepository](内含 JNA native 加载),而 Robolectric 单测会启动本
     * Application(manifest 声明)⇒ 必须由真正要用它的路径(Service / alarm Receiver)按需触发。
     */
    private val reminderWiring: ReminderWiring by lazy {
        ReminderWiring(
            repoProvider = { repository },
            configStore = ReminderConfigStore(this),
            applySchedule = { next ->
                if (next == null) ReminderScheduler.cancel(this) else ReminderScheduler.ensureScheduled(this, next)
            },
            cancelNotification = { NotificationHelper.cancelReminder(this) },
        )
    }

    /** 进程内**唯一**的提醒检查器(spec §3.4⑧:单飞与限流是实例态,不能各入口各 new)。 */
    private val reminderChecker: ReminderChecker by lazy {
        ReminderChecker(
            repo = repository,
            configStore = ReminderConfigStore(this),
            notifier = object : ReminderNotifier {
                override fun post(count: Int, lines: List<String>, unread: Int, messageId: String?) =
                    // unread 不再传入通知构建:再提醒 number 恒 0(角标口径见 NotificationHelper)。
                    NotificationHelper.postReminder(this@NoticeApp, count, lines, messageId)

                override fun cancel() = NotificationHelper.cancelReminder(this@NoticeApp)
            },
            applySchedule = { next ->
                if (next == null) ReminderScheduler.cancel(this) else ReminderScheduler.ensureScheduled(this, next)
            },
        )
    }

    /**
     * 进程内单例接线(T11):Service ON_START / watchdog tick / alarm Receiver 三个入口都走这里。
     *
     * 幂等:已有实例直接复用(单飞与 60s 限流都挂在实例上,重复构造会让它们失效)。
     */
    fun ensureReminderRuntime(): ReminderChecker = synchronized(this) {
        ReminderRuntime.checker ?: reminderChecker.also {
            ReminderRuntime.checker = it
            ReminderRuntime.scope = appScope
        }
    }

    /**
     * FGS 降级路径的**进程级 ON_START 入口**(Task 7 / G1)。
     *
     * 缺口:[com.notice.android.service.NoticeService.onCreate] 在 startForeground 被系统拒绝时会
     * `stopSelf()` 提前返回,**根本不注册**它自己的 ProcessLifecycleOwner 观察者 ⇒ 那条路径上
     * 整个进程再也没有「回到前台」的唤醒信号。watchdog 必须在 Application 层也接一个。
     *
     * 冷启动/回前台语义:allowReconnect = false(此刻可能尚未 connect / 无用户配置,只补洞不拆建连接)。
     */
    @VisibleForTesting
    internal val processStartObserver = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_START) {
            // Wave 2 Batch 3 去重:服务存活时它的 ON_START 观察者已负责 setForeground +
            // handleKeepAlive(内含 watchdog 派发),本进程级兜底只在服务未接管时(FGS 被拒
            // 而提前退出、未注册自己的观察者)才派发 —— 避免同一 ON_START 双派发 watchdog。
            if (NoticeServiceState.isRunning) return@LifecycleEventObserver
            // 惰性取 repository:lazyRepository 在 JVM 单测(Robolectric,无 jnidispatch native)里
            // 构造会失败;用例可 overrideRepositoryForTest 注入,取不到时静默跳过(生产路径恒成功)。
            val repo = runCatching { repository }.getOrNull()
            if (repo != null) SuspendWatchdogHook.dispatch(this, repo, appScope, allowReconnect = false)
        }
    }

    /** 测试注入的替换实例(非空时优先于 [lazyRepository])。 */
    private var repositoryOverride: NoticeRepository? = null

    /** 进程级唯一 repository。 */
    val repository: NoticeRepository
        get() = repositoryOverride ?: lazyRepository

    /**
     * 测试注入:替换进程级 repository(见 [NoticeRepository.injectIncomingForTest])。
     *
     * 调用时机:应在启动 Activity/Service **之前**——它们的 `repository` 引用是启动期取的;
     * 覆盖值本身始终优先, 因此对之后新建立的订阅同样生效。用完请调 [resetRepositoryForTest]。
     */
    @VisibleForTesting
    fun overrideRepositoryForTest(repo: NoticeRepository) {
        repositoryOverride = repo
    }

    /** 撤销 [overrideRepositoryForTest]。 */
    @VisibleForTesting
    fun resetRepositoryForTest() {
        repositoryOverride = null
    }

    override fun onCreate() {
        super.onCreate()
        // T11/F2:**只安装 lambda,不构造**(构造会碰 lazyRepository ⇒ JNA,Robolectric 会炸)。
        // 这样后台冷启动(开机 / alarm / job / 网络变化)的任一入口都能按需把检查器建起来,
        // 不依赖"有 Activity 进前台"才派发的 ProcessLifecycleOwner.ON_START。
        ReminderRuntime.provider = { ensureReminderRuntime() }
        ReminderRuntime.scope = appScope
        NotificationHelper.ensureChannels(this)
        // Task 2:运行日志统一门面(debug 构建默认 DEBUG 起,release 默认 INFO 起)。
        NoticeLog.init(this, debug = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
        // Task 7:FGS 降级路径的进程级 ON_START 兜底(NoticeService 被拒时不注册自己的观察者)。
        ProcessLifecycleOwner.get().lifecycle.addObserver(processStartObserver)
    }
}
