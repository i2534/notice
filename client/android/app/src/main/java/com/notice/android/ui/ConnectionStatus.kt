package com.notice.android.ui

import androidx.annotation.StringRes
import com.notice.android.R
import com.notice.android.ffi.ConnectionState

/**
 * 连接状态的**文案/取色单一来源**(纯函数,无 Android 依赖,可直接 JVM 单测)。
 *
 * 背景:主界面顶栏连接徽标与会话详情返回条此前各写一份 —— 会话详情那份把「已连接」写死,
 * 断连时仍显示已连接(K90 真机实测)。抽到此对象后两处共用,新增状态只改一处。
 *
 * 文案走 @string 资源(UI 文案不进 Kotlin 字面量),调用方用 getString(labelRes(state)) 取。
 */
object ConnectionStatus {

    /** 连接状态文案的字符串资源(已连接 / 连接中 / 未连接 / 重连中)。 */
    @StringRes
    fun labelRes(state: ConnectionState): Int = when (state) {
        ConnectionState.CONNECTED -> R.string.conn_state_connected
        ConnectionState.CONNECTING -> R.string.conn_state_connecting
        ConnectionState.DISCONNECTED -> R.string.conn_state_disconnected
        ConnectionState.RECONNECTING -> R.string.conn_state_reconnecting
    }

    /** 连接状态的取色:已连接 = colorGreen,其余(textSecondary)= 中性次要色。 */
    fun colorRes(state: ConnectionState): Int =
        if (state == ConnectionState.CONNECTED) R.color.colorGreen else R.color.textSecondary
}