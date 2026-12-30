package com.notice.android.ui.settings

import androidx.annotation.DrawableRes
import com.notice.android.R

/**
 * 连接分组四个输入项的文案单一来源(U3)。
 *
 * - [desc] 显示在标签行**右侧**的灰字:讲清"这一项是什么",不重复标签,也不增行高;
 * - [hint] 是**示例值**,不是"XX 地址"这类与标签重复的话;Token 的 hint 即其回落值。
 *
 * 文案逐字取自 spec §3 U3 表格(每条都注明了语义来源),改动前请先改 spec。
 */
enum class ConnectionField(
    @DrawableRes val icon: Int,
    val label: String,
    val desc: String,
    val hint: String,
) {
    BROKER(R.drawable.ic_ms_dns, "Broker", "MQTT 接入地址,支持 tcp / tls / ws / wss", "tcp://10.0.0.1:1883"),
    HTTP(R.drawable.ic_ms_public, "HTTP", "历史补洞与消息内图片的 HTTP 基址", "http://10.0.0.1:9090"),
    TOKEN(R.drawable.ic_ms_key, "Token", "broker 与 HTTP 接口共用的鉴权 token;留空回落 notice123", "notice123"),
    TOPIC(R.drawable.ic_ms_podcasts, "订阅主题", "支持 #、+ 通配符", "notice/#"),
}
