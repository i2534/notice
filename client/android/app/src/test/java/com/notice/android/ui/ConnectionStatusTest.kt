package com.notice.android.ui

import com.notice.android.R
import com.notice.android.ffi.ConnectionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 连接状态文案/取色的**单一来源**(主界面与会话详情共用)。
 *
 * K90 真机实测:会话详情返回条此前把「已连接」写死,断连时仍显示已连接 —— 比样式不一致更严重。
 * 抽成纯函数 [ConnectionStatus] 后两处共用同一份 when,由本测试覆盖 4 个状态。
 *
 * 文案走 @string(调用方 getString(labelRes(...)))⇒ 纯 JVM 测试断言**资源 id 映射**,
 * 并读 strings.xml 断言文案没漂移(测试工作目录是模块目录 client/android/app)。
 */
class ConnectionStatusTest {

    @Test
    fun labelResCoversAllFourStates() {
        assertEquals(R.string.conn_state_connected, ConnectionStatus.labelRes(ConnectionState.CONNECTED))
        assertEquals(R.string.conn_state_connecting, ConnectionStatus.labelRes(ConnectionState.CONNECTING))
        assertEquals(R.string.conn_state_disconnected, ConnectionStatus.labelRes(ConnectionState.DISCONNECTED))
        assertEquals(R.string.conn_state_reconnecting, ConnectionStatus.labelRes(ConnectionState.RECONNECTING))
    }

    @Test
    fun labelTextsLiveInStringsXml() {
        val strings = locate("src/main/res/values/strings.xml").readText()
        listOf(
            "conn_state_connected" to "已连接",
            "conn_state_connecting" to "连接中",
            "conn_state_disconnected" to "未连接",
            "conn_state_reconnecting" to "重连中",
        ).forEach { (name, text) ->
            assertTrue(
                "strings.xml 缺 $name = $text",
                strings.contains("<string name=\"$name\">$text</string>"),
            )
        }
    }

    @Test
    fun onlyConnectedUsesGreenOthersSecondary() {
        assertEquals(R.color.colorGreen, ConnectionStatus.colorRes(ConnectionState.CONNECTED))
        listOf(
            ConnectionState.CONNECTING,
            ConnectionState.DISCONNECTED,
            ConnectionState.RECONNECTING,
        ).forEach { state ->
            assertEquals(
                "仅 CONNECTED 用 colorGreen,其余 textSecondary:$state",
                R.color.textSecondary,
                ConnectionStatus.colorRes(state),
            )
        }
    }

    /** 单测 JVM 工作目录是模块目录(client/android/app);向上找以便 IDE 里也能跑。 */
    private fun locate(rel: String): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            val f = File(dir, rel)
            if (f.exists()) return f
            dir = dir.parentFile
        }
        throw AssertionError("找不到 $rel")
    }
}