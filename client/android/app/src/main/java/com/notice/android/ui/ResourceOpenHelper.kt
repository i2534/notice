package com.notice.android.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.notice.android.ui.markdown.MessageSegment
import com.notice.android.ui.markdown.ResourceUrlResolver

/**
 * 音频/文件段点击反馈(Wave 2 Batch 3):不再只写日志 —— 优先用 `ACTION_VIEW`
 * 打开对应 URL(相对路径经 [ResourceUrlResolver] 补全为绝对 URL),无可用应用时弹明确 Toast。
 *
 * 三处调用点统一走这里:[MessageDetailView]、[ConversationAdapter]、[list.MessageItemView]。
 */
object ResourceOpenHelper {

    enum class OpenDecision { OPEN, NO_HANDLER }

    /** 纯决策:有可处理 ACTION_VIEW 的应用才打开,否则提示。 */
    fun decision(hasHandler: Boolean): OpenDecision =
        if (hasHandler) OpenDecision.OPEN else OpenDecision.NO_HANDLER

    fun open(context: Context, notice: MessageSegment.Notice) {
        val url = ResourceUrlResolver(context).absolute(notice.url)
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val canOpen = intent.resolveActivity(context.packageManager) != null
        if (decision(canOpen) == OpenDecision.NO_HANDLER) {
            Toast.makeText(context, "无法打开该文件:没有可用的应用", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching { context.startActivity(intent) }
            .onFailure {
                Toast.makeText(context, "打开失败,请重试", Toast.LENGTH_SHORT).show()
            }
    }
}
