package com.notice.android.ui.markdown

import android.content.Context
import com.notice.android.data.NoticeConfig
import com.notice.android.data.NoticeConfigStore

/**
 * 取图所需的 HTTP 配置(来自 [NoticeConfig.httpUrl],不再有独立的 httpPort)。
 *
 * 为什么要这层间接:NoticeConfigStore 的构造会拉 AndroidKeyStore(Robolectric 下不可用),
 * 而"相对路径必须补成 http(s)://host:port/..."是硬性要求,必须可测。
 * 生产走 [load](默认实现 = NoticeConfigStore,失败一律回落 null 由调用方降级);
 * 测试用 [installForTest] 注入假配置,并在 tearDown 里还原。
 */
internal object NoticeConfigAccess {

    @Volatile
    private var forTest: ((Context) -> NoticeConfig?)? = null

    /** 线上实现;NoticeConfigStore 构造/读取失败(Keystore 异常等)回落 null,绝不抛给调用方。 */
    private val fromStore: (Context) -> NoticeConfig? =
        { ctx -> runCatching { NoticeConfigStore(ctx).load() }.getOrNull() }

    fun load(ctx: Context): NoticeConfig? = (forTest ?: fromStore)(ctx)

    /** 仅测试:注入假配置提供者;传 null 还原为真实实现。 */
    internal fun installForTest(provider: ((Context) -> NoticeConfig?)?) {
        forTest = provider
    }
}
