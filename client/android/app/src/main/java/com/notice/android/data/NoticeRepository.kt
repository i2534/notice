package com.notice.android.data

import android.content.Context
import com.notice.android.BuildConfig
import com.notice.android.ffi.ConnectionState
import com.notice.android.ffi.NoticeClient
import com.notice.android.ffi.NoticeMessage
import com.notice.android.ffi.NoticeEventListener
import androidx.annotation.VisibleForTesting
import com.notice.android.ffi.NoticeClientInterface
import com.notice.android.ffi.isValidPublishTopic
import com.notice.android.ffi.topicForPublish
import com.notice.android.ffi.DisposeBag
import com.notice.android.service.BACKFILL_MAX_AGE_MS
import com.notice.android.service.BACKFILL_MAX_PAGES
import com.notice.android.service.PAGE_BUDGET_PER_HOUR
import com.notice.android.service.SUSPEND_THRESHOLD_MS
import com.notice.android.util.E2eTrustRoot
import com.notice.android.util.NoticeLog
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

// ============================================================
// 纯逻辑(顶层函数,供 JVM 单测;不依赖 Android/内核运行时)
// ============================================================

/** 回环抑制时间窗:距本机发送 ≤60s 且指纹命中,判定为回环。 */
const val ECHO_WINDOW_MS = 60_000L


/** 判重时间窗:同指纹行与来件的 |Δt| ≤ 5s 才算同一条(与 `server/web/src/lib/dedupe.js:14` 同值)。 */
const val DEDUPE_WINDOW_MS = 5_000L

/**
 * 去重决策。
 * - [SKIP]:忽略(被判为同一条消息:[isSameMessage] 的同 id 同指纹、同指纹且落在 5s 窗内、或已存行是 `isOutgoing`)。
 * - [NOTIFY]:新消息,upsert + 未读 + 通知。
 * - [STORE_ONLY]:回环/本机发出,仅入库(isOutgoing),不通知不计未读。
 */
enum class DedupAction { SKIP, NOTIFY, STORE_ONLY }

/** 去重指纹:`"$topic|$content"`(与 [NoticeMessageEntity.fingerprintOf] 一致)。 */
fun fingerprint(topic: String, content: String): String = "$topic|$content"

/**
 * 「同一条消息」判定。
 *
 * - [sameIdRow] = 库里存在**同 id 且同指纹**的行(重投递/回灌)⇒ 同一条,**不看时间窗**(计划 D1 取舍);
 * - [existingIsOutgoing] = 库里距来件最近的那条同指纹行是**本机发出**(实体 `isOutgoing`)⇒ 同一条,**不看时间窗**。
 *   为什么必须单列:本机 `sendReplyTo` 的本地行主键是 `local-<now>`、时间戳用设备墙钟,而服务端 `/messages`
 *   或实时回环给的是**数字服务端 id + 另一侧时间戳** ⇒ 对自发消息 `sameIdRow` **恒为 false**,5s 窗也未必成立
 *   (时钟偏差/离线补发/QoS1 晚到回环)⇒ 会被当新消息重复入库(界面显示成「收到」的重复)+ 误报未读/通知。
 *   靠本机发出的同指纹行认领即恢复旧行为。**代价**:与自发内容逐字相同的**他人**新消息会被判重(旧代码亦如此)。
 * - 否则看时间窗:同指纹行与来件的时间差 `|Δt| <= windowMs` ⇒ 同一条,超出 ⇒ 新消息。
 *
 * 为什么需要:正文逐字节恒定的主题(如定时签到)会让「指纹命中即丢」把跨天/跨小时的新消息静默吞掉。
 * [existingTs] 传库里距来件**最近**的一条同指纹行的时间戳(DAO `nearestByFingerprint`);无同指纹行传 null。
 *
 * 与 Web 对齐范围:**时间窗与 `<=` 边界**对齐 `server/web/src/lib/dedupe.js:20-36`;**id 权威口径不同**
 * (Web 在两侧都是十进制 id 时**同 id 即同条、不看内容**,且其指纹含 `title`;Android 要求「同 id **且** 同指纹」,
 * 见计划 D1)。
 */
fun isSameMessage(
    sameIdRow: Boolean,
    existingTs: Long?,
    incomingTs: Long,
    existingIsOutgoing: Boolean = false,
    windowMs: Long = DEDUPE_WINDOW_MS,
): Boolean = sameIdRow || existingIsOutgoing ||
    (existingTs != null && abs(incomingTs - existingTs) <= windowMs)

/**
 * 去重决策(纯函数)。
 * 回环优先判定为 [DedupAction.STORE_ONLY];否则 [isDuplicate](已有同一条消息,由 [isSameMessage] 判定)
 * → [DedupAction.SKIP];全新 → [DedupAction.NOTIFY]。
 */
fun dedupAction(isDuplicate: Boolean, isEcho: Boolean): DedupAction = when {
    isEcho -> DedupAction.STORE_ONLY
    isDuplicate -> DedupAction.SKIP
    else -> DedupAction.NOTIFY
}

/**
 * 入库主键:服务端 id 与本地已有行**撞号**时派生出唯一键。
 *
 * 为什么需要:服务端 message id 只在其**存储代际内**单调(badger Sequence 随 `data/` 共存亡)。
 * 一旦 broker 存储被清理或从旧备份恢复,id 会回退并与本地旧行撞号;此时若按 id 跳过,
 * 新消息会被**静默丢弃**(表现为「日志有 recv、库里零新增、UI 无正文」)。
 * 撞号且指纹不同 → 判定为**另一条消息**,用 `"$serverId#$timestampMs"` 作主键入库,两条都保留。
 */
fun storageId(serverId: String, existsId: Boolean, timestampMs: Long): String =
    if (existsId) "$serverId#$timestampMs" else serverId

/**
 * 回环判定:指纹命中本机最近一次发送,且时间戳落在 [ECHO_WINDOW_MS] 窗口内。
 */
fun isEcho(ts: Long, fp: String, lastSentFp: String?, lastSentTs: Long): Boolean {
    if (lastSentFp == null) return false
    if (fp != lastSentFp) return false
    return abs(ts - lastSentTs) <= ECHO_WINDOW_MS
}

/**
 * 未读增量(纯函数,保留)。
 * ⚠ D7① 起生产路径**不再**用它累加未读数 —— 徽标改由行级未读计数([MessageDao.observeUnreadCount])驱动;
 * 它作为「后台 NOTIFY = 1」这一口径的纯函数表达与既有单测守卫继续存在。
 */
fun unreadDelta(isForeground: Boolean, action: DedupAction): Int = when {
    isForeground -> 0
    action == DedupAction.NOTIFY -> 1
    else -> 0
}

/**
 * 后台「新消息」事件发射门控(纯函数):仅后台且 [DedupAction.NOTIFY] 时发射
 * (通知由宿主 NoticeService 弹,repository 只负责数据/未读)。
 * - 前台不发射:用户已在前台,不再弹通知(未读由行级计数自行反映);
 * - SKIP / STORE_ONLY 不发射(重复/回环消息)。
 * D7① 起未读数字已与通知门控解耦(徽标由行级计数驱动),本函数只决定「要不要发射通知事件」。
 */
fun shouldEmitNewMessage(isForeground: Boolean, action: DedupAction): Boolean =
    !isForeground && action == DedupAction.NOTIFY


// ---- 历史补洞响应 → 模型 → 实体(顶层,便于 JVM 单测) ----


/**
 * 一次后台批量补回的批次快照(D7②,Task 10)。
 *
 * [NoticeRepository.historySync] 在**后台**且本批真正入库 [count] > 0 条时发射一条:
 * - [count] = 本批真正 upsert 的条数(N,不是请求/页内条数);
 * - [topics] = 本批涉及的会话名(**去重**,用于汇总通知正文;最多展示 3 个 + 「等」);
 * - [newest] = 本批时间戳最新的一条实体(N==1 时它就是那条单条消息通知的对象)。
 *
 * 只在该批是**后台补回**时发 —— 前台补回不弹通知(与 [NoticeRepository.newMessages] 的门控同口径)。
 */
data class BackfillBatch(
    val count: Int,
    val topics: List<String>,
    val newest: NoticeMessageEntity,
)

// ============================================================
// NoticeRepository:内核客户端封装 + Room 存储 + 收发去重 + 历史补洞 + 未读
// ============================================================

/**
 * Notice 仓库:封装 Rust 内核客户端([NoticeClient])与本地 Room 存储。
 *
     * - 内部自带 [NoticeEventListener],`connect()` 时先 register 再 connect。
     * - `onMessage` 回调在 Rust worker 线程触发,切 `Dispatchers.IO` 后进入 [handleIncoming] 去重入库
     *   (Wave 2 Batch 3:Room DAO 与 StateFlow 均线程安全,主线程不再做正则/查库/写库)。
     * - `onConnectionState` 更新 [connection],进入 CONNECTED 时在 IO 线程触发 [historySync] 补洞。
 * - [messages]/[connection]/[unread] 三个 StateFlow 供 UI 观察;未读徽标由**行级未读计数**(DAO Flow)驱动(D7①),
 *   prefs 的 [KEY_UNREAD] 仅作首次迁移初值。
 * - [newMessages] 发射「后台**单条**新消息」事件(NOTIFY 且后台时)、[backfillBatches] 发射「后台**批量补回**」
 *   事件(N>1 且后台时),**通知发射由宿主 NoticeService 负责**;
 *   repository 只负责数据/未读,不直接弹通知(避免双弹,见 client/AGENTS §7/§9)。
 *
 * 注:构造函数在 brief 三参(dao/cfg/scope)基础上增加 [Context](未读持久化)与三个窄注入:
 * [publisher](发布委托,默认 native `client.publish`)/[validator](主题合法性,默认 native `isValidPublishTopic`)
 * /[historyFetcher](补洞取页,默认顶层 [fetchHistoryPageHttp]),测试可注入 fake,不触达 native。
 */
class NoticeRepository(
    private val dao: MessageDao,
    private val cfg: NoticeConfigStore,
    private val scope: CoroutineScope,
    context: Context,
    private val client: NoticeClientInterface = NoticeClient(),
    private val publisher: suspend (String, String) -> Unit = { t, c -> client.publish(t, c) },
    private val validator: (String) -> Boolean = { t -> isValidPublishTopic(t) },
    /** 取页接缝(Task 3/G2):默认走顶层阻塞实现 fetchHistoryPageHttp;测试注入 fake 覆盖补洞接线。 */
    private val historyFetcher: (String, String, String?) -> HistoryPage? = ::fetchHistoryPageHttp,
    /**
     * D6 水位线/断点 + D1 页数令牌桶(Task 2 装配;测试注入 fake)。
     * 有默认值 ⇒ 既有 10 个构造点零改动。
     */
    private val stats: FreezeStats = PrefsFreezeStats(context),
    /**
     * 墙钟接缝(Task 3):"入库时刻"要写进 `firstUnreadAtMs`,测试必须能精确断言。
     * 有默认值 ⇒ 既有 16 个构造点零改动。
     */
    private val nowMs: () -> Long = System::currentTimeMillis,
    /**
     * 提醒排期失效回调(T11):入库/置读/清空后通知宿主"下一次到期可能变了"。
     * 默认 no-op ⇒ 既有构造点零改动;生产由 NoticeApp 接到 `ReminderWiring.recompute()`。
     */
    private val onReminderStateChanged: suspend () -> Unit = {},
) {
    private val appContext = context.applicationContext

    /** 当前注册的监听器清理袋;每次 connect 重建。 */
    private var bag: DisposeBag? = null

    /** 未读徽标的**首次迁移初值**来源(专用 key,与连接配置隔离);D7① 后不再写入。 */
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _messages = MutableStateFlow<List<NoticeMessageEntity>>(emptyList())
    val messages: StateFlow<List<NoticeMessageEntity>> = _messages.asStateFlow()

    private val _connection = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connection: StateFlow<ConnectionState> = _connection.asStateFlow()

    /**
     * 全局未读徽标(D7①):由**行级未读计数**([MessageDao.observeUnreadCount])驱动,
     * 不再由 prefs 计数器 / 未读增量维护(那套在"前台补回"与"回前台全量置读"下会与行状态打架)。
     *
     * 初值取 prefs 的 [KEY_UNREAD] —— **仅作首次迁移初值**(老版本升级后、Flow 首帧到达前的一瞬),
     * 此后不再有任何写入方往它写。
     */
    val unread: StateFlow<Int> = dao.observeUnreadCount()
        .stateIn(scope, SharingStarted.Eagerly, prefs.getInt(KEY_UNREAD, 0))

    /**
     * 后台新消息事件:仅 [DedupAction.NOTIFY] 且后台时发射(实体已入库;未读徽标由行级计数自行反映)。
     * 宿主 NoticeService 订阅它弹 CH_MESSAGE 通知;缓冲 16 条,无人订阅时丢弃(与旧 notify 行为等价)。
     */
    private val _newMessages = MutableSharedFlow<NoticeMessageEntity>(extraBufferCapacity = 16)
    val newMessages: SharedFlow<NoticeMessageEntity> = _newMessages.asSharedFlow()

    /**
     * 后台**批量补回**事件(D7②):仅当本批真正入库 >0 条且处于后台时发射(见 [BackfillBatch])。
     * 宿主 NoticeService 订阅后分流:N>1 发一条**汇总**通知(固定 id);N==1 仍走 [newMessages] 单条。
     * 缓冲 16 条,无人订阅时丢弃(与 [newMessages] 同口径)。
     */
    private val _backfillBatches = MutableSharedFlow<BackfillBatch>(extraBufferCapacity = 16)
    val backfillBatches: SharedFlow<BackfillBatch> = _backfillBatches.asSharedFlow()

    /** 前后台判定(宿主经 ProcessLifecycleOwner 调 [setForeground])。 */
    @Volatile private var foreground = false

    /** 回环抑制:最近一次发送的指纹与本地时间戳。 */
    @Volatile private var lastSentFp: String? = null
    @Volatile private var lastSentTs: Long = 0L

    /** 本机发送本地主键序号:与 `now` 组合保证同毫秒两次发送主键不冲突。 */
    private val localIdSeq = AtomicLong(0)

    /** 历史补洞节流:距上次 ≥ [HISTORY_SYNC_THROTTLE_MS] 才允许再次补洞。 */
    @Volatile private var lastHistorySyncAt: Long = 0L

    /**
     * 补洞临界区(Task 4):「读-判-写」(节流判定 + 翻页 + 入库 + 未读/积压)全部互斥。
     * 为什么必须:原来 check-then-set 无互斥,两个并发调用会双跑 ⇒ 双入库/双通知/_backlog 双计。
     */
    private val syncMutex = Mutex()

    /**
     * [observeWatermark] 读-改-写的**进程内**互斥(M-1):补洞走 IO、实时入库走 Main,两边都会推进水位线。
     * 不加锁时后写者可能拿着旧 prev 把更高的值覆盖掉(水位线偏低 ⇒ 下次重扫,只是多补,但仍是竞态)。
     */
    private val watermarkLock = Any()

    private val _backlog = MutableStateFlow(0)
    /** 离线积压条数(回前台后由 UI 消费,见 BacklogSummary.kt)。 */
    val backlog: StateFlow<Int> = _backlog.asStateFlow()

    /** 进入 CONNECTED 的时刻(0=未连过)。 */
    @Volatile private var lastConnectedAtMs = 0L

    /**
     * 最近一次**回到前台**的时刻(0=从未回到过前台)。
     * 它是 [awaySinceLastConsume] 的**有效期锚点**:该标记只在回前台后的 [RECOVERY_WINDOW_MS] 内有效。
     * 原因:进后台→回前台但**零积压**时 [consumeBacklog] 不会被调用(UI 只消费 n>0),标记会残留;
     * 若不给有效期,之后任意一次网络抖动/Doze 退出的重连都会刷新 [lastConnectedAtMs],
     * 120s 内前台收到一条**实时**消息就会被计成"离线期间收到"(违背 Review Focus 4:不得误报)。
     */
    @Volatile private var foregroundSinceMs = 0L

    /** 自上次消费汇总以来是否离开过前台(setForeground(false) 置 true;consumeBacklog() 清 false)。 */
    @Volatile private var awaySinceLastConsume = false

    /** 消费积压汇总(UI 弹完提示后调用):计数归零,并清除"离开过前台"标记。 */
    fun consumeBacklog() {
        _backlog.value = 0
        awaySinceLastConsume = false
    }

    /**
     * 是否处于「可能是断档后补回」的有效期 —— [countsAsOfflineBacklog] 的 `wasAway` 来源(两个,取或):
     *
     * ① **同进程**: "离开过前台"的标记仍在有效期内 —— 锚定**回前台时刻**([foregroundSinceMs]):
     *    只有回前台后 [RECOVERY_WINDOW_MS] 内的消息才可能是"断档后补回"的那批。
     *    超期即作废(不清标记,故"回前台时连接仍未恢复"的断档也有确定的失效边界,不会永不过期)。
     * ② **跨进程/冷启动**(D4/A9): 持久化证据 [FreezeStats.readLastSeenAtMs] 距现在
     *    ≥ [SUSPEND_THRESHOLD_MS]。进程被杀后重开的场景里 `awaySinceLastConsume` 是初值 false
     *    (新进程从没调过 `setForeground(false)`)⇒ 只看 ① 会**恒不计数**,恰好漏掉最严重的那类断档。
     *    `lastSeenAtMs == 0`(全新安装/数据被清)按无记录处理,不制造假信号。
     *
     * 签名与调用点不变(**不改** [countsAsOfflineBacklog] 的 4 参接口)。
     */
    private fun outOfForegroundRecovery(): Boolean {
        val now = System.currentTimeMillis()
        val inForegroundWindow = awaySinceLastConsume && foregroundSinceMs != 0L &&
            now - foregroundSinceMs <= RECOVERY_WINDOW_MS
        val seen = stats.readLastSeenAtMs()
        val stalePersistentEvidence = seen != 0L && now - seen >= SUSPEND_THRESHOLD_MS
        return inForegroundWindow || stalePersistentEvidence
    }

    /**
     * 距最近一次进入 CONNECTED 的毫秒数;从未连过(0)返回 0
     * —— 与 [countsAsOfflineBacklog] 的 `msSinceConnected in 1..windowMs` 配合,天然排除"从未连过"。
     */
    private fun msSinceConnected(): Long =
        if (lastConnectedAtMs == 0L) 0L else System.currentTimeMillis() - lastConnectedAtMs

    private val listener = object : NoticeEventListener {
        override fun onMessage(topic: String, message: NoticeMessage) {
            // Rust worker 线程回调 → 切 IO 处理:handleIncoming 做指纹正则/DAO 查写库/StateFlow 更新,
            // Room 与 Flow 均线程安全,主线程不再背这些开销(与 historySync 同口径)。
            scope.launch(Dispatchers.IO) { runCatching { handleIncoming(topic, message) } }
        }

        override fun onConnectionState(state: ConnectionState) {
            // R12 打点:每次连接状态变化一行(`[MQTT] state=…`),供后台断联/假死取证(RF5)。
            NoticeLog.i("MQTT", "state=" + state)
            _connection.value = state
            if (state == ConnectionState.CONNECTED) {
                lastConnectedAtMs = System.currentTimeMillis()
                // 进入 Connected(含恢复会话)即触发历史补洞;内部有 60s 节流。
                scope.launch(Dispatchers.IO) { runCatching { historySync() } }
            }
        }
    }

    init {
        // 启动即从本地库加载最近消息。
        scope.launch(Dispatchers.IO) { runCatching { reloadMessages() } }
    }

    /** 连接:先注册内部监听器,再 connect。重复调用会先释放旧监听器。 */
    suspend fun connect(c: NoticeConfig) {
        NoticeLog.i("MQTT", "connect " + c.brokerUrl + " topic=" + c.subscribeTopic)
        val broker = BrokerEndpoint.parse(c.brokerUrl)
        if (broker == null) {
            // spec §4.3:非法地址降级(不拨号 + 日志),绝不抛。
            NoticeLog.w("MQTT", "Broker 地址非法,不拨号: " + c.brokerUrl)
            return
        }
        bag?.dispose()
        bag = client.registerNoticeListener(listener)   // 先注册
        client.connectWith(
            broker.transport, broker.host, broker.port.toUShort(), c.token, c.subscribeTopic,
            if (BuildConfig.DEBUG) E2eTrustRoot.pem else null,   // 审核 B4:debug 下 CA 的真实通道
        )
    }

    /** 断开连接并注销监听器。 */
    suspend fun disconnect() {
        NoticeLog.i("MQTT", "disconnect")
        runCatching { client.disconnect() }
        client.unregisterAllNoticeListener()
        bag?.dispose()
        bag = null
        _connection.value = ConnectionState.DISCONNECTED
    }

    /** 探活(内核实现:发布 $notice/ping 等 PUBACK;恢复会话跳过返回 true)。 */
    suspend fun probeAlive(): Boolean = client.probeAlive()

    /** 同步读内核当前连接状态(非阻塞,供保活调度检查;宿主观察变化请用 [connection] Flow)。 */
    fun state(): ConnectionState = client.state()

    /** 强制重连(宿主应先 probeAlive 判定假活/断开再调用)。 */
    suspend fun forceReconnect() = client.forceReconnect()

    /**
     * 前后台切换。切到前台:重新锚定 [foregroundSinceMs]。
     * D7① 起未读徽标由行级未读计数驱动,这里**不再**清零 prefs 计数器(那个写入方已退役);
     * D7③ 起回前台**不再全量置读** —— 置读只发生在用户**打开会话/详情**时(UI 已接线:
     * `MainActivity` → `NoticeViewModel.openConversation` → [markTopicRead]),未读因此能跨前后台保留。
     * 后台时 [foreground] 仅用于通知门控([shouldEmitNewMessage])与积压判定。
     */
    fun setForeground(f: Boolean) {
        foreground = f
        if (f) {
            // R12 修复环:重新锚定"离开过前台"标记的有效期(标记本身仍不清 —— 否则"回前台瞬间补回"的那批不计)。
            foregroundSinceMs = System.currentTimeMillis()
        } else {
            // 只在**进后台**时置位;回前台不清 —— 否则"回前台瞬间补回"的那批消息不计入积压。
            // 清除点:[consumeBacklog]()(UI 已把汇总展示给用户之后),或 [outOfForegroundRecovery] 的窗口到期。
            awaySinceLastConsume = true
        }
    }

    /**
     * 发送回复(便捷包装):订阅过滤器 → 可发布 topic → [sendReplyTo]。
     */
    suspend fun sendReply(content: String, subscribeFilter: String): Result<Unit> {
        return sendReplyTo(topicForPublish(subscribeFilter), content)
    }

    /**
     * 发送到显式 topic。承接回环抑制链路(AGENTS §11)。
     * 容错(最终评审 I-1):publish 抛异常时吞掉转 Result.failure,不冒泡到协程。
     *
     * @return [Result.success] = publish 已发起;[Result.failure] = 主题非法或发布失败(不抛异常)。
     */
    suspend fun sendReplyTo(topic: String, content: String): Result<Unit> {
        return try {
            if (!validator(topic)) {
                Result.failure(IllegalArgumentException("发布主题非法: $topic"))
            } else {
                publisher(topic, content)
                val now = System.currentTimeMillis()
                val fp = fingerprint(topic, content)
                lastSentFp = fp
                lastSentTs = now
                dao.upsert(
                    NoticeMessageEntity(
                        id = "local-$now-${localIdSeq.incrementAndGet()}",
                        topic = topic,
                        title = "我",
                        content = content,
                        timestamp = now,
                        isOutgoing = true,
                        fingerprint = fp,
                    )
                )
                dao.trimToSize(MESSAGES_LIMIT)   // I-2:本机发送也入库,同样限制在最近 MESSAGES_LIMIT 条
                reloadMessages()
                NoticeLog.i("MSG", "sent topic=" + topic)
                Result.success(Unit)
            }
        } catch (e: CancellationException) {
            throw e   // 协程取消必须继续向上传播,不能吞进 Result
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** 收到消息:按 id/指纹/回环三态去重,分派 SKIP / STORE_ONLY / NOTIFY。 */
    private suspend fun handleIncoming(topic: String, m: NoticeMessage) {
        val serverId = m.id ?: fingerprint(topic, m.content)   // 原样保留(派生主键要用)
        val fp = fingerprint(topic, m.content)
        val existsId = dao.existsById(serverId)                // 原样保留:不是 existsById(m.id);无 id 时按指纹兜底查
        // ⚠ NoticeMessage.id 是 uniffi 生成的 **var**(notice_ffi.kt:2171)⇒ 必须先取局部 val,否则 smart cast 不成立(编译不过)。
        val incomingId = m.id
        // 同 id 且同指纹 ⇒ 同一条(id 权威,D1);或已存同指纹行是本机发出(isOutgoing,自发消息回环/补洞);
        // 否则按同指纹行与来件的 |Δt| ≤ 5s 窗判重。
        val sameIdRow = incomingId != null && dao.findById(incomingId)?.fingerprint == fp
        val existing = dao.nearestByFingerprint(fp, m.timestampMs)
        val action = dedupAction(
            isDuplicate = isSameMessage(
                sameIdRow, existing?.timestamp, m.timestampMs,
                existingIsOutgoing = existing?.isOutgoing == true,
            ),
            isEcho = isEcho(m.timestampMs, fp, lastSentFp, lastSentTs),
        )
        NoticeLog.i(
            "MSG",
            "recv topic=" + topic + " id=" + (m.id ?: "-") +
                if (existsId && existing == null) " idCollision->derivedKey" else "",
        )
        // 档位(spec §3.1):契约外值 ⇒ 落 null **且打点**(不静默吞、也不升格成 important)。
        val parsedPriority = parsePriority(m.extra[EXTRA_PRIORITY])
        if (parsedPriority is PriorityParse.Unknown) {
            NoticeLog.i("REMIND", "unknown priority=" + parsedPriority.raw)
        }
        val priority = (parsedPriority as? PriorityParse.Known)?.priority?.name?.lowercase()

        // ---- 墓碑拦截(Task 4 实时 / Task 5 补洞共用 [tombstoneHit]):已删除的消息不得被重投/回环写回来 ----
        // 位置 = `when` 之前(两处 `dao.upsert` 的**共同上游**)⇒ 一次「批量查墓碑 + decide」覆盖
        // 两条入库分支:NOTIFY(正常入库)与 STORE_ONLY(回环补存)。**只拦入站** —— sendReplyTo
        // (用户主动发送)不经过这里。拦下只 return:不写库、不动未读、不 reload、不触发通知。
        // 补洞路径(historySync 的 runPagePhase)用的是同一个函数,口径只有一份。
        val rowId = storageId(serverId, existsId, m.timestampMs)
        val hit = tombstoneHit(rowId, fp)
        if (hit != null) {
            // 打点口径(spec §5)只从 [TombstoneKeys.logLine] 来:id 维带 id、fp 维**不带值**(指纹=整篇正文)。
            NoticeLog.i("TOMBSTONE", TombstoneKeys.logLine(hit))
            // 同 id 但内容不同 = 服务端 id 复用/回退,是另一条消息 ⇒ 放行(否则新消息被永久吞掉);
            // 其余命中 ⇒ 拦下(只 return:不写库 / 不动未读 / 不 reload / 不弹通知)。
            if (hit.kind != TombstoneKeys.KIND_ID_REUSE) return
        }

        when (action) {
            DedupAction.SKIP -> Unit

            // 回环:本地指纹已存在(本机发送记录)则不重复入库;否则补存为 isOutgoing。
            DedupAction.STORE_ONLY -> {
                if (existing == null) {
                    // 事务内合并旧行提醒状态(见 MessageDao.upsertPreservingReminderState)。
                    dao.upsertPreservingReminderState(
                        m.toEntity(
                            topic, isOutgoing = true,
                            storageId = rowId,
                        )
                    )
                    observeWatermark(rowId)   // Task 5:数值 id 入库成功 ⇒ 推进「已见过的最大 id」
                    dao.trimToSize(MESSAGES_LIMIT)   // I-2:入库后限制表大小
                    reloadMessages()
                }
            }

            // 全新消息:入库 + 刷新列表 + 后台发射「新消息」事件(通知由宿主 Service 弹;未读徽标由行级计数驱动)。
            DedupAction.NOTIFY -> {
                val entity = m.toEntity(
                    topic, isOutgoing = false,
                    storageId = rowId,
                    priority = priority,
                    firstUnreadAtMs = nowMs(),
                )
                // 事务内合并旧行提醒状态:消除与 historySync(IO) 的 TOCTOU 竞态。
                // tryEmit 发射的是新实体(与入库合并后的旧状态列无关:通知只用 id/title/content)。
                dao.upsertPreservingReminderState(entity)
                observeWatermark(rowId)   // Task 5:数值 id 入库成功 ⇒ 推进「已见过的最大 id」
                dao.trimToSize(MESSAGES_LIMIT)   // I-2:入库后限制表大小
                reloadMessages()
                // D7①:未读徽标不再在这里累加 —— 由 [MessageDao.observeUnreadCount] 的行级计数驱动
                // (前台入库的消息**同样**计入,不再是"前台恒 0")。
                // R12 F8:回前台瞬间由实时通道补回的消息(前台被通知门控掉)计入离线积压汇总。
                // 修复环:wasAway 用带有效期的 outOfForegroundRecovery(),防"残留标记 + 抖动重连"误报(RF4)。
                if (countsAsOfflineBacklog(foreground, msSinceConnected(), RECOVERY_WINDOW_MS, wasAway = outOfForegroundRecovery())) {
                    _backlog.update { it + 1 }   // update 而非 += :historySync 走 IO、本路径走 Main,并发时 += 会丢计数
                }
                if (shouldEmitNewMessage(foreground, action)) _newMessages.tryEmit(entity)
                onReminderStateChanged()   // T11:新入库的重要消息可能要排一次性 alarm
            }
        }
    }

    /**
     * id 维墓碑的查询键:取维规则**只从 [TombstoneKeys.of] 来**(不在仓库里复刻正则)。
     *
     * 让 [TombstoneKeys.of] 对候选行 id 算一次墓碑行:落在 `id` 维时它的 `keyValue` 就是要查的服务端 id
     * (`<digits>#<digits>` ⇒ 前缀,`<digits>` ⇒ 整串);落在 `fp` 维(**本机发送行 `local-<now>`**、
     * 无 id 的指纹兜底行)**没有服务端 id 可查**,返回 null ⇒ 入站拦截只查指纹维。
     * 这样「键怎么取」永远只有一份定义,不会因为两处各写一份正则而漂移。
     */
    private fun tombstoneIdKey(rowId: String, fp: String): String? =
        TombstoneKeys.of(rowId, fp, 0L).single()
            .takeIf { it.keyKind == TombstoneKeys.KIND_ID }
            ?.keyValue

    /**
     * 墓碑命中判定 —— **两条入库路径共用**(T4 实时 [handleIncoming] / T5 补洞 [runPagePhase])。
     *
     * 入参 [rowId] 是**实际要写库的主键**(含撞号派生的 `<id>#<ts>`):查询键与写库键同源,
     * 不可能出现「查的是 A、写的是 B」。两维查询:
     * - id 维([MessageDao.findTombstonesByIds]):不过期;查询键由 [tombstoneIdKey] 从 [TombstoneKeys.of] 反推;
     * - fp 维([MessageDao.findTombstonesByFingerprints]):只在 [TombstoneKeys.FP_WINDOW_MS] 内生效,
     *   时间基准统一走可注入的 [nowMs] ⇒ 测试能推过 7 天窗,验证「过期后放行」。
     *
     * @return `null` = 新消息(可入库);非 null 时调用方按 kind 决定:命中 [TombstoneKeys.KIND_ID_REUSE](同 id 不同内容
     *   = 服务端 id 复用,是另一条消息)⇒ **放行**,其余 ⇒ **拦截**。补洞额外要求拦截时把 `pageAllExist` 置 false
     *   (被删 ≠ 已存在,不能因此触发「某页全已存在即停」)。
     */
    private suspend fun tombstoneHit(rowId: String, fp: String): TombstoneKeys.Hit? {
        val idKey = tombstoneIdKey(rowId, fp)
        val idRow = idKey?.let { dao.findTombstonesByIds(listOf(it)).firstOrNull() }
        val fpRow = dao
            .findTombstonesByFingerprints(listOf(fp), nowMs() - TombstoneKeys.FP_WINDOW_MS)
            .firstOrNull()
        return TombstoneKeys.decide(fp, idRow, fpRow)
    }

    /**
     * 测试注入:模拟内核投递一条消息。
     *
     * 走与生产 `onMessage` 回调**完全相同**的路径(三态去重 -> 入库/撞号派生主键 -> 未读 -> newMessages),
     * 因此"收消息"这条链路可以在**不连 MQTT**的前提下被覆盖 —— JVM/Robolectric 与 Espresso 都能用。
     * 常规单测请优先用它, 而不是去构造 [NoticeClient]。
     */
    @VisibleForTesting
    suspend fun injectIncomingForTest(
        topic: String,
        title: String,
        content: String,
        id: String? = null,
        timestampMs: Long = System.currentTimeMillis(),
        client: String? = null,
        extra: Map<String, String> = emptyMap(),
    ) {
        handleIncoming(topic, NoticeMessage(title, content, extra, timestampMs, client, id))
    }

    /** 测试注入:标记"刚刚进入 CONNECTED"(生产由 [listener] 的 onConnectionState 调用同款赋值)。 */
    @VisibleForTesting
    internal fun noteConnectedForTest(nowMs: Long = System.currentTimeMillis()) {
        lastConnectedAtMs = nowMs
    }

    /**
     * 测试注入:把"回前台时刻"([foregroundSinceMs])拨到指定时刻 —— 用于模拟"回前台后已过去一段时间"
     * (生产由 [setForeground] 的 `if (f)` 分支调用同款赋值;墙钟无法在测试里前进,故留此接缝)。
     */
    @VisibleForTesting
    internal fun noteForegroundSinceForTest(nowMs: Long) {
        foregroundSinceMs = nowMs
    }

    /**
     * 历史补洞(默认配置):HTTP GET `/messages?page_size=50[&before_id=cursor]`,Bearer token 认证。
     * @return 本次真正入库的条数(Task 4)
     */
    suspend fun historySync(): Int = historySync(force = false)

    /**
     * 历史补洞(默认配置 + [force])。内部读 [cfg] 取 baseUrl/token —— Task 6 的恢复路径要能调到它们,
     * 故这是 [NoticeRepository] 的成员函数(不能是别处的扩展函数,否则读不到 private `cfg`)。
     *
     * [force] = true 绕过「常规 60s 节流」;**D2 的「同一分钟一次」不在本层判定**
     * (由 watchdog 在调用前判定并打点),否则会把 A 分量的即时补洞静默吞掉(见 Task 4 用例 #5b)。
     */
    suspend fun historySync(force: Boolean): Int {
        val c = cfg.load()
        val base = HttpEndpoint.parse(c.httpUrl)?.baseUrl() ?: return 0
        return historySync(baseUrl = base, token = c.token, force = force)
    }

    /**
     * 挂起恢复动作(G1 / Task 6):**先补洞,再条件性自愈连接**;可重入但**非幂等**。
     *
     * 1. [historySync](force = true) —— 走 HTTP,不依赖 MQTT 状态;force 绕常规 60s 节流
     *    (D2 的「同一分钟一次」由 watchdog 在**调用前**判定并打点,不在本层,否则会吞掉 A 分量的即时补洞);
     * 2. 仅当 state() != CONNECTED || !probeAlive() 时 [forceReconnect] —— 与既有 shouldForce 语义一致,
     *    避免无谓拆建:ForceReconnect 会 fail_all_contracts(),在途发送会拿到 Err(Publish)。
     *
     * ⚠️ 非幂等:每次调用都会重发补洞请求,并可能真的重建连接;必须由 [suspendWatchdog] 的单飞 + 限流兜住。
     * ⚠️ 可见性:必须是 [NoticeRepository] 的**成员函数**(不是扩展函数)—— 只有它能读 private [cfg]。
     *
     * @param allowReconnect true = 允许条件性 [forceReconnect](挂起恢复路径恒传 true);
     *   false = 只补洞、不碰连接(冷启动等尚未 connect / 无用户配置的入口用,见 Task 7)。
     * @return (inserted, reconnected) —— 本次真正入库的条数 / 是否真的调过 [forceReconnect]
     */
    suspend fun recoverAfterSuspend(allowReconnect: Boolean = true): Pair<Int, Boolean> {
        val inserted = historySync(force = true)
        val reconnected = allowReconnect && (state() != ConnectionState.CONNECTED || !probeAlive())
        if (reconnected) forceReconnect()
        return inserted to reconnected
    }

    /**
     * 历史补洞核心(**原子化**:「读-判-写」全在 [syncMutex] 临界区内;D6 水位线驱动):
     *
     * - **Phase 1(每次必跑)**:`cursor = null` 从服务端**最新页**往回翻,页内逐条处理到
     *   「**回到已知区**」即停 —— 判据是**证据驱动**(Task 5 修复轮 I-1):该行**已知**
     *   (判重命中 `duplicate`,或命中墓碑且不是 `id-reuse`)且 `id ≤ 生效水位线`,**且它之后本页再无未知行**;
     *   未接上则一直翻到 7 天前 / 页空 / 无更多 / 页数上限。
     *   ⚠ 不能只比数值:实时入库会推进水位线(这是设计的一部分),若只要 `id ≤ 水位线` 就停,
     *   首页第一条恰好是「实时收到的那条」时,它下面的缺口(如 101..199)就永远补不回来。
     *   ⚠️ 水位线是**终止边界不是起点**:`before_id` 是排除式的,拿它当起点会落在本地已有区、
     *   立刻「全已存在」break,冻结期间的新消息(id > 水位线)永远请求不到。
     * - **水位线语义(Task 5)**:`FreezeStats.watermarkId` = **已见过的最大数值 id**,只由
     *   「数值 id 行入库成功」推进([observeWatermark]),**不再从表里推导** ⇒ 删掉本地最新行不会把它拖低。
     *   唯一允许写低值的地方是 Phase 1 首页的 **id 重置检测**(服务端 id 回退)。
     * - **墓碑过滤(Task 5)**:补洞每行入库前走 [tombstoneHit](与实时路径同款)⇒ 已删消息不补回;
     *   命中时 `pageAllExist = false`(**被删 ≠ 已存在**)。墓碑命中本身是「这一行已知」的证据 ⇒
     *   与判重同权参与「接上」判定(`id-reuse` 除外:那是另一条消息,按未知行处理)。
     * - **Phase 2(仅当 Phase 1 之后仍有断点)**:以 [FreezeStats.resumeCursor] 继续往更旧翻,
     *   补齐上次因页数/令牌桶上限没补完的缺口(id 重置命中会清掉旧 id 空间的断点,见 M-3)。
     * - 上限:[BACKFILL_MAX_PAGES] 页 & 早于 `now - BACKFILL_MAX_AGE_MS`(7 天)& 页空;
     *   未补完 ⇒ [FreezeStats.setResumeCursor],补完 ⇒ [FreezeStats.finishBackfill]。
     * - **页数令牌桶**:[PAGE_BUDGET_PER_HOUR] 页/小时([FreezeStats.pagesThisHour]/[FreezeStats.recordPages]),
     *   超限则停本批并留断点(Phase 1/2 都记数)。
     * - **批次豁免一轮 trim**:本批入库后不调 `trimToSize`(库允许暂时超过 [MESSAGES_LIMIT],下次常规 trim 收敛)。
     * - 距上次补洞 ≥ [HISTORY_SYNC_THROTTLE_MS] 节流([force] 绕过,且 [force] **也刷新**时间戳,D2);
     * - 通知事件按 D7② 分流:N>1 只发 [backfillBatches](宿主弹一条汇总);N==1 仍发
     *   [newMessages](单条,行为不变)。前台不弹;未读徽标由行级计数驱动。
     *
     * `HISTORY_WINDOW_MS` / [shouldIncludeInHistory] 作为纯函数与既有用例保留,页循环已改用 7 天口径。
     *
     * @return 本次真正入库(upsert)的条数
     */
    suspend fun historySync(baseUrl: String, token: String, force: Boolean = false): Int = syncMutex.withLock {
        val now = System.currentTimeMillis()
        // force 只绕「常规 60s 节流」;**不要**在这里再加第二个静默 return —— 否则
        // 「30 秒前刚常规补洞、随后进程被冻 40 分钟 → 解冻即恢复」会被静默吞掉。
        // D2 的「同一分钟一次」由 watchdog 在**调用前**判定并打点(见 Task 6)。
        if (!force && now - lastHistorySyncAt < HISTORY_SYNC_THROTTLE_MS) return@withLock 0
        lastHistorySyncAt = now   // force 也刷新(D2 裁定)

        val pagesBefore = stats.pagesThisHour(now)
        if (PAGE_BUDGET_PER_HOUR - pagesBefore <= 0) {
            NoticeLog.i("SYNC", "history sync skipped: page budget exhausted pages=" + pagesBefore)
            return@withLock 0
        }
        val batch = SyncBatch()

        // D6:水位线是**终止边界**(不是起点),Phase 1 只读一次。首次补洞时它是 null ⇒ 不截停,
        // 退化为既有的「某页全已存在 ⇒ break」。
        // Task 5:水位线 = **已见过的最大数值 id** —— 只由「数值 id 行入库成功」推进([observeWatermark]),
        // **不再从表里推导**(删掉的最新行/库里遗留的旧高 id 行都不参与),故本函数收尾不写它。
        val watermark = stats.watermarkId()
        // —— Phase 1(每次必跑):cursor = null,从服务端**最新页**往回翻到「接上水位线」——
        // ⚠️ 绝不能把水位线当 `before_id` 起点:`before_id` 是**排除式**的(服务端只返回 id **严格小于**
        //    它的消息)⇒ 第 1 页会落在本地已有区、立刻「全已存在」break,而冻结期间的新消息
        //    (id > 水位线)永远请求不到。故起点恒为 null,终止靠**页内逐条比较** id ≤ watermark。
        val p1 = runPagePhase(
            baseUrl = baseUrl, token = token, startCursor = null,
            stopAtWatermark = true, watermark = watermark,
            nowMs = now, pagesBefore = pagesBefore, batch = batch,
        )
        // D6:断点是**续传游标**(往更旧翻的起点)。这里在 Phase 1 **之后**重读,而不是本批开始前捕获:
        // id 重置检测命中会清掉旧 id 空间的断点(M-3),重读才能让 Phase 2 不再拿失效游标重扫。
        val pendingResume = stats.resumeCursor()
        if (p1.completed) {
            if (pendingResume != null) {
                // —— Phase 2(仅当本批开始前已有断点):以该游标继续往更旧翻 ——
                val p2 = runPagePhase(
                    baseUrl = baseUrl, token = token, startCursor = pendingResume,
                    stopAtWatermark = false, watermark = watermark,
                    nowMs = now, pagesBefore = pagesBefore, batch = batch,
                )
                if (p2.completed) stats.finishBackfill()
                else p2.nextCursor?.let { stats.setResumeCursor(it, now) }
            } else {
                stats.finishBackfill()
            }
        } else {
            // Phase 1 未补完(页数/令牌桶上限):留断点,本批到此;下次以 Phase 2 继续往更旧翻。
            p1.nextCursor?.let { stats.setResumeCursor(it, now) }
        }

        val inserted = batch.inserted
        val newest = batch.newest
        if (inserted.isNotEmpty()) {
            // R12 F8:补洞多为"回前台瞬间批量补回",按**本批实际入库条数**累加(不能按"最新一条"计 1);
            // 与 handleIncoming 并发(IO vs Main)故用 update 保证原子。
            if (countsAsOfflineBacklog(foreground, msSinceConnected(), RECOVERY_WINDOW_MS, wasAway = outOfForegroundRecovery())) {
                _backlog.update { it + inserted.size }
            }
            // K8 覆盖写保护:逐行走 DAO 事务 `upsertPreservingReminderState`(查旧行 → 合并
            // isRead/提醒状态列 → upsert),与实时路径同一口径,消除与 handleIncoming(Main)的 TOCTOU 竞态。
            inserted.forEach { dao.upsertPreservingReminderState(it) }
            // 水位线推进必须在**落库成功之后**(Task 5 修复轮 I-2):若在写之前推进,进程在两者之间被杀(补洞多发生在冻结恢复/后台,被系统杀是常态)
            // 或写库抛异常 ⇒ 水位线已到 X、库里 0 行 ⇒ 下次 sync 首页第一条 X 即「接上」⇒ 最多 20 页永久漏补。
            // 崩溃方向必须落在「水位线偏低、下次重扫」这一安全侧 ⇒ 只对**实际写入的行**逐行推进。
            inserted.forEach { observeWatermark(it.id) }
            // D6「批次豁免一轮 trim」:本批刚补回的旧消息**不在这里** trim —— 否则「补回 300 条后仍在库、
            // 通知指向的行可打开」不成立(库允许暂时超过 MESSAGES_LIMIT)。交下一次常规 trim
            // (handleIncoming / sendReplyTo 路径的 dao.trimToSize(MESSAGES_LIMIT))按 MESSAGES_LIMIT 收敛。
            reloadMessages()
            onReminderStateChanged()   // T11:补洞批量入库后同样要重算排期
        }

        // 水位线推进**不在收尾做**:每次数值 id 行入库成功时由 [observeWatermark] 就地推进(Task 5)。
        // ⚠️ 绝不能在这里读 `dao.newestNumericId()` 写回 —— 用户刚删掉的最新行会让它**变低**,
        //    库里遗留的旧高 id 行/撞号派生行会让它**变高或失真**,「id 重置」写下的低值就再也失效了。

        // D7②:后台补回的通知分流 —— N>1 只发**批次事件**(宿主弹一条汇总,固定 id);
        // N==1 仍走既有 newMessages 单条通知(行为不变)。两者互斥 ⇒ 同一批**恰好一条**通知,
        // 「抑制该批的 newMessages 单条通知」在这里结构性保证(与事件到达顺序无关)。
        // 前台不弹(shouldEmitNewMessage 门控),未读徽标仍由行级计数驱动(D7①)。
        if (inserted.isNotEmpty() && shouldEmitNewMessage(foreground, DedupAction.NOTIFY)) {
            val newestEntity = newest ?: inserted.last()
            if (inserted.size > 1) {
                _backfillBatches.tryEmit(
                    BackfillBatch(
                        count = inserted.size,
                        topics = inserted.map { it.topic }.distinct(),
                        newest = newestEntity,
                    )
                )
            } else {
                _newMessages.tryEmit(newestEntity)
            }
        }
        NoticeLog.i("SYNC", "history sync done")
        inserted.size
    }

    /** 一次补洞批次的可变状态(Phase 1/2 共享 inserted/newest/pages)。 */
    private class SyncBatch {
        val inserted = mutableListOf<NoticeMessageEntity>()
        var newest: NoticeMessageEntity? = null
        var pages = 0
    }

    /** 一个翻页阶段的结束状态。completed=false ⇒ 走到页数/令牌桶上限,需要断点续传。 */
    private data class PhaseOutcome(val completed: Boolean, val nextCursor: String?)

    /**
     * 跑一个翻页阶段(D6 + Task 5)。
     *
     * 阶段内维护 `effectiveWatermark`(初值 = 入参 [watermark]):**id 重置检测**命中时它被置 null,
     * 之后本阶段一律不截停 —— 这条路径专治「服务端 id 回退后旧水位线把每条都判成已接上」。
     *
     * @param startCursor Phase 1 传 null(从服务端最新页);Phase 2 传断点(往更旧翻)
     * @param stopAtWatermark Phase 1 = true(页内处理到**证据驱动的「已接上」**停止:该行已知且 `id ≤ 水位线`,
     *   且其后本页无未知行;未知行即便 `id ≤ 水位线` 也照常入库 —— 它属于缺口);
     *   Phase 2 = false —— 断点之后的数据本来就比水位线旧,不能再用水位线截停。
     * @param watermark 本阶段开始时的水位线(= 已见过的最大数值 id);null = 还没有见过数值 id。
     */
    private suspend fun runPagePhase(
        baseUrl: String,
        token: String,
        startCursor: String?,
        stopAtWatermark: Boolean,
        watermark: String?,
        nowMs: Long,
        pagesBefore: Int,
        batch: SyncBatch,
    ): PhaseOutcome {
        var cursor = startCursor
        /** 本阶段生效的水位线;**只**在 id 重置检测里被置 null(此后本阶段恒为 null)。 */
        var effectiveWatermark: String? = watermark
        val pageLimit = minOf(
            BACKFILL_MAX_PAGES - batch.pages,
            PAGE_BUDGET_PER_HOUR - pagesBefore - batch.pages,
        )
        if (pageLimit <= 0) return PhaseOutcome(completed = false, nextCursor = cursor)

        for (i in 0 until pageLimit) {
            // 注入实现可能直接抛异常(默认实现自身吞异常返回 null)⇒ 统一兜住,
            // 保持「网络/解析/注入失败一律静默停止」的既有语义(Task 3 用例 #14)。
            val page = try {
                historyFetcher(baseUrl, token, cursor)
            } catch (e: Exception) {
                null
            } ?: return PhaseOutcome(completed = false, nextCursor = cursor)   // 取页失败:保持断点,本次到此
            batch.pages += 1
            stats.recordPages(1, nowMs)   // D1 令牌桶:Phase 1/2 都记数
            if (page.messages.isEmpty()) return PhaseOutcome(completed = true, nextCursor = null)

            // —— id 重置检测(Task 5):只在 Phase 1 的**首页**、处理任何消息之前 ——
            // 服务端 id 回退(存储被清理 / 从旧备份恢复)时,旧水位线会把每条消息都判成「已接上」⇒ 新消息永远补不到。
            // 这是**唯一允许把水位线写低**的地方:收尾不再从表里推导,写下的低值不会被抬回去。
            if (stopAtWatermark && i == 0) {
                val maxPageId = page.messages.mapNotNull { it.id.toLongOrNull() }.maxOrNull()
                val old = effectiveWatermark?.toLongOrNull()
                if (maxPageId != null && old != null && maxPageId < old) {
                    effectiveWatermark = null
                    stats.setWatermarkId(maxPageId.toString())
                    // M-3:断点属于**旧 id 空间**,重置后已无意义;不清掉的话 Phase 2 会拿它把旧区间重扫一遍
                    // (多 1–2 次请求,不影响正确性)。historySync 会在 Phase 1 结束后重读断点(不为 null 才跑 Phase 2)。
                    stats.setResumeCursor(null, nowMs)
                    NoticeLog.i("BACKFILL", "watermark reset from=$old to=$maxPageId")
                }
            }

            var pageAllExist = true
            var reachedBoundary = false
            /** 本页是否出现过**已知证据**(判重 / 非 id-reuse 的墓碑)且 id ≤ 生效水位线的行,且它之后没有任何未知行。 */
            var boundaryJoined = false
            for (m in page.messages) {
                // D6 时间上限:页内倒序,遇早于 now - 7 天即整体停止(后续更旧,超出补洞价值)
                if (m.timestampMs < nowMs - BACKFILL_MAX_AGE_MS) {
                    reachedBoundary = true
                    break
                }
                val fp = fingerprint(m.topic, m.content)
                // 同接收路径:同 id 同指纹(重投递/回灌,D1 id 权威)、已存行是本机发出(isOutgoing,
                // 自发消息的补洞/回环)、或同指纹且 |Δt| ≤ 5s 才算同一条。
                // 跨天同文不再算重复 —— 否则整页会被判成「全已存在」提前 break,补洞永远补不回。
                val sameIdRow = dao.findById(m.id)?.fingerprint == fp
                val existing = dao.nearestByFingerprint(fp, m.timestampMs)
                val duplicate = isSameMessage(
                    sameIdRow, existing?.timestamp, m.timestampMs,
                    existingIsOutgoing = existing?.isOutgoing == true,
                )
                // 「接上」= **证据驱动**(Task 5 修复轮 I-1):只有**这一行已知**(判重命中,或命中墓碑)才算
                // 「回到已知区」;纯数值比较会把「实时消息推进了水位线」误判成已接上(缺口 101..199 永久漏补)。
                val wm = effectiveWatermark
                val atOrBelowWatermark = stopAtWatermark && wm != null && idAtOrBelowWatermark(m.id, wm)
                if (duplicate) {
                    if (atOrBelowWatermark) boundaryJoined = true
                    continue
                }
                // 墓碑过滤(Task 5,与 T4 实时路径共用 [tombstoneHit]):被删的消息不得被补洞补回来。
                // 查询键与写库主键同源(同一个 rowId);命中 id 复用 ⇒ 是另一条消息,放行。
                val rowId = storageId(m.id, dao.existsById(m.id), m.timestampMs)
                val hit = tombstoneHit(rowId, fp)
                if (hit != null) {
                    // 与实时路径同一口径(spec §5):id 维带 id、fp 维不带值;补洞行加 `backfill ` 前缀。
                    NoticeLog.i("TOMBSTONE", TombstoneKeys.logLine(hit, backfill = true))
                    if (hit.kind != TombstoneKeys.KIND_ID_REUSE) {
                        // 被删 ≠ 已存在:整页都删过时不得判成「某页全已存在即停」,否则更旧的缺口永远补不到。
                        pageAllExist = false
                        // 墓碑只证明「这一行我们删过」= 已知证据(fp 维 / id 维同权;id-reuse 是另一条消息,
                        // 已被上面的条件排除 ⇒ 按未知行处理)。
                        if (atOrBelowWatermark) boundaryJoined = true
                        continue
                    }
                }
                // 走到这里 = **未知行**(新消息 / id 复用)。它若落在水位线之下,说明水位线**不代表**「下面都补过」
                // ⇒ 本页先前看到的「已知边界」不能作为已接上的证据,必须继续翻页(这行本身就属于缺口,照常入库)。
                pageAllExist = false
                boundaryJoined = false
                val e = m.toEntity(
                    fp,
                    storageId = rowId,
                    nowMs = nowMs,
                )
                batch.inserted += e
                if (batch.newest == null || e.timestamp > batch.newest!!.timestamp) batch.newest = e
            }
            if (reachedBoundary) return PhaseOutcome(completed = true, nextCursor = null)
            // 接上即停:本页出现过已知证据(id ≤ 水位线),且其**之后不再有未知行** ⇒ 已回到已知区,不再往更旧翻。
            // ⚠ 只有「本行已知」不足以判定接上:实时消息会把水位线推到最新页第一条,而它下面可能还有缺口
            //   (I-1 的形态:首页第一条正是实时收到的 200,101..199 仍未投递)⇒ 必须看它之后是否还有未知行。
            if (boundaryJoined) return PhaseOutcome(completed = true, nextCursor = null)
            if (pageAllExist) return PhaseOutcome(completed = true, nextCursor = null)   // 某页全已存在即停
            cursor = page.nextId ?: return PhaseOutcome(completed = true, nextCursor = null)
        }
        // 页数 / 令牌桶耗尽 ⇒ 未补完,留断点续传
        return PhaseOutcome(completed = false, nextCursor = cursor)
    }

    /**
     * 推进水位线(Task 5):**已见过的最大数值 id**。
     *
     * 只在**数值 id 行入库成功之后**调用(实时路径在 `dao.upsert` 之后;补洞路径在整批
     * `dao.upsertAll` 成功之后,见 I-2);非数值 id(本机发送行 `local-<now>`、无 id 的指纹兜底行、
     * 撞号派生的 `<id>#<ts>`)一律不参与。
     * **只升不降**:`prev == null || n > prev` 才写 —— 这是「删掉本地最新行后水位线被拖低」的根因修复。
     * 唯一允许写低值的地方是 [runPagePhase] 的 id 重置检测(服务端 id 回退)。
     *
     * ⚠ M-1:读-改-写不是天然原子的 —— 补洞在 IO 线程、实时入库在主线程,两边都会调它。
     * [watermarkLock] 只兜**进程内**这一对并发(后写者不得用旧 prev 覆盖更高值);`FreezeStats` 的
     * SharedPreferences 实现在内存里同步可见,故进程内加锁即可,跨进程不适用(本 App 水位线只有这一个进程写)。
     */
    private fun observeWatermark(id: String?) {
        val n = id?.toLongOrNull() ?: return
        synchronized(watermarkLock) {
            val prev = stats.watermarkId()?.toLongOrNull()
            if (prev == null || n > prev) stats.setWatermarkId(n.toString())
        }
    }

    /**
     * 服务端 id 是否不大于水位线。只比较**数值** id(水位线恒为十进制数字,由 [observeWatermark] /
     * 重置检测维护);任一侧不是十进制数字一律 false(保守:不截停)。
     */
    private fun idAtOrBelowWatermark(id: String, watermark: String): Boolean {
        val a = id.toLongOrNull() ?: return false
        val b = watermark.toLongOrNull() ?: return false
        return a <= b
    }

    private fun NoticeMessage.toEntity(
        topic: String,
        isOutgoing: Boolean,
        storageId: String? = null,
        /** 归一后的档位;`null` = 没给/契约外(spec §3.1)。 */
        priority: String? = null,
        /** 未读起点(入库时刻墙钟);本机发出的行恒 0 ⇒ 永不参与提醒。 */
        firstUnreadAtMs: Long = 0,
    ) = NoticeMessageEntity(
        id = storageId ?: (id ?: fingerprint(topic, content)),
        topic = topic,
        title = title,
        content = content,
        timestamp = timestampMs,
        client = client,
        isOutgoing = isOutgoing,
        fingerprint = fingerprint(topic, content),
        priority = priority,
        firstUnreadAtMs = firstUnreadAtMs,
    )

    private suspend fun reloadMessages() {
        _messages.value = dao.recent(MESSAGES_LIMIT)
    }

    /** 单条置读(点开详情)。 */
    suspend fun markRead(id: String) {
        dao.markRead(id)
        reloadMessages()
        onReminderStateChanged()   // T11:读掉后可能没有待到期行了 ⇒ 撤 alarm
    }

    /** 会话置读(进入会话详情)。 */
    suspend fun markTopicRead(topic: String) {
        dao.markTopicRead(topic)
        reloadMessages()
        onReminderStateChanged()
    }
    // ---------------- 重要消息再提醒(Task 9):暴露给检查器的四个转发 ----------------

    /** 到期候选(limit 默认取 [REMINDER_CANDIDATE_LIMIT]:调用点只有一个,不许散写字面量)。 */
    suspend fun dueReminderCandidates(
        nowMs: Long,
        allowed: List<String>,
        firstDelayMs: Long,
        repeatIntervalMs: Long,
        maxReminders: Int,
        limit: Int = REMINDER_CANDIDATE_LIMIT,
    ): List<NoticeMessageEntity> =
        dao.dueReminderCandidates(nowMs, allowed, firstDelayMs, repeatIntervalMs, maxReminders, limit)

    /** 未来最早到期(**排期的唯一来源**)。 */
    suspend fun nextReminderAtMs(
        allowed: List<String>,
        firstDelayMs: Long,
        repeatIntervalMs: Long,
        maxReminders: Int,
    ): Long? = dao.nextReminderAtMs(allowed, firstDelayMs, repeatIntervalMs, maxReminders)

    /** 未读重要行计数(1003 的退场条件)。 */
    suspend fun unreadImportantCount(allowed: List<String>): Int = dao.unreadImportantCount(allowed)

    /** 提醒计数写回(批量 +1 并盖戳)。 */
    suspend fun markReminded(ids: List<String>, nowMs: Long): Int = dao.markReminded(ids, nowMs)

    /**
     * 全部置读。
     * ⚠ D7③ 起**回前台不再自动调用**它(改为打开会话时按 topic 置读);保留为显式 API 与单测使用。
     */
    suspend fun markAllRead() {
        dao.markAllRead()
        reloadMessages()
        onReminderStateChanged()   // 全量置读后可能没有待到期行了 ⇒ 撤 alarm / 撤 1003
    }

    // ---------------- 删除入口(Task 3):写墓碑 + 删行 ----------------
    //
    // 所有删除入口(含 [clearAll])都必须**写墓碑**:删除只发生在本地,服务端并不知道;
    // 只删 `messages` 行的话,下一次实时重投或历史补洞会把同一条消息**重新写回来**。
    // `trimToSize()` 的容量淘汰**不写**墓碑(那是本机自己的容量策略,不是用户意图)。

    /**
     * 删除消息(单条 / 多选):按 [DELETE_BATCH_SIZE] 分批,每批一个 DAO 事务(写墓碑 + 删行)。
     * 返回**实际删除条数**(已不存在的 id 不计数)。
     */
    suspend fun deleteMessages(ids: List<String>): Int {
        val at = nowMs()
        var deleted = 0
        for (batch in ids.chunked(DELETE_BATCH_SIZE)) {
            deleted += dao.deleteWithTombstones(batch, at)
        }
        reloadMessages()
        onReminderStateChanged()   // 删掉未读重要行后可能没有待到期行了 ⇒ 重算 alarm / 1003
        return deleted
    }

    /** 清空某个会话(topic):一个 DAO 事务(写墓碑 + 删行)。返回实际删除条数。 */
    suspend fun clearTopic(topic: String): Int {
        val deleted = dao.clearTopicWithTombstones(topic, nowMs())
        reloadMessages()
        onReminderStateChanged()
        return deleted
    }

    /** 清空全部消息(设置"清空全部消息")。签名不变;内部改为写墓碑,否则补洞会把它整批补回来。 */
    suspend fun clearAll() {
        dao.clearAllWithTombstones(nowMs())
        reloadMessages()
        onReminderStateChanged()   // T11:删空 ⇒ 撤 alarm + 撤 1003
        // D7①:未读徽标由行级计数驱动,删空后 Flow 自然归零,无需在此写计数器。
    }

    companion object {
        const val MESSAGES_LIMIT = 500
        /** 删除分批上限(每批一个 DAO 事务):一次 `IN (…)` 塞太多 id 会撞 SQLite 变量上限/变慢。 */
        const val DELETE_BATCH_SIZE = 500
        const val PAGE_SIZE = 50
        const val HISTORY_SYNC_THROTTLE_MS = 60_000L
        const val HTTP_TIMEOUT_MS = 10_000
        const val PREFS_NAME = "notice_unread"
        const val KEY_UNREAD = "unread"
    }
}

