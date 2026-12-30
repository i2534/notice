package com.notice.android.data

/** "回前台才补回"的离线积压统计窗口:进入 CONNECTED 后这段时间内入库的消息视为积压补偿。 */
const val RECOVERY_WINDOW_MS = 120_000L

/**
 * 是否计入离线积压(R12 F8 + 用户裁定):必须同时满足
 * ① 前台可见(此时实时通知被门控掉,消息只能靠"补回");② **确实离开过前台**(`wasAway`)——
 * 否则"用户一直在看、只是网络抖动重连"也会误报(RF4);③ 距最近一次 CONNECTED 在窗口内。
 */
fun countsAsOfflineBacklog(
    isForeground: Boolean,
    msSinceConnected: Long,
    windowMs: Long,
    wasAway: Boolean,
): Boolean = isForeground && wasAway && msSinceConnected in 1..windowMs

/**
 * 挂起恢复判定(G3/D3-C2):最近一次 [FreezeStats.noteResume] 若落在 [RECOVERY_WINDOW_MS] 内,
 * 本次积压按「后台挂起期间」措辞提示,而不是普通离线(进程被杀/重启)。
 *
 * - `lastResumeAtMs <= 0` = 无记录(全新安装 / 数据被清)⇒ 不判挂起;
 * - 墙钟回拨(`nowMs < lastResumeAtMs`)按**未挂起**处理,不制造假信号。
 */
fun isSuspendedRecovery(
    lastResumeAtMs: Long,
    nowMs: Long,
    windowMs: Long = RECOVERY_WINDOW_MS,
): Boolean = lastResumeAtMs > 0L && nowMs - lastResumeAtMs in 0..windowMs

/**
 * 汇总文案(D3-C2 分流):count<=0 返回 null(不提示);
 * 挂起恢复 ⇒「后台挂起期间收到 N 条消息」,普通离线 ⇒ 保持原文案「离线期间收到 N 条消息」。
 */
fun backlogText(count: Int, suspended: Boolean): String? = when {
    count <= 0 -> null
    suspended -> "后台挂起期间收到 $count 条消息"
    else -> "离线期间收到 $count 条消息"
}

/**
 * 回前台积压提示的**处置结果**(G3/D3-C3):
 * - [text]:本次要 Toast 的文案;null = 不提示;
 * - [consume]:是否必须调 `NoticeRepository.consumeBacklog()`。
 *
 * **同日门控**:`alreadyShownToday` 为 true 时抑制提示,但**仍必须消费** —— 否则 `_backlog`
 * 与 `awaySinceLastConsume` 会跨天累积,次日提示会报出跨天累计数。
 * `count <= 0` 时不消费(与既有口径一致:零积压不得清 `awaySinceLastConsume`)。
 */
data class BacklogHint(val text: String?, val consume: Boolean)

/** 计算一次 backlog 事件的处置(纯函数,可单测;"抑制仍消费"由此守卫)。 */
fun backlogHint(count: Int, suspended: Boolean, alreadyShownToday: Boolean): BacklogHint = when {
    count <= 0 -> BacklogHint(null, false)
    alreadyShownToday -> BacklogHint(null, true)
    else -> BacklogHint(backlogText(count, suspended), true)
}
