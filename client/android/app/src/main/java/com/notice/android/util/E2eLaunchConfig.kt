package com.notice.android.util

import android.content.Intent

/**
 * E2E 专用启动参数(仅 debug 构建消费,见 MainActivity.onCreate 里的 BuildConfig.DEBUG 守卫)。
 *
 * 新 extras(两 URL 模型,Task 14 起):
 *   adb shell am start -n com.notice.android/.MainActivity --ez notice_e2e_enable true
 *       --es notice_e2e_broker 'tcp://127.0.0.1:9091' --es notice_e2e_http 'http://127.0.0.1:9090'
 *       --es notice_e2e_organize flat --es notice_e2e_token notice123 --es notice_e2e_topic 'notice/#'
 *
 * 兼容分支:旧 extras(`notice_e2e_host`/`notice_e2e_port`/`notice_e2e_http_port`)在未给新值时
 * 仍按旧语义拼出 `tcp://host:port`(port 默认 9091)与 `http://host:http_port`(默认 9090);
 * 新 extras 优先于旧值。
 *
 * [caPemBase64] 必须是**单行 base64** —— 多行 PEM 经 adb 传参会被截断;[organize] 只认 `conv|flat`。
 * 只读解析、不落盘;写入仍由 NoticeConfigStore(加密)完成,因此不绕过 Task 3 的安全链路。
 */
data class E2eLaunchConfig(
    val brokerUrl: String,
    val httpUrl: String,
    val token: String,
    val topic: String,
    val caPemBase64: String?,
    val organize: String?,
) {
    companion object {
        const val PREFIX = "notice_e2e_"

        fun from(intent: Intent?): E2eLaunchConfig? {
            val i = intent ?: return null
            if (!i.getBooleanExtra(PREFIX + "enable", false)) return null
            // 旧 extras 兼容分支:host 非空时按旧语义拼两 URL。空串/纯空白按"未提供"处理,
            // 否则会写入空 host,连出 `:9091` 这类无效目标。
            val legacyHost = i.getStringExtra(PREFIX + "host")?.takeIf { it.isNotBlank() }
            val legacyBroker = legacyHost?.let { "tcp://" + it + ":" + i.getIntExtra(PREFIX + "port", 9091) }
            val legacyHttp = legacyHost?.let { "http://" + it + ":" + i.getIntExtra(PREFIX + "http_port", 9090) }
            // 两 URL 都必需(NoticeConfig.save 会各自校验):新 extras 优先,其次旧 host 推导,都没有则视为未配置。
            val brokerUrl = i.getStringExtra(PREFIX + "broker")?.takeIf { it.isNotBlank() } ?: legacyBroker
            val httpUrl = i.getStringExtra(PREFIX + "http")?.takeIf { it.isNotBlank() } ?: legacyHttp
            val token = i.getStringExtra(PREFIX + "token")?.takeIf { it.isNotBlank() }
            // enable=true 却缺必填项 = 注入整块被跳过;必须留痕,否则 E2E 现场只看到"什么都没发生"。
            if (brokerUrl == null || httpUrl == null || token == null) {
                NoticeLog.w("E2E", "extras 不完整,注入跳过")
                return null
            }
            return E2eLaunchConfig(
                brokerUrl = brokerUrl,
                httpUrl = httpUrl,
                token = token,
                topic = i.getStringExtra(PREFIX + "topic")?.takeIf { it.isNotBlank() } ?: "notice/#",
                caPemBase64 = i.getStringExtra(PREFIX + "ca_pem_b64")?.takeIf { it.isNotBlank() },
                // organize 只认 conv|flat(大小写不敏感);其它值按未提供处理,避免把非法偏好落进 prefs。
                organize = i.getStringExtra(PREFIX + "organize")?.trim()?.lowercase()
                    ?.takeIf { it == "conv" || it == "flat" },
            )
        }
    }
}
