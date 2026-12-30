package com.notice.android.service

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FgsStartGuardTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @After
    fun restore() {
        FgsStartGuard.starter = FgsStartGuard.defaultStarter
        FgsStartGuard.foregroundStarter = FgsStartGuard.defaultForegroundStarter
    }

    @Test
    fun forSdkUsesRemoteMessagingOnlyFrom34() {
        assertEquals("API29 不得传平台不认识的类型位", 0, FgsTypes.forSdk(29))
        assertEquals(0, FgsTypes.forSdk(33))
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING,
            FgsTypes.forSdk(34),
        )
        assertEquals(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING,
            FgsTypes.forSdk(36),
        )
    }

    @Test
    fun startReturnsFalseWhenSystemRejectsInsteadOfThrowing() {
        FgsStartGuard.starter = { _, _ -> throw IllegalStateException("ForegroundServiceStartNotAllowedException") }
        assertFalse(FgsStartGuard.start(ctx, NoticeService::class.java))
    }

    @Test
    fun startForegroundSafelyReturnsFalseWhenSystemRejectsInsteadOfThrowing() {
        // Service.onBind 是抽象方法,必须实现(否则编译不过)
        val service = object : Service() {
            override fun onBind(intent: Intent): IBinder? = null
        }
        FgsStartGuard.foregroundStarter = { _, _, _, _ -> throw IllegalStateException("did not stop within its timeout") }
        assertFalse(
            FgsStartGuard.startForegroundSafely(
                service, 1, Notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING,
            ),
        )
    }
}
