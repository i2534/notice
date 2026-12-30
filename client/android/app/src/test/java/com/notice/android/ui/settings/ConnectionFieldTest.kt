package com.notice.android.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ConnectionFieldTest {

    @Test
    fun descriptionsMatchSpec() {
        assertEquals("MQTT 接入地址,支持 tcp / tls / ws / wss", ConnectionField.BROKER.desc)
        assertEquals("历史补洞与消息内图片的 HTTP 基址", ConnectionField.HTTP.desc)
        assertEquals("broker 与 HTTP 接口共用的鉴权 token;留空回落 notice123", ConnectionField.TOKEN.desc)
        assertEquals("支持 #、+ 通配符", ConnectionField.TOPIC.desc)
    }

    @Test
    fun tokenHintStatesFallbackValue() {
        // U3 硬要求:说明里必须写明"留空回落 notice123"
        assertEquals("notice123", ConnectionField.TOKEN.hint)
        assertEquals(true, ConnectionField.TOKEN.desc.contains("notice123"))
    }

    @Test
    fun hintsAreExampleValues_notRepeatedLabels() {
        assertEquals("tcp://10.0.0.1:1883", ConnectionField.BROKER.hint)
        assertEquals("http://10.0.0.1:9090", ConnectionField.HTTP.hint)
        assertEquals("notice/#", ConnectionField.TOPIC.hint)
        ConnectionField.entries.forEach {
            assertNotEquals("hint 不得与 label 相同(" + it.name + ")", it.label, it.hint)
        }
    }

    @Test
    fun labelsStayShort() {
        assertEquals(listOf("Broker", "HTTP", "Token", "订阅主题"), ConnectionField.entries.map { it.label })
    }
}
