# Android 重要消息未读再提醒(声音) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让「发送方用档位标记的重要消息,长时间未读时响一次提醒」在 Android 端落地:档位落库、未读超时判定、聚合再提醒通知(新 channel + 固定 id),参数全部可在设置页配置。

**Architecture:** 判定与调度解耦。**纯函数层**(`Priority` 解析 / `shouldRemind` / `isQuiet`)不碰 Android,可 JVM 直测;**状态层**把档位与提醒状态(`firstUnreadAtMs`/`remindCount`/`lastRemindAtMs`)落进既有 `messages` 表(Room v2→v3);**检查器**只做「读候选 → 判定 → 写回计数 → 发/撤一条 1003」并单飞;**调度**不新增常驻唤醒,复用既有 5min alarm / 15min job 的 tick + 入库时排一次性 alarm。

**Tech Stack:** Kotlin / AndroidX(Room 2.6.1、AlarmManager、JobScheduler、NotificationCompat);测试 = JVM 单测 + Robolectric + 内存 Room,统一走 `bash client/android/rebuild-ui.sh :app:testDebugUnitTest`。

**Spec:** `docs/superpowers/specs/2026-10-17-android-important-message-reminder-design.md`(v4 + 两阶段审核修订;本计划按 spec §6 的建议值编写,**R1–R9 若被你改动,受影响的任务在 §待裁定影响 里列出**)

## Global Constraints

以下为 spec 已固定的值,**每个任务都隐含包含本节的约束**(逐条都有出处):

- 载荷契约:`extra.priority`;主值 `normal` / `important` / `urgent`;中文别名 `常规` / `重要` / `加急`;去空白 + 大小写不敏感;缺键/空值 ⇒ `null`;契约外值 ⇒ `null` **且**打一行 `[REMIND] unknown priority=<raw>`(**不升格成 important**)(spec §3.1)。
- 默认值:开关 **开**;门槛 **重要**;首次延迟 **15 分钟**;重复间隔 **30 分钟**;最多 **3 次**;免打扰 **关**(spec §3.6 表,待 R2/R3 确认)。
- 表结构:`priority TEXT`(可空,默认 null)+ `firstUnreadAtMs INTEGER NOT NULL DEFAULT 0` + `remindCount INTEGER NOT NULL DEFAULT 0` + `lastRemindAtMs INTEGER NOT NULL DEFAULT 0`;实体侧三个非空列必须带 `@ColumnInfo(defaultValue = "0")`,与迁移 SQL **逐字对齐**(spec §3.2)。
- 迁移:仅 Room `Migration(2, 3)`;**禁用** `fallbackToDestructiveMigration`(spec §3.7 第 5 条)。
- 通知:channel `notice_reminder`(`IMPORTANCE_HIGH`)、固定 id `1003`;**不登记进 `activeMessageIds`**;退场只由检查器 `cancel(1003)`(spec §3.5)。
- 免打扰:命中 ⇒ 返回 `NONE` 且 **不递增 `remindCount`、不写 `lastRemindAtMs`**(spec §3.3)。
- 调度标识:只新增 alarm `requestCode 0x5245`;**不新注册 job**(检查搭在既有 15min job `0x4B42` 的 tick 上;`0x5246` 仅预留)(spec §3.4)。
- 检查限流:两次检查间隔 < **60 秒**直接跳过(`NetworkCallback` 抖动/Doze 变化可能远密于 5min),打点 `skip=throttled`(spec §3.4⑦)。
- 打点格式:`[REMIND] due=<到期候选数> fire=first:<a>,repeat:<b> post=<0|1> next=<ms> quiet=<bool> skip=<threshold|maxed|notdue|quiet|throttled|notify_failed>`(spec §3.4;`skip` 的**最终值域就是这 6 个**,不得再用别的词)。
- 文案:**通知文案**走 `res/values/strings.xml`(不得硬编码);**设置页行**沿用 `SettingsRows` 既有硬编码做法(它是无 Context 的纯函数对象,`displayRows`/`deviceRows` 全硬编码,不为本次重构其签名)(spec §3.6)。
- 边界:**不改**新消息到达通知(`CH_MESSAGE`/1001/1002)、不改未读徽标口径(D7①)、不写 `isRead`(**唯一例外**:T15 在 R9=并入时按"可见会话到达即置读"写)、不动 `core/` 与 `server/`、不新增依赖(spec §1 非目标、§3.7)。
- 起点口径:`firstUnreadAtMs` = **入库时刻**的墙钟(不是消息 timestamp),且只对 `isOutgoing=false` 的行写(spec §3.2 硬理由 3)。
- **不限次数**(R2 建议值):`maxReminders = 0` 表示不限 ⇒ SQL 与判定必须写成 `(maxReminders <= 0 OR remindCount < maxReminders)` / `(maxReminders <= 0 OR remindCount != maxReminders)`;**禁止**直接写 `remindCount < maxReminders`(0 会让功能静默全灭)(spec §3.4、§6 R2)。
- **排期用"未来最早到期"查询**:排 alarm 的时刻来自 T5 的 `nextReminderAtMs(...)`(去掉时间谓词的 `MIN(CASE ...)`),**不是**到期候选 —— 刚入库的消息还没到期,不在候选里(spec §3.4)。
- **迁移必须注册到生产 builder**:`NoticeApp.kt:40` 的 `.addMigrations(MIGRATION_1_2)` 要追加 `MIGRATION_2_3`;并同步 `MessageDaoTest.kt:221-266`(既有 v1→v2 用例断言 `version == 2`,version=3 后必红)。漏注册 ⇒ 真机 v2→v3 直接抛 "A migration from 2 to 3 was required but not found",消息库不可用。
- **入库排期不得放进前台门控块**:`historySync` 里的排期调用放在 `dao.upsertAll`(`NoticeRepository.kt:725`)之后、`if (shouldEmitNewMessage(...))` **之外** —— 该 if 的条件是 `!isForeground`,放进去会让**前台补洞进来的重要消息永不排期**。
- **检查器是进程内单例**(`NoticeApp` 持有):单飞 `AtomicBoolean` 与 60s 限流是实例态,三个入口各 `new` 会让两者同时失效(spec §3.4⑧)。
- **`handleKeepAlive` 里的检查调用放在 `probing.compareAndSet` 早退(`KeepAliveScheduler.kt:250`)之前** —— 放早退之后会被探活并发连带跳过。
- **新增 Robolectric 用例必须 `@Config(sdk = [33])`**:Robolectric 4.10.3 最高 API 33,而本仓 `targetSdk = 35`,不 pin 会报 `targetSdkVersion=35 > maxSdk=33`;仓里 39 个 Robolectric 文件全部 pin 33。
- **前台也响**(R4 建议值):检查器**不**按前台状态门控。
- **测试命令约定**:每个任务的 Step 2/Step 4 都用 `bash client/android/rebuild-ui.sh :app:testDebugUnitTest --tests "<该任务 Test 列的 FQCN>"`(全限定类名;同一任务要连带的相邻类再加一个 `--tests`);判据必须**可观察**(编译错、断言文案、`tests=0 failures=0`),不写"应该失败"。
- 15min job 的 `BACKFILL_ONLY` 分支不经过 `handleKeepAlive`(F15)⇒ 不承诺"每 15 分钟必查一次",靠 ON_START + 一次性 alarm 兜住(spec §3.4)。

## Review Focus

五类"spec 隐含、但没有单个任务的测试自然覆盖"的输入/失效模式,最可能咬到使用者;每条都在**拥有该代码的任务**里配了用例(任务号已标):

1. **同 id 重投递把 `isRead`/提醒状态重置** —— DAO 是 `@Insert(REPLACE)`(删+插),任何被放行的同 id 重写会把已读变未读、`firstUnreadAtMs` 重新起算 ⇒ 已读消息会再响。测试:**T3**(重投递后 `isRead`/`firstUnreadAtMs`/`remindCount`/`lastRemindAtMs` 逐项不变;`priority` **取新载荷**,并断言降档后不再提醒)+ **T4**(补洞 `upsertAll` 命中已存在行时的合并)。
2. **迁移后的老行 `firstUnreadAtMs = 0` 被反复扫到** —— 候选 SQL 必须带 `firstUnreadAtMs > 0`,否则每 5 分钟扫一遍永远不会到期的行。测试:T5。
3. **配置变更/已读/删除/开关关闭后 alarm 未重排或未取消** —— 会"该响不响"或"关了还响"。测试:**T12**(设置变更:关闭/改档 ⇒ cancel 或重排;用例在 T12,因为它才碰得到 `MainActivity` 的 `onSegment`)+ **T11**(`markRead`/`markTopicRead`/`clearAll` 与"无候选" ⇒ `cancel`)+ **T10**(alarm 不自续排)。
4. **免打扰跨零点、`start == end`、时钟回拨** —— `22:00–08:00` 这类跨零点区间最容易判反。测试:T7。
5. **通知权限被拒 / 用户关掉 channel** —— `notify()` 与 `cancel()` 必须不抛、静默失效并留一行日志,不能崩。测试:**T8 生产适配器**(`runCatching` + `NoticeLog`,Robolectric 断言)+ **T9**(fake 抛异常时的"不写回计数"语义)。

---

## File Structure

**新增**

| 文件 | 职责 |
|---|---|
| `app/src/main/java/com/notice/android/data/Priority.kt` | 档位枚举 + 解析/严重度/门槛判定的**纯函数唯一落点** |
| `app/src/main/java/com/notice/android/service/reminder/ImportantReminder.kt` | `ReminderState`/`ReminderAction`/`isQuiet`/`shouldRemind` —— 纯判定 |
| `app/src/main/java/com/notice/android/service/reminder/ReminderChecker.kt` | 检查器:单飞、查候选、写回、发/撤 1003、打点 |
| `app/src/main/java/com/notice/android/service/reminder/ReminderScheduler.kt` | 一次性 alarm 的排/撤 + 调度不变量 |
| `app/src/main/java/com/notice/android/service/reminder/ReminderConfig.kt` | 参数模型 `ReminderConfig` + `defaults()`(纯数据) |
| `app/src/main/java/com/notice/android/service/reminder/ReminderReceiver.kt` | 一次性 alarm 的 `BroadcastReceiver`:`onReceive` ⇒ 检查器;**不自续排**(不变量④) |
| `app/src/main/java/com/notice/android/data/ReminderConfigStore.kt` | 提醒参数持久化(SharedPreferences,非敏感) |
| 对应测试 | 见各任务 Test 清单 |

**修改**

| 文件 | 改动 |
|---|---|
| `data/NoticeMessageEntity.kt:16-27` | +4 列(`priority` / `firstUnreadAtMs` / `remindCount` / `lastRemindAtMs`) |
| `data/NoticeDatabase.kt:14,21` | `version = 3` + `MIGRATION_2_3` |
| `NoticeApp.kt:38-45` | **生产 builder 注册 `MIGRATION_2_3`**(`:40` 现在只有 `MIGRATION_1_2`);`ensureChannels` 在 `:93` 已覆盖新 channel |
| `AndroidManifest.xml` | 注册 `.service.reminder.ReminderReceiver`(`exported=false`) |
| `data/MessageDao.kt` | +4 查询(到期候选 / **未来最早到期** / 未读重要计数 / 批量写回) |
| `data/NoticeRepository.kt:166-240,512-570,854-867` | 补 `extra` 解析、落 `priority` 与 `firstUnreadAtMs`、对检查器暴露 3 个转发方法、+可注入时钟、读掉/删除后重算排期 |
| `notify/NotificationHelper.kt:29-66,96-176` | +channel `notice_reminder`、+`NOTIFICATION_ID_REMINDER=1003`、+`reminderNotification`/`cancelReminder`(生产侧 `runCatching`+日志) |
| `service/KeepAliveScheduler.kt:244-250` | `handleKeepAlive` 在 `probing` 早退**之前**顺带调检查器 + 恢复重排 |
| `service/NoticeService.kt:60-65` | ON_START 路径同样调检查器(不变量⑤) |
| `ui/SettingsRows.kt:10,124-194`、`ui/SettingsAdapter.kt:28-48,192-197` | 新增「重要消息提醒」分组行模型 + 适配器**回调通道**与 6 个 action 分派(`SegmentAction` 在 `SettingsRows.kt:10`) |
| `MainActivity.kt:180-200,786-890,932-960` | 新 `reminderAdapter` 字段 + `buildSettingsView` 加一节(设备组之后)+ `refreshSettingsRows` 接线 |
| `client/android/app/src/test/java/com/notice/android/data/MessageDaoTest.kt:221-266` | 既有 v1→v2 迁移用例断言 `version == 2` ⇒ `version=3` 后必红,必须同步更新 |
| `res/values/strings.xml` | **通知**文案(约 8 条;设置页行沿用既有硬编码) |

**可选(仅当 R5 = 同轮做)**

| 文件 | 改动 |
|---|---|
| `client/cli/src/args.rs`、`client/cli/src/send.rs:43` | `--priority <normal\|important\|urgent>` → webhook 体里加 `extra.priority` |

---

## Task 1: 档位纯函数(`Priority`)

**Files:**
- Create: `client/android/app/src/main/java/com/notice/android/data/Priority.kt`
- Test: `client/android/app/src/test/java/com/notice/android/data/PriorityTest.kt`

**Interfaces:**
- Consumes: 无(纯 Kotlin,不 import Android)。
- Produces:
  - `enum class Priority { NORMAL, IMPORTANT, URGENT }`
  - `sealed interface PriorityParse { Absent; Known(priority: Priority); Unknown(raw: String) }`
  - `fun parsePriority(raw: String?): PriorityParse`
  - `fun priorityOf(extra: Map<String, String>): Priority?`
  - `fun severityOf(p: Priority): Int`(NORMAL 0 / IMPORTANT 1 / URGENT 2)
  - `fun meetsReminderThreshold(priority: Priority?, threshold: Priority): Boolean`
  - `fun allowedPriorities(threshold: Priority): List<String>`(门槛展开成 SQL `IN` 用的集合:重要 ⇒ `["important","urgent"]`、加急 ⇒ `["urgent"]`、常规 ⇒ 三个全给;T5 的两个查询都用它)

- [ ] **Step 1: 写失败用例**(覆盖三种解析结果 + 别名 + 边界)

```kotlin
@Test fun parsesMainValuesAndChineseAliases()   // "IMPORTANT"/" important "/"重要"/"加急" ⇒ Known
@Test fun absentAndUnknownAreDistinguishable()  // null/"" ⇒ Absent;"warn"/"fatal"/"importnat" ⇒ Unknown(raw 原样带回)
@Test fun unknownIsNotPromoted()                // priorityOf 对 Unknown 返回 null
@Test fun thresholdUsesSeverityOrder()          // NORMAL 在 IMPORTANT 门槛下 false;IMPORTANT/URGENT true
@Test fun allowedSetExpandsByThreshold()        // 重要 ⇒ 2 项;加急 ⇒ 1 项;常规 ⇒ 3 项(与门槛判定同源,不得各写一份)
```

- [ ] **Step 2: 跑它,确认失败**

Run: `bash client/android/rebuild-ui.sh :app:testDebugUnitTest --tests "com.notice.android.data.PriorityTest"`
Expected: FAIL —— `Unresolved reference: Priority`

- [ ] **Step 3: 实现 `Priority.kt`**(枚举 + 三个函数;别名表 `normal/常规→NORMAL`、`important/重要→IMPORTANT`、`urgent/加急→URGENT`;归一 = `trim().lowercase()`)

- [ ] **Step 4: 跑用例,确认通过**

Run: 同 Step 2。Expected: PASS

- [ ] **Step 5: 提交**

```bash
git add client/android/app/src/main/java/com/notice/android/data/Priority.kt \
        client/android/app/src/test/java/com/notice/android/data/PriorityTest.kt
git commit -m "feat(android): 新增消息档位纯函数(priority 解析/严重度/门槛)"
```

---

## Task 2: Room v2→v3 迁移

**Files:**
- Modify: `data/NoticeMessageEntity.kt:16-27`、`data/NoticeDatabase.kt:14,21`、`NoticeApp.kt:38-45`(生产 builder 追加 `addMigrations(MIGRATION_2_3)`)、`client/android/app/src/test/java/com/notice/android/data/MessageDaoTest.kt:221-266`(既有 v1→v2 用例断言 `version == 2`,必须同步)
- Test: `client/android/app/src/test/java/com/notice/android/data/NoticeMigrationV2ToV3Test.kt`

**Interfaces:**
- Consumes: 无。
- Produces: `NoticeMessageEntity` 的 4 个新字段(`priority: String? = null`、`firstUnreadAtMs: Long = 0`、`remindCount: Int = 0`、`lastRemindAtMs: Long = 0`)与 `NoticeDatabase.MIGRATION_2_3`、`version = 3`。

- [ ] **Step 1: 写失败用例**(**文件型**库 + 命名 + `addMigrations` —— 照仓里既有范式 `MessageDaoTest.kt:246-247`;**不能用内存库**:内存库每次打开都是新库,根本走不到迁移;`exportSchema=false` 也用不了 `MigrationTestHelper`)

```kotlin
@Test fun migrationKeepsOldRowsAndAppliesDefaults()  // 手工建 v2 schema + 插老行 ⇒ 用 MIGRATION_2_3 打开 ⇒ 行还在、4 列取默认值
@Test fun migrationSqlMatchesEntityDefaults()       // 打开库不抛 IllegalStateException(实体 @ColumnInfo(defaultValue) 与迁移 SQL 逐字对齐)
@Test fun noDestructiveFallbackIsRegistered()       // 不注册 MIGRATION_2_3 打开 v2 库 ⇒ **必须抛**(证明没挂 fallbackToDestructiveMigration;挂了就会静默清库)
```

- [ ] **Step 2: 跑它,确认失败**(判据:`Unresolved reference: MIGRATION_2_3` 或 `IllegalStateException: A migration from 2 to 3 was required but not found`)

Run: `bash client/android/rebuild-ui.sh :app:testDebugUnitTest --tests "com.notice.android.data.NoticeMigrationV2ToV3Test" --tests "com.notice.android.data.MessageDaoTest"`
Expected: FAIL —— 新列不存在 / `MIGRATION_2_3` 未定义

- [ ] **Step 3: 实现**
  - 实体加 4 个字段,三个非空列**必须**写 `@ColumnInfo(defaultValue = "0")`;
  - `NoticeDatabase`:`version = 3` + `MIGRATION_2_3`,四条 `ALTER TABLE messages ADD COLUMN ...`(`priority TEXT` 可空无默认;其余 `INTEGER NOT NULL DEFAULT 0`);
  - **生产 builder 注册**:`NoticeApp.kt:40` 的 `.addMigrations(MIGRATION_1_2)` 追加 `MIGRATION_2_3`(漏了 ⇒ 真机 v2→v3 抛 "A migration from 2 to 3 was required but not found",消息库不可用);
  - **同步既有用例**:`MessageDaoTest.kt:221-266` 只注册了 `MIGRATION_1_2` 且断言 `version == 2` ⇒ `version=3` 后必红,改成注册两条迁移并断言 `version == 3`(或把 v1→v2 断言并进新用例)。

- [ ] **Step 4: 跑用例,确认通过**

Run: 同 Step 2。Expected: PASS

- [ ] **Step 5: 提交** —— `feat(android): messages 表 v2→v3(档位 + 提醒状态 4 列)`

---

## Task 3: 实时路径落档位与未读起点

**Files:**
- Modify: `data/NoticeRepository.kt:262-277(构造器加时钟接缝)、:512-570(`handleIncoming`)、:854-867(`toEntity`)`
- Test: `client/android/app/src/test/java/com/notice/android/data/NoticeRepositoryPriorityTest.kt`

**Interfaces:**
- Consumes: `priorityOf` / `parsePriority`(T1)、4 个新列(T2)。
- Produces: 入库行带 `priority`(归一值)与 `firstUnreadAtMs`(非本机发出 = 注入时钟的当前时刻;本机发出 = 0);`NoticeRepository` 新增构造参数 `nowMs: () -> Long = System::currentTimeMillis`(有默认值 ⇒ 既有构造点零改动)。

- [ ] **Step 1: 写失败用例**

```kotlin
@Test fun incomingImportantRowStoresNormalizedPriorityAndStart()  // extra={"priority":"重要"} ⇒ priority="important"、firstUnreadAtMs=注入时钟值
@Test fun outgoingRowHasNoUnreadStart()                          // isOutgoing 行 firstUnreadAtMs == 0
@Test fun unknownPriorityIsStoredNullAndLogged()                 // extra={"priority":"critical"} ⇒ priority=null;日志含 unknown priority=critical
@Test fun redeliveryDoesNotResetReadStateOrReminderState()       // Review Focus #1:重投递后 isRead/firstUnreadAtMs/remindCount/lastRemindAtMs 逐项不变
@Test fun downgradeFollowsLatestPayloadAndStopsReminding()       // 先 important 再以 normal 重投递 ⇒ priority="normal",不再进候选(spec §3.1)
```

- [ ] **Step 2: 跑它,确认失败** —— Run: `... --tests "com.notice.android.data.NoticeRepositoryPriorityTest"`;Expected: FAIL(字段不存在/值不对)

- [ ] **Step 3: 实现** —— 在 `handleIncoming` 取到 `m.extra` 后调 `parsePriority`:`Known` ⇒ 落归一值;`Unknown(raw)` ⇒ 落 null + `NoticeLog.i("REMIND", "unknown priority=" + raw)`;`Absent` ⇒ null。`firstUnreadAtMs` 在非 outgoing 的入库路径写注入时钟值。**重投递保护**:被判重放行而走到 `upsert` 的路径,必须先 `findById` 读旧行,合并 `isRead` 与 **3 个状态列**(`firstUnreadAtMs`/`remindCount`/`lastRemindAtMs`);`priority` **不合并、取新载荷**(升/降档都跟随,降档后不再提醒 —— spec §3.1),整行覆盖不允许。

- [ ] **Step 4: 跑用例,确认通过** —— Expected: PASS

- [ ] **Step 5: 提交** —— `feat(android): 实时入库落档位与未读起点(含重投递保状态)`

---

## Task 4: 补洞路径解析 extra

**Files:**
- Modify: `data/NoticeRepository.kt:166-173(`HistoryMessage`)、:195-228(`parseHistoryPage`)、:231-240(`toEntity`)`
- Test: `client/android/app/src/test/java/com/notice/android/data/NoticeHistoryParseTest.kt`(追加用例)

**Interfaces:**
- Consumes: `priorityOf`(T1)、4 个新列(T2)。
- Produces: `HistoryMessage.extra: Map<String, String> = emptyMap()`;`internal fun HistoryMessage.toEntity(fp: String, storageId: String? = null, nowMs: Long = System.currentTimeMillis())`(**顶层函数拿不到构造器上的时钟接缝,必须显式加形参**;带默认值 ⇒ `NoticeRepository.kt:832` 与 `NoticeHistoryParseTest.kt:59-66` 零改动);补洞入库行同样带 `priority` 与 `firstUnreadAtMs`。

- [ ] **Step 1: 写失败用例**

```kotlin
@Test fun historyPageParsesExtraPriorityAlias()   // extra={"priority":"重要"} ⇒ entity.priority == "important"(整链,不只测 priorityOf)
@Test fun historyPageWithoutExtraKeepsNullPriority()  // 缺键 ⇒ null,不抛
@Test fun historyPageExtraNonObjectIsIgnored()    // extra=123 / extra=[] ⇒ 不抛、priority=null
@Test fun historyPageExtraNestedValueIsStringified()  // 嵌套对象按 toString/JSON 文本存,不被当档位(⇒ Unknown ⇒ null)
@Test fun backfillUpsertOnExistingRowMergesState()    // Review Focus #1 另一条路径:补洞 upsertAll 命中已存在行 ⇒ isRead+3 状态列保留、priority 取新载荷
```

- [ ] **Step 2: 跑它,确认失败** —— Expected: FAIL(`extra` 未解析)

- [ ] **Step 3: 实现** —— `parseHistoryPage` 里读 `optJSONObject("extra")`,按键取值 `toString()`(与内核 `notice-ffi/src/dto.rs:12-25` 同款:标量取字符串、嵌套序列化为 JSON 文本);`HistoryMessage.toEntity` 落 `priority = priorityOf(extra)`、`firstUnreadAtMs = nowMs()`。

- [ ] **Step 4: 跑用例,确认通过** —— Expected: PASS

- [ ] **Step 5: 提交** —— `feat(android): 补洞路径解析 extra.priority`

---

## Task 5: DAO 提醒查询与写回

**Files:**
- Modify: `data/MessageDao.kt`(在 `:99` 一带追加)
- Test: `client/android/app/src/test/java/com/notice/android/data/MessageDaoReminderTest.kt`(内存 Room)

**Interfaces:**
- Consumes: 4 个新列(T2)。
- Produces:
  - `suspend fun dueReminderCandidates(nowMs, allowed: List<String>, firstDelayMs, repeatIntervalMs, maxReminders, limit): List<NoticeMessageEntity>`
  - `suspend fun nextReminderAtMs(allowed: List<String>, firstDelayMs, repeatIntervalMs, maxReminders): Long?` —— **排期唯一来源**:同"到期候选"的 WHERE 去时间谓词,取 `MIN(CASE WHEN remindCount = 0 THEN firstUnreadAtMs + :firstDelayMs ELSE lastRemindAtMs + :repeatIntervalMs END)`(刚入库、未到期的消息只有这条算得出时刻)
  - `suspend fun unreadImportantCount(allowed: List<String>): Int`
  - `suspend fun markReminded(ids: List<String>, nowMs: Long): Int`
  - 文件内 `internal const val REMINDER_CANDIDATE_LIMIT = 50`(候选上限;调用点只有一个,不许散写字面量)
  - **"不限次数"编码**:`maxReminders = 0` ⇒ 两个查询都必须写 `(:maxReminders <= 0 OR remindCount < :maxReminders)`

- [ ] **Step 1: 写失败用例**

```kotlin
@Test fun candidatesExcludeZeroStartRows()      // Review Focus #2:firstUnreadAtMs=0 的老行**不得**入选
@Test fun candidatesRespectThresholdSet()       // 门槛=IMPORTANT ⇒ 只 important/urgent;门槛=URGENT ⇒ 只 urgent
@Test fun candidatesRespectFirstDelayAndRepeatWindow()  // now-firstUnread<delay 不选;repeatInterval 内不重选
@Test fun candidatesExcludeExhaustedRows()      // remindCount >= maxReminders 不选
@Test fun candidatesIgnoreReadAndOutgoing()
@Test fun unreadImportantCountIgnoresCounters() // 次数用尽但未读 ⇒ 仍计入(1003 退场条件用)
@Test fun markRemindedIncrementsAndStamps()
@Test fun unlimitedMaxRemindersKeepsReturningCandidates()  // maxReminders=0 ⇒ 用尽判定不得命中(0 不是"0 次")
@Test fun nextReminderAtMsPicksEarliestFutureDue()         // 未到期行也参与;remindCount>0 取 lastRemindAtMs+interval;无行 ⇒ null
@Test fun nextReminderAtMsUsesCandidateLimitIndependently() // 常量 REMINDER_CANDIDATE_LIMIT 生效,且不改变"到期候选"的语义
```

- [ ] **Step 2: 跑它,确认失败** —— Run: `... --tests "com.notice.android.data.MessageDaoReminderTest"`;Expected: FAIL(方法未定义)

- [ ] **Step 3: 实现** —— **四条** `@Query`(SQL 见 spec §3.4;`firstUnreadAtMs > 0`、`isOutgoing = 0`、`priority IN (:allowed)` 三条为必填;次数谓词一律写成 `(:maxReminders <= 0 OR remindCount < :maxReminders)`)

- [ ] **Step 4: 跑用例,确认通过** —— Expected: PASS

- [ ] **Step 5: 提交** —— `feat(android): 提醒候选/未读重要计数/计数写回的 DAO`

---

## Task 6: 提醒参数与持久化

**Files:**
- Create: `service/reminder/ReminderConfig.kt`、`data/ReminderConfigStore.kt`
- Test: `client/android/app/src/test/java/com/notice/android/data/ReminderConfigStoreTest.kt`

**Interfaces:**
- Consumes: `Priority`(T1)。
- Produces:
  - `data class ReminderConfig(enabled: Boolean, priorityThreshold: Priority, firstDelayMs: Long, repeatIntervalMs: Long, maxReminders: Int, quietStartMin: Int, quietEndMin: Int)` + `companion object { fun defaults(): ReminderConfig }`
    - **没有 `quietEnabled` 字段**:免打扰是否启用**只**由 `quietStartMin < 0 || quietEndMin < 0` 表示(spec §3.3 的 `-1` 约定,唯一事实来源)
    - `maxReminders = 0` = **不限次数**;`defaults()` 给 3
  - `class ReminderConfigStore(context: Context) { fun load(): ReminderConfig; fun save(c: ReminderConfig) }`(prefs `notice_reminder_cfg`)

- [ ] **Step 1: 写失败用例** —— `defaultsMatchSpec()`(开/重要/15min/30min/3/免打扰关=`quietStartMin == -1`)、`saveThenLoadRoundTrips()`、`corruptedValuesFallBackToDefaults()`、`unlimitedIsZeroAndQuietOffIsMinusOne()`(0 与 -1 的**编码语义**钉死,防"不限"被当成"0 次")
- [ ] **Step 2: 跑它,确认失败** —— Expected: FAIL
- [ ] **Step 3: 实现**(键名 `enabled/threshold/first_delay_ms/repeat_ms/max_reminders/quiet_start_min/quiet_end_min` —— 无 `quiet_enabled`;损坏值一律回落默认,不抛)

- [ ] **Step 3b: 跑用例命令** —— Run: `bash client/android/rebuild-ui.sh :app:testDebugUnitTest --tests "com.notice.android.data.ReminderConfigStoreTest"`
- [ ] **Step 4: 跑用例,确认通过** —— Expected: PASS
- [ ] **Step 5: 提交** —— `feat(android): 提醒参数模型与持久化(默认值按 spec)`

---

## Task 7: 判定纯函数(`isQuiet` / `shouldRemind`)

**Files:**
- Create: `service/reminder/ImportantReminder.kt`
- Test: `client/android/app/src/test/java/com/notice/android/service/reminder/ImportantReminderTest.kt`

**Interfaces:**
- Consumes: `ReminderConfig`(T6)、`Priority`/`severityOf`/`meetsReminderThreshold`(T1)。
- Produces: `data class ReminderState(priority: Priority?, isRead: Boolean, isOutgoing: Boolean, firstUnreadAtMs: Long, remindCount: Int, lastRemindAtMs: Long)`;`enum class ReminderAction { NONE, FIRST, REPEAT }`;`fun isQuiet(nowMs: Long, cfg: ReminderConfig, tzOffsetMin: Int): Boolean`(**免打扰未启用 = `quietStartMin < 0 || quietEndMin < 0`;`start == end` 也视为未启用**);`fun shouldRemind(state, nowMs, cfg, tzOffsetMin): ReminderAction`(**`maxReminders = 0` ⇒ 不设上限**:用尽判定写成 `cfg.maxReminders > 0 && state.remindCount >= cfg.maxReminders`)

- [ ] **Step 1: 写失败用例**(≥12 条,含 Review Focus #4)

```kotlin
@Test fun disabledNeverReminds()
@Test fun belowThresholdOrNullPriorityNeverReminds()
@Test fun readOrOutgoingNeverReminds()
@Test fun zeroStartNeverReminds()               // 迁移后的老行
@Test fun clockSkewBackwardsIsTreatedAsNotYet() // now < firstUnreadAtMs
@Test fun firstFiresExactlyAtDelayBoundary()    // delay-1ms ⇒ NONE;== delay ⇒ FIRST
@Test fun repeatFiresAtIntervalBoundary()       // 首提醒后 interval-1ms ⇒ NONE;== interval ⇒ REPEAT
@Test fun maxedOutNeverReminds()                // remindCount == maxReminders
@Test fun maxRemindersOneAllowsSingleReminder()
@Test fun quietWindowCrossingMidnight()         // 22:00–08:00:23:30 静音、07:59 静音、08:01 不静音
@Test fun quietStartEqualsEndMeansDisabled()
@Test fun quietDoesNotConsumeReminder()         // 命中免打扰时调用方**不得**写回计数(纯函数只返回 NONE;由 T9 断言写回)
@Test fun unlimitedNeverMaxesOut()              // maxReminders=0 ⇒ remindCount 到 5、50 都仍 REMIND(不是"0 次")
@Test fun quietOffIsMinusOneNotZero()           // quietStartMin=-1 ⇒ 永不静音(0 是"00:00",不能当关闭)
```

- [ ] **Step 2: 跑它,确认失败** —— Expected: FAIL
- [ ] **Step 3: 实现** —— 判定顺序严格按 spec §3.3(`NONE` 的每一个理由都要能被 T9 打点:门槛/用尽/未到/免打扰);`isQuiet` 与 `shouldRemind` 共用同一处实现;分钟口径用 `tzOffsetMin` 换算,不读系统时区

- [ ] **Step 3b: 跑用例命令** —— Run: `bash client/android/rebuild-ui.sh :app:testDebugUnitTest --tests "com.notice.android.service.reminder.ImportantReminderTest"`
- [ ] **Step 4: 跑用例,确认通过** —— Expected: PASS
- [ ] **Step 5: 提交** —— `feat(android): 再提醒判定纯函数(含免打扰/跨零点/时钟回拨)`

---

## Task 8: 通知 channel 与 1003

**Files:**
- Modify: `notify/NotificationHelper.kt:29-50,96-176`
- Test: `client/android/app/src/test/java/com/notice/android/notify/NotificationHelperReminderTest.kt`

**Interfaces:**
- Consumes: 现有 `ensureChannels` 结构。
- Produces: `const val CH_REMINDER = "notice_reminder"`;`const val NOTIFICATION_ID_REMINDER = 1003`;`fun reminderNotification(context, count: Int, lines: List<String>, unread: Int, messageId: String? = null): Notification`;`fun cancelReminder(context)`;`const val EXTRA_OPEN_MESSAGE_ID = "notice_open_message_id"`(供 R6 深链)。

- [ ] **Step 1: 写失败用例**(Review Focus #5)

```kotlin
@Test fun reminderChannelIsCreatedWithHighImportance()
@Test fun reminderIdIsNotRegisteredInActiveMessageIds()  // clearMessage() 后 1003 仍在(退场只归检查器)
@Test fun reminderNotificationCarriesCountLinesAndUnread()
@Test fun cancelReminderDoesNotThrowWhenNothingPosted() // 权限被拒/无通知 ⇒ 不抛
@Test fun postFailureIsSwallowedAndLoggedInProduction()  // Review Focus #5:生产适配器 runCatching ⇒ 不崩 + 一行 [REMIND] notify_failed
@Test fun contentIntentCarriesMessageIdWhenProvided()    // R6=并入时:contentIntent 带 EXTRA_OPEN_MESSAGE_ID(RED 先行)
```

- [ ] **Step 2: 跑它,确认失败** —— Expected: FAIL
- [ ] **Step 3: 实现**(channel 建在 `ensureChannels`(`NoticeApp.kt:93`);`reminderNotification` 用 `CH_REMINDER` + 固定 id + `setDefaults(DEFAULT_ALL)` + `setAutoCancel(true)`;正文复用 `summaryText` 口径;**不**写 `activeMessageIds`;**post 与 cancel 都包 `runCatching` + `NoticeLog`**(权限被拒/channel 被关时不崩、留痕迹,Review Focus #5);channel 名一旦发布不可改 —— 将来只能新建 `notice_reminder_v2`(spec §5 K1,本轮仍用 `notice_reminder`))
- [ ] **Step 4: 跑用例,确认通过** —— Expected: PASS
- [ ] **Step 5(可选,仅当 R6 = 并入深链): 给 `MainActivity` 加"带 `EXTRA_OPEN_MESSAGE_ID` 启动即打开该消息详情"的入口**(复用既有 `openMessage(id)`,`MainActivity.kt:721`),并在 `reminderNotification` 的 `contentIntent` 带上该 extra**
  Run: `bash client/android/rebuild-ui.sh :app:testDebugUnitTest --tests "com.notice.android.notify.NotificationHelperReminderTest"`;Expected: PASS

- [ ] **Step 6: 提交** —— `feat(android): 再提醒通知 channel 与固定 id 1003`

---

## Task 9: 检查器(单飞 + 聚合 + 退场)

**Files:**
- Create: `service/reminder/ReminderChecker.kt`
- Modify: `data/NoticeRepository.kt`(暴露 `dueReminderCandidates`/`nextReminderAtMs`/`unreadImportantCount`/`markReminded` 四个转发方法)
- Test: `client/android/app/src/test/java/com/notice/android/service/reminder/ReminderCheckerTest.kt`

**Interfaces:**
- Consumes: T1/T5/T6/T7/T8。
- Produces:
  - `interface ReminderNotifier { fun post(count: Int, lines: List<String>, unread: Int, messageId: String? = null); fun cancel() }`(生产实现 = `NotificationHelper.reminderNotification`/`cancelReminder`;测试注入 fake;**`messageId` 与 T8 的 `EXTRA_OPEN_MESSAGE_ID` 对齐**,R6=并入时传"最新一条到期消息的 id")
  - `class ReminderChecker(repo, configStore, notifier, applySchedule: (Long?) -> Unit, nowMs: () -> Long = System::currentTimeMillis, tzOffsetMin: () -> Int = { TimeZone.getDefault().getOffset(nowMs()) / 60_000 }, log: (String) -> Unit = { NoticeLog.i("REMIND", it) })` 与 `fun check(scope: CoroutineScope)`;单飞用 `AtomicBoolean.compareAndSet`(照 `KeepAliveScheduler.kt:250` 先例);类内常量 `MIN_CHECK_INTERVAL_MS = 60_000L`
    - `applySchedule` 是**必填接缝**(不给默认值):测试注入 fake 断言"排到几点/是否取消",生产由 T11 传 `ReminderScheduler` 的真实实现 ⇒ T9 仍是纯 JVM 用例(Robolectric 只在 T10/T11)
    - **实例必须进程内唯一**(由 `NoticeApp` 持有并注入三个入口):单飞与限流都是实例态,各入口各 `new` 会让两者同时失效(spec §3.4⑧)
  - **写回时机**:先 `notifier.post(...)` **成功**再 `markReminded(到期 ids, now)`;post 抛异常 ⇒ **不写回**(该行下个 tick 仍到期,自愈)+ 打点 `skip=notify_failed`
  - `NoticeRepository` 侧四个**同名转发**(与 T5 的 DAO 方法一一对应):`dueReminderCandidates(...)` / `nextReminderAtMs(...)` / `unreadImportantCount(allowed)` / `markReminded(ids, nowMs)`

- [ ] **Step 1: 写失败用例**

```kotlin
@Test fun postsOneAggregatedReminderForDueRowsOnly()   // 3 条到期 ⇒ 一条 1003、count=3;未到期行不动
@Test fun incrementsOnlyDueRowsAndStampsThem()
@Test fun quietWindowPostsNothingAndConsumesNothing()  // Review Focus #4:计数不变
@Test fun cancelsReminderWhenNoUnreadImportantRows()   // 全已读 ⇒ cancel(1003)
@Test fun keepsReminderWhenRowsAreMaxedButUnread()     // 次数用尽仍算"未读重要行"⇒ 不 cancel
@Test fun concurrentChecksRunOnce()                    // 单飞:两次并发 check ⇒ 只 post 一次、每行只 +1
@Test fun logsSkipReasonAndCounts()                    // [REMIND] due=.. fire=first:a,repeat:b post=.. skip=..
@Test fun notifyFailureIsSwallowedAndNotCounted()      // Review Focus #5:post 抛 ⇒ 不崩、remindCount 不变、打 skip=notify_failed
@Test fun throttlesRapidChecks()                       // 距上次 < 60s ⇒ 直接返回并打 skip=throttled(不查库)
@Test fun schedulesThroughSeamAndCancelsWhenNothingPending()  // applySchedule(next) 收到 t5 的未来时刻;无待到期行 ⇒ 收到 null(取消)
```

- [ ] **Step 2: 跑它,确认失败** —— Expected: FAIL
- [ ] **Step 3: 实现** —— 顺序:**限流(60s)短路** → 开关/门槛短路 → 单飞抢占(`compareAndSet`)→ 查"到期候选"与 `nextReminderAtMs`(注入时钟)→ 逐行判定 → 有到期则 `notifier.post(...)` 成功后 `markReminded(到期 ids, now)`;无"未读重要行"则 `notifier.cancel()`;**最后用 `nextReminderAtMs` 算出 next 调 `applySchedule(next)`(null ⇒ 取消 alarm)**;打点一行(spec §3.4 格式)
- [ ] **Step 4: 跑用例,确认通过** —— Expected: PASS
- [ ] **Step 5: 提交** —— `feat(android): 重要消息再提醒检查器(单飞/聚合/退场/打点)`

---

## Task 10: 调度器(一次性 alarm + 不变量)

**Files:**
- Create: `service/reminder/ReminderScheduler.kt`、`service/reminder/ReminderReceiver.kt`
- Modify: `AndroidManifest.xml`(注册 `.service.reminder.ReminderReceiver`,`exported=false`)
- Test: `client/android/app/src/test/java/com/notice/android/service/reminder/ReminderSchedulerTest.kt`(Robolectric + `@Config(sdk = [33])`,`ShadowAlarmManager.getScheduledAlarms()/getTriggerAtMs()/isAllowWhileIdle()` —— 仓里 `MainActivityExactAlarmGuideTest` 已用过)

**Interfaces:**
- Consumes: T6(`firstDelayMs`/`repeatIntervalMs`)、T5(`nextReminderAtMs` —— **不是**"候选的最早 due":候选只含已到期行,算不出刚入库消息的排期时刻)。
- Produces:
  - `object ReminderScheduler { fun ensureScheduled(context, nextCheckAtMs: Long); fun cancel(context) }` —— 内部维护 **内存态** `@Volatile private var scheduledAtMs: Long?`:只在"未排过"或"`nextCheckAtMs < scheduledAtMs`"时才 `setExact/cancel` 重排(**`AlarmManager` 没有读 pending `triggerAtMs` 的公开 API**,不要去读;进程重建后重排是幂等的,见不变量⑤)
  - `requestCode = 0x5245`、动作常量 `ACTION_REMIND_CHECK`、`class ReminderReceiver`(`onReceive` ⇒ `goAsync()` + 调检查器;**绝不自我续排**,不变量④)
  - **排期时刻不再由本对象计算**:来自 T5 的 `nextReminderAtMs(...)`(此前写的 `computeNextCheckAtMs(candidates, cfg)` 作废 —— 到期候选里没有未到期的新消息)

- [ ] **Step 1: 写失败用例**(Review Focus #3)

```kotlin
@Test fun schedulesAtEarliestDueWithExactAlarmWhenAllowed()
@Test fun fallsBackToAllowWhileIdleWithoutExactPermission()
@Test fun doesNotRescheduleWhenPendingAlarmIsEarlier()  // 不变量①
@Test fun reschedulesWhenNewDueIsEarlier()
@Test fun cancelRemovesPendingAlarm()                   // 不变量③
@Test fun receiverOnReceiveRunsCheckAndDoesNotSelfReschedule()  // 不变量④:onReceive 后 ShadowAlarmManager 里**不得**多出新的 reminder alarm
@Test fun nothingScheduledMeansNoAlarm()                       // nextCheckAtMs == null ⇒ cancel,不留悬挂 alarm
```

- [ ] **Step 2: 跑它,确认失败** —— Expected: FAIL
- [ ] **Step 3: 实现** —— 精确/降级两路照 `KeepAliveScheduler.scheduleAlarm`(`:297-318`)的写法;`ensureScheduled` 比较**内存态** `scheduledAtMs`,只在"未排或新值更早"时重排(不变量①);`cancel` 用同一 `PendingIntent` 标志并清 `scheduledAtMs`;`ReminderReceiver.onReceive` 里用 `goAsync()` 跑检查、**不重排**(不变量④);manifest 注册 `exported=false`
- [ ] **Step 4: 跑用例,确认通过** —— Expected: PASS
- [ ] **Step 5: 提交** —— `feat(android): 再提醒调度器(一次性 alarm + 不变量)`

---

## Task 11: 宿主接线(入库排期 / tick 检查 / 重启恢复)

**Files:**
- Modify: `service/KeepAliveScheduler.kt:244-250`(插入点在 `probing` CAS **早退之前**)、`service/NoticeService.kt:60-65`(ON_START)、`NoticeApp.kt:38-45,93`(**持有检查器单例** + channel)、`data/NoticeRepository.kt:552,725,874-886`(入库/读掉/清空后重算排期)
- Test: `client/android/app/src/test/java/com/notice/android/service/reminder/ReminderWiringTest.kt`

**Interfaces:**
- Consumes: T9(`ReminderChecker`)、T10(`ReminderScheduler`)。
- Produces: 三个入口(`handleKeepAlive` 的 tick、`NoticeService` ON_START、入库后)复用**同一个** `ReminderChecker` 实例:① tick/ON_START 调 `check`(检查器内部用 `nextReminderAtMs` 算 next 并走 `applySchedule`,不变量⑤⑥⑧);② 入库后只调 `ReminderScheduler.ensureScheduled(next)`;③ 读掉/删除后重算并取消(不变量②)。

- [ ] **Step 1: 写失败用例** —— `handleKeepAliveDispatchesReminderCheck()`、`onStartRecomputesAndReschedules()`、`newImportantMessageSchedulesOneShotAlarm()`(**前台补洞**也要排到 —— 这条专防"排期被写进 `!isForeground` 门控块")、`markReadCancelsAlarmWhenNoPendingLeft()`、`clearAllCancelsAlarmAndNotification()`、`allEntriesShareOneCheckerInstance()`(三入口拿到同一实例,单飞/限流才有效)
- [ ] **Step 2: 跑它,确认失败** —— Expected: FAIL
- [ ] **Step 3: 实现**(接线**只加调用、不改既有语义**;三处调用点写死)
  1. `KeepAliveScheduler.handleKeepAlive`(`:244`):放在 `probing.compareAndSet` **早退(:250)之前** ⇒ 调 `app.reminderChecker.check(lifecycleScope)`(检查器**自己**用 `nextReminderAtMs` 算 next 并走 `applySchedule`,**不变量⑤**的执行点;放早退之后会被探活并发连带跳过);
  2. `NoticeService` 的 `Lifecycle.Event.ON_START`(`:60-65`):同上(进程重建/回前台即恢复);
  3. **入库后**:`NoticeRepository.handleIncoming` 的 `DedupAction.NOTIFY` 分支(`:552`)与 `historySync` 里 `dao.upsertAll`(`:725`)之后、`if (shouldEmitNewMessage(...))` **之外**(该 if 的条件是 `!isForeground`,放进去会让**前台补洞永不排期**)⇒ 只调 `ReminderScheduler.ensureScheduled(next)`(**不调 check**,避免入库路径同步跑检查);
  4. **读掉/删除后重算**:`markRead`(`:874`)/`markTopicRead`(`:877`)/`clearAll`(`:886`)之后各调一次"重算 + 排期或取消"(不变量②:无候选 ⇒ `cancel` alarm + `cancel(1003)`);
  5. **单例**:`NoticeApp` 持有唯一的 `ReminderChecker`(`applySchedule` 传 `ReminderScheduler` 的真实实现),三个入口都用它 —— 各入口各 `new` 会让单飞/限流失效(spec §3.4⑧)。
- [ ] **Step 4: 跑用例,确认通过** —— Expected: PASS
- [ ] **Step 5: 提交** —— `feat(android): 再提醒接入保活 tick / 前台恢复 / 入库排期`

---

## Task 12: 设置页「重要消息提醒」

**Files:**
- Modify: `ui/SettingsRows.kt:10`(`SegmentAction` 定义在此,**不在** SettingsAdapter)、`ui/SettingsRows.kt:124-194`、`ui/SettingsAdapter.kt:28-48`(行模型 + 构造回调)、`:192-197`(`when(action)` 中央分派)、`MainActivity.kt:180-200(新增 reminderAdapter 字段)、:786-890(buildSettingsView 里加"通知 → 重要消息提醒"节:sectionTitle + bg_msg_card 卡片宿主)、:932-960(refreshSettingsRows 提交行)`、`res/values/strings.xml`
- Test: `client/android/app/src/test/java/com/notice/android/ui/SettingsRowsTest.kt`(追加)、`SettingsAdapterDispatchTest.kt`(追加)

**Interfaces:**
- Consumes: T6(`ReminderConfig`/`ReminderConfigStore`)。
- Produces: `SegmentAction` 新增 `REMINDER_ENABLED / REMINDER_THRESHOLD / REMINDER_FIRST_DELAY / REMINDER_REPEAT / REMINDER_MAX / QUIET_HOURS`;`SettingsRows.reminderRows(cfg: ReminderConfig): List<SettingsRow>`(纯函数、**不接回调** —— 回调通道由适配器承担);`SettingsAdapter(..., onReminderSegment: (SegmentAction, Int) -> Unit)` —— **必须新增这条回调通道**:适配器现在只有 `(onOrganize, onTheme, onClearAll)` 三个回调、选项点击在 `SettingsAdapter.kt:192-197` 的 `when(row.action)` 中央分派,`SettingsRow.Segment` 没有回调字段 ⇒ 不补通道的话 T12 的 `onSegment` 是**死参**

- [ ] **Step 1: 写失败用例** —— `reminderRowsReflectConfig()`(6 行、选中项与 cfg 一致)、`reminderSegmentsDispatchByAction()`(按 `action` 分派、不看标题)、`reminderSegmentCallbackIsInvoked()`(点击真的回调到主界面 —— 防死参)、`everySegmentActionHasAHandler()`(**Kotlin 1.9.24 的 `NON_EXHAUSTIVE_WHEN_STATEMENT` 只是 warning**:漏分支不报错、点了没反应,故用逐 action 断言兜住)、`disablingSwitchCancelsAlarmAndNotification()`(Review Focus #3:开关关闭 ⇒ `ReminderScheduler.cancel` + `cancelReminder`)、`changedThresholdReschedulesAlarm()`
- [ ] **Step 2: 跑它,确认失败** —— Expected: FAIL
- [ ] **Step 3a: 加行模型** —— `SettingsRows.reminderRows(cfg)` 返回 6 个 `SettingsRow.Segment` + 1 个 `SettingsRow.Info`(**写明支持集合** `normal/important/urgent`(含中文别名);契约外值不提醒,spec §5 K7)(开关 2 项 / 门槛 3 项 / 首延迟 4 项 / 重复间隔 4 项 / 最多次数 4 项 / 免打扰 3 项 = 关 · 22:00–08:00 · 自定义),文案全部取自 `strings.xml`

- [ ] **Step 3b: 加分派与回调通道** —— `SegmentAction` 增 6 个键;`SettingsAdapter` 构造新增 `onReminderSegment` 回调,`when(row.action)` 里 6 个新键**逐个**显式分派(不看标题、不留空转 `else`),回调到 `MainActivity`

- [ ] **Step 3c: 接线** —— 在 `buildSettingsView()` 的**设备组之后**(`:861-874`)、关于(`:875`)之前插入 `sectionTitle("重要消息提醒")` + 一个 `bg_msg_card` 卡片宿主(照 `:854-874` 设备组的写法);新增 `reminderAdapter` 字段;`refreshSettingsRows` 追加 `reminderAdapter.submit(SettingsRows.reminderRows(...))`;每个 onSegment 回调:写 `ReminderConfigStore` → `ReminderScheduler.ensureScheduled/cancel`(**不变量②③**)→ 刷新行;免打扰"自定义"弹 `TimePickerDialog` 写 `quietStartMin/quietEndMin`
- [ ] **Step 4: 跑用例,确认通过** —— Expected: PASS
- [ ] **Step 5: 提交** —— `feat(android): 设置页「重要消息提醒」可配置(6 项)`

---

## Task 13: 真机验收(**需用户授权**,无代码产出)

**Files:**
- Create: `docs/superpowers/notes/2026-10-18-android-important-reminder-device-acceptance.md`(实测记录:命令 + 原始输出 + 截图)

- [ ] **Step 1: 前置检查**(先做,否则后面的"不响"无法归因)
  1. `adb shell dumpsys alarm | grep -A3 notice` 能看到 `0x5245` 的待触发项;
  2. 精确闹钟权限:`adb shell appops get com.notice.android SCHEDULE_EXACT_ALARM` 允许/拒绝两种都要验(拒绝时走 `setAndAllowWhileIdle` 降级,不崩);
  3. 通知权限与 channel:`notice_reminder` 存在且未被用户关闭(关闭后 post 必须不崩、留日志)。

- [ ] **Step 2: 按 spec §4.2 逐条执行**(每条都要"命令 + 原始输出 + 时间戳")

| # | 场景 | 命令/操作 | 通过判据 |
|---|---|---|---|
| 1 | 重要消息到点响 | 注入 `extra.priority="important"` 的消息 → 熄屏/退后台 → 等首延迟 | 通知栏有 1003;logcat 有 `[REMIND] ... post=1` |
| 2 | 打开会话后不再响 | 打开该会话(标记已读) | 1003 消失;下次 tick 打 `skip=threshold`/无 due |
| 3 | 门槛改"常规"后开始提醒 | 设置页改门槛 | 无档位消息也进候选;`[REMIND] due=` 变大 |
| 4 | 改首延迟立即生效 | 改首延迟 → 触发一次 tick | `[REMIND] next=` 随改变;alarm 被重排 |
| 5 | 免打扰内不响 | 设免打扰覆盖当前时刻 | `quiet=true`,`remindCount` **不增** |
| 6 | 进程被杀后仍提醒 | `adb shell am kill com.notice.android`(退后台后)→ 等到点 | 仍响(证明 `ReminderReceiver` + manifest 生效;`force-stop` 会清 alarm,**不作为验收**) |
| 7 | 授权后恢复 | 关掉通知权限再打开 | 开启后下一次检查恢复 post,不崩 |
| 8 | **真实 v2 老库覆盖安装**(spec §5 K3) | 装旧版(DB v2)→ 攒几条消息并标已读 → 装新包 | 消息数与已读状态**不变**;无 `IllegalStateException: A migration from 2 to 3 was required`;`[REMIND]` 正常 |

- [ ] **Step 3: 把每条的原始输出与时间戳写进 notes;凡未复现/未执行的一律写"未验证"**(spec §4.3 的未验证清单同样落在这里)
- [ ] **Step 3: 提交** —— `docs(android): 重要消息再提醒真机验收记录`

---

## Task 14(**可选,仅当 R5 = 同轮做**):CLI 支持 `--priority`

**Files:**
- Modify: `client/cli/src/args.rs`、`client/cli/src/send.rs:43`
- Test: `client/cli/src/send.rs` 内联测试(该仓风格)

**Interfaces:**
- Consumes: 载荷契约(Global Constraints)。
- Produces: `send --priority <normal|important|urgent>` ⇒ webhook 体含 `extra: {"priority": "<主值>"}`;不传 ⇒ 不带 `extra`(保持现状)。

- [ ] **Step 1: 写失败用例** —— `priorityFlagAddsExtraToWebhookBody()`、`withoutFlagBodyHasNoExtra()`、`invalidPriorityRejectedBeforePost()`
- [ ] **Step 2: 跑它,确认失败** —— Run: `cd client/cli && cargo test --locked`(仓里习惯 `--locked`,见 `docs/superpowers/notes/2026-09-24-core-dependency-updates.md:106`);Expected: FAIL
- [ ] **Step 3: 实现** —— 参数解析 + 序列化;非法值本地即拒(与 server 400 口径一致);**同步改 `send.rs:43` 的注释**(那里现在写着"timestamp/extra 由 server 注入,CLI 不传",与本任务矛盾)
- [ ] **Step 4: 跑用例,确认通过** —— Expected: PASS
- [ ] **Step 5: 提交** —— `feat(cli): send 支持 --priority(写入 extra.priority)`

---

## Task 15(**可选,仅当 R9 = (a) 会话可见期间到达即置读**)

**Files:**
- Modify: `client/android/app/src/main/java/com/notice/android/data/NoticeRepository.kt`(新增"当前可见会话"接缝 + 到达即置读)、`client/android/app/src/main/java/com/notice/android/MainActivity.kt`(会话详情可见/不可见时设置该接缝)
- Test: `client/android/app/src/test/java/com/notice/android/data/NoticeRepositoryVisibleTopicTest.kt`

**Interfaces:**
- Consumes: `markTopicRead`(既有)、`handleIncoming`(T3 改过的那条路径)。
- Produces: `fun setVisibleTopic(topic: String?)`;当 `handleIncoming` 落到"会话详情正开着该 topic"时,新行直接 `isRead = true`(等同用户当场看到),且 `firstUnreadAtMs = 0`。

- [ ] **Step 1: 写失败用例** —— `visibleTopicArrivalIsMarkedRead()`、`hiddenTopicArrivalStaysUnread()`、`switchingTopicClearsVisibility()`
- [ ] **Step 2: 跑它,确认失败** —— Run: `bash client/android/rebuild-ui.sh :app:testDebugUnitTest --tests "com.notice.android.data.NoticeRepositoryVisibleTopicTest"`;Expected: FAIL
- [ ] **Step 3: 实现** —— 接缝只存"当前可见 topic";入库时用它决定 `isRead`/`firstUnreadAtMs`;**不改** D7③ 的"回前台不全量置读"
- [ ] **Step 4: 跑用例,确认通过** —— Expected: PASS
- [ ] **Step 5: 提交** —— `feat(android): 会话可见期间到达的重要消息按"已见"置读`

---

## 待裁定对计划的影响(spec §6)

| 裁定 | 若改变,受影响的任务 |
|---|---|
| R1 键名/取值形态/默认门槛/别名映射 | T1(键与别名表)、T3/T4(解析调用)、T12(门槛文案) |
| R2 默认值(开关/门槛/延迟/间隔/次数) | T6(`defaults()`)、T12(选项表)、T7 用例断言 |
| R3 免打扰 | T6/T7(字段与判定)、T12(免打扰行与 TimePicker) |
| R4 前台是否也响 | T9(是否按前台门控) |
| R5 发送端同轮 | Task 14 做/不做 |
| R6 通知深链到具体消息 | T8(`contentIntent` 加 extra)、T9(传 messageId) |
| R7 文案 | T8/T12(strings.xml) |
| R8 加急是否影响"怎么提醒" | T8(是否需要第二个 channel) |
| R9 "已见未读"是否置读 | **Task 15** |

## 建议执行方式

**Native(本会话内逐任务实现 + 最后一名独立评审)** —— 理由:任务之间有明确的接口依赖链(T1→T3/T4→T5→T9→T10→T11→T12),串行代价低;而设计与取值已由 spec + 本计划钉死,出错成本主要在"接线漏一处"(已配 T11/T5 用例兜住)。
