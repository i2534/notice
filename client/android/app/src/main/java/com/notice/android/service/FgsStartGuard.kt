package com.notice.android.service

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.annotation.VisibleForTesting
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.notice.android.util.NoticeLog

/**
 * 前台服务类型选择(R12 F3/F4):REMOTE_MESSAGING 类型与 FOREGROUND_SERVICE_REMOTE_MESSAGING 权限
 * 都是 **API 34** 才引入,而本 App minSdk=29 ⇒ 34 以下一律传 0(不传平台不认识的类型位)。
 */
object FgsTypes {
    fun forSdk(sdkInt: Int): Int =
        if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
        } else {
            0
        }
}

/**
 * 前台服务启动兜底(R12 F3/F4):任何"系统不允许启动 FGS"的情况都不得让 App 崩溃 ——
 * 覆盖 Android 12+ 后台启动限制、Android 15+ dataSync 预算耗尽、BOOT_COMPLETED 限制。
 * 全部 FGS 启动点必须经此入口(NoticeService/MainActivity/BootReceiver/KeepAliveScheduler.onAlarm)。
 *
 * 诚实边界:本入口只能吞掉 `startForegroundService` / `startForeground` 的**同步抛出**。
 * 系统对"发了启动请求却迟迟没 `startForeground`"的处理是**异步**的
 * (`RemoteServiceException$ForegroundServiceDidNotStartInTimeException`) —— 那类异常不经过这里的
 * catch,只能靠 [NoticeService] 尽早 `startForeground`(onCreate 第一件事)与 `onTimeout` 里
 * `stopSelf()` 兜底。别把结论写成"catch 住了就不会崩"。
 */
object FgsStartGuard {

    private const val TAG = "FGS"

    /** 默认启动动作(生产);测试可替换成抛异常的实现来覆盖"被拒"路径。 */
    internal val defaultStarter: (Context, Class<*>) -> Unit = { c, k ->
        ContextCompat.startForegroundService(c, Intent(c, k))
    }
    internal val defaultForegroundStarter: (Service, Int, Notification, Int) -> Unit = { s, id, n, t ->
        ServiceCompat.startForeground(s, id, n, t)
    }

    @VisibleForTesting internal var starter: (Context, Class<*>) -> Unit = defaultStarter
    @VisibleForTesting internal var foregroundStarter: (Service, Int, Notification, Int) -> Unit = defaultForegroundStarter

    /** 发出启动请求;返回是否发出(不代表服务已起来)。被拒时记日志并返回 false。 */
    fun start(context: Context, serviceClass: Class<*>): Boolean = try {
        starter(context, serviceClass)
        NoticeLog.i(TAG, "startForegroundService ok: " + serviceClass.simpleName)
        true
    } catch (e: RuntimeException) {
        NoticeLog.w(TAG, "startForegroundService 被拒: " + e.javaClass.simpleName + ": " + e.message)
        false
    }

    /** 安全 startForeground;被拒时返回 false(调用方须降级,不得继续假装自己是前台服务)。 */
    fun startForegroundSafely(service: Service, id: Int, notification: Notification, type: Int): Boolean = try {
        foregroundStarter(service, id, notification, type)
        NoticeLog.i(TAG, "startForeground ok type=" + type)
        true
    } catch (e: RuntimeException) {
        NoticeLog.w(TAG, "startForeground 被拒: " + e.javaClass.simpleName + ": " + e.message)
        false
    }
}
