package com.notice.android.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

/**
 * 消息表的 DAO。
 *
 * 去重策略:主键 [NoticeMessageEntity.id] 冲突时按 REPLACE 覆盖(upsert);
 * 历史补洞/回环消息按 [NoticeMessageEntity.fingerprint](topic|content) + 时间窗判定「同一条」:
 * 先用 [nearestByFingerprint] 取距来件最近的一条同指纹行,再比 |Δt|;
 * [existsByFingerprint] 仅保留作「库中是否存在该指纹」的存在性检查。
 */
/** 一次最多取多少条到期候选(调用点只有一个;不许在别处散写字面量)。 */
internal const val REMINDER_CANDIDATE_LIMIT = 50

@Dao
interface MessageDao {

    /** upsert:同 id 覆盖,不重复插入。 */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(message: NoticeMessageEntity)

    /** 批量 upsert(历史补洞批量入库用)。 */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(messages: List<NoticeMessageEntity>)

    /**
     * 覆盖写保护(K8):查旧行 → 合并 `isRead`/`firstUnreadAtMs`/`remindCount`/`lastRemindAtMs`
     * (`priority` **不合并**,跟随最新载荷)→ `upsert`,全部收进**单一数据库事务**。
     *
     * 消除 Main `handleIncoming` 与 IO `historySync` 之间「查旧行 → upsert」的 TOCTOU 竞态:
     * 事务内查与写原子,另一线程的覆盖写不会在两者之间插进来丢掉已读/提醒状态。
     * 旧行不存在时原样入库。
     */
    @Transaction
    suspend fun upsertPreservingReminderState(entity: NoticeMessageEntity) {
        val old = findById(entity.id)
        val merged = if (old == null) {
            entity
        } else {
            entity.copy(
                isRead = old.isRead,
                firstUnreadAtMs = old.firstUnreadAtMs,
                remindCount = old.remindCount,
                lastRemindAtMs = old.lastRemindAtMs,
            )
        }
        upsert(merged)
    }

    /** 按 id 判重。 */
    @Query("SELECT EXISTS(SELECT 1 FROM messages WHERE id = :id)")
    suspend fun existsById(id: String): Boolean

    /** 库中是否存在该 fingerprint(topic|content)。判重已改走 [nearestByFingerprint] + 时间窗,此法仅作存在性检查。 */
    @Query("SELECT EXISTS(SELECT 1 FROM messages WHERE fingerprint = :fp)")
    suspend fun existsByFingerprint(fp: String): Boolean

    /**
     * 本地最新的**数值**服务端 id(D6 水位线)。
     *
     * 必须排除两类非服务端 id,否则会被当 `before_id` 传给服务端:
     * - 本机发出的 `local-<now>`(不匹配 `GLOB '[0-9]*'`);
     * - id 撞号派生的 `"<id>#<ts>"`(被 `NOT LIKE '%#%'` 排除)。
     *
     * ⚠️ 期望值已按真 SQLite 实测校正:`7 / 63 / 80#123` ⇒ **`"63"`**(不是 `"80"`,后者被
     * `NOT LIKE '%#%'` 排除);只有 `local-*` 或 `x#y` ⇒ null;只有 `80#123` ⇒ null。
     * **不要**为迎合期望删掉 `NOT LIKE '%#%'` —— 那会把派生主键重新漏给 `before_id`。
     */
    @Query("SELECT id FROM messages WHERE id GLOB '[0-9]*' AND id NOT LIKE '%#%' ORDER BY CAST(id AS INTEGER) DESC LIMIT 1")
    suspend fun newestNumericId(): String?

    /** 距 [ts] **最近**的一条同指纹行(按 |timestamp - ts| 取最小)。
     *  为什么不是 ORDER BY timestamp DESC:补洞/重放是乱序的,`最大时间戳` ≠ `时间上最近`
     *  (已存 T0 与 T0+100s、来件 T0+3s 时,取后者会差 97s 而误判为新消息)。 */
    @Query("SELECT * FROM messages WHERE fingerprint = :fp ORDER BY ABS(timestamp - :ts) ASC LIMIT 1")
    suspend fun nearestByFingerprint(fp: String, ts: Long): NoticeMessageEntity?

    /** 按 id 取单行(判「同 id 同指纹 = 重投递/回灌」用;无则 null)。 */
    @Query("SELECT * FROM messages WHERE id = :id LIMIT 1")
    suspend fun findById(id: String): NoticeMessageEntity?

    /** 最近 n 条消息,按时间倒序(新→旧)。 */
    @Query("SELECT * FROM messages ORDER BY timestamp DESC LIMIT :n")
    suspend fun recent(n: Int): List<NoticeMessageEntity>

    /** 只保留最近 keep 条,删除更旧的;返回删除条数。 */
    @Query("DELETE FROM messages WHERE id NOT IN (SELECT id FROM messages ORDER BY timestamp DESC LIMIT :keep)")
    suspend fun trimToSize(keep: Int): Int

    /** 按 id 批量取消息(顺序不保证,与传入顺序无关)。 */
    @Query("SELECT * FROM messages WHERE id IN (:ids)")
    suspend fun findByIds(ids: List<String>): List<NoticeMessageEntity>

    /** 已出现过的全部 topic(去重,按 topic 排序)。 */
    @Query("SELECT DISTINCT topic FROM messages ORDER BY topic ASC")
    suspend fun distinctTopics(): List<String>

    /** 按 topic 取最近 n 条(会话详情定向拉取)。 */
    @Query("SELECT * FROM messages WHERE topic = :topic ORDER BY timestamp DESC LIMIT :limit")
    suspend fun recentByTopic(topic: String, limit: Int): List<NoticeMessageEntity>

    /** 单条置读(点开详情)。 */
    @Query("UPDATE messages SET isRead = 1 WHERE id = :id")
    suspend fun markRead(id: String): Int

    /** 会话(topic)全部置读(进入会话详情)。 */
    @Query("UPDATE messages SET isRead = 1 WHERE topic = :topic")
    suspend fun markTopicRead(topic: String): Int

    /** 全部置读(进入前台)。 */
    @Query("UPDATE messages SET isRead = 1")
    suspend fun markAllRead(): Int

    /**
     * 行级未读计数(D7①):只统计「收到且未读」的行 —— 本机发起的行(isOutgoing = 1)不计。
     *
     * 这是**未读徽标 / 会话未读点(hasUnread)/ 未读筛选**三处的同源权威口径:
     * 徽标 = 本 Flow 的计数;会话未读点 = 该 topic 内是否**存在**未读行;
     * 未读筛选 = 逐行过滤。三者都从同一份行数据派生 ⇒ 不再有 prefs 计数器与行状态打架的可能。
     */
    @Query("SELECT COUNT(*) FROM messages WHERE isRead = 0 AND isOutgoing = 0")
    fun observeUnreadCount(): Flow<Int>

    /**
     * 清空全部消息(设置"清空全部消息")。
     *
     * ⚠ **不写墓碑**:裸删之后,下一次实时重投或历史补洞会把同一批消息原样写回来(用户以为删掉了,
     * 界面上又出现)。**入口一律走 [clearAllWithTombstones]**(枚举行 → 写墓碑 → 删行,同一事务);
     * 本方法只供该事务内部与既有单测使用。
     */
    @Query("DELETE FROM messages")
    suspend fun deleteAll(): Int

    /** 按 id 批量删除,返回删除行数(删除事务内部用;外部入口请走 [deleteWithTombstones])。 */
    @Query("DELETE FROM messages WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>): Int

    /** 按 topic 删除该会话全部行(删除事务内部用;外部入口请走 [clearTopicWithTombstones])。 */
    @Query("DELETE FROM messages WHERE topic = :topic")
    suspend fun deleteByTopic(topic: String): Int

    // ---------------- 删除前的行枚举(写墓碑要 id + fingerprint) ----------------

    /** 某会话的全部行(**不**分页/不排序):清空会话前枚举,才能逐行落墓碑。 */
    @Query("SELECT * FROM messages WHERE topic = :topic")
    suspend fun allByTopic(topic: String): List<NoticeMessageEntity>

    /** 全部行:清空全部前枚举,才能逐行落墓碑。 */
    @Query("SELECT * FROM messages")
    suspend fun allMessages(): List<NoticeMessageEntity>

    // ---------------- 重要消息再提醒(Task 5,spec §3.4) ----------------

    /**
     * 到期候选:决定"响不响"。
     *
     * - ~~BT~~firstUnreadAtMs > 0~~BT~~ **必填** —— 迁移后的老行该列是 0,不排除会被每 5 分钟反复扫到;
     * - ~~BT~~isOutgoing = 0~~BT~~ **必填** —— 本机发出的行不参与提醒(Task 3 已在实体侧写 0,这里再兜一层);
     * - 次数谓词写成 ~~BT~~(:maxReminders <= 0 OR remindCount < :maxReminders)~~BT~~ —— ~~BT~~maxReminders = 0~~BT~~ 表示**不限**,
     *   直接写 ~~BT~~remindCount < :maxReminders~~BT~~ 会让"不限"静默变成"永不提醒";
     * - 首次延迟与重复间隔都按**墙钟**比较;~~BT~~ORDER BY firstUnreadAtMs~~BT~~ 保证"最早未读的先响"。
     */
    @Query(
        """
        SELECT * FROM messages
        WHERE isRead = 0 AND isOutgoing = 0
          AND priority IN (:allowed)
          AND firstUnreadAtMs > 0
          AND (:maxReminders <= 0 OR remindCount < :maxReminders)
          AND (:nowMs - firstUnreadAtMs) >= :firstDelayMs
          AND (remindCount = 0 OR (:nowMs - lastRemindAtMs) >= :repeatIntervalMs)
        ORDER BY firstUnreadAtMs ASC
        LIMIT :limit
        """,
    )
    suspend fun dueReminderCandidates(
        nowMs: Long,
        allowed: List<String>,
        firstDelayMs: Long,
        repeatIntervalMs: Long,
        maxReminders: Int,
        limit: Int,
    ): List<NoticeMessageEntity>

    /**
     * 未来最早到期时刻:**排期的唯一来源** —— 刚入库、还没到期的消息**不在**候选里,只有这条算得出它的时刻。
     * 与候选同 WHERE 但**去掉时间谓词**;无行 ⇒ null(调用方据此取消 alarm)。
     */
    @Query(
        """
        SELECT MIN(CASE WHEN remindCount = 0 THEN firstUnreadAtMs + :firstDelayMs
                        ELSE lastRemindAtMs + :repeatIntervalMs END)
        FROM messages
        WHERE isRead = 0 AND isOutgoing = 0
          AND priority IN (:allowed)
          AND firstUnreadAtMs > 0
          AND (:maxReminders <= 0 OR remindCount < :maxReminders)
        """,
    )
    suspend fun nextReminderAtMs(
        allowed: List<String>,
        firstDelayMs: Long,
        repeatIntervalMs: Long,
        maxReminders: Int,
    ): Long?

    /**
     * 未读重要行计数:决定 1003 **退不退场**。**不含**次数/时间谓词 ——
     * 否则"提醒次数已用尽但仍未读"的行会让退场条件永远不成立(1003 挂着不走)。
     */
    @Query("SELECT COUNT(*) FROM messages WHERE isRead = 0 AND isOutgoing = 0 AND priority IN (:allowed)")
    suspend fun unreadImportantCount(allowed: List<String>): Int

    /** 提醒计数写回:批量 +1 并盖时间戳(与候选读取同在检查器的一个互斥段内)。 */
    @Query("UPDATE messages SET remindCount = remindCount + 1, lastRemindAtMs = :nowMs WHERE id IN (:ids)")
    suspend fun markReminded(ids: List<String>, nowMs: Long): Int

    // ---------------- 墓碑(已删除消息的键,见 DeletedMsgEntity / TombstoneKeys) ----------------

    /**
     * 按 **id 维**取墓碑。**不带时间窗**:id 维永不过期,靠 [DeletedMsgEntity.fp] 自校验
     * (同 id 不同指纹 ⇒ 服务端 id 复用 ⇒ 放行,判定见 [TombstoneKeys.decide])。
     */
    @Query("SELECT * FROM deleted_msgs WHERE key_kind = 'id' AND key_value IN (:ids)")
    suspend fun findTombstonesByIds(ids: List<String>): List<DeletedMsgEntity>

    /**
     * 按 **fp 维**取墓碑,**只返回窗内**的行(`deleted_at >= sinceMs`)。
     *
     * 时间窗落在 SQL 里而不是调用方:否则每个调用点都要自己比一遍 `deleted_at`,迟早有一处漏掉
     * ⇒ 指纹墓碑永不过期,同主题的周期性同文消息(定时签到)被**永久吞掉**。
     */
    @Query("SELECT * FROM deleted_msgs WHERE key_kind = 'fp' AND key_value IN (:fps) AND deleted_at >= :sinceMs")
    suspend fun findTombstonesByFingerprints(fps: List<String>, sinceMs: Long): List<DeletedMsgEntity>

    /** 批量写墓碑(复合主键 REPLACE ⇒ 同一个键重复删除只覆盖一行,天然幂等)。 */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTombstones(rows: List<DeletedMsgEntity>)

    /** 当前墓碑总行数(上限清理的判定依据 / 测试与打点用)。 */
    @Query("SELECT COUNT(*) FROM deleted_msgs")
    suspend fun tombstoneCount(): Int

    /**
     * 上限清理:只保留 `deleted_at` 最新的 [keep] 条,返回删除行数。
     *
     * **前置条件**:调用方必须**先确认已超限**(本文件的 [trimTombstonesIfOverCap] 按
     * `tombstoneCount() > [TombstoneKeys.CAP]` gate,且 `keep` 正常传 [TombstoneKeys.CAP])。
     * 无条件调用 = 每次删除都对全表排序两万行(Task 2 评审要求 gate);直接调用时请自行确认
     * 行数确实超过 [keep],否则这次调用的收益为零、代价是全表扫描。
     *
     * - 清理**只能**按 `deleted_at` 排序:墓碑的价值随时间衰减(fp 维 7 天后失效),被挤掉的必须是最旧的;
     * - 同 `deleted_at` 用 `rowid DESC` 兜底:同一毫秒连删多个键时时间戳分不出先后,没有第二排序键
     *   会让每次清理留下的行不确定(结果不可复现);
     * - 用行值比较 `(key_kind, key_value)` 而不是 `rowid IN (…)`:复合主键才是墓碑的身份——`rowid` 在
     *   REPLACE(删除+重插)后会变,拿它当保序依据会误删「刚删过又被重新写回」的那行。
     */
    @Query(
        """
        DELETE FROM deleted_msgs
        WHERE (key_kind, key_value) NOT IN (
            SELECT key_kind, key_value FROM deleted_msgs
            ORDER BY deleted_at DESC, rowid DESC
            LIMIT :keep
        )
        """,
    )
    suspend fun trimTombstones(keep: Int): Int

    // ---------------- 三个删除组合(写墓碑 + 删行,同一事务) ----------------
    //
    // 为什么必须是一个 @Transaction(而不是「仓库里先查、再写、再删」):
    // 中途失败会留下「行已删、墓碑没写」的半态 —— 那条消息下一次实时重投或历史补洞就会**复活**,
    // 而用户以为自己已经删掉了。事务把「枚举行 → 写墓碑 → 删行」捆成一次原子写。
    //
    // 形态:非抽象方法 + default 实现(Room 2.6 经 KotlinDefaultMethodDelegateBinder 生成委托并包事务),
    // 因此**不引入** `db` / `withTransaction`,也不改 21 处 `NoticeRepository(` 构造点。
    //
    // 上限清理一律走 [trimTombstonesIfOverCap] 的 **gate**:未超上限时绝不清理 ——
    // 否则每次删除都要对两万行做一次全表排序(Task 2 评审要求)。

    /**
     * 按 id 删除(单条/多选):枚举行 → 写墓碑 → 删行。返回**实际删除行数**
     * (已不存在/重复的 id 不计数 ⇒ 对同一批 id 重复调用返回 0,且不会刷新墓碑时间戳)。
     */
    @Transaction
    suspend fun deleteWithTombstones(ids: List<String>, nowMs: Long): Int {
        val rows = findByIds(ids)
        if (rows.isEmpty()) return 0
        insertTombstones(rows.flatMap { TombstoneKeys.of(it.id, it.fingerprint, nowMs) })
        val deleted = deleteByIds(rows.map { it.id })
        trimTombstonesIfOverCap()
        return deleted
    }

    /** 清空某个会话(topic):枚举行 → 写墓碑 → 删行。返回实际删除行数。 */
    @Transaction
    suspend fun clearTopicWithTombstones(topic: String, nowMs: Long): Int {
        val rows = allByTopic(topic)
        if (rows.isEmpty()) return 0
        insertTombstones(rows.flatMap { TombstoneKeys.of(it.id, it.fingerprint, nowMs) })
        val deleted = deleteByTopic(topic)
        trimTombstonesIfOverCap()
        return deleted
    }

    /** 清空全部消息:枚举行 → 写墓碑 → 删行。返回实际删除行数。 */
    @Transaction
    suspend fun clearAllWithTombstones(nowMs: Long): Int {
        val rows = allMessages()
        if (rows.isEmpty()) return 0
        insertTombstones(rows.flatMap { TombstoneKeys.of(it.id, it.fingerprint, nowMs) })
        val deleted = deleteAll()
        trimTombstonesIfOverCap()
        return deleted
    }
}

/**
 * 墓碑上限清理的**唯一**入口:只有真超过 [TombstoneKeys.CAP] 才清理。
 *
 * 为什么 gate 不能省:无条件 `trimTombstones(CAP)` 每次删除都会跑一遍
 * 「按 deleted_at 排序 + 行值 NOT IN」的两万行全表操作,而正常删除一条消息根本不可能触顶。
 *
 * 放在接口外的文件级扩展:DAO 里的非抽象成员会被 Room 处理器逐个审查,
 * 纯 Kotlin 辅助函数不参与注解处理,零风险。
 */
private suspend fun MessageDao.trimTombstonesIfOverCap() {
    if (tombstoneCount() > TombstoneKeys.CAP) trimTombstones(TombstoneKeys.CAP)
}
