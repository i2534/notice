package com.notice.android.ui.markdown

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import com.notice.android.util.NoticeLog
import io.noties.markwon.LinkResolver

/**
 * 交系统打开;Markwon core 默认的 LinkResolverDef 只 Log.w,这里补日志与 Toast。
 * 用 applicationContext 构造(见 Markdown 单例),故 Intent 必须带 FLAG_ACTIVITY_NEW_TASK。
 */
class MessageLinkResolver(private val ctx: Context) : LinkResolver {
    // brief 写的是 TextView,但 Markwon 4.6.2 的 LinkResolver.resolve 形参是 View(实测 javap)。
    override fun resolve(view: View, link: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(link))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            // NoticeLog.w 只收 (tag, msg):把异常类型拼进消息,保留可诊断性。
            NoticeLog.w("Markdown", "无法打开链接: " + link + " (" + e.javaClass.simpleName + ")")
            android.widget.Toast.makeText(ctx, "没有可打开该链接的应用", android.widget.Toast.LENGTH_SHORT).show()
        }
    }
}
