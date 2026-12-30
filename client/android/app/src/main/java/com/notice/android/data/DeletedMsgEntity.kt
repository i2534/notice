package com.notice.android.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index

/**
 * 一条**墓碑**(已删除消息的键),持久化到 Room `deleted_msgs` 表(DB v3 → v4 新增)。
 *
 * 为什么需要:删除只在本地发生,服务端并不知道;若只删 `messages` 行,下一次实时重投或
 * 历史补洞会把同一条消息**重新写回来**。墓碑在两条入库路径写库前拦截。
 *
 * 双维键(由 [keyKind] 区分):
 * - `"id"`:键值是服务端消息 id;[fp] 记删除时的指纹,用于**自校验** ——
 *   服务端 id 复用/回退时,同 id 但指纹不同的新消息必须**放行**,否则会被永久吞掉;
 * - `"fp"`:键值是指纹(`topic|content`),只对本机发送行(`local-<now>`,无稳定服务端 id)
 *   与指纹兜底行写,且只在有限时间窗内生效;此时 [fp] 为 null。
 *
 * 不加自增主键:复合主键 `(key_kind, key_value)` 天然幂等(同一键重复删除只会覆盖一行)。
 */
@Entity(
    tableName = "deleted_msgs",
    primaryKeys = ["key_kind", "key_value"],
    indices = [Index(value = ["deleted_at"])],
)
data class DeletedMsgEntity(
    /** 墓碑键类型:`"id"` 或 `"fp"`(见类注释;不做 enum —— DAO 里按字面量查)。 */
    @ColumnInfo(name = "key_kind") val keyKind: String,
    /** 墓碑键值:服务端消息 id,或 `topic|content` 指纹。 */
    @ColumnInfo(name = "key_value") val keyValue: String,
    /** 删除时的消息指纹;仅 `"id"` 键行有值,用于 id 复用自校验。 */
    @ColumnInfo(name = "fp") val fp: String? = null,
    /** 删除时刻(墙钟毫秒):`"fp"` 键的时间窗与行数上限清理都按它排序。 */
    @ColumnInfo(name = "deleted_at") val deletedAt: Long,
)
