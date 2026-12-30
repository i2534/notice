# Android 重要消息未读再提醒(声音) — 设计 — inner-source

- 日期:2026-10-17(同日三次迭代:v1 初稿 → v2 日志级别 → v3 三档 → v4 语义档位)
- 状态:**设计初稿 v4,待用户逐条裁定**(§6 的 R2–R8;**R1 的判定口径经用户 2026-10-18 三次裁定收敛为「语义档位:常规 / 重要 / 加急」——载荷写 `extra.priority`,取值 `normal|important|urgent`(兼容中文别名),键名由 `level` 改为 `priority`**,细节留 §3.1 收口);**尚未改动任何代码**。裁定后已另立实施计划 `docs/superpowers/plans/2026-10-18-android-important-message-reminder.md`。
- 关联:
  - 宿主层护栏 `client/AGENTS.md` §11(通知双 channel 与未读口径的历次裁定)
  - 问题台账 `docs/superpowers/notes/2026-09-25-android-render-and-background-notify-open-issues.md`(§2.4 B4 通知无分组摘要、§2.6 B6 通知不定位具体消息、§2.8 B8 权限被拒无引导、§1.12 R12 后台被杀)
  - 代码:`notify/NotificationHelper.kt`、`service/KeepAliveScheduler.kt`、`data/{NoticeMessageEntity,MessageDao,NoticeDatabase,NoticeRepository}.kt`、`ui/{SettingsRows,SettingsAdapter}.kt`
  - 服务端(只读依赖):`server/handlers/webhook.go`、`server/store/store.go`
  - 内核(只读依赖):`core/notice-ffi/src/lib.rs`(extra 透传)、`client/cli/src/send.rs`
- 证据来源:F1–F15 的行号**复核于 2026-10-17**;2026-10-18 的 v2–v4 只改本文档文案,未改动任何被引用文件(同日唯一的代码提交 `1502d1f` 只动 `ui/markdown/*`,与本设计引用的文件不重叠)。**本设计未做任何真机实测**,凡未经实测的都在 §4.3/§5 明确标注。
- 决策方式:需求由用户 2026-10-17 会话提出;三条前提已拍板(见 §2.1);其余待裁定项见 §6。
- 配套(独立,不属本文档范围):「消息详情页正文可复制」按 brainstorming 的 **bounded** 路径在对话内定稿(短设计已提交,等点头),**不写 spec**。

## 0. 摘要

用户需求:**「重要消息长时间未读时,需要有声音提醒」**,且提醒参数**可配置**;「重要」由**发送方在 `extra` 里标记**(用户 2026-10-17 裁定 A 案),**标记口径 = 语义档位「常规 / 重要 / 加急」**(用户 2026-10-18 三次裁定):载荷写 `extra.priority = normal|important|urgent`(另接受中文别名 `常规/重要/加急`;只有三档),客户端按**提醒门槛**判定"算不算重要"(默认 ≥ `important`)。

现状(已核对):新消息**到达那一刻**已经会响(`CH_MESSAGE` = `IMPORTANCE_HIGH` + 每条 `setDefaults(DEFAULT_ALL)`),但**没有任何"未读超时后再提醒"的机制**,也**没有"重要"这个概念**——`messages` 表(DB v2)没有 `extra` 列、没有重要标记列,`extra` 只在 FFI DTO 上透传、**未落库**。

本设计的骨架(最小改动面):

1. **判定**:`extra.priority` → 入库时落成 `priority: String?`(归一值;Room DB **v2→v3** 迁移);"是否重要"由**门槛**算出(`severity(priority) >= severity(门槛)`,默认门槛 `important`),**不落布尔列**;
2. **状态**:同表另增三个提醒状态列(`firstUnreadAtMs` / `remindCount` / `lastRemindAtMs`),**必须落库**(进程会被杀、消息行会被 trim,放内存/prefs 都会失真);
3. **判定纯函数** `shouldRemind(state, nowMs, cfg, tzOffsetMin)`(+ `isQuiet`) —— 与 Android 无关,JVM 直接测;
4. **调度**:**不新增常驻唤醒**,挂在现有 `KeepAliveScheduler` 的 5min alarm / 15min job 的 tick 上 + 入库时排一次一次性 alarm;
5. **通知**:新 channel `notice_reminder`(IMPORTANCE_HIGH,可被用户单独静音)+ 固定 id 1003,与新消息通知(`CH_MESSAGE` / `1001` / `1002`)完全隔离;
6. **设置页**:新增「重要消息提醒」小节(开关 / **提醒门槛** / 首次延迟 / 重复间隔 / 最多次数 / 免打扰)。**通知文案**走 `strings.xml`;**设置页行文案沿用仓里既有做法**(`SettingsRows` 是**无 Context 的纯函数对象**,现有 `displayRows`/`deviceRows` 全部硬编码中文 —— 不为本次单独重构其签名)。

**不改**:新消息到达行为、未读徽标口径(D7① 行级未读)、内核 `core/`、服务端;不引入新依赖;**不承诺准时**(Doze/被杀/权限被拒下的实际到达,见 §4.3/§5)。

## 1. 范围与非目标

**范围**(Android 端 `client/android`;**发送端(CLI / Web)是否同轮由 §6 R5 决定 —— 若做,范围追加 `client/cli`**。注意 F12:CLI 目前不发 `extra` ⇒ 不做发送端时,§4.2 的端到端验收只能**手工注入**载荷):

1. 档位判定与落库:实时路径 + 补洞路径都解析 `extra.priority` 并落 `priority` 列;补洞 DTO 补 `extra` 解析(照 R10b 给 `client` 补字段的同一先例);
2. Room **v2→v3** 迁移(4 个新列,全部带默认值,老数据不动);
3. 提醒判定纯函数 + 提醒检查器接线(独立 requestCode / jobId + 打点 `[REMIND]`);
4. 再提醒通知(新 channel + 固定 id);
5. 设置页「重要消息提醒」小节 + 持久化(新 `ReminderConfigStore`)。

**非目标**:

- **不改**新消息到达时的通知行为(`CH_MESSAGE` 的响铃/震动、`messageNotification`/`summaryNotification` 的 id 与形态);
- **不改**未读口径:`observeUnreadCount()`(`isRead=0 AND isOutgoing=0`)仍是唯一事实来源;不把"重要"引入徽标/未读筛选;
- **不改**内核与服务端:server 的 webhook 已收 `extra` 并透传(`webhook.go:24,230`),`store.Message` 带 `extra,omitempty`(`store.go:47`),`/messages` 用的就是这个结构 ⇒ **无需服务端改动**;
- 不做台账 B4(通知分组/摘要)、B5(常驻通知可点);B6(通知深链具体消息)是否并入见 §6 R6;
- 不修 B8(通知权限被拒无引导)—— 但本设计的验收会覆盖"权限被拒时不崩、仅静默失效";
- 不引入新依赖:`WorkManager` 不在现有依赖里,且现有 `AlarmManager + JobScheduler` 已覆盖同等语义。

## 2. 需求与已核事实

### 2.1 用户口径(逐字)

> ⚠ 下表**含历史裁定**:S6/S7 记录的是口径演进过程,**现行契约以 §3.1 为准**(S6 的 `extra.level` + 阈值、S7 的 `info/warn/error` 均已被取代,保留仅为可追溯)。

| # | 用户原话/裁定 | 本设计的对应 |
|---|---|---|
| S1 | 「android客户端的消息详情页中内容需要可以复制并且重要消息长时间未读时, 需要有声音提醒」 | 本条 = 后半句;前半句(复制)走 bounded 路径另办 |
| S2 | 「1. 都先不升级。」 | 底座不动,本设计不涉及依赖升级 |
| S3 | 「3. A」(重要判定方式) | §3.1:`extra` 由**发送方**标记 |
| S4 | 「4. 可以配置」 | §3.6:设置页可配置(默认值待 R2 裁定) |
| S5 | 「5. 走 brainstorm」 | 本文 = brainstorming 的 architectural 产物(spec),等审 |
| S6 | 「spec 中, 重要级别可以按照log的常见级别来定, 这样更清晰」(2026-10-18) | **v2**:改为 `extra.level` + 阈值判定,布尔 `isImportant` 列取消;**v3**:集合收敛为三档 |
| S7 | 「info/warn/error似乎语义上不太好,改成常规/重要/加急是不是会更好一些?」(2026-10-18) | **v4**:档位语义改为 **常规/重要/加急**;载荷 `priority = normal/important/urgent`(兼容中文别名);键名 `level`→`priority` |

### 2.2 已核事实(全部来自当前工作区,行号可复核)

| # | 事实 | 出处 |
|---|---|---|
| F1 | 新消息**到达即响**:根因是消息 channel `IMPORTANCE_HIGH`、且通知带 `setDefaults(DEFAULT_ALL)`。⚠ 精确口径:本 App `targetSdk=35`,**API 26+ 的响铃/震动由 channel 决定**,`setDefaults()`/`setPriority()` 在该 API 段被系统忽略(Android 文档语义,**未在本机实测**)⇒ "再提醒能响"的真正保证是**新 channel 的 importance**,不是 `setDefaults` | `notify/NotificationHelper.kt:59-65`、`:117`、`:163` |
| F2 | 前台服务常驻通知是 `IMPORTANCE_LOW` + `setSilent(true)`,与消息通知隔离 | `NotificationHelper.kt:53-58`、`:80` |
| F3 | 现有通知 id:`NOTIFICATION_ID_SERVICE=1001`、`NOTIFICATION_ID_SUMMARY=1002`(后台批量补回 N>1 的汇总);`clearMessage()` 只取消登记过的 id | `NotificationHelper.kt:34,41,47,169-176` |
| F4 | **channel 的 importance/声音在创建后 App 侧不可修改**(只能新建 channel id;但用户仍可在系统设置里改该 channel 的行为) | 台账 §2.8 尾注(B8) |
| F5 | 未读权威口径 = 行级计数 `isRead=0 AND isOutgoing=0`,`NoticeRepository.unread` 直接暴露该 Flow | `MessageDao.observeUnreadCount()`、`NoticeRepository.kt:299` |
| F6 | 置读只发生在**打开会话/打开详情**:`markTopicRead(topic)` / `markRead(id)`;回前台**不再**全量置读(D7③) | `NoticeRepository.kt:873-883` |
| F7 | `messages` 表为 Room **DB v2**,字段 `id/topic/title/content/timestamp/client/isOutgoing/isRead/fingerprint`;**无 extra 列、无重要标记**;已有 `MIGRATION_1_2` 先例 | `NoticeMessageEntity.kt:16-27`、`NoticeDatabase.kt:14,21` |
| F8 | `extra` 在 FFI 面是 `Map<String,String>`(嵌套值已序列化成 JSON 字符串);**实时路径拿得到** | `core/notice-ffi/src/lib.rs:45`、`core/notice-ffi/src/dto.rs:12-25` |
| F9 | **补洞路径拿不到 `extra`**:`HistoryMessage` 只有 `client`(R10b 补的),`parseHistoryPage` 不解析 `extra`(服务端其实**有**返回) | `NoticeRepository.kt:166-173`、`:204-217`、`:231-240` |
| F10 | 服务端 webhook 接受 `extra`(任意 JSON)并透传落库/发布 | `server/handlers/webhook.go:24,230` |
| F11 | `/messages` 返回的是 `store.Message`,带 `extra,omitempty` ⇒ **补洞只要客户端补解析就能拿到** | `server/store/store.go:42-50` |
| F12 | **CLI 目前不发送 `extra`**(注释明确:"timestamp/extra 由 server 注入,CLI 不传") | `client/cli/src/send.rs:43` |
| F13 | 调度底座:`KeepAliveScheduler` 已有「5min 一次性 alarm(精确 `setExactAndAllowWhileIdle` / 无权限降级 `setAndAllowWhileIdle`)」+「15min `setPersisted(true)` JobScheduler job」;requestCode `0x4B41`、jobId `0x4B42` | `service/KeepAliveScheduler.kt:68,137,181-184,297-315` |
| F14 | 消息行会被 `trimToSize(MESSAGES_LIMIT=500)` 淘汰(补洞批次豁免一轮) | `NoticeRepository.kt:499,546,558,893` |
| F15 | 系统级约束:深 Doze 下 alarm 单次推迟 **+240s(实测)**;HyperOS 冻结/杀进程(**台账 §4:649 明确"被系统强杀"是**推断**、终止原因未判定**,本设计只按"可能被冻结/被杀"计提);通知权限被拒后无引导(已登记 B8) | 台账 §1.12/§2.8/§4:649 |

## 3. 设计

### 3.1 「重要」如何判定与落库

**跨端约定**(口径经用户 2026-10-18 三次裁定收敛为**语义档位**;细节待 R1 收口):发送方在 webhook 载荷里写 `extra.priority`,取值**只有三个** —— **载荷主值用语言无关的 ASCII token,中文只出现在 UI 与文档**(中文别名同样接受):

| 档位 | 载荷主值 | 中文别名 | 严重度 | 说明 |
|---|---|---|---|---|
| 常规 | `normal` | `常规` | 0 | 常规通知(缺省级) |
| 重要 | `important` | `重要` | 1 | **默认门槛**:重要及以上才提醒 |
| 加急 | `urgent` | `加急` | 2 | 最高档 |

```json
{"topic":"notice/alert","title":"磁盘 92%","content":"...","extra":{"priority":"important"}}
```

判定纯函数(唯一落点;大小写/空白都归一):

```kotlin
/** 解析结果:能区分"没给 / 给了合法值 / 给了契约外的值",并带回 raw 供调用点打点(**纯函数不依赖日志**)。 */
sealed interface PriorityParse {
    data object Absent : PriorityParse
    data class Known(val priority: Priority) : PriorityParse
    data class Unknown(val raw: String) : PriorityParse
}

/** 去空白 + 大小写不敏感;认主值 normal/important/urgent **与中文别名 常规/重要/加急**;缺键/空值 ⇒ Absent,其它 ⇒ Unknown。 */
fun parsePriority(raw: String?): PriorityParse

/** 便捷读法(供判定纯函数用)。 */
fun priorityOf(extra: Map<String, String>): Priority? =
    (parsePriority(extra["priority"]) as? PriorityParse.Known)?.priority

/** 严重度序:常规 0 / 重要 1 / 加急 2(只有三档,见 §3.1 表)。 */
fun severityOf(p: Priority): Int

/** 门槛判定:未提供/契约外值 ⇒ **false(绝不误报)**;命中才算"该提醒"。 */
fun meetsReminderThreshold(priority: Priority?, threshold: Priority): Boolean =
    priority != null && severityOf(priority) >= severityOf(threshold)
```

`PriorityParse.Unknown(raw)` 的**打点只能在调用点**做(纯函数不碰 `NoticeLog`):入库路径见到 `Unknown` 就记 `[REMIND] unknown priority=<raw>`、落 `priority=null`(⇒ 不提醒)。

两条入库路径都必须解析:

- **实时路径**(MQTT 收到):`NoticeRepository.handleIncoming` 拿得到 `NtNoticeMessage.extra`(F8);
- **补洞路径**(HTTP `/messages`):必须给 `HistoryMessage` 增 `extra: Map<String, String>` 并在 `parseHistoryPage` 解析、`toEntity` 透传(**与 R10b 给 `client` 补字段完全同款**;服务端已返回该键,F11)。若不做这一步,补洞进来的 `important/urgent` 消息会被当成「无档位」 —— 与 R10b 的「存量差异」同类,spec 必须写明。
- **值归一的唯一契约**(两条路径必须一致,否则 `priorityOf` 的输入形态会漂移):实时路径经内核 `notice-ffi/src/dto.rs:12-25`,**标量取字符串、嵌套对象/数组序列化成 JSON 文本**;补洞路径从 `org.json` 解析,同样**只取标量并 `toString()`,对象/数组序列化为 JSON 文本**。`parsePriority` 只认三档主值/中文别名,任何其它形态(含 JSON 文本)⇒ `Unknown` + 打点。

**为什么用"档位字段"而不是布尔 `important=true`**:

1. 档位保留发送方的**程度信息**:同一条通路既能表达"常规通知"也能表达"加急";布尔把"有多重要"压成一个 bit,信息在入口就丢了;
2. 一个档位字段同时支持"只提醒加急""常规也要提醒"这类偏好(门槛可配),不必再加字段;
3. **门槛改变时老消息的判定自动跟随** —— 布尔列做不到(改了还得回填历史行);
4. 档位是**单调序**,判定退化成纯比较,可完整单测。

**未知/缺失的处置**(待 R1 收口):缺键 ⇒ `null`,永不提醒;**契约外的值**(旧命名 `"info"/"warn"/"error"`、`"fatal"/"critical"` 等别名,或拼写错 `"importnat"`)⇒ 同样按 `null` 处理,并打一行 `[REMIND] unknown priority=<raw>`(**不静默吞,也不升格成 important** —— 宁可漏报不误报)。

**重投递改判**(待 R1 收口):同 id 走 REPLACE upsert ⇒ `priority` **跟随最新载荷**(升/降档都跟随,降档后不再提醒)。

**但 REPLACE 语义必须显式防住**(评审 #3,已复核):`MessageDao.upsert` 是 `@Insert(onConflict = REPLACE)`(删+插),而 `toEntity` 不设 `isRead` 与新列 ⇒ **任何被放行的同 id 重写**都会把 `isRead` 重置为未读、`firstUnreadAtMs` 重新起算、`remindCount` 归零(已读消息会再响)。
现状的防线是**判重先 SKIP**:已核 `handleIncoming` —— 同 id 同指纹(`sameIdRow`)⇒ `DedupAction.SKIP`,根本到不了 upsert;id 冲突走派生主键 `<id>#<ts>` 也不覆盖原行 ⇒ **当前不是已存在的 bug**。但这条防线**很脆**(补洞批量 `upsertAll`、未来的回环/重放路径都可能绕开)。故设计**必须**:
1. 补守卫用例:同 id 重投递(判重放行)后 `isRead`/`firstUnreadAtMs`/`remindCount`/`lastRemindAtMs` **逐项不变**;
2. 若实现选择在补洞/回环路径 `upsert` 已存在的行,必须先读旧行**合并**这 4 列(而不是整行覆盖);
3. 登记为风险 **K8**(§5)。

### 3.2 提醒状态:为什么必须落库

`messages` 表新增 4 列(1 个档位列 + 3 个提醒状态列):

| 列 | 类型/默认 | 语义 |
|---|---|---|
| `priority` | `String?`,默认 `null` | 发送方给的档位**归一值**(`normal`/`important`/`urgent`;中文别名也归一成主值);**不存"是否重要"** —— 那是门槛算出来的 |
| `firstUnreadAtMs` | `Long`,默认 `0` | **入库且未读**的起点(墙钟 ms);`0` = 无 |
| `remindCount` | `Int`,默认 `0` | 已发出的再提醒次数 |
| `lastRemindAtMs` | `Long`,默认 `0` | 上次再提醒的墙钟 ms |

**Room 落地约束(必须,否则 K3 直接兑现)**:4 个新列里 `firstUnreadAtMs`/`remindCount`/`lastRemindAtMs` 是 **NOT NULL**:SQLite 的 `ALTER TABLE ADD COLUMN` 要求非空列带 `DEFAULT`,而 Room 2.6.1 会**逐字比对**实体注解与迁移后的实际 schema ⇒ 这三个列必须在实体上写 `@ColumnInfo(defaultValue = "0")`,迁移 SQL 写成 `ALTER TABLE messages ADD COLUMN <col> INTEGER NOT NULL DEFAULT 0`(与现有 `isRead` 的"注解 + 迁移成对"写法完全一致:`NoticeMessageEntity.kt:25` / `NoticeDatabase.kt:23`);`priority` 可空,无需默认值。任一处不对齐都会在**打开数据库时**抛 `IllegalStateException: Migration didn't properly handle ...`。

三条硬理由(任一不满足设计即错):

1. **进程会被杀**(台账 R12 实证):提醒状态放内存 = 重启后全部丢失;
2. **消息行会被淘汰**(F14):状态必须与**行**同生命周期 ⇒ 放同一张表,随行删除;
3. **`firstUnreadAtMs` 必须在入库时记**:若等"提醒检查器第一次看见它"才记,那么进程被杀的那段时间就会被算成"刚未读",未读时长被静默重置 —— 与 D1「两个时钟」同款教训,故用**入库时刻**作起点,不做推测。

### 3.3 判定纯函数(可 JVM 直测,不碰 Android)

```kotlin
data class ReminderConfig(
    val enabled: Boolean,
    val priorityThreshold: Priority, // 默认 IMPORTANT:该档位及以上才算「重要」
    val firstDelayMs: Long,     // 首次提醒:未读满多久
    val repeatIntervalMs: Long, // 两次提醒之间至少间隔
    val maxReminders: Int,      // 上限(待 R2:0 表示不限?)
    val quietStartMin: Int,     // 免打扰起点(当日第几分钟;未启用为 -1)
    val quietEndMin: Int,
)

data class ReminderState(
    val priority: Priority?, val isRead: Boolean, val isOutgoing: Boolean,
    val firstUnreadAtMs: Long, val remindCount: Int, val lastRemindAtMs: Long,
)

enum class ReminderAction { NONE, FIRST, REPEAT }

/** 免打扰判定(纯函数,与 shouldRemind 同一处实现,避免调用方各写一份)。tzOffsetMin = 设备当前时区偏移(分钟)。 */
fun isQuiet(nowMs: Long, cfg: ReminderConfig, tzOffsetMin: Int): Boolean

fun shouldRemind(state: ReminderState, nowMs: Long, cfg: ReminderConfig, tzOffsetMin: Int): ReminderAction
```

判定顺序(短路,顺序即语义):`enabled` → `priority==null` 或 `severity(priority) < severity(cfg.priorityThreshold)`(契约外值归一为 null,同此路) → 已读/本机发出 → `firstUnreadAtMs<=0` 或 `now<firstUnreadAtMs`(时钟回拨,按未到处理) → 免打扰 → 次数用尽 → 首次/重复。

**免打扰不消耗次数**(语义硬约束,实现极易搞错):命中免打扰时返回 `NONE`,**不递增 `remindCount`、不写 `lastRemindAtMs`** —— 免打扰只是"现在不响",不是"这次机会作废";出免打扰后按原 due 在下一次 tick(≤5min)补响一次(若已达 `maxReminders` 则不再响)。

边界用例(§4.1 全部要有用例):阈值减 1ms、恰好命中、`remindCount == maxReminders`、`maxReminders=1`、免打扰跨零点(`start>end`)、`start==end`(待 R3)、时钟回拨、`firstUnreadAtMs=0`(历史行);**档位边界**:门槛上一档/下一档各一例(`important` 门槛下 `normal` vs `important`)、`priority=null`、契约外值(旧命名 `"warn"`/`"fatal"`/拼写错 归一为 null 后不提醒)。

### 3.4 调度:挂在既有唤醒路径上,不新增常驻唤醒

- **新增独立标识**:只加 alarm requestCode `0x5245`("RE"),沿用 `KeepAliveScheduler` 的「精确优先、无权限降级 `setAndAllowWhileIdle`」两路写法(F13)。**不新注册 job**:检查搭在既有 15min job(`0x4B42`)的 tick 上;`0x5246` 仅为将来"独立的提醒 job"预留,本轮不使用。
- **调度不变量(必须实现,否则会自伤)**:
  ① 维护 `nextCheckAtMs` = 全部候选 due 的最小值;**入库时只在"尚未排"或"新 due 比已排的更早"时才重排**一次性 alarm(否则每条新消息都把已排的更早闹钟推后)。`nextCheckAtMs` 是**进程内内存态** —— `AlarmManager` 没有"读当前 pending 的 `triggerAtMs`"的公开 API,不要试图去读;进程重建后重排是幂等的(见⑤);
  ② **设置变更**(开关/门槛/首次延迟/免打扰)以及"候选被读掉/删掉/降到门槛下"之后,都要**重排或取消** alarm;重算后**没有任何待到期行 ⇒ `cancel` alarm 且 `cancel(1003)`**(否则读掉/删光之后还挂着一条永不触发的 alarm);
  ③ 开关关闭 ⇒ 立即 `cancel` 提醒 alarm 且 `cancel(1003)`;
  ④ 提醒 alarm **只做一次到点检查,不自我续排**(重复提醒由下一次检查按 `repeatIntervalMs` 决定),避免闹钟堆积;
  ⑤ **开机 / 进程重建后必须恢复**:alarm 不跨重启(`force-stop` 也会清),`nextCheckAtMs` 又是内存态 ⇒ `NoticeService` 的启动路径(含 `BootReceiver` 拉起的冷启动)与 watchdog 任一入口进入时,都要按 DB **重算最早 due 并重排一次**;因为单次检查幂等(见⑥)且只按 DB 时间谓词判定,重复重排不会造成重复响铃;
  ⑥ **检查器必须单飞**:照 `KeepAliveScheduler.probing` 的 `AtomicBoolean.compareAndSet` 先例(`KeepAliveScheduler.kt:250`),**"读候选 → 逐行 `remindCount+1` → post 1003"必须在一个互斥段内**;否则 7 个触发源(一次性 alarm / 5min alarm / 15min job / NetworkCallback / Doze receiver / ON_START / 10s 心跳)并发会双自增、双响;与 `markRead` 的竞态按"进互斥段后重新读一次 DB 为准"处理;
  ⑦ **检查限流**:两次检查间隔 < `60s` 直接跳过并打点 `skip=throttled` —— 触发源里 `NetworkCallback`(onAvailable/onLost,`KeepAliveScheduler.kt:176-177`)与 Doze 变化可能**远密于 5min**,不加限流会变成"网络一抖就查一次库";
  ⑧ **检查器是进程内单例**(`NoticeApp` 持有,三个入口共用):`AtomicBoolean` 单飞与 60s 限流都是**实例态**,各入口各 `new` 一个会让两者同时失效(并让单飞用例假绿);
- **两个触发点**:① 上述一次性 alarm 到点;② 检查器在现有 5min alarm / 15min job 的 tick 里被顺带调用(成本可忽略:一条 SQL + 纯计算 + 必要时写回计数/发一条通知,见 §3.5)。注意 15min job 的 `BACKFILL_ONLY` 分支**不经过** `handleKeepAlive`(F15,是前台服务被拒时的常见路径)⇒ 该路径靠 ON_START 与一次性 alarm 兜住,**不承诺"每 15 分钟必查一次"**;
- **两个谓词必须分清**(混用会导致 1003 永不退场、或反复扫迁移后的老行):
  - **到期候选**(决定"响不响"):`isRead=0 AND isOutgoing=0 AND priority IS NOT NULL [AND priority IN (门槛及以上)] AND firstUnreadAtMs > 0 AND (maxReminders <= 0 OR remindCount < maxReminders) AND (now-firstUnreadAtMs >= firstDelayMs) AND (remindCount=0 OR now-lastRemindAtMs >= repeatIntervalMs)` —— `firstUnreadAtMs > 0` 是**必须**的:迁移后的老行该列为 0,不排除就会被反复扫到;`maxReminders = 0` 表示**不限次数**(见 R2),写成 `remindCount < :maxReminders` 会让"不限"静默全灭;
  - **未读重要行**(决定"1003 退不退场"):只按 `isRead=0 AND isOutgoing=0 AND priority IS NOT NULL [AND priority IN (...)]`,**不含**次数/时间谓词 —— 否则"次数已用尽但仍未读"的行会让退场条件永远不成立;
  - **未来最早到期**(决定"下一次 alarm 排在哪",排期唯一来源):同"到期候选"的 WHERE 但**去掉时间谓词**,取 `MIN(CASE WHEN remindCount = 0 THEN firstUnreadAtMs + firstDelayMs ELSE lastRemindAtMs + repeatIntervalMs END)` —— 刚入库、还没到期的消息**不在**到期候选里,只有这条能给出它的排期时刻;
  - 三条都走**一条 SQL**(门槛展开成 `IN` 集合;门槛=常规时省略 `IN`),不整表读出再在 Kotlin 里过滤。
- **打点**(批内可混合 FIRST/REPEAT,口径写死):`[REMIND] due=<到期候选数> fire=first:<a>,repeat:<b> post=<0|1> next=<ms> quiet=<bool> skip=<threshold|maxed|notdue|quiet|throttled|notify_failed>`(走既有 `NoticeLog` → logcat + 环形文件;`LogParser` 无 tag 白名单,无需改解析器);
- **不做**:不注册新的常驻广播/前台服务,不新增周期性 job 类型 —— 避免与厂家省电/冻结策略正面对抗(与 R12 的结论一致)。

### 3.5 通知:新 channel + 固定 id

- channel `notice_reminder`,名「重要消息提醒」,`IMPORTANCE_HIGH`,`description` 说明"重要消息长时间未读时的再次提醒";**与 `CH_MESSAGE` 分开**的用户价值 = 用户可单独静音"再提醒"而保留新消息通知;代价是设置项更多(F4:channel 一旦建好不可改 —— 将来要改声音/重要性只能**新建** `notice_reminder_v2`,本轮仍用 `notice_reminder`);
- 固定 id `1003`(与 1001/1002 隔离);**不登记进 `activeMessageIds`** —— 该集合的唯一消费者是 `clearMessage()`,而它被 `NoticeService` 的 ON_START **无条件**调用(全仓唯一调用点 `NoticeService.kt:63`):一旦登记,1003 会在每次回前台被清掉,正是下条要避免的"清掉又弹回";1003 的退场**只**由检查器负责;
- **聚合语义**:一次检查把**所有到期行**合并成**一条** 1003 通知(只响一次),并把这批行各自 `remindCount+1`、`lastRemindAtMs=now`;**未到期的候选行既不计入也不消耗次数**;
- 文案口径见 §6 R7(当前建议:标题「N 条重要消息未读」+ 会话名/标题列表,最多 3 条 + 「等」,复用 `summaryText` 的同款口径);`setNumber(未读)`、`setAutoCancel(true)`、`setDefaults(DEFAULT_ALL)`;
- **1003 的退场**由**检查器**负责:**"未读重要行"为空**(全已读/已删/已降到门槛下;注意**不含**"次数用尽"这一条)或开关关闭时 `cancel(1003)`;**不接** `clearMessage()` 的"回前台即清"路径 —— D7③ 之后回前台不再置读,若在那里清通知,会出现"通知没了但其实一条都没读"的不一致,且下一次 tick 会再弹(反复);
- 点击行为见 R6(默认:进 `MainActivity`,与现有消息通知同款);
- ⚠ **前台时是否也响**见 R4(默认建议:响 —— 用户就在看别的页面时,声音仍是"提醒"的主要通道);
- ⚠ **"已见但未读"缺口**(评审 #7,需裁定):D7③ 之后置读只发生在 `openConversation`/`openMessage` 那一刻(`NoticeViewModel.kt:94-95`),**没有"会话可见期间新到达即置读"的接线** ⇒ 用户正开着某会话时到达的重要消息,15 分钟后**照样会响**。两条路:**(a)** 当前可见会话的新到达消息按"已见"置读(与"打开会话即置读"同口径,顺带不涨角标,推荐);**(b)** 接受该代价并写进文档。见 §6 **R9**。

### 3.6 设置页:可配置项

位置:设备组之后、关于之前;行模型走纯函数 `SettingsRows.*`(U2 的既定做法),分段/开关行沿用现有 `SettingsRow` 类型。

| 项 | 默认(待 R2) | 可选值 |
|---|---|---|
| 重要消息提醒(开关) | 开 | 开 / 关 |
| 提醒门槛 | 重要 | 常规 / 重要 / 加急 三档(与发送侧档位**一一对应**;选「常规」= 三档都提醒,选「加急」= 只提醒加急) |
| 首次提醒延迟 | 15 分钟 | 5 / 15 / 30 / 60 分钟 |
| 重复间隔 | 30 分钟 | 15 / 30 / 60 / 120 分钟 |
| 最多提醒次数 | 3 次 | 1 / 3 / 5 / 不限 |
| 免打扰时段 | 关(待 R3) | 关 / 22:00–08:00 / 自定义起止 |

- 持久化:新 `ReminderConfigStore`(SharedPreferences,非敏感),**不塞进 `NoticeConfigStore`**(那是连接配置,含加密 token,职责不同);
- **通知文案全部走 `strings.xml`**:台账 B7 已点出通知文案硬编码问题,本次不得再新增硬编码(设置页行按上条沿用既有硬编码做法);
- 每项改动立即生效(检查器每次读 store,不做内存缓存)。

### 3.7 与既有机制的边界(不得越界)

1. 只**读**未读口径,不写 `isRead`;D7③「回前台不全量置读、按会话置读」不动。**唯一例外**:R9 若裁定为"会话可见期间到达即置读",则由**计划 Task 15** 在入库那一刻写 `isRead`(等价于用户当场看到),其余路径一律不写;
2. 不覆盖/不复用 1001/1002;新 id 1003 独立;
3. 不改变 `markRead`/`markTopicRead` 语义:用户读掉 ⇒ 候选自然为空 ⇒ **由检查器**取消 1003 且不再提醒,并按不变量②**取消 alarm**(通知与闹钟的退场都挂在检查器/重算路径上,不挂在回前台路径;见 §3.5);
4. 不修改 `NotificationHelper` 现有两个方法的行为(只新增第三个方法与第三个 channel);
5. 迁移失败不得走 destructive 回退(`fallbackToDestructiveMigration`)—— 会丢用户消息。

## 4. 验收

### 4.1 JVM(纯函数 + 迁移 + 解析)

- `shouldRemind` 用例矩阵 ≥ 12 条(§3.3 的全部边界);
- `parsePriority`/`priorityOf`/`severityOf`/`meetsReminderThreshold`:`priorityOf` 返回 null 的两种情形必须可区分(缺键/空值 = `Absent` vs 契约外 = `Unknown(raw)`、且 raw 原样带回);`IMPORTANT`/` important `/`urgent`/**中文别名 `重要`/`加急`** → 命中;`normal`/`常规` 在默认门槛(`important`)下 → 不命中;缺键/`""`/契约外(`"info"`/`"warn"`/`"error"`/`"fatal"`/`"critical"`/`"importnat"`)→ `null` 且**不提醒**;
- **档位边界**:门槛上一档与下一档各一例;门槛由「重要」改「加急」时,同一批老消息的判定自动跟随(证明"不落布尔列"的收益);
- Room **v2→v3** 迁移:**用真实的 v2 库**(或按 v2 schema 建库)打开并断言 Room **schema 校验通过**(它会逐字比对 `@ColumnInfo(defaultValue)`)、老行保留、4 个新列取默认值(沿用 `MIGRATION_1_2` 的测试风格);
- 补洞解析:含 extra / 缺 extra / extra 非对象 / 嵌套对象 四例;
- 接线守卫:入库时写 `firstUnreadAtMs`、提醒后 `remindCount/lastRemindAtMs` 递增(用**可注入时钟**;禁止在测试里用真实 `System.currentTimeMillis()` 做判定);
- **免打扰语义**:命中免打扰 ⇒ 返回 `NONE` 且 `remindCount`/`lastRemindAtMs` **原值不变**(用例钉死,防止"免打扰把次数吃掉");
- **补洞链路归一**:`/messages` 返回 `extra={"priority":"重要"}` ⇒ 落库 `priority="important"`(整链一例,不只测 `priorityOf`);
- **取消/重排接线**(可注入 alarm 与 Notification 接缝):**未读重要行为空** ⇒ `cancel(1003)`(注意:次数用尽但未读时**不**取消);已有更早 pending alarm 时新消息入库**不重排**;开关关闭 ⇒ `cancel` alarm + `cancel(1003)`;**进程/开机重建 ⇒ 按 DB 重排一次**(§3.4⑤);**并发**:两个触发源同时进检查器 ⇒ 只响一次、每行只 +1(§3.4⑥);
- **重投递保状态**(K8):同 id 重投递(判重放行)后 `isRead`/`firstUnreadAtMs`/`remindCount`/`lastRemindAtMs` **逐项不变**。

### 4.2 真机(**需授权**;本设计尚未执行)

1. 注入一条 `extra.priority="important"` 的消息(默认门槛下命中)→ 熄屏/退后台 → 超过首延迟 → **听到提醒音**且通知栏出现 id 1003(⚠ 前置:先看 `canScheduleExactAlarms()`;本 App 只声明 `SCHEDULE_EXACT_ALARM`、未声明 `USE_EXACT_ALARM`,无权限时走 `setAndAllowWhileIdle`,**Doze 下到点会推迟** ⇒ 该步只断言"最终响了、1003 存在",**不断言秒级准时**;时延归 §4.3);
2. 打开该会话 → 不再响(也不再有新 1003);
3. 设置页改「首次延迟」→ 行为随之改变,**并核对 alarm 已重排**(logcat `[REMIND] next=` 的值随之变化,对应 §3.4 的调度不变量②);
4. 免打扰时段内不响;
5. **进程被杀**(`input keyevent KEYCODE_HOME` 退后台 → `adb shell am kill com.notice.android` → `ps -A | grep notice` 确认进程已无;**不要用 `am force-stop`**,且注意 `am kill` 对前台进程无效、必须先退后台:它会清掉本 App 的 alarm/job 并把包置为 stopped 状态,"不提醒"属系统语义而非缺陷)→ 到点仍能提醒(证明状态落库生效);另**登记边界**:`am force-stop` / 系统强制停止后,到下次用户手动打开 App 前不会提醒。
6. 低于门槛的消息(`extra.priority="normal"`)与无档位的消息(`extra` 缺键)全程不产生任何 1003;把门槛改成「常规」后,前者开始提醒(证明门槛生效);
7. **通知权限被拒**(API 33+ 拒绝 `POST_NOTIFICATIONS`):**不崩**、无 1003、logcat 有一行明确记录;到系统设置里授予后,下一条到期的提醒恢复正常 —— 兑现 §1「非目标」里"不崩、仅静默失效"的承诺(完整权限模型在 §4.3 仍标**未验证**)。

### 4.3 未验证项(必须如实标注,不得写成"已支持")

- Doze 下提醒的**实际延迟**(可复用 R12 的实测口径:单次推迟 +240s 量级);
- HyperOS 冻结/杀进程后,**alarm 是否还能到点**(R12 未定论);
- 通知权限被拒时(台账 B8 未修)的完整路径 —— 本设计只保证"不崩、静默失效";
- 用户设备上的电池白名单/省电策略对提醒时延的影响;
- 生产 Doze 下首延迟的实际到达时刻分布(需长期观测,本轮不做)。

## 5. 风险

| # | 风险 | 处理 |
|---|---|---|
| K1 | channel 不可变(F4):将来改声音/重要性只能新建 id | 预留命名规则 `notice_reminder_v2`;spec 已写明 |
| K2 | 重复响铃骚扰 | 两条防线:① **每条消息**最多提醒 `maxReminders` 次;② **同一时刻到期的多条消息合并成一条通知**(只响一次,见 §3.5 聚合语义);免打扰可选 |
| K3 | **DB v2→v3 迁移失败 = 消息库不可用** | 仅用 Room `Migration`(禁 destructive);**三个非空列必须 `@ColumnInfo(defaultValue="0")` 与迁移 SQL 逐字对齐**(§3.2);用例须用**真实 v2 老库**打开并断言 schema 校验通过;上线前在真机上用真实老库装一次 |
| K4 | `trimToSize(500)` 淘汰重要未读行 ⇒ 不再提醒 | 可接受,登记在案;不做"重要行免疫淘汰"(会涨库) |
| K5 | 时钟回拨/跨时区免打扰 | 纯函数 + 用例钉住;回拨按"未到"处理 |
| K6 | 与厂家省电策略的对抗 | 明确不做常驻唤醒,只搭现有 tick(§3.4) |
| K8 | **REPLACE 语义下重投递会重置 `isRead`/提醒状态**(§3.1):现状靠判重 SKIP 保护,但保护面脆(补洞批量/未来重放路径) | 守卫用例钉"重投递后 4 列不变";任何 `upsert` 已存在行的路径必须先读旧行合并这 4 列 |
| K7 | 发送方给了**契约外的值**(旧命名 `info/warn/error`、`fatal/critical` 之类别名、拼写错)⇒ 该消息永不提醒 | 按 `null` 处理并打 `[REMIND] unknown priority=<raw>`(**不升格成 important**:宁可漏报不误报);文档与设置页写明支持集合 = `normal/important/urgent`;**待 R1 定**:旧命名要不要别名映射(`info→normal`/`warn→important`/`error→urgent`) |

## 6. 决策裁定(待用户逐条拍板)

| # | 决策点 | 我的建议(可改) |
|---|---|---|
| R1 | 档位口径收口:键名(`priority`?)、**载荷值形态**(ASCII 主值 + 中文别名,还是直接用中文)、**默认门槛**(重要?)、契约外值是否把旧命名 `info/warn/error` 别名映射、重投递改判 | 键 `priority`;主值 `normal/important/urgent` + 中文别名;默认门槛「重要」;契约外 ⇒ 当无档位 + 打点(不别名);**跟随最新** |
| R2 | 开关默认值 + **门槛默认** + 其余四个默认数值;`0` 是否表示"不限次数" | 开 / 门槛「重要」/ 15 分钟 / 30 分钟 / 3 次(`0`=不限,仅内部语义) |
| R3 | 免打扰是否要;要的话默认时段;`start==end` 语义 | 要功能、默认关;`start==end` 视为"不启用" |
| R4 | 用户正在前台时是否也响 | **也响** |
| R5 | 本轮是否同时改**发送端**(CLI `--priority important` / Web 发送面板选档位) | 建议同轮做 CLI(小改),Web 另议 |
| R6 | 再提醒通知点击是否**深链到具体消息**(即台账 B6 是否并入) | 建议并入(否则点开只到列表,用户仍要自己找) |
| R7 | 通知文案最终口径 | 「N 条重要消息未读」+ 会话名列表(最多 3 + 「等」);若同批含加急,是否单独标出 |
| R8 | 三档**只影响"是否提醒"**,还是也影响"**怎么**提醒"(加急:响更久/单独 channel/免打扰可否穿透) | 本期只影响"是否";"怎么提醒"另立 —— 否则又要新建 channel(见 K1) |
| R9 | **"已见未读"口径**:用户正开着某会话时**新到达**的重要消息要不要按"已见"置读(否则 15 分钟后照样响) | 建议 **(a) 会话可见期间到达即置读**(与"打开会话即置读"同口径、顺带不涨角标);不做则登记为已知代价 |

## 附录 A. 复核命令(本设计引用的每一处事实)

```bash
cd /home/lan/workspace/rust/simple-notice
# F1–F4 通知与 channel
sed -n '50,66p;109,121p;156,167p' client/android/app/src/main/java/com/notice/android/notify/NotificationHelper.kt
# F5–F6 未读口径与置读
grep -n "observeUnreadCount\|val unread\|suspend fun markRead\|suspend fun markTopicRead" -A3 \
  client/android/app/src/main/java/com/notice/android/data/MessageDao.kt \
  client/android/app/src/main/java/com/notice/android/data/NoticeRepository.kt
# F7 表结构与迁移
sed -n '14,30p' client/android/app/src/main/java/com/notice/android/data/NoticeDatabase.kt
grep -n "isRead\|fingerprint" client/android/app/src/main/java/com/notice/android/data/NoticeMessageEntity.kt
# F8 extra 透传(内核)
grep -n "extra" core/notice-ffi/src/lib.rs core/notice-ffi/src/dto.rs
# F9 补洞 DTO(缺 extra)
sed -n '166,173p;204,217p;231,240p' client/android/app/src/main/java/com/notice/android/data/NoticeRepository.kt
# F10–F11 服务端 extra
grep -n "Extra" server/handlers/webhook.go server/store/store.go
# F12 CLI 不传 extra
sed -n '40,46p' client/cli/src/send.rs
# F13 调度底座
grep -n "REQUEST_CODE_KEEP_ALIVE\|JOB_ID_KEEP_ALIVE\|setExactAndAllowWhileIdle\|setAndAllowWhileIdle" \
  client/android/app/src/main/java/com/notice/android/service/KeepAliveScheduler.kt
# F14 trim
grep -n "MESSAGES_LIMIT\|trimToSize" client/android/app/src/main/java/com/notice/android/data/NoticeRepository.kt
```

## 附录 B. 变更记录

- 2026-10-17:初稿(基于 2026-10-17 工作区代码核对;无真机实测)。
- 2026-10-18:v2 —— 按用户裁定,「重要」判定口径由布尔 `extra.important` 改为**常见日志级别**(`extra.level` + 阈值判定,阈值可配、默认 `warn`);同步改 §0/§2.1/§3.1/§3.2/§3.3/§3.6/§4.1/§4.2/§5/§6。
- 2026-10-18:v3 —— 用户二次裁定**级别只要三档** `info` / `warn` / `error`:§3.1 级别表 6→3 行、严重度改 0/1/2;`trace/debug/fatal` 移入"契约外级别"并明确其处置;§3.6 阈值行、§4.1 用例、§5 K7、§6 R1 同步。
- 2026-10-18:**两阶段审核** —— 自审 14 条(阻断 2:§3.1 残留"日志级别"论据、§4.2 用 `am force-stop` 的**不可达验收**;重要 7:免打扰是否消耗次数、1003 退场时机、调度不变量、候选 SQL 口径、F4 表述、纯函数 quiet 入参、验收缺项;次要 5)全部已修;随后**独立评审**(干净上下文)18 条 —— #1 1003 登记 `activeMessageIds` 与"退场不接 clearMessage"矛盾(阻断)、#2 三个 NOT NULL 列缺 `@ColumnInfo(defaultValue)`、#3 REPLACE 重置 `isRead`/提醒状态、#4 缺"重启/进程重建后重排"、#5 缺检查器单飞、#6 次数耗尽行让 1003 永不退场、#7 "已见未读"缺口(新增 **R9**)等。**逐条复核后**:#1/#2/#4/#5/#6/#7/#8~#18 已按建议修;**#3 降级表述** —— 复核 `handleIncoming` 后确认判重 SKIP 挡住了现存路径(非现存 bug),但防线脆,改为"必须显式防护 + 新增 **K8**"。
- 2026-10-18:v4 —— 用户三次裁定「日志级别语义不好,改用 **常规/重要/加急**」:§3.1 改为**语义档位**表(载荷主值 `normal/important/urgent` + 中文别名,键名 `level`→`priority`)、纯函数 `priorityOf`/`severityOf`/`meetsReminderThreshold`、DB 列 `priority`;§3.6 阈值项改「提醒门槛」;§4.1/§4.2 用例、§5 K7、§6 R1/R2/R5 同步;新增 **R8**(三档是否只影响"是否提醒")。(另:同日的「长消息点开卡死」修复已提交 `1502d1f` 并完成真机 A/B 验收,不属本文档范围。)
