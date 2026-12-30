package com.notice.android.ui

/**
 * 会话头像 emoji(纯 UI 函数, deterministic):按 topic 路径的**最后一段/关键词段**映射主题 emoji,
 * 对齐 design mockup `.conv .av`(security🔐/ops🛠/docs📚/events🎉)。
 *
 * 匹配策略:
 * 1. 把 topic 按 `/` 切段,从**最后一段往前**找(越靠后的段越接近具体主题);
 * 2. 段小写后精确命中 [TOPIC_EMOJI] → 返回对应 emoji;
 * 3. 全部未命中 → 回退通用 📢(保持"有图标"观感统一, 非首字符)。
 *
 * 无需后端/协议改动; SessionListAdapter 用它替换原「topic 首字符」。
 */
private val TOPIC_EMOJI: Map<String, String> = mapOf(
    "security" to "🔐",
    "ops" to "🛠",
    "docs" to "📚",
    "events" to "🎉",
    "alert" to "⚠️",
    "alarm" to "🚨",
    "error" to "🚨",
    "bug" to "🐞",
    "deploy" to "🚀",
    "release" to "🚀",
    "build" to "📦",
    "reply" to "💬",
    "message" to "💬",
    "notice" to "📢",
    "system" to "⚙️",
    "news" to "📰",
    "monitor" to "📊",
    "metric" to "📈",
    "test" to "🧪",
)

fun topicEmoji(topic: String): String {
    val segs = topic.split('/').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
    for (seg in segs.asReversed()) {
        TOPIC_EMOJI[seg]?.let { return it }
    }
    return "📢"
}
