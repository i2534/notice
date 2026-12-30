package com.notice.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context

/**
 * 详情页「复制」的两个口径(2026-10-19,bounded)——**唯一定义点**,别在别处再拼一套:
 *
 * - [LABEL_PLAIN]「复制纯文本」= 正文**渲染后**的可见文本(Markdown 标记已被消费);
 * - [LABEL_SOURCE]「复制原文」= 存储的 `content`(Markdown 源文,标记**保留**)。
 *
 * 长按选择走系统行为(选中的也是渲染后的字符),与「复制纯文本」同源;两者都不等于原文。
 */
internal object DetailCopy {
    const val LABEL_PLAIN = "复制纯文本"
    const val LABEL_SOURCE = "复制原文"

    /** 纯文本:直接用渲染结果,只裁首尾空白 —— **不二次解析** Markdown,避免出现第二套口径。 */
    fun plainText(rendered: String): String = rendered.trim()

    /** 原文:空/全空白 ⇒ null(界面据此提示「无可复制内容」,不往剪贴板写空串)。 */
    fun sourceText(content: String?): String? = content?.takeIf { it.isNotBlank() }

    /** 写剪贴板(本仓先例:`LogsActivity.kt:116-117`)。 */
    fun writeClipboard(context: Context, text: String, label: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }
}
