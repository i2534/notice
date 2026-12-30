package com.notice.android.service

import com.notice.android.ffi.ConnectionState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * KeepAliveScheduler 纯逻辑 JVM 单测(普通 JUnit,不依赖 Android 运行时/内核)。
 *
 * 覆盖保活检查决策 [KeepAliveScheduler.shouldForce]:
 * - CONNECTED → !alive(僵尸连接:状态连着但探活失败 → 强制重连);
 * - DISCONNECTED → true(断开直接重建);
 * - CONNECTING → false(正在过渡,不强断);
 * - RECONNECTING → 仅在超过 [KeepAliveScheduler.RECONNECTING_FORCE_MS] 后强制(R12 F7:
 *   否则连接卡在"重连中"会永远不自愈)。
 *
 * 其余触发源(NetworkCallback/Alarm/Doze/10s 心跳/12h 风控)依赖 Android 运行时,走真机验证。
 */
class KeepAliveSchedulerTest {

    @Test
    fun connectedAliveFalseShouldForce() {
        assertTrue(KeepAliveScheduler.shouldForce(ConnectionState.CONNECTED, alive = false, reconnectingMs = 0))
    }

    @Test
    fun connectedAliveTrueShouldNotForce() {
        assertFalse(KeepAliveScheduler.shouldForce(ConnectionState.CONNECTED, alive = true, reconnectingMs = 0))
    }

    @Test
    fun disconnectedShouldForce() {
        assertTrue(KeepAliveScheduler.shouldForce(ConnectionState.DISCONNECTED, alive = false, reconnectingMs = 0))
        // 断开即重建,与探活结果无关
        assertTrue(KeepAliveScheduler.shouldForce(ConnectionState.DISCONNECTED, alive = true, reconnectingMs = 0))
    }

    @Test
    fun connectingShouldNotForce() {
        assertFalse(KeepAliveScheduler.shouldForce(ConnectionState.CONNECTING, alive = false, reconnectingMs = 0))
        assertFalse(KeepAliveScheduler.shouldForce(ConnectionState.CONNECTING, alive = true, reconnectingMs = 0))
    }

    @Test
    fun reconnectingForcesOnlyAfterThreshold() {
        assertFalse(
            "阈值前不介入",
            KeepAliveScheduler.shouldForce(ConnectionState.RECONNECTING, alive = false, reconnectingMs = 0),
        )
        assertFalse(
            KeepAliveScheduler.shouldForce(
                ConnectionState.RECONNECTING, alive = false,
                reconnectingMs = KeepAliveScheduler.RECONNECTING_FORCE_MS - 1,
            ),
        )
        assertTrue(
            "卡在重连中超过阈值必须强断重连(R12 F7)",
            KeepAliveScheduler.shouldForce(
                ConnectionState.RECONNECTING, alive = false,
                reconnectingMs = KeepAliveScheduler.RECONNECTING_FORCE_MS,
            ),
        )
    }

    @Test
    fun canScheduleExactShortCircuitsBelowS() {
        // API29 上 must not 调用 canScheduleExactAlarms()(API31+ 才有,直接调会 NoSuchMethodError)
        assertTrue(KeepAliveScheduler.canScheduleExact(29) { error("API29 不得调用 canScheduleExactAlarms()") })
        assertTrue(KeepAliveScheduler.canScheduleExact(31) { true })
        assertFalse("API31+ 未授权即降级", KeepAliveScheduler.canScheduleExact(33) { false })
    }
}
