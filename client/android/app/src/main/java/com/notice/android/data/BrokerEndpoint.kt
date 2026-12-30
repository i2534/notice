package com.notice.android.data

import java.net.URI

/** MQTT 端点。契约:命中四个白名单 scheme 才按 URL 解析;含 "://" 但 scheme 不合法 → null;否则按裸 host[:port]。 */
data class BrokerEndpoint(val transport: String, val host: String, val port: Int) {
    companion object {
        private val SCHEMES = mapOf("tcp" to 1883, "tls" to 8883, "ws" to 80, "wss" to 443)

        fun parse(raw: String): BrokerEndpoint? {
            val text = raw.trim()
            if (text.isEmpty()) return null
            val known = SCHEMES.keys.firstOrNull { text.startsWith(it + "://", ignoreCase = true) }
            if (known == null) {
                // 关键:带 "://" 但不是白名单 scheme → 拒绝(别退化成裸 host:port,那会把 mqtt://host 当主机名)
                if (text.contains("://")) return null
                val idx = text.lastIndexOf(':')
                if (idx < 0) return text.takeIf { it.isNotBlank() }?.let { BrokerEndpoint("tcp", it, 1883) }
                val host = text.substring(0, idx)
                val port = text.substring(idx + 1).toIntOrNull() ?: return null
                return host.takeIf { it.isNotBlank() }?.let { BrokerEndpoint("tcp", it, port) }
            }
            return runCatching {
                val uri = URI(text)
                val h = uri.host ?: return null
                BrokerEndpoint(known, h, if (uri.port > 0) uri.port else SCHEMES.getValue(known))
            }.getOrNull()
        }
    }
}

/** HTTP 端点:只接受 http/https,默认 80/443;baseUrl() 无尾斜杠。 */
data class HttpEndpoint(val scheme: String, val host: String, val port: Int) {
    fun baseUrl(): String = "$scheme://$host:$port"

    companion object {
        fun parse(raw: String): HttpEndpoint? {
            val text = raw.trim()
            val scheme = when {
                text.startsWith("https://", ignoreCase = true) -> "https"
                text.startsWith("http://", ignoreCase = true) -> "http"
                else -> return null
            }
            return runCatching {
                val uri = URI(text)
                val h = uri.host ?: return null
                HttpEndpoint(scheme, h, if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80)
            }.getOrNull()
        }
    }
}
