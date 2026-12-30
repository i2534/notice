package com.notice.android.util

import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** E2E 启动参数解析(Robolectric,无副作用)。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class E2eLaunchConfigTest {

    private val ctx get() = ApplicationProvider.getApplicationContext<android.app.Application>()

    /** 新 extras(broker/http/ca_pem_b64/organize)全量解析。 */
    @Test fun parsesAllFields() {
        val i = Intent(ctx, Any::class.java)
            .putExtra("notice_e2e_enable", true)
            .putExtra("notice_e2e_broker", "wss://10.0.2.2:9443")
            .putExtra("notice_e2e_http", "https://10.0.2.2:9444")
            .putExtra("notice_e2e_token", "notice123")
            .putExtra("notice_e2e_topic", "notice/#")
            .putExtra("notice_e2e_ca_pem_b64", "TUlJQ2VUQ0NBV0dnQXdJQkFnSUJBVEFO")
            .putExtra("notice_e2e_organize", "flat")
        assertEquals(
            E2eLaunchConfig(
                "wss://10.0.2.2:9443",
                "https://10.0.2.2:9444",
                "notice123",
                "notice/#",
                "TUlJQ2VUQ0NBV0dnQXdJQkFnSUJBVEFO",
                "flat",
            ),
            E2eLaunchConfig.from(i),
        )
    }

    /** ca_pem_b64/organize 可选:未给 → null,不误填默认值。 */
    @Test fun defaultsTopicAndOptionalFields() {
        val i = Intent(ctx, Any::class.java)
            .putExtra("notice_e2e_enable", true)
            .putExtra("notice_e2e_broker", "tcp://10.0.0.2:9091")
            .putExtra("notice_e2e_http", "http://10.0.0.2:9090")
            .putExtra("notice_e2e_token", "t")
        val c = E2eLaunchConfig.from(i)!!
        assertEquals("tcp://10.0.0.2:9091", c.brokerUrl)
        assertEquals("http://10.0.0.2:9090", c.httpUrl)
        assertEquals("notice/#", c.topic)
        assertNull(c.caPemBase64)
        assertNull(c.organize)
    }

    /** 旧 extras 兼容分支:host/port/http_port → 拼出两 URL(Task 12-13 之前的脚本/手工命令)。 */
    @Test fun legacyHostPortExtrasBecomeTwoUrls() {
        val i = Intent(ctx, Any::class.java)
            .putExtra("notice_e2e_enable", true)
            .putExtra("notice_e2e_host", "127.0.0.1")
            .putExtra("notice_e2e_port", 9091)
            .putExtra("notice_e2e_http_port", 9090)
            .putExtra("notice_e2e_token", "notice123")
            .putExtra("notice_e2e_topic", "notice/#")
        assertEquals(
            E2eLaunchConfig("tcp://127.0.0.1:9091", "http://127.0.0.1:9090", "notice123", "notice/#", null, null),
            E2eLaunchConfig.from(i),
        )
    }

    /** 旧 extras 只给 host 时,port/http_port 取旧默认值 9091/9090。 */
    @Test fun legacyHostOnlyUsesDefaultPorts() {
        val i = Intent(ctx, Any::class.java)
            .putExtra("notice_e2e_enable", true)
            .putExtra("notice_e2e_host", "10.0.0.2")
            .putExtra("notice_e2e_token", "t")
        assertEquals(
            E2eLaunchConfig("tcp://10.0.0.2:9091", "http://10.0.0.2:9090", "t", "notice/#", null, null),
            E2eLaunchConfig.from(i),
        )
    }

    /** 新 extras 优先于旧 extras(broker/http 覆盖 host 推导值)。 */
    @Test fun newExtrasBeatLegacyOnes() {
        val i = Intent(ctx, Any::class.java)
            .putExtra("notice_e2e_enable", true)
            .putExtra("notice_e2e_host", "127.0.0.1")
            .putExtra("notice_e2e_broker", "tls://broker.example:8883")
            .putExtra("notice_e2e_http", "https://api.example:7777")
            .putExtra("notice_e2e_token", "t")
        val c = E2eLaunchConfig.from(i)!!
        assertEquals("tls://broker.example:8883", c.brokerUrl)
        assertEquals("https://api.example:7777", c.httpUrl)
    }

    /** organize 只认 conv|flat;非法值按未提供处理(不会把垃圾偏好落盘)。 */
    @Test fun organizeWhitelistAndLowercase() {
        fun cfg(organize: String?): E2eLaunchConfig? {
            val i = Intent(ctx, Any::class.java)
                .putExtra("notice_e2e_enable", true)
                .putExtra("notice_e2e_broker", "tcp://10.0.0.2:9091")
                .putExtra("notice_e2e_http", "http://10.0.0.2:9090")
                .putExtra("notice_e2e_token", "t")
            if (organize != null) i.putExtra("notice_e2e_organize", organize)
            return E2eLaunchConfig.from(i)
        }
        assertEquals("flat", cfg("FLAT")!!.organize)
        assertEquals("conv", cfg("conv")!!.organize)
        assertNull(cfg("bogus")!!.organize)
        assertNull(cfg(null)!!.organize)
    }

    /** 空 token / 缺 broker / 缺 http 均视为未配置(不能写入非法 NoticeConfig)。 */
    @Test fun returnsNullForBlankOrIncompleteConfig() {
        assertNull(
            "空串 token 应视为缺失",
            E2eLaunchConfig.from(
                Intent(ctx, Any::class.java)
                    .putExtra("notice_e2e_enable", true)
                    .putExtra("notice_e2e_broker", "tcp://10.0.0.2:9091")
                    .putExtra("notice_e2e_http", "http://10.0.0.2:9090")
                    .putExtra("notice_e2e_token", ""),
            ),
        )
        assertNull(
            "空白 host 且无 broker 应视为缺失(否则会连到空主机)",
            E2eLaunchConfig.from(
                Intent(ctx, Any::class.java)
                    .putExtra("notice_e2e_enable", true)
                    .putExtra("notice_e2e_host", "   ")
                    .putExtra("notice_e2e_token", "t"),
            ),
        )
        assertNull(
            "只有 broker 没有 http 应视为缺失",
            E2eLaunchConfig.from(
                Intent(ctx, Any::class.java)
                    .putExtra("notice_e2e_enable", true)
                    .putExtra("notice_e2e_broker", "tcp://10.0.0.2:9091")
                    .putExtra("notice_e2e_token", "t"),
            ),
        )
    }

    @Test fun returnsNullWhenDisabledOrMissing() {
        assertNull(E2eLaunchConfig.from(null))
        assertNull(E2eLaunchConfig.from(Intent(ctx, Any::class.java)))
        assertNull(E2eLaunchConfig.from(Intent(ctx, Any::class.java).putExtra("notice_e2e_enable", true)))
    }
}
