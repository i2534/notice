package com.notice.android.ui.markdown

import java.util.regex.Matcher
import java.util.regex.Pattern

/** 一条资源引用。`path` 不含 scheme/host,`raw` 是命中原文(可能带 scheme+host)。 */
data class ResourceRef(
    val id: String,
    val exp: String,
    val sig: String,
    val ext: String,
    val path: String,
    val raw: String,
) {
    val kind: ResourceKind get() = ResourceKind.of(ext)
}

enum class ResourceKind {
    IMAGE, AUDIO, OTHER;

    companion object {
        // 对齐服务端 config.go:127-131 defaultResourceKinds()
        private val IMAGE_EXT = setOf(".jpg", ".jpeg", ".png", ".gif", ".webp")
        private val AUDIO_EXT = setOf(".m4a", ".mp3", ".webm", ".ogg", ".wav")

        /**
         * 归一化:带点(".jpg")与不带点("jpg")两种写法都接受。
         * 服务端白名单是带点形态,而 ResourceRef.ext 取自 path.substring(dot + 1) 是无点形态,
         * 两者必须命中同一批扩展名,否则 ResourceRef.kind 恒为 OTHER。
         */
        fun of(ext: String): ResourceKind {
            val raw = ext.lowercase()
            val e = if (raw.startsWith(".")) raw else "." + raw
            return when {
                e in IMAGE_EXT -> IMAGE
                e in AUDIO_EXT -> AUDIO
                else -> OTHER
            }
        }
    }
}

/**
 * 资源 URL 识别。正则**逐字**取自服务端 server/resource/parse.go:10,
 * 由 ResourceUrlTest#regexIsByteIdenticalToServerSource 看守(字符级漂移会变红)。
 */
object ResourceUrl {
    const val PATTERN: String = """(?i)(https?://[^\s"'<>)\]]*)?(/api/res/([A-Za-z0-9_-]{22})/([A-Za-z0-9_-]{6})/([A-Za-z0-9_-]{22})\.[A-Za-z0-9]{1,5})"""

    private val RE: Pattern = Pattern.compile(PATTERN)

    /**
     * 零拷贝游标(2026-10-17,修「消息内容过长时点开卡死」)。
     *
     * 为什么要它:资源管线原来在每个字符位置都做 `text.substring(i)` + 对这份拷贝跑一遍全尾正则
     * (见 [com.notice.android.ui.markdown.BareUrlLinker.link] 与
     * [com.notice.android.ui.markdown.MessageSegmenter.bareResourceAt]),合起来 **O(n²)** ——
     * 实测:真实 JUnit 守卫(含资源 URL 的 60 KB 正文、生产同形三步) **24.3 s**;Node 同形复刻的 100 KB
     * 单次 link ≈ 7.2 s(累计拷贝 4.7 GB 字符);而"**不含**资源 URL 的长正文"更差(评审独立实测 60 KB ≈ 38.8 s)。
     *
     * `Matcher.region(from, length)` + `lookingAt()` 直接在**原串**上就地匹配:零拷贝、零分配,
     * 且语义与旧的「`findAll(tail).first()` 且起于 i」逐字等价(`lookingAt` 即"必须从 region 起点开始")。
     */
    class Cursor internal constructor(private val text: String, private val m: Matcher) {

        /** [from] 处**恰好**开始的资源命中;不命中返回 null(负索引/越界一律 null,**不抛** —— 评审 F7)。 */
        fun matchAt(from: Int): ResourceRef? {
            if (from < 0 || from >= text.length) return null
            m.region(from, text.length)
            return if (m.lookingAt()) ref(m) else null
        }
    }

    /** 一次 matcher、就地逐位置复用(热循环用)。 */
    fun cursor(text: String): Cursor = Cursor(text, RE.matcher(text))

    fun findAll(text: String): List<ResourceRef> {
        val m = RE.matcher(text)
        val out = mutableListOf<ResourceRef>()
        while (m.find()) out += ref(m)
        return out
    }

    fun replaceAll(text: String, transform: (ResourceRef) -> String): String {
        val m = RE.matcher(text)
        val sb = StringBuilder(text.length)
        var last = 0
        while (m.find()) {
            sb.append(text, last, m.start()).append(transform(ref(m)))
            last = m.end()
        }
        sb.append(text, last, text.length)
        return sb.toString()
    }

    /** 由当前命中构造 [ResourceRef](findAll / replaceAll / Cursor 共用同一处派生逻辑)。 */
    private fun ref(m: Matcher): ResourceRef {
        val path = m.group(2)!!
        val dot = path.lastIndexOf('.')
        return ResourceRef(
            id = m.group(3)!!,
            exp = m.group(4)!!,
            sig = m.group(5)!!,
            ext = path.substring(dot + 1),
            path = path,
            raw = m.group(0)!!,
        )
    }
}
