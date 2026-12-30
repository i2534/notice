package com.notice.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BrokerEndpointTest {
    @Test fun parsesFullUrl() {
        val e = BrokerEndpoint.parse("wss://9e6.myds.me:7777")!!
        assertEquals("wss", e.transport); assertEquals("9e6.myds.me", e.host); assertEquals(7777, e.port)
    }

    @Test fun bareHostPortDefaultsToTcp() {
        val e = BrokerEndpoint.parse("192.0.2.7:9091")!!
        assertEquals("tcp", e.transport); assertEquals("192.0.2.7", e.host); assertEquals(9091, e.port)
    }

    @Test fun schemeDefaultsFollowConvention() {
        assertEquals(443, BrokerEndpoint.parse("wss://example.com")!!.port)
        assertEquals(1883, BrokerEndpoint.parse("tcp://example.com")!!.port)
    }

    @Test fun rejectsGarbageAndForeignSchemes() {
        assertNull(BrokerEndpoint.parse(""))
        assertNull(BrokerEndpoint.parse("mqtt://host:1883"))    // 白名单外 scheme(回归:曾被当裸 host:port)
        assertNull(BrokerEndpoint.parse("https://host:443"))    // http(s) 属于 HttpEndpoint,不属于这里
        assertNull(BrokerEndpoint.parse("tcp://host:not-a-port"))
    }

    @Test fun httpEndpointIsStrictAndNormalizesBase() {
        assertEquals("https://9e6.myds.me:7777", HttpEndpoint.parse("https://9e6.myds.me:7777/")!!.baseUrl())
        assertEquals(443, HttpEndpoint.parse("https://example.com")!!.port)
        assertNull(HttpEndpoint.parse("mqtt://h:1"))
        assertNull(HttpEndpoint.parse("example.com:9090"))      // 裸 host:port 对 HTTP 侧一律拒绝(UI 提示补全)
    }

    // C2 补充:四个白名单 scheme 的默认端口 + 裸 host(无端口)+ http 默认 80 + 大小写/空白容错
    @Test fun coversEverySchemeDefaultAndWhitespace() {
        assertEquals(8883, BrokerEndpoint.parse("tls://example.com")!!.port)
        assertEquals(80, BrokerEndpoint.parse("ws://example.com")!!.port)
        val bare = BrokerEndpoint.parse("example.com")!!
        assertEquals("tcp", bare.transport); assertEquals("example.com", bare.host); assertEquals(1883, bare.port)
        assertEquals("tcp", BrokerEndpoint.parse("  example.com:1883  ")!!.transport)
        assertEquals(80, HttpEndpoint.parse("http://example.com")!!.port)
        assertEquals("http://example.com:80", HttpEndpoint.parse("http://example.com/")!!.baseUrl())
    }
}
