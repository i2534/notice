package com.notice.android.data

/**
 * 墓碑键的**判定规则**([DeletedMsgEntity] 的键怎么取、命中算不算「已删」)。
 *
 * 纯函数、无 Android/Room 依赖 —— 入库路径(实时接收入口与历史补洞入口)在写库前都拿它做判断,
 * 因此这两条路径的「已删拦截」口径必须**只从这一个地方**来(两处各写一份就迟早漂移)。
 *
 * 双维键的存在理由见 [DeletedMsgEntity]:`id` 维精确但会因服务端 id 复用/回退误伤;`fp` 维
 * 没有 id 可用(本机发送行、无 id 的兜底行)但会随内容重复而误伤 ⇒ 必须按行 id 的**形态**选维。
 */
object TombstoneKeys {

    /** `id` 维:键值是服务端消息 id(**不过期**,靠 [DeletedMsgEntity.fp] 自校验防 id 复用误伤)。 */
    const val KIND_ID = "id"

    /** `fp` 维:键值是 `topic|content` 指纹(只在 [FP_WINDOW_MS] 内生效)。 */
    const val KIND_FP = "fp"

    /**
     * `id` 维命中但**指纹不同** = 服务端 id 复用/回退后的**另一条**消息 ⇒ 调用方必须**放行**。
     *
     * ⚠ 归因值只能从这里取:**三处各写一份字面量时,只要有一处改错(或只改一处),id 复用就会被当成
     * 普通命中 ⇒ 新消息被永久吞掉**(正是本分支要防的形态)。仓库与测试一律引用本常量。
     */
    const val KIND_ID_REUSE = "id-reuse"

    /** `fp` 维的生效时间窗:7 天。为什么有限期:指纹会随「同一主题周期性同文」重复出现(如定时签到),
     *  永不过期会让第一次删除**永久吞掉**之后所有同文消息。7 天足以覆盖补洞(20 页 / 7 天)的回灌范围。 */
    const val FP_WINDOW_MS = 7L * 24 * 60 * 60 * 1000

    /** 墓碑表行数上限。超出的清理见 [MessageDao.trimTombstones](按 `deleted_at` 保留最新)。 */
    const val CAP = 20000

    /** 纯数字 id(服务端 id 的正常形态)。 */
    private val NUMERIC_ID = Regex("^\\d+$")

    /** 撞号派生主键 `<id>#<timestampMs>`(见 `NoticeRepository` 入库主键派生):
     *  取 group(1) 的**服务端 id** 作键,**不能**把整串当键 —— 整串是本地造的主键,服务端/重投递永远给不出同值。 */
    private val ID_WITH_TS = Regex("^(\\d+)#\\d+$")

    /**
     * 把「被删除消息的行 id + 指纹」翻成**一棵**墓碑行(定长 1 行;返回 List 只为让调用方拼批量写入)。
     *
     * 取维规则(**按行 id 形态**,不可用「是否含 `#`」或「前缀像不像」之类启发式):
     * - `<digits>#<digits>` ⇒ id 维,键 = 前半段;
     * - 纯数字 ⇒ id 维,键 = 整串;
     * - **其它一律 fp 维**(含 `local-<now>` 本机发送行,以及「无 id ⇒ 用指纹兜底当 id」的行)。
     *   fp 兜底行的 id 里**带 `#` 也照样不截断**(如 `notice/x|修复 #123`:它不匹配上面两条正则,
     *   按 id 维处理会被截成 `notice/x|修复 ` —— 既匹配不到原消息,又会误伤别的行)。
     *
     * [DeletedMsgEntity.fp] 只在 id 维写(供 id 复用自校验);fp 维写 null —— fp 维的「键」本身已是指纹,
     * 再存一份没有信息量,还会让「fp 维存 fp」和「id 维存 fp」在查询时混为一谈。
     */
    fun of(rowId: String, fingerprint: String, nowMs: Long): List<DeletedMsgEntity> {
        ID_WITH_TS.matchEntire(rowId)?.let { m ->
            return listOf(DeletedMsgEntity(KIND_ID, m.groupValues[1], fingerprint, nowMs))
        }
        if (NUMERIC_ID.matches(rowId)) {
            return listOf(DeletedMsgEntity(KIND_ID, rowId, fingerprint, nowMs))
        }
        return listOf(DeletedMsgEntity(KIND_FP, fingerprint, null, nowMs))
    }

    /**
     * 一次墓碑判定的结果:命中哪一维([KIND_ID] / [KIND_FP] / [KIND_ID_REUSE])、命中的键值。
     * `kind == KIND_ID_REUSE` 表示**已删除的 id 已被别的内容占用**(另一条消息,调用方必须放行)。
     */
    data class Hit(val kind: String, val value: String)

    /**
     * 一次命中的**日志行** —— 口径(spec §5)与归因值的**唯一构造点**:
     * - [KIND_ID] ⇒ `skip=id:<keyValue>`(id 是服务端消息 id,可定位,必须打);
     * - [KIND_FP] ⇒ `skip=fp`(**绝不带值**:值 = `topic|content` 指纹,content 是整篇正文,
     *   打出来等于把正文写进日志);
     * - [KIND_ID_REUSE] ⇒ `id-reuse id=<keyValue>`;
     * - [backfill] = true(补洞路径)⇒ 行首加 `backfill `,便于在日志里区分两条入库路径。
     *
     * 未知 kind 一律按 fp 处理(不带值)—— 失败方向是"少打一点",不会泄漏正文。
     */
    fun logLine(hit: Hit, backfill: Boolean = false): String {
        val prefix = if (backfill) "backfill " else ""
        return when (hit.kind) {
            KIND_ID -> prefix + "skip=id:" + hit.value
            KIND_ID_REUSE -> prefix + "id-reuse id=" + hit.value
            else -> prefix + "skip=fp"
        }
    }

    /**
     * 判定来件是否已被删除。
     *
     * **先判 id、且 id 一旦命中就短路**(不再看 [fpRow]):
     * - [idRow] 存在且 `fp == incomingFp` ⇒ [Hit] `kind = KIND_ID`:同 id 同指纹,就是用户删掉的那条,**拦**;
     * - [idRow] 存在但 `fp != incomingFp` ⇒ [Hit] `kind = KIND_ID_REUSE`:**放行**(不拦)。
     *   为什么必须这么判:服务端 id 只在存储代际内单调(badger Sequence 随 `data/` 共存亡),broker 存储被
     *   清理或从旧备份恢复后 id 会**回退/复用**;若只看「这个 id 被删过」就把新消息永久吞掉(表现为「日志有收、
     *   库里零新增、UI 无正文」)。这里把判定权交回调用方:既然是另一条消息,放行即可,后面的删除会覆盖这行墓碑;
     * - 否则看指纹维:[fpRow] 非空 ⇒ [Hit] `kind = KIND_FP`(**fp 维的时间窗已由 DAO 查询落实**
     *   —— [MessageDao.findTombstonesByFingerprints] 只返回窗内的行,这里不再重复比时间);
     * - 两维都没命中 ⇒ null(新消息,入库)。
     *
     * 为什么 id 优先于 fp:同一条消息若两维都留着墓碑,按 fp 判会给出 `kind = "fp"` 的错误归因
     * (调用方据此可能做出不同的清理判断),且 id 维是更精确的语义来源。
     */
    fun decide(incomingFp: String, idRow: DeletedMsgEntity?, fpRow: DeletedMsgEntity?): Hit? {
        if (idRow != null) {
            return if (idRow.fp == incomingFp) {
                Hit(KIND_ID, idRow.keyValue)
            } else {
                Hit(KIND_ID_REUSE, idRow.keyValue)
            }
        }
        if (fpRow != null) return Hit(KIND_FP, fpRow.keyValue)
        return null
    }
}
