package com.notice.android.ui.markdown

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.notice.android.data.NoticeConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [ResourceUrlResolver] 的 URL 补全契约(spec §6.2 / §4.3):
 * 相对路径用配置的 http(s) base;绝对 https 原样;配置为 https 且 host:port 一致时绝对 http 升级为 https;
 * 配置只读一次;配置缺失降级为原样。
 *
 * 这三条断言原先由 CacheKeyTest / MarkdownWiringTest 看守,抽出 [ResourceUrlResolver] 后迁到这里
 * (缓存键语义仍由 CacheKeyTest 看守,不在本文件)。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ResourceUrlResolverTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val idA = "9kQm2XvT4pR7sLbN3wYd6A"
    private val path = "/api/res/$idA/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg"

    private fun install(brokerUrl: String, httpUrl: String) {
        NoticeConfigAccess.installForTest {
            NoticeConfig(brokerUrl, httpUrl, "t", "notice/#")
        }
    }

    @After
    fun tearDown() {
        NoticeConfigAccess.installForTest(null)
    }

    /**
     * 相对资源路径用配置的 **https base**(spec §4.3):base = `scheme://host:port`,无尾斜杠。
     * 新模型下只有一个 httpUrl,"httpPort vs MQTT port" 的旧二分已无意义。
     */
    @Test
    fun httpsBaseIsUsedForRelativePaths() {
        install("wss://9e6.myds.me:7777", "https://9e6.myds.me:7777")
        val url = ResourceUrlResolver(ctx).absolute(path)
        assertEquals("https://9e6.myds.me:7777$path", url)
    }

    /** 已是绝对 https 的地址原样使用,不再拼接(签名 URL 场景)。 */
    @Test
    fun absoluteHttpsUrlIsLeftUntouched() {
        install("wss://9e6.myds.me:7777", "https://9e6.myds.me:7777")
        val resolver = ResourceUrlResolver(ctx)
        val https = "https://cdn.example.com/api/res/$idA/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg"
        assertEquals(https, resolver.absolute(https))
        // scheme 大小写不敏感(spec §6.2 的"绝对"判定)
        val upper = "HTTPS://cdn.example.com/x.png"
        assertEquals(upper, resolver.absolute(upper))
    }

    /** 配置为明文 http 时,绝对 http 原样返回(不做任何升级)。 */
    @Test
    fun absoluteUrlIsLeftUntouched() {
        install("tcp://192.0.2.7:9091", "http://192.0.2.7:9090")
        val resolver = ResourceUrlResolver(ctx)
        val https = "https://cdn.example.com/api/res/$idA/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.jpg"
        assertEquals(https, resolver.absolute(https))
        // scheme 大小写不敏感(spec §6.2 的"绝对"判定)
        val upper = "HTTP://cdn.example.com/x.png"
        assertEquals(upper, resolver.absolute(upper))
    }

    /** 配置为 https 且 host:port 一致 ⇒ 绝对 http 仅把 scheme 升级为 https(路径/查询原样)。 */
    @Test
    fun absoluteHttpUpgradedWhenHttpsAndSameHost() {
        install("wss://9e6.myds.me:7777", "https://9e6.myds.me:7777")
        val resolver = ResourceUrlResolver(ctx)
        val abs = "http://9e6.myds.me:7777/api/res/$idA/Bq8fR2/x.jpg?sig=abc"
        assertEquals("https://9e6.myds.me:7777/api/res/$idA/Bq8fR2/x.jpg?sig=abc", resolver.absolute(abs))
    }

    /** 配置为 https 但绝对 http 的 host 不同 ⇒ 原样返回(别把别人的资源改指到本机)。 */
    @Test
    fun absoluteHttpKeptWhenHostDiffers() {
        install("wss://9e6.myds.me:7777", "https://9e6.myds.me:7777")
        val resolver = ResourceUrlResolver(ctx)
        val abs = "http://other.example.com:7777/x.jpg"
        assertEquals(abs, resolver.absolute(abs))
    }

    /** 配置为 https 且 host 相同但 port 不同 ⇒ 原样返回(spec §4.3:必须 host:port 归一后一致)。 */
    @Test
    fun absoluteHttpKeptWhenPortDiffers() {
        install("wss://9e6.myds.me:7777", "https://9e6.myds.me:7777")
        val resolver = ResourceUrlResolver(ctx)
        val abs = "http://9e6.myds.me:8888/x.jpg"
        assertEquals(abs, resolver.absolute(abs))
    }

    /** host 比较忽略大小写(spec §4.3「host:port 归一后一致」;URI 不保证 host 归一为小写)。 */
    @Test
    fun absoluteHttpUpgradedWhenHostCaseDiffers() {
        install("wss://9e6.myds.me:7777", "https://9e6.myds.me:7777")
        val resolver = ResourceUrlResolver(ctx)
        val abs = "http://9E6.MyDS.ME:7777/x.jpg"
        assertEquals("https://9E6.MyDS.ME:7777/x.jpg", resolver.absolute(abs))
    }

    /** scheme 大小写混写(Http://)也要升级,不能只做 replacePrefix 精确匹配。 */
    @Test
    fun mixedCaseSchemeIsUpgraded() {
        install("wss://9e6.myds.me:7777", "https://9e6.myds.me:7777")
        val resolver = ResourceUrlResolver(ctx)
        val abs = "Http://9e6.myds.me:7777/x.jpg"
        assertEquals("https://9e6.myds.me:7777/x.jpg", resolver.absolute(abs))
    }

    /** draw 路径不得每张图都进 AndroidKeyStore:同一实例多次补全只能读一次配置。 */
    @Test
    fun readsConfigOncePerInstance() {
        var calls = 0
        NoticeConfigAccess.installForTest { _ ->
            calls++
            NoticeConfig("tcp://192.0.2.7:9091", "http://192.0.2.7:9090", "t", "notice/#")
        }
        val resolver = ResourceUrlResolver(ctx)
        // 只钉"配置只读一次";具体补全结果由 httpsBaseIsUsedForRelativePaths 单独看守,避免耦合。
        val results = List(3) { resolver.absolute(path) }
        assertEquals("同一实例只应读一次配置(否则每张图都进 Keystore)", 1, calls)
        assertTrue(results.all { it.endsWith(path) })
        assertEquals(results[0], results[1])
        assertEquals(results[1], results[2])
    }

    /** 配置读不到(null)⇒ 原样返回并降级,绝不抛异常;且失败不缓存(下次调用会重试)。 */
    @Test
    fun missingConfigReturnsDestinationAsIs() {
        var calls = 0
        NoticeConfigAccess.installForTest { _ ->
            calls++
            null
        }
        val resolver = ResourceUrlResolver(ctx)
        assertEquals(path, resolver.absolute(path))
        // 读失败不缓存 ⇒ 每次都重试(与"成功只读一次"互为对照)
        assertEquals(path, resolver.absolute(path))
        assertEquals(2, calls)
    }
}
