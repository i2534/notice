package com.notice.android.service.reminder

import com.notice.android.data.NoticeRepository
import com.notice.android.data.ReminderConfigStore
import com.notice.android.data.allowedPriorities

/**
 * 排期重算接线(T11):**只算"下一次最早到期"并排期/取消**,不跑检查、不碰通知内容。
 *
 * 与 [ReminderChecker] 的分工:检查器负责"到点响不响/1003 退不退场";本类负责"alarm 排在哪"。
 * 两者共用同一份 WHERE(DAO 的 `nextReminderAtMs`),不会各算一套。
 */
class ReminderWiring(
    private val repoProvider: () -> NoticeRepository,
    private val configStore: ReminderConfigStore,
    /** null = 取消 alarm。 */
    private val applySchedule: (Long?) -> Unit,
    /** 没有待到期行时撤 1003(开关关闭同理)。 */
    private val cancelNotification: () -> Unit = {},
) {

    /** 入库/置读/清空/设置变更后调用:重算并应用排期。 */
    suspend fun recompute() {
        val cfg = configStore.load()
        val allowed = allowedPriorities(cfg.priorityThreshold)
        val next = if (!cfg.enabled) {
            null
        } else {
            repoProvider().nextReminderAtMs(allowed, cfg.firstDelayMs, cfg.repeatIntervalMs, cfg.maxReminders)
        }
        applySchedule(next)
        // F4:撤 1003 的条件是"**没有未读重要行**"(与检查器同口径,spec §3.5),
        // 而不是"next == null" —— 次数用尽但仍未读的行会让 next 为 null,但通知必须留着。
        if (next == null && repoProvider().unreadImportantCount(allowed) == 0) {
            cancelNotification()
        }
    }
}