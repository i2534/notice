package com.notice.android.ui.markdown

/**
 * 正文的一段(A2-1 分段模型)。
 *
 * 归一化后的正文由 [MessageSegmenter] 切成若干段;A2-2 的容器按段类型分别用 Markwon TextView
 * (Text)与真 View(Image / Notice)承载,块级间距完全由布局参数决定。
 */
sealed interface MessageSegment {

    /** 一段 Markdown 文本(已归一化:HTML 已转、裸 URL 已包 `<url>`)。 */
    data class Text(val markdown: String) : MessageSegment

    /**
     * 一张资源图片。
     *
     * [ref] 为 null 只表达"类型上 `![](url)` 里的 url 可能不是本服务资源"这一可能口子;
     * **当前切分器不会产出 ref == null 的 Image 段** —— 非资源图片(规则 7)一律留在 [Text] 段里
     * 原样保留(不做设计稿未定义的外联抓图);非资源 URL 也不构成 Image。保留可空是为将来留口。
     *
     * [url] 是命中的资源 URL 原文(相对形式即 `/api/res/...`,绝对形式含 scheme+host)。
     */
    data class Image(val url: String, val ref: ResourceRef?) : MessageSegment

    /**
     * 音频/文件占位行(kind 为 AUDIO 或 OTHER)。
     *
     * [ref] 与 [Image.ref] 同口径:当前恒非 null。真正的占位样式/点击行为由 A2-2 的容器决定。
     */
    data class Notice(val kind: ResourceKind, val url: String, val ref: ResourceRef?) : MessageSegment
}
