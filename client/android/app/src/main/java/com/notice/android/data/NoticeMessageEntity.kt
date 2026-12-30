package com.notice.android.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 一条 Notice 消息(已接收或本机发出),持久化到 Room `messages` 表。
 *
 * - [id] 服务端消息 id(数字/字符串均可,原样保存;若为空可退化为 fingerprint)
 * - [fingerprint] 去重指纹,默认 `"$topic|$content"`,用于历史补洞/回环消息去重
 * - [isOutgoing] 是否本机发出(回环抑制:不弹通知、不计未读)
 * - [isRead] 是否已读(默认 false;v1→v2 迁移新增列,默认 0)
 * - [client] 发送端标识(可选)
 */
@Entity(
    tableName = "messages",
    indices = [
        // v5 二级索引:去重(nearestByFingerprint / existsByFingerprint)、时间序(recent/trimToSize)、
        // 会话分组(distinctTopics/recentByTopic)与未读计数(observeUnreadCount)的高频查询路径。
        Index(value = ["fingerprint"]),
        Index(value = ["timestamp"]),
        Index(value = ["topic"]),
        Index(value = ["isRead", "isOutgoing", "priority"]),
    ],
)
data class NoticeMessageEntity(
    @PrimaryKey val id: String,
    val topic: String,
    val title: String,
    val content: String,
    val timestamp: Long,
    val client: String? = null,
    val isOutgoing: Boolean = false,
    @ColumnInfo(defaultValue = "0") val isRead: Boolean = false,
    val fingerprint: String = "$topic|$content",
    // ---- v3 新增(spec §3.2):档位 + 提醒状态。列顺序紧跟 fingerprint,与迁移的 ALTER 追加顺序一致。----
    /**
     * 档位归一值(`normal`/`important`/`urgent`);`null` = 发送方没给档位,
     * 或给了契约外的值(spec §3.1:不升格)。可空且**无默认值**。
     */
    val priority: String? = null,
    /**
     * 未读起点的**入库时刻**墙钟(毫秒)。`0` 表示"不参与提醒":迁移前的老行、本机发出的行。
     * 候选 SQL 必须带 `firstUnreadAtMs > 0`,否则迁移后的老行会被反复扫到。
     */
    @ColumnInfo(defaultValue = "0") val firstUnreadAtMs: Long = 0,
    /** 已经提醒过几次(上限见 `ReminderConfig.maxReminders`;0 = 从未)。 */
    @ColumnInfo(defaultValue = "0") val remindCount: Int = 0,
    /** 最近一次提醒的墙钟(毫秒;0 = 从未)。 */
    @ColumnInfo(defaultValue = "0") val lastRemindAtMs: Long = 0,
) {
    companion object {
        /** 按 topic|content 计算去重指纹(与默认字段值保持一致)。 */
        fun fingerprintOf(topic: String, content: String): String = "$topic|$content"
    }
}
