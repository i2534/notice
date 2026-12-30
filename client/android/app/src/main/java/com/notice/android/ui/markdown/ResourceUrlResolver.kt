package com.notice.android.ui.markdown

import android.content.Context
import com.notice.android.data.HttpEndpoint

/**
 * 相对资源 URL 的补全器(spec §6.2 / §4.3)。
 *
 * 规则:
 * - destination 以 `https://` 开头(忽略大小写)⇒ **原样返回**
 *   (签名 URL 的路径原样保留,任何改写都会破坏签名)。
 * - destination 以 `http://` 开头(忽略大小写):
 *   - 配置为 https 且 host:port 与解析产物一致 ⇒ **仅把 scheme 改写为 https**
 *     (反代场景:配置升级为 https 后,消息里残留的绝对 http 资源应改走 TLS);
 *   - 否则(配置非 https,或 host/port 不同)⇒ 原样返回。
 * - 相对路径 ⇒ 取配置解析产物 [HttpEndpoint] 的 `baseUrl()`(`scheme://host:port`,无尾斜杠)后拼接。
 * - 配置读不到(null,例如 Keystore 不可用或地址非法降级为空串)⇒ 原样返回 destination,绝不抛异常。
 *
 * 缓存:base 与解析产物一起在本实例内解析一次并缓存(spec §4.3「解析产物随配置缓存」)。
 * resolveUrl 位于绘制/取图路径,每张图都会调用,而 [NoticeConfigAccess.load] 会构造
 * NoticeConfigStore 并做一次 AndroidKeyStore AES-GCM 解密;不缓存就等于每张图都进一次 Keystore。
 * 读配置失败(null)**不缓存**,保留后续调用重试的机会。
 *
 * **前提(实例级缓存永不失效)**:在设置页改 broker/http URL 后,已构造的 [ResourceUrlResolver]
 * 实例仍用首次成功解析的 base —— 必须**重建视图**(重新构造 resolver / 重新 bind)新 base 才生效;
 * 同一实例内的后续调用不会重新读配置。这正是"per-instance 而非进程级"的一部分,不是 bug。
 *
 * 之所以是 class 而不是 object:进程级静态缓存会让测试注入的新配置在同一 JVM 内不生效
 * (用例间串味),也会让"同一实例只读一次"的断言在缓存已热时假红。
 */
class ResourceUrlResolver(private val ctx: Context) {

    /** 每实例一份的 HTTP 解析产物缓存,供补全与绝对 URL scheme 改写判定(base 由它现算)。 */
    @Volatile
    private var cachedHttp: HttpEndpoint? = null

    /** 每实例只解析一次:base 与解析产物一起缓存(spec §4.3)。 */
    private fun http(): HttpEndpoint? = cachedHttp ?: synchronized(this) {
        cachedHttp ?: NoticeConfigAccess.load(ctx)
            ?.let { HttpEndpoint.parse(it.httpUrl) }
            ?.also { cachedHttp = it }
    }

    /**
     * 把相对资源路径补成绝对 URL。
     * 已是绝对 http(s) 时原样返回,唯一例外:配置为 https 且 host:port 一致时把绝对 http 改写为 https。
     */
    fun absolute(destination: String): String {
        val cfg = http() ?: return destination
        val lower = destination.lowercase()
        if (lower.startsWith("https://")) return destination
        if (lower.startsWith("http://")) {
            // 仅在"配置为 https 且 host:port 一致"时改写;host/port 不同或配置非 https 一律原样。
            if (cfg.scheme != "https") return destination
            val target = HttpEndpoint.parse(destination) ?: return destination
            // host 比较忽略大小写(spec §4.3「host:port 归一后一致」;URI 不保证把 host 归一为小写)。
            return if (target.host.equals(cfg.host, ignoreCase = true) && target.port == cfg.port) {
                destination.replaceFirst(HTTP_PREFIX, "https://")
            } else {
                destination
            }
        }
        return cfg.baseUrl() + destination
    }

    private companion object {
        /** 预编译:absolute() 位于每张图的绘制/取图路径,不能每次调用都构造 Regex。 */
        val HTTP_PREFIX = Regex("^http://", RegexOption.IGNORE_CASE)
    }
}
