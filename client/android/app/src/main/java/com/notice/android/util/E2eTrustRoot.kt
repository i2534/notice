package com.notice.android.util

/**
 * E2E 测试专用 CA 注入点(仅 debug 构建消费,见 MainActivity 的 E2E 注入块与 Task 14)。
 *
 * 生产路径不写不读;内核在非 test-tls-root 构建下也会忽略该 PEM。
 */
object E2eTrustRoot {
    @Volatile
    var pem: String? = null
}
