# Android 后台冻结恢复与消息补收 Implementation Plan

> **For agentic workers:** 由 **subagent 逐 Wave 执行**（用户 2026-10-08 裁定 A1），评审**按 Wave 分批**、不逐任务单评 —— 见 §0.1。执行时用勾选框 `- [ ]` 跟踪。

> 修订历史：
> - **v1**（2026-10-08）初稿。依据 `docs/superpowers/specs/2026-10-08-android-background-freeze-recovery-design.md`（该 spec 经两阶段审核 + §8 的 D1–D7 逐条裁定）。

**Goal:** 让「后台被 MIUI 冻结后收不到消息」不再造成**永久丢失**：一有机会拿到 CPU 就**确定的**补洞（不依赖判定逻辑正确），把「可能永久丢」变成「最长晚 5 分钟补齐」，并把断档变成用户与日志都能自证的信息。

**Architecture:** 四条互相独立的改动叠加：(1) **触发与兜底** —— `SuspendWatchdog` 用两个时钟做**粗标**判定（A 分量：命中即触发），并以「距上次成功补洞 ≥5 分钟」在所有入口做**兜底**（B 分量），正确性由兜底而非判定保证；(2) **收敛动作** —— `NoticeRepository.recoverAfterSuspend()` 先补洞后条件性重连，**非幂等**，受单飞 + 每分钟一次限流；(3) **补洞正确性** —— 给补洞引入可注入的取页接缝（JVM 可测）+ 原子化节流 + 返回 `inserted`；并取消 24h 硬边界，改为**按服务端 id 水位线往回补到接上**（含**断点续传**与**批次豁免 trim**）；(4) **可见性** —— 角标改为**行级未读计数**（唯一事实来源）、后台补回 N>1 发**一条汇总通知**、回前台提示区分「挂起 / 离线」且同日一次、设置页给状态行与白名单自检。

**Tech Stack:** Kotlin + 原生 View、AGP 8.7.3 / Gradle 8.9、compileSdk 35 / targetSdk 35 / minSdk 29、Robolectric 4.10.3（`@Config(sdk=[33])`）、JUnit4、Room（内存库测试）；**不新增任何依赖**。

**Spec:** `docs/superpowers/specs/2026-10-08-android-background-freeze-recovery-design.md` —— 设计细节看 §5，判据看 §6，**裁定看 §8（实施时不得再改口径）**，实测证据看 §3。

---

## 0. 前置与口径

### 0.1 执行/评审流程（D5：已定 —— 派 subagent、按 Wave 分批）

**已定（2026-10-08，用户裁定 A1：派 subagent 执行）**：每个 Wave 派一个**干净 subagent**（任务书 = 本文件的对应 Task 段落 + §0.2/§0.4 约束 + 测试命令与基线），**评审按 Wave 分批**（不逐任务单独评审）。

- **Wave 1**：Task 1+2（只新建文件）∥ Task 3（只改 `NoticeRepository.kt`）—— 文件不相交。
- **Wave 2**：Task 4+5（`historySync` 链，**必须串行**）∥ Task 12（设置页/文案，文件不相交）。
- **Wave 3**：Task 6+7（watchdog 调度与接线）→ Task 8/9/11（`NoticeRepository` 串行）→ Task 10（通知）。
- **Wave 4**：Task 13（文档收口 + 全量回归）→ Task 14（真机验收，**需用户在场**）。
- 每个 subagent 必须交**实跑测试的原始聚合输出**；Lead 在每 Wave 结束审 diff + 跑一次全量回归。
- **分支**：`feat/android-background-freeze-recovery`（2026-10-08 从 master `808bb6a` 新开，**本地、未 push**）；本计划的文档与实现都落在此分支。
- ⚠️ **未授权事项（2026-10-08 用户未答 C3）**：不 commit / 不 bump 版本 / 不 push，改动留在工作树；真机验收中**重启相关项不做**（B2 未授权）。
- ⚠️ **串行链（不得并行）**：Task 3 → 4 → 5 改同一文件（`NoticeRepository.kt`）与同一测试类；Task 9 与 Task 11 也改同一文件的相邻代码。SDD 拆 brief 时**按文件粒度**拆（或把 3/4/5 合成一个 Task），否则并行 worker 会互相覆盖，且各自「绿」不独立可验。

**无论哪种流程，两件事必须保留**：① 最后做一次**独立只读审核**（干净上下文）；② **真机验收**（Task 14）—— 本轮修的是"单测全绿但真机静默丢消息"这类缺陷，只有真机能判。

### 0.2 已实证事实（不得当作假设重新论证）

| # | 事实 | 证据（2026-10-08，K90 / HyperOS 3） |
|---|---|---|
| F1 | app **没有**被杀死 | 进程连续存活 8 天 2 小时（`ps ETIME`）；`exitinfo` 本包 0 条；`[SVC] onDestroy` 0 次 |
| F2 | 它被 MIUI 私有 `greezer` **整体冻结** | `cgroup.freeze=1`；`Frozen processes` 含本 pid；`persist.sys.gz.fztimeout=5000`；AOSP `cached_apps_freezer=disabled` |
| F3 | 冻结期间**闹钟/心跳/网络/广播全不执行** | 101.7 分钟窗口内 app 持久环形日志 **0 行**（该区间约 20 次 5 分钟闹钟都没打）；另两个窗口 8 分 16 秒 / 10 分 32 秒同样 0 行 |
| F4 | 解冻只有四种触发 | `thawReason: {Activity Start/2, Activity Resume/1, Activity Front/1, screen on/4}` —— **无 alarm / job / network** |
| F5 | 保活链路本身健康 | `dumpsys alarm` 中 `tag=*walarm*:com.notice.android.action.KEEP_ALIVE`（重启前 85 wakeups；重启后同 tag 重置为 37） |
| F6 | 前台服务**不豁免** | 系统一边打印 `PolicyMaker: HasForegroundService pkgName=com.notice.android` 一边冻结 |
| F7 | 免冻手段**全部无效或不可判** | `省电策略=无限制` ❌（一直开着仍被冻）；`perf_proc_protect_list` ❌；三个 `power_*`/cloud 键 ⏳ 不可判（拿不到基线） |
| F8 | 冻结**不可控、不可复现** | 同机同 app 同一天：上午反复被冻；重启后 ~26 分钟、多次熄屏、窗口过期仍 **0 次**；唯一同向变量是 MIUI 待机桶 `10 → 5`（**相关，非因果**） |
| F9 | 消息永久丢失的机制（旧包） | 设备装的是修复前包（dex 有 `existsByFingerprint`、无 `isSameMessage`）⇒ quark「隔周期同文」被逐条 SKIP；补洞同判重 + 「整页全已存在即 break」⇒ 补不回 |
| F10 | 补洞的硬边界 | `HISTORY_WINDOW_MS = 24h` + `break@pageLoop`；实测已出现 **23.3 小时**静默（`10-06 10:20:37 → 10-07 09:39:56`）—— 只差 42 分钟踩线 |
| F11 | 收敛速度基线 | `THAW 09:45:03.354 → CONNECTED 09:45:08.133 → SYNC done 09:45:08.585` ≈ **5.2 秒** |

### 0.3 用户裁定（D1–D7，2026-10-08；以 spec §8 为准）

| # | 裁定 | 对本计划的直接约束 |
|---|---|---|
| D1 | **C**：A 触发 + B 兜底，**T = 5 分钟**，页数**令牌桶 ≤20 页/小时** | Task 1（常量）、Task 6（两分量/单飞/1-min）、**Task 5**（令牌桶） |
| D2 | **B**：挂起恢复**绕过节流**但**全局同一分钟一次**；`force=true` **也刷新** `lastHistorySyncAt` | Task 4（force 语义）+ **Task 6**（1/min 判定与打点） |
| D3 | **B + C2 + C3**：状态行 + 白名单自检；回前台提示**复用既有 backlog Toast 通道**、文案分流、**同日一次**；**D 不做** | Task 2（提示频率持久化）+ Task 12（三项并重申「D 不做」） |
| D4 | **B**：并入 A9 —— `wasAway` 增「持久化 gap ≥ 阈值」来源，**4 参接口不动** | Task 8 |
| D5 | **派 subagent 执行 + 按 Wave 分批评审**（2026-10-08 用户裁定 A1） | §0.1 |
| D6 | **B**：id 水位线往回补到接上；上限 **20 页 & 7 天**；**批次豁免一轮 trim**；必须**续传/断点** | Task 5 |
| D7 | **C + 三子项**：① 角标=**行级未读计数** ② 后台 N>1 发**一条汇总通知**（N=1 单条、与 live **去重**）③ 回前台改**按会话置读**（取消 `markAllRead()`） | Task 9/10/11 |

### 0.4 全局约束（Global Constraints）

- **不新增任何依赖**；不碰 `core/` 与 `server/`；不改 `client/android/e2e/**` 既有断言。
- 只改 `client/android`；包名/主题/日志 tag 等内部标识不动（`client/AGENTS.md` §11）。
- 测试命令统一：`bash client/android/rebuild-ui.sh :app:testDebugUnitTest --rerun`；结果以 `app/build/test-results/testDebugUnitTest/*.xml` 聚合为准。
- **回归基线：403 例 / 59 suite / 0 失败 / 0 跳过**（2026-10-01）。每个 Task 结束时该数字**只能增、不能减**；最终数字按实际运行写文档。
- Robolectric 用例统一 `@Config(sdk = [33])`；`unitTests.isReturnDefaultValues = true` **勿删**。
- 提交信息用**中文**，格式 `feat(android): …（Dx）` / `fix(android): …`。
- 打点一律走 `NoticeLog`（tag：`SUSPEND`/`RESUME`/`RECOVER`）；**`kind=NONE` 不得每 tick 打**（见 Review Focus 第 5 条）。
- 真机验收用 **release** 包（设备装的是 release，debug 签名会冲突）。

### 0.5 Review Focus（spec 沉默但合理的输入，最可能咬人的五条）

1. **时长恰在阈值边缘**：`gapElapsed` 落在 9:59 / 10:00 / 10:01 —— 用户预期"该补的补上"；判定边界不得让 10:00 变成"什么都没发生"。
2. **补洞中途被打断**：限流命中 / 断网 / 进程被杀 —— 用户预期"下次还能补上"；**不得**因水位线前移而永久跳过旧缺口（D6 的续传）。
3. **服务端 id 回退/撞号**（broker 存储被清理或从备份恢复）：用户预期"不丢新消息"；水位线不得把回退后的消息判成"已补过"。
4. **同一消息双来源**（live 载荷 + `/messages` 补回）：用户预期"一条就是一条"；不得双入库/双通知/双未读。
5. **未读与通知的边界**：前台补回、打开会话、N=1 vs N>1 —— 用户预期"徽标数字与列表未读一致、点开通知能看到内容"。

---

### 0.6 执行进度台账（Lead 维护；每 Wave 结束更新）

| Wave | 任务 | 状态 | 提交 | 验证（Lead 复核） |
|---|---|---|---|---|
| — | 设计规格 + 本计划 | ✅ | `4497acb` / `e306b69` | 两阶段审核（自查 13 + 独立评审 20+20），见 spec §9 |
| 1 | Task 1（挂起判定纯函数与常量） | ✅ | `fc9a55a` | `SuspendWatchdogTest` 21 例绿；Lead 已审代码（SuspendKind 放 data 包、null uptime 不判 SLEEP、同进程用单调时钟） |
| 1 | Task 2（FreezeStats + PrefsFreezeStats） | ✅ | `6c4d224` | `FreezeStatsTest` 16 例绿；Lead 已审（损坏值 runCatching 降级、游标/水位线分离） |
| 1 | Task 3（补洞取页接缝） | ✅ | `bc87563` | 全量 `62/453/0`；**暴露检查确实触发**（`'public' function exposes its 'internal' parameter type argument HistoryPage` @ `NoticeRepository.kt:235`）⇒ HistoryPage/HistoryMessage 提升 public；**mutation 证据**（回退 `existsByFingerprint` ⇒ #1 `crossCycleIdenticalContentIsBackfilled` FAILED `expected:<2> but was:<1>`），还原后 sha256 与 mutation 前逐字节一致；子代理独立复现同一结果 |
| 2 | Task 4 + Task 5（原子化/force + D6 水位线续传） | ✅ | `ae87ee3` | 全量 `65→66/474→` 后 `66/508/0`；Mutex mutation 两条红、trim mutation 一条红、#18 分批 trace 证明更旧半段未跳过；**偏离已裁定接受**：截停收紧为「先判重复再比 id ≤ 水位线」（护 #15/Review Focus 3）、水位线无条件在 upsert 后写入 |
| 2 | Task 12（G3 设置页/白名单/文案/回前台提示） | ✅ | `29ce431` | 既有 `SettingsRowsTest` 5→9 行、新增 9 例；suppressed-Toast-still-consume 有 mutation 守卫；它自查出「假绿」用例并修正 |
| 3 | Task 6（recoverAfterSuspend + 两分量调度） | ✅ | `31b2f53` | 去掉限流 mutation ⇒ `expected:<1> but was:<4>`；**Lead 改名** `force`→`allowReconnect`（补洞恒 force=true，该参只控重连） |
| 4 | Task 7（watchdog 接入全部唤醒入口） | ✅ | `a06cfae` | 11 个入口逐条接线（含 10s 心跳、BACKFILL_ONLY、FGS 降级走 `NoticeApp`）；新增 `SuspendWatchdogHook` 让「入口是否调到」可单测（12 例，接线前 10 条全红） |
| 4 | Task 8 + 9 + 11（wasAway / 行级未读 / 按会话置读） | ✅ | `231249e` | `unread` 改 `observeUnreadCount().stateIn(Eagerly)`（Eagerly 是刻意：Service/NotificationHelper 只读 `.value`）；既有 2 条用例必改（前台未读 0→1） |
| 5 | Task 10（D7② 汇总通知） | ✅ | `a91d63a` | 固定 id 1002 登记进 `activeMessageIds`；**发射点互斥**（N>1 只发批次事件 / N==1 只发单条）⇒「同批恰好一条」与事件到达顺序无关；两条 mutation 各红一条 |
| 5 | Task 13（AGENTS §11 收口 + spec §6 数字） | ✅ | `975d062` + 本批文档 | AGENTS 7 项逐条落地（`恒不计数` 已消失）；spec §6 写入实测 508 例 / 66 suite + 6 条 mutation 台账 |
| 6 | Task 14（真机验收 K90） | ⚠️ **部分通过** | — | **唤醒/重连链路实测通过**（判定与两分量行频、1 分钟限流 `throttled=true`、进程死 12 分钟的跨进程判定 `gapElapsedMs=720107/gapUptimeMs=null`、断连 6 分 40 秒的退避重连与 7 秒恢复、无 ANR；原始行见 spec §6）；**真实 MIUI 冻结未复现**（4 条制造路径全部失败并留证）；验收项 7 的「≤5 行/小时」与 D1 的 T=5 实测冲突（实测 13 行/小时，口径待裁定）；设备状态已核对还原 |

**基线**：Task 1 之前 `59 suite / 403 例 / 0 失败`；Task 1–3 之后 `62 suite / 453 例 / 0 失败`（400 秒内可跑完）。

### 0.7 执行期踩到的两个环境问题（后续 Wave 必读）

1. **共享 build 目录会互相踩踏**：并发 subagent 同时跑 `:app:testDebugUnitTest` 会互相截断 `app/build/test-results/**/*.xml`（`Could not write XML test results…`），聚合脚本报 `ParseError`。
   ⇒ **每个 agent 一份私有 build 目录**：`/tmp/sn-iso.gradle`（重定向 `buildDirectory`）+`SN_ISO_BUILD=<私有目录>` + `--project-cache-dir <私有目录>`。
2. **已知 flake**：`NoticeRepositoryConnectTest.tearDown` 的 `db.close()` 偶发死锁（`client/AGENTS.md` §11 有记录）。本轮实际卡住过两次（测试 worker 17 分钟仅耗 20s CPU）。
   ⇒ `/tmp/sn-iso.gradle` 已加**看门狗**：所有 `Test` 任务 `6 分钟`超时判失败（不会无限挂住流水线），失败后**重试一次**即可。

---

## 文件结构（创建 / 修改清单）

| 文件 | 动作 | 职责 |
|---|---|---|
| `service/SuspendWatchdog.kt` | **新建** | 挂起判定纯函数 + 常量 + 两分量调度（单飞 / 限流 / 令牌桶）。⚠️ `SuspendKind` **放 `data` 包或独立小文件**：`FreezeStats.markSuspend(…, kind)` 在 data 侧，放 service 会与既有 service→data 形成反向依赖/成环 |
| `data/FreezeStatsStore.kt` | **新建** | 后台冻结统计与续传状态的持久化（专用 prefs，损坏即降级为"多补一次"） |
| `data/NoticeRepository.kt` | 修改 | 补洞原子化 + 取页注入 + 水位线/续传 + `recoverAfterSuspend()` + 徽标改行级 + `wasAway` 第三来源 |
| `data/MessageDao.kt` | 修改 | 新增 `newestNumericId()`、`observeUnreadCount()`(Flow) |
| `service/KeepAliveScheduler.kt` | 修改 | 心跳 / `handleKeepAlive` / `onAlarm` 接入 watchdog |
| `service/KeepAliveJobService.kt` | 修改 | `KEEPALIVE` 与 `BACKFILL_ONLY` 两分支都过 watchdog |
| `service/NoticeService.kt` | 修改 | 冷启动/降级路径接入；汇总通知发射与去重 |
| `notify/NotificationHelper.kt` | 修改 | 新增汇总通知 builder（该文件在 `notify/` 包，**不是** `service/`） |
| `receiver/BootReceiver.kt` | 修改 | 起服务后走同一入口 |
| `NoticeApp.kt` | 修改（如需） | `FreezeStatsStore` 装配（有默认值可省）；FGS 降级路径的**进程级 `ON_START` 入口**（Task 7） |
| `ui/SettingsRows.kt` + `MainActivity.kt` | 修改 | 后台状态行 / 白名单自检 / 文案 / 跳转 / 回前台提示接线 |
| `ui/NoticeViewModel.kt` | 修改（如需） | 角标改订阅行级未读计数 |
| 打开会话的 UI 路径 | 不改（接线已存在） | 打开会话 ⇒ **`markTopicRead`**（`MessageDao.kt:71`）已在 `MainActivity.kt:190 → :666 → NoticeViewModel.kt:94` 生效；本计划只需**删掉**回前台的全量置读 |
| 测试（`app/src/test/...`） | 新建/修改 | 见各 Task 的用例清单 |

---

## Task 1 — 挂起判定纯函数与常量

**目标**：把「多久算挂起」变成可测纯函数，不碰任何 Android API。

**文件**：新建 `service/SuspendWatchdog.kt`、`app/src/test/java/com/notice/android/service/SuspendWatchdogTest.kt`。

**接口（照抄，勿改名）**

```kotlin
enum class SuspendKind { NONE, FREEZE_HINT, SLEEP_HINT, MIXED }

const val SUSPEND_THRESHOLD_MS = 2 * KeepAliveScheduler.ALARM_INTERVAL_MS // 10 分钟
const val FREEZE_SLACK_MS = 5_000L
const val BACKFILL_FALLBACK_MS = 5 * 60 * 1000L   // D1 的 T
const val RECOVER_MIN_INTERVAL_MS = 60_000L       // D2 的「同一分钟一次」
const val PAGE_BUDGET_PER_HOUR = 20               // D1 的令牌桶
const val BACKFILL_MAX_PAGES = 20                 // D6 的页数上限（**取代**既有 MAX_PAGES=5）
const val BACKFILL_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000 // D6 的 7 天上限

/** 只做**粗标**：两钟同步推进 ≠ 进程被冻；冻结与深睡可同时发生。
 *  ⚠️ gapUptimeMs == null（进程重建/重启，无进程内证据）**不得按 0 处理** —— 0 会让 sleepMs = gapElapsed
 *   ⇒ 一律判成 SLEEP_HINT、把日志读歪；此时走 FREEZE_HINT 兜底，两个原始数字照打。 */
fun suspendKind(gapElapsedMs: Long, gapUptimeMs: Long?, thresholdMs: Long = SUSPEND_THRESHOLD_MS): SuspendKind   // null = 无联立证据（进程重建/重启）

/** 同进程：用**单调时钟**判定（免疫 NTP/用户改时间）。 */
fun shouldRecoverInProcess(lastSeenElapsedMs: Long, nowElapsedMs: Long, thresholdMs: Long = SUSPEND_THRESHOLD_MS): Boolean

/** 跨进程/重启：只能用墙钟（前跳被容忍为「多补一次」）。 */
fun shouldRecoverAcrossRestart(lastSeenAtMs: Long, nowMs: Long, thresholdMs: Long = SUSPEND_THRESHOLD_MS): Boolean
```

**TDD 步骤**

1. 写失败用例：`gapElapsed = 0 / threshold-1` ⇒ `NONE`；`= threshold` 且 `gapUptime == gapElapsed` ⇒ `FREEZE_HINT`；两钟差 `= FREEZE_SLACK_MS / FREEZE_SLACK_MS+1 / gapElapsed/2-1 / gapElapsed/2` ⇒ `FREEZE_HINT / MIXED / MIXED / SLEEP_HINT`；`shouldRecoverAcrossRestart`：`lastSeenAtMs = 0` ⇒ false；墙钟回拨（`nowMs < lastSeenAtMs`）⇒ false；`nowMs - lastSeenAtMs == threshold` ⇒ true。`shouldRecoverInProcess`：`lastSeenElapsed = 0` ⇒ false；`nowElapsed - lastSeenElapsed == threshold - 1` ⇒ false；`== threshold` ⇒ true；**深睡场景**（`gapUptime` 很小但 `gapElapsed ≥ threshold`）⇒ **true**（守住「整夜深睡后要补」）。
2. 跑测试 ⇒ **RED**（类不存在）。
3. 实现（照抄 spec §5.1 的 `when` 分支）。
4. 跑测试 ⇒ **GREEN**。
5. 提交：`feat(android): 挂起判定纯函数与常量（D1）`。

**验收判据**：上述用例全绿；**未改动任何既有文件**；注释里写明「kind 仅提示，判据以两个原始数字为准」。

> 注：`BACKFILL_MAX_PAGES` / `BACKFILL_MAX_AGE_MS` 在本 Task 只**定义**；**替换既有 `MAX_PAGES = 5` 在 Task 5 才生效**（Task 3 的 #4 断言此刻仍是 5 页）。

---

## Task 2 — FreezeStatsStore：统计与续传状态持久化

**目标**：给状态行 / 提示频率 / D6 续传 / D1 的 `lastSeenAtMs` 一个**可降级**的家。

**文件**：新建 `data/FreezeStatsStore.kt`、`app/src/test/java/com/notice/android/data/FreezeStatsStoreTest.kt`。

**接口**

```kotlin
interface FreezeStats { /* 下列全部方法 */ }

class PrefsFreezeStats(context: Context) : FreezeStats {   // prefs 名 "notice_freeze_stats"
    fun readLastSeenAtMs(): Long                    // 0 = 无记录
    fun writeLastSeenAtMs(nowMs: Long)              // 调用方必须**先读后写**（冷启动判定依赖旧值）
    fun markSuspend(gapMs: Long, kind: SuspendKind, nowMs: Long)  // 24h 窗口计数 + 记录上次 gap
    fun noteResume(nowMs: Long)
    fun noteBackfillInserted(n: Int, nowMs: Long)
    fun suspendCountIn24h(nowMs: Long): Int
    fun lastGapMs(): Long
    fun lastResumeAtMs(): Long
    fun lastInsertedCount(): Int
    fun hintShownToday(nowMs: Long): Boolean        // D3-C3 的「同日一次」
    fun markHintShown(nowMs: Long)
    // —— D6 的两个字段**语义不同，别混** ——
    fun resumeCursor(): String?                     // 断点 = 服务端 next_id（**续传游标**，往更旧翻的起点）
    fun setResumeCursor(cursor: String?, nowMs: Long)
    fun watermarkId(): String?                      // 水位线 = 本地最新的数值 id（**终止边界**，Phase 1 只读一次）
    fun setWatermarkId(id: String?)
    fun finishBackfill()                            // 补完 ⇒ 清断点
    // —— D1 令牌桶 ——
    fun pagesThisHour(nowMs: Long): Int             // 本小时已消费页数
    fun recordPages(n: Int, nowMs: Long)
    private fun dayKey(nowMs: Long): String         // 本地日期 yyyy-MM-dd
    // 注：lastSeenElapsed / lastSeenUptime 属**进程内**状态，由 watchdog 持有、**不落盘**（落盘值仅供跨进程/重启分支使用）。
}
```

**TDD 步骤**

1. 失败用例：24h 窗口计数（插 3 条、其中 1 条在 25h 前 ⇒ `suspendCountIn24h == 2`）；**损坏值降级必须靠 `try/catch ClassCastException` 或统一按 String 存取**（AOSP `SharedPreferences.getLong` 遇类型不符会**抛** `ClassCastException`，**不会**返回默认值 —— 这是本用例最容易写错的地方）；`hintShownToday` 跨日翻转；`setResumeCursor`/`resumeCursor` 与 `setWatermarkId`/`watermarkId` 往返；`recordPages`/`pagesThisHour` 跨小时翻转；**损坏值降级**（把整数键写成非数字串 ⇒ 读回默认值且不抛）。
2. RED ⇒ 实现 ⇒ GREEN ⇒ 提交 `feat(android): 冻结统计与续传状态持久化（D1/D3/D6）`。

**装配（必须在本 Task 定死，否则 Task 6/8/9/12 无接缝可用）**：`FreezeStatsStore` 改成**接口 `FreezeStats`**（实现 `PrefsFreezeStats(context)`），在 `NoticeRepository` 构造器**末尾**加
`private val stats: FreezeStats = PrefsFreezeStats(context),`
—— 与既有 `publisher`/`validator` 同款窄注入先例。
—— 有默认值 ⇒ **Task 3 的「10 个构造点零改动」仍成立**，`NoticeApp.kt:34` 也不必显式传；需要注入假 stats 的用例显式传参（Task 6 的调度测试就靠它）。

**验收判据**：损坏/缺失一律返回默认值（**降级为「多补一次」，绝不为「不补」**）；不持有 Activity 引用。

---

## Task 3 — 补洞取页接缝（注入 + 迁出现状接线）

**目标**：让 `historySync` 的**接线**（判重、翻页停止、入库、通知）第一次可被 JVM 测到。

**文件**：改 `data/NoticeRepository.kt`；新建 `app/src/test/java/com/notice/android/data/NoticeRepositoryHistorySyncTest.kt`。

**改动**

1. 把现有 `private fun fetchPage(...)`（`:606-625`，**阻塞**函数）原样上提为**顶层** `internal fun fetchHistoryPageHttp(baseUrl: String, token: String, cursor: String?): HistoryPage?`；仓库内部调用点改用它。
2. 构造器**末尾**加参数（既有 7 个参数不动）：
   `private val historyFetcher: (String, String, String?) -> HistoryPage? = ::fetchHistoryPageHttp,`
3. **可见性先行验证**：`HistoryPage` 现为 `internal`（`:158`）。若编译器报 `EXPOSED_PARAMETER_TYPE`，把 `HistoryPage`（及其成员类型）**提升为 public**；这一步**必须先做并记录报错原文**（没报错也要记录"未报错"）。
4. 不改任何行为：判重仍是 `isSameMessage` + 5s 窗 + `sameIdRow`。

**TDD 步骤**

1. 用例（fake fetcher 返回构造页 + 内存 Room）：
   - **#1 隔周期同文**（同 topic/同正文、相差 1 天、不同 id）⇒ **必须入库**。⚠️ 当前 master 上它**是绿的**（`932d252` 已 merge）—— 定位是**回归守卫**。
   - **#1-mutation**：临时把补洞判重回退为 `existsByFingerprint` ⇒ **#1 必须变红**；把 mutation 的**前后输出原文**写进 Task 报告，然后**还原**。
   - #2 页内全部已存在 ⇒ `break`，fetcher 只被调 1 次。
   - #3 页内出现早于 24h 的消息 ⇒ 停止翻页（Task 5 会改口径，届时同步改断言）。
   - #4 超过 `MAX_PAGES=5` ⇒ 最多 5 页。
   - #7 已存行是**本机发出**（`isOutgoing`）⇒ 判为同一条。
   - #8 fetcher 返回 `null` ⇒ 不抛、静默停止。
   - **#13** `nextId` 缺失 / 重复 / 页内乱序 ⇒ 不死循环、不重复入库、不因乱序提前 `break`。
   - **#14** fetcher **抛异常**（不只是返回 null）⇒ 异常被吞、不污染节流、不影响后续调度。
   - **#15** 补洞路径的 **id 撞号派生主键**（`storageId`）⇒ 不覆盖既有行、不静默漏消息。
   - **#17 双来源同一条**（live 载荷入库 + `/messages` 补回）⇒ 只入库一次、只弹一次、未读只 +1（有 id 靠 `sameIdRow`，无 id 靠 5s 窗）。
2. RED ⇒ 实现 ⇒ GREEN ⇒ 提交 `feat(android): 补洞取页接缝与接线回归守卫（G2）`。

**验收判据**：**mutation 必须红**（否则这条守卫是假信心）；10 个既有构造点（7 JVM + 2 androidTest + `NoticeApp`）**零改动**；回归数字只增不减。

---

## Task 4 — 补洞原子化 + force 语义 + 返回 inserted

**目标**：修掉「check-then-set 无互斥」，并让恢复路径能「绕过 60s 但不超过每分钟一次」。

**文件**：改 `data/NoticeRepository.kt`；测试并入 Task 3 的测试类。

**改动**

```kotlin
private val syncMutex = Mutex()

suspend fun historySync(baseUrl: String, token: String, force: Boolean = false): Int {
    syncMutex.withLock {                       // 「读-判-写」全部进临界区
        val now = System.currentTimeMillis()
        // force 只绕「常规 60s 节流」；**不要**在这里再加第二个静默 return —— 否则
        // 「30 秒前刚常规补洞、随后进程被冻 40 分钟 → 解冻即恢复」会被静默吞掉。
        // D2 的「同一分钟一次」由 watchdog 在**调用前**判定并打点（见 Task 6）。
        if (!force && now - lastHistorySyncAt < HISTORY_SYNC_THROTTLE_MS) return 0
        lastHistorySyncAt = now                // force 也刷新（D2 裁定）
        // …原逻辑（水位线/续传见 Task 5）…
        return inserted.size
    }
}
```

- 三个入口（**Task 6 需要 `force = true` 的无参形式**，现在并不存在）：
  `suspend fun historySync(): Int = historySync(force = false)`；
  `suspend fun historySync(force: Boolean): Int`（内部读 `cfg` 取 baseUrl/token）；
  `suspend fun historySync(baseUrl: String, token: String, force: Boolean = false): Int`（测试用）。
- ⚠️ `recoverAfterSuspend` 要能调到 baseUrl/token ⇒ 必须做成 `NoticeRepository` 的**成员函数**（不能是别处的扩展函数，否则读不到 private `cfg`）。
- 调用点同步：`NoticeRepository`（`:323`，进入 CONNECTED）、`KeepAliveJobService`（`:38`）。

**TDD 步骤**

1. 用例：#5 距上次 <60s 被节流（返回 0、fetcher 不被调用）；`force = true` 绕过 60s；**#5b**「30 秒前刚常规补洞 ⇒ 立刻 `force = true` **仍必须补上**」（守住 A 分量不被静默吞掉）；**#12** `force` 之后 1 秒内的常规触发仍被抑制（证明 `force` 刷新了时间戳）；**#10 并发** —— 两个协程同时调用，fetcher **只被调用一次**，无重复通知/未读，**且 `_backlog` 不被双计**（spec #10 的另一半）。
2. RED（当前无互斥 ⇒ 并发会双跑）⇒ 实现 ⇒ GREEN ⇒ 提交 `fix(android): 补洞节流原子化并支持恢复路径 force（D2）`。

**验收判据**：#10 在**去掉 `Mutex` 的临时变体**下必须变红（否则守不住竞态）；输出留档后还原。⚠️ 该用例必须用 `CountDownLatch`（或双线程 + 闸门）**强制两个协程在临界区内交叉**，只写「同时 launch 两次」的话变体可能仍是绿的（假信心）。

---

## Task 5 — D6：id 水位线补洞 + 断点续传 + 批次豁免 trim

**目标**：消灭「停机 >24h ⇒ 前段消息永久丢失」。

**文件**：改 `data/NoticeRepository.kt`、`data/MessageDao.kt`；测试并入 Task 3 测试类。

**改动**

1. `MessageDao` 新增（**必须排除两类非服务端 id**：本机发出的 `local-<now>`、撞号派生的 `"<id>#<ts>"`；否则会把它们当水位线传给 `before_id`）：
   `@Query("SELECT id FROM messages WHERE id GLOB '[0-9]*' AND id NOT LIKE '%#%' ORDER BY CAST(id AS INTEGER) DESC LIMIT 1") suspend fun newestNumericId(): String?`
   - 用例（**期望值已按真 SQLite 实测校正**）：库里只有 `local-*` 与 `x#y` 行 ⇒ 返回 `null`；库里有 `7 / 63 / 80#123` ⇒ 返回 `"63"`（`80#123` 被 `NOT LIKE '%#%'` 排除，**不是 "80"** —— 写成 80 必红）；库里**只有** `80#123` ⇒ `null`。
   - ⚠️ **不要为了让期望值好看而删掉 `NOT LIKE '%#%'`** —— 那会把派生主键重新漏给 `before_id`。
2. 页循环改为**水位线驱动**：
   - ⚠️ **语义**：水位线是**终止边界**，**不是起点**；起点永远是「服务端最新页」。
   - ⚠️ **`before_id` 是排除式的**（服务端只返回 id **严格小于**它的消息，见 `server/store/store.go:321`）⇒ 把水位线当 `before_id` 传，**冻结期间新到的消息（id > 水位线）永远不会被请求**；而期待水位线那一行出现在页里也永远命不中。所以：Phase 1 必须 `cursor = null`，终止用**页内逐条比较** `id <= watermarkId`，外加既有的「某页全已存在 ⇒ break」。
   - **Phase 1（每次必跑）**：`cursor = null` ⇒ 从服务端最新页往回翻；处理到 `id <= stats.watermarkId()` 即「接上」并停（本页更旧的部分不再处理），本页更新且本地没有的入库；Phase 1 结束后把水位线前移到本次见到的最新 id。
     - ❌ **不要把「本地最新 id」当 `before_id` 起点**：第 1 页就会落在本地已有区、立刻「全已存在」`break`，**既补不到 >24h 缺口，又破坏现有行为**（现实现以 `cursor=null` 从最新页开始，见 `NoticeRepository.kt:551-560`）。
   - **Phase 2（仅当 `stats.resumeCursor() != null`）**：以该游标继续往更旧翻，直到 `pageIdx == BACKFILL_MAX_PAGES(20)`／消息早于 `now - BACKFILL_MAX_AGE_MS(7 天)`／页空；补完 ⇒ `finishBackfill()`，未补完 ⇒ `setResumeCursor(next_id)`。
   - **两个字段别混**：水位线（`watermarkId`，只读一次、用于「接上」判定）vs 断点（`resumeCursor`，续传游标）。
   - `HISTORY_WINDOW_MS` / `shouldIncludeInHistory` **原样保留**（常量、纯函数**及其既有用例 `NoticeRepositoryTest.kt:225-231`/`:234-238` 都不动**），**只删页循环里的调用点**（`NoticeRepository.kt:560`）；7 天下限改由 `BACKFILL_MAX_AGE_MS` 在页循环内判定。（**删掉函数会让那两个用例编译不过 —— 不要删。**）
   - ⚠️ 既有常量 `MAX_PAGES = 5`（`:670`，仅用于页循环 `:554`）由 `BACKFILL_MAX_PAGES` **取代**（**本 Task 生效**）；Task 3 的 #4 断言（「最多 5 页」）在本 Task 同改为 20 页。
3. `trimToSize`：**本批 `upsert` 后不调用**（批次豁免一轮），交下一次常规 trim 收敛；注释写明原因与 `MESSAGES_LIMIT` 的关系。
4. 页数**令牌桶**（用 Task 2 的 `pagesThisHour(now)` / `recordPages(n, now)`）：超 `PAGE_BUDGET_PER_HOUR` 时**停止本批并留断点**（不丢缺口）；**Phase 1 与 Phase 2 都要记数**。

**TDD 步骤**

1. 用例：**#16** 跨 >24h 空档仍补齐；**#18** 分两批补（先给 1 页配额 ⇒ 只补最新一段并留断点；再跑一次 ⇒ **把更旧的那半补齐**，证明没跳过）；**#11** 补回 300 条后**仍在库**且通知指向的行可打开；水位线命中时不再翻页。
2. RED ⇒ 实现 ⇒ GREEN ⇒ 提交 `feat(android): 补洞改水位线驱动并支持断点续传（D6）`。

**验收判据**：#18 是核心 —— **任何"分批"的实现都不得让旧缺口被跳过**。

---

## Task 6 — recoverAfterSuspend 与两分量调度

**目标**：把 D1/D2 做成**一个入口、幂等触发、非幂等动作**。

**文件**：改 `service/SuspendWatchdog.kt`（加调度部分）、`data/NoticeRepository.kt`；新建 `app/src/test/java/com/notice/android/service/SuspendWatchdogDispatchTest.kt`。

**接口与取值**

```kotlin
data class RecoverResult(val triggered: Boolean, val inserted: Int, val reconnected: Boolean, val kind: SuspendKind)

/** 所有入口都调它；内部单飞 + 限流；返回是否真的做过动作。
 *  传参是为了可注入 fake（repo/store/clock），**不要**做成无参全局对象 —— 否则调度用例无法构造。 */
suspend fun suspendWatchdog(
    repo: NoticeRepository,
    store: FreezeStatsStore,
    clock: () -> Long = System::currentTimeMillis,
): RecoverResult

/** 仓库层：先补洞，再条件性自愈连接。**可重入但非幂等**。 */
// 放在 NoticeRepository 内部（成员函数，非扩展函数 —— 否则读不到 private cfg）
suspend fun recoverAfterSuspend(allowReconnect: Boolean = true): Pair<Int, Boolean>
// 补洞恒 force=true；本参只控制「是否允许条件性 forceReconnect」
// （Task 7 的冷启动入口传 false = 只补洞不重连；不叫 force 以免被误读成「是否强制补洞」）
```

- 顺序：**① `repo.historySync(force = true)`（HTTP，不依赖 MQTT）→ ② 仅当 `state() != CONNECTED || !probeAlive()` 时 `forceReconnect()`**（与既有 `shouldForce` 语义一致）。
- 判定二选一：**同进程有内存态** ⇒ `shouldRecoverInProcess(lastSeenElapsed, elapsedRealtime())`（首选，免疫改时间）；**进程刚起/重启** ⇒ `shouldRecoverAcrossRestart(store.readLastSeenAtMs(), now)`。
- 先读旧 `lastSeenAtMs`（判定用）→ **再写新值**（避免覆盖证据）；内存里的 `lastSeenElapsed`/`lastSeenUptime` 由 watchdog 维护（**不持久化**，进程重启即失效 ⇒ 自然落到跨进程分支）。
- 「距上次补洞 ≥5 分钟」的口径是**上次尝试**（`lastHistorySyncAt` 在发起时刷新、失败也刷新 —— 现状 `:548-549` 即如此；节流要的正是「别刷请求」）。措辞与实现必须一致，**不要**写成「上次成功」。
- 全局限「同一分钟一次」：状态落点为 watchdog 进程内 `@Volatile lastRecoverAtMs`（进程重启后归零，不会误拦）；**在这一层（watchdog）判定并打点**（`[RECOVER] throttled=true`），**不要**在 `historySync` 里静默 return —— 否则会把 A 分量的即时补洞吞掉（见 Task 4 与用例 #5b）。A 分量绕 60s 节流但不能突破这条；B 分量按 `BACKFILL_FALLBACK_MS = 5 分钟`。
- FGS 降级路径（`NoticeService.kt:82-92`）现已在退出前补排 15 分钟 job（`:89`）—— 那是**已有的兜底重试链**；watchdog 接上 job 分支后它也会走恢复逻辑。
- 全程 `withContext(Dispatchers.IO)`；调用方只 `scope.launch`，**禁止快调**。
- 打点：`[SUSPEND] kind=… gapElapsedMs=… gapUptimeMs=…` / `[RESUME]` / `[RECOVER] force=… inserted=… reconnected=…`；`kind=NONE` 只在状态变化或整点后首次打。

**TDD 步骤**

0. **语义先定死（原文自相矛盾，此处为准）**：D2 的「同一分钟一次」限的是**整次 `recover` 动作**（补洞 + 重连一起），命中限流时打 `[RECOVER] throttled=true` 后**什么都不做**；**reconnect 的抑制是另外一回事**（只看 `state()/probeAlive()`）。
1. 用例（注入 fake repository + fake clock + 假 stats）：A 分量命中 ⇒ 立即 1 次 force 补洞；**同一挂起窗口内 4 个入口连续触发 ⇒ 恰好一行 `[RECOVER]`、`forceReconnect` 不重复**；**#9a** `recover()` 带出的 `inserted` 计入离线积压（`noteBackfillInserted`）；距上次成功补洞 <5 分钟且未命中判定 ⇒ 兜底不触发；命中判定但 60 秒内已恢复过 ⇒ 只补洞不重连；`state()==CONNECTED && probeAlive()` ⇒ **不** `forceReconnect`。
2. RED ⇒ 实现 ⇒ GREEN ⇒ 提交 `feat(android): 挂起恢复两分量调度与单飞限流（D1/D2）`。

**验收判据**：**"风暴"用例必须能抓住去掉限流的临时变体**（留档后还原）。

---

## Task 7 — 把 watchdog 接到**所有**「进程获得 CPU」的入口

**目标**：漏一个入口，就漏一类恢复场景（原设计就漏了 10s 心跳与 FGS 降级路径）。

**文件**：改 `service/KeepAliveScheduler.kt`、`service/KeepAliveJobService.kt`、`service/NoticeService.kt`、`receiver/BootReceiver.kt`、`MainActivity.kt`（仅接线）。

**接线点（逐个勾）**

- [ ] `KeepAliveScheduler.handleKeepAlive`（`:242-266`，内部已有 `probing` CAS）
- [ ] **10s 心跳 `heartbeatJob`（`:212-226`）** —— thaw 后最先跑到的协程
- [ ] `onAlarm`（`:274-283`）
- [ ] `KeepAliveJobService` 的 `KEEPALIVE` **与** `BACKFILL_ONLY` 两分支（`:29-42`；后者现在**直连 historySync、无判定无打点**）
- [ ] `NetworkCallback`（`:175-178`）/ Doze receiver（`:189-195`）
- [ ] `NoticeService.onCreate` / `onStartCommand`（`:69-110`，冷启动）—— ⚠️ **只补洞、不 `forceReconnect`**：此刻可能尚未 connect / 无用户配置，先判 `hasUserConfig()` 或只走补洞分支
- [ ] **FGS 降级路径**：`NoticeService.onCreate` 被拒时**根本不注册** ProcessLifecycle 观察者（`:82-94`）⇒ 需在 `NoticeApp.appScope` 或 `MainActivity` 侧补一个**进程级 `ON_START` 入口**
- [ ] `BootReceiver`（`:21-26`）
- [ ] **明确不接**：`onMessage`（`:311`）、`sendReplyTo`（`:401`）

**TDD 步骤**

1. 用例（Robolectric + 计数 fake）：每个入口调用后 `suspendWatchdog` 被调到；心跳在 `HEARTBEAT_INTERVAL_MS` 后被调到（`ShadowLooper` 推进）；`BACKFILL_ONLY` 分支也过 watchdog。
2. RED ⇒ 实现 ⇒ GREEN ⇒ 提交 `feat(android): watchdog 接入全部唤醒入口（G1）`。

**验收判据**：上表每一项都有对应用例或显式「不接」的注释理由；**无一处阻塞主线程**。

---

## Task 8 — D4：wasAway 第三来源（冷启动补回也计数、也提示）

**文件**：改 `data/NoticeRepository.kt`；测试并入 `NoticeRepositoryBacklogTest`。

**改动**：`outOfForegroundRecovery()`（`:295-301`）**签名不变**，内部改为：

```kotlin
// 原：awaySinceLastConsume && foregroundSinceMs != 0 && 距回前台 <= RECOVERY_WINDOW_MS
// 新：上面这条  ||  持久化证据 —— 距上次「真的跑到代码」>= SUSPEND_THRESHOLD_MS（冷启动场景）
awaySinceLastConsume && foregroundSinceMs != 0 && (now - foregroundSinceMs) <= RECOVERY_WINDOW_MS
    || run { val seen = stats.readLastSeenAtMs(); seen != 0L && now - seen >= SUSPEND_THRESHOLD_MS }
```

**`countsAsOfflineBacklog` 的 4 参签名一律不动**（这是 D4 的关键：AGENTS §11 里"要动 4 参接口"的判断在有了持久化 `lastSeenAtMs` 后不再成立）。

**时钟接缝**：仓库全程直接用 `System.currentTimeMillis()`（`:308/321/377/407/547`），而既有做法是 `@VisibleForTesting` 接缝（`noteConnectedForTest:519`、`noteForegroundSinceForTest:528`）⇒ 本 Task **沿用该风格**补接缝，不要引依赖或大改构造器。

**TDD 步骤**：用例 **#9b** —— 模拟冷启动（`wasAway` 标记为初值 false）+ 持久化 `lastSeenAtMs` = 40 分钟前 + 前台 + 刚 CONNECTED ⇒ 补洞后 `_backlog` 增加；对照：`lastSeenAtMs` = 1 分钟前 ⇒ 不计数。RED ⇒ 实现 ⇒ GREEN ⇒ 提交 `feat(android): 冷启动补回也计入离线积压（D4/A9）`。

---

## Task 9 — D7①：角标改为行级未读计数

**文件**：改 `data/MessageDao.kt`、`data/NoticeRepository.kt`、`MainActivity.kt`（订阅点不变）、必要时 `ui/NoticeViewModel.kt`。

**改动**

```kotlin
@Query("SELECT COUNT(*) FROM messages WHERE isRead = 0 AND isOutgoing = 0")
fun observeUnreadCount(): Flow<Int>
```

- `unread` 不再由 prefs 计数器驱动（`KEY_UNREAD`/`persistUnread()` 退役，或仅作首次迁移初值）；取值改为上面这条 Flow。
- `unreadDelta` / `shouldEmitNewMessage` 的**通知**职责保留（决定"要不要弹通知"），但**不再负责未读数字**。
- **行为变化（已裁定）**：前台补回的消息**也**计入徽标（现状恒 0）。
- **必须一并处置** `setForeground(true)` 里的 `_unread.value = 0` 与 `persistUnread()`（`NoticeRepository.kt:378-379`）：行级 Flow 生效后这两行会与之打架，应**删除**（只保留 `foregroundSinceMs` 重锚）；`KEY_UNREAD` 仅作首次迁移初值。
- **既有用例必改（不改则本 Task 交付即红）**：`NoticeRepositoryIncomingTest.kt:72-80`（`:78` 断言**前台**未读为 **0** ⇒ D7① 后必须改 **1**）；`:61-70`（`:68` 读 `unread.value`，Flow 化后取值方式需同步）。
- ⚠️ 依赖树里**没有 `kotlinx-coroutines-test`**（`build.gradle.kts:306-311`）⇒ Flow 断言用 Robolectric idle looper（`shadowOf(getMainLooper()).idle()`）驱动，**不要新引依赖**。
- **spec 用例 #6 的期望按 D7 改写**（本 Task + Task 10 共同守）：后台 N 条 ⇒ 徽标 **+N**、**一条**汇总通知（N=1 走单条消息通知）+ 发事件；前台入库即未读（也计入徽标）、不弹通知。

**TDD 步骤**：**#19** —— 插 3 条未读 ⇒ 徽标 3；`markAllRead` ⇒ 0；一条 `isOutgoing` 不计入；前台补洞入库 2 条 ⇒ 徽标 +2（**新行为**）；**并断言「徽标 / 会话未读点（`NoticeViewModel.kt:40`）/ 未读筛选（`:48`）三处同值**」。RED ⇒ 实现 ⇒ GREEN ⇒ 提交 `refactor(android): 未读徽标改由行级未读计数驱动（D7①）`。RED ⇒ 实现 ⇒ GREEN ⇒ 提交 `refactor(android): 未读徽标改由行级未读计数驱动（D7①）`。

---

## Task 10 — D7②：后台批量补回发一条汇总通知（与 live 去重）

**文件**：改 `notify/NotificationHelper.kt`（新增 `summaryNotification(context, count, topics, unread)`）、`service/NoticeService.kt`（`:141-146` 按 N 分流 + 同批去重）。

**已知事实（别想当然）**：`NotificationHelper` 里只有 `NOTIFICATION_ID_SERVICE = 1001`（`:33`）与**按消息派生的** `messageIdFor(entity) = entity.id.hashCode() and 0x7fffffff`（`:77`）—— **不存在** `NOTIFICATION_ID_MESSAGE` 常量。汇总通知须新增一个**固定** id（建议 `NOTIFICATION_ID_SUMMARY = 1002`），多次触发只覆盖自身、不叠加；N=1 继续用 `messageIdFor` 保持现状。

**数据来源（缺它本 Task 无法实施）**：现有 `_newMessages` 每次只发「最新一条」实体（`NoticeRepository.kt:594-600`），**没有任何地方产出 N**。本 Task 须先在仓库侧加：

```kotlin
data class BackfillBatch(val count: Int, val topics: List<String>, val newest: NoticeMessageEntity)
val backfillBatches: SharedFlow<BackfillBatch>   // 仅当 inserted.size > 0 且**后台**时发射
```

`historySync` 在批量入库后发射它；`NoticeService` 订阅后分流：**N > 1 ⇒ 发汇总（固定 id）并抑制该批的 `newMessages` 单条通知**（避免双发）；**N == 1 ⇒ 仍走既有 `newMessages`**（单条消息通知，行为不变）。

**两个易漏点**：① 固定 id `1002` 必须**加进 `activeMessageIds`**（`NotificationHelper.kt:36/86/112-119`）—— `clearMessage()` 只取消集合内的 id，否则回前台时汇总通知**残留**；② 汇总通知必须有 `contentIntent`（点开进会话列表），否则不可点。
**关于「同一批」**：本设计的 `BackfillBatch` 是**一次补洞发一个事件**，故 `NoticeService` 侧**不需要**任何去抖批窗口（逐事件处理即可）—— 与「在 Service 侧加窗口」的方案有本质区别，**不要再引入窗口**。

**规则**：N > 1 ⇒ **一条汇总**（标题如「收到 8 条消息」，含会话名最多 3 个 + 「等」）；N == 1 ⇒ **保持现有单条消息通知**（`messageIdFor(entity)` 不变）；同一批里 live 与补回同时命中 ⇒ **只发一条**。

**TDD 步骤**：**#20** —— N=3 ⇒ `summaryNotification` 被调用且 `messageNotification` 未被调用；N=1 ⇒ 反之；live + 补回同批 ⇒ notify 总数为 1。RED ⇒ 实现 ⇒ GREEN ⇒ 提交 `feat(android): 后台批量补回发汇总通知（D7②）`。

---

## Task 11 — D7③：回前台按会话置读（取消全量置读）

**文件**：改 `data/NoticeRepository.kt`（删 `setForeground(true)` 里的 `markAllRead()` 调用 `:380`，并处置 `:378-379` 的 `_unread.value = 0` / `persistUnread()` —— 由 Task 9 的行级 Flow 取代）。

**注意（别改错名字、别重复造轮子）**：DAO 方法名是 **`markTopicRead`**（`MessageDao.kt:71`，KDoc 在 `:70`），**不是** `markReadByTopic`；且「打开会话即置读该会话」的 UI 接线**已经存在**（`MainActivity.kt:190 → :666 → NoticeViewModel.kt:94`）⇒ 本 Task 实际**只需**删掉全量置读 + 处置上面两行，**不要**新写接线。

**TDD 步骤**：**#21** —— 回前台不再清空未读；打开 `notice/a` 只置读该 topic，`notice/b` 的未读保留；未读筛选与徽标同步变化。RED ⇒ 实现 ⇒ GREEN ⇒ 提交 `fix(android): 回前台改为按会话置读（D7③）`。

---

## Task 12 — G3：设置页状态行 / 白名单自检 / 文案 / 跳转 / 回前台提示

**文件**：改 `ui/SettingsRows.kt`（纯函数行模型 + 文案）、`MainActivity.kt`、`data/BacklogSummary.kt`（文案分流）、用 `data/FreezeStatsStore.kt`。

**内容**

1. **「后台运行状态」行**：文案与 spec §5.3 逐字一致 —— `后台冻结:近 24h N 次 · 上次挂起 96 分钟(10-08 08:03) · 上次补回 M 条`（**用 `lastGapMs()` 出时长、`lastResumeAtMs()` 出时刻**，不要写成「X 分钟前」）；数据全部来自 `FreezeStatsStore`。
2. **「系统白名单」自检**：读 `Settings.System.getString(cr, "perf_proc_protect_list")` 等可读键（读不需权限），只展示**是否读到 / 原值 / 该项实测状态（无效·不可判·未测）**；**禁止**"已加入 ⇒ 不会冻结"的推断。
3. **文案修订**：`忽略电池优化` 副标题改实测口径；补 `省电策略→无限制`（实测**未阻止**冻结）、`最近任务加锁`（未实测）、`自启动`（未授权时开机 6 分钟无进程）。
4. **跳转**：`com.miui.securitycenter/com.miui.permcenter.autostart.AutoStartManagementActivity`（失败回落应用详情页）；省电页组件 `com.miui.securitycenter/com.miui.powercenter.PowerMainActivity`（注意 `com.miui.powercenter` **不是包**）。
5. **回前台提示（D3-C2/C3）**：复用 `MainActivity` 的 backlog Toast 收集器（`:274-277`）—— 检测到挂起 ⇒ 「后台挂起期间收到 N 条消息」；其余离线 ⇒ 保持原文案；**同日最多一次**（`hintShownToday`/`markHintShown`）；积压计数与 `awaySinceLastConsume` 的清除点仍是既有的 `consumeBacklog()`（`:289`，UI 展示完才清）—— **不要**新增第二个清除点。
   - **信号来源（必须定，否则「挂起文案」无从判断）**：`backlogText` 现只收 `count`（`BacklogSummary.kt:19`）⇒ 本 Task 改签名为 `backlogText(count: Int, suspended: Boolean): String?`；`suspended` 由 `FreezeStatsStore.lastResumeAtMs()`（在 `RECOVERY_WINDOW_MS` 内即视为挂起恢复）传入；三态（挂起 / 离线 / 0）各有用例。

**TDD 步骤 + 既有用例必改**：`SettingsRowsTest.kt:39-57` —— `deviceRows(...)` 增参会让该调用点**编译错**；`:46` 的 `assertEquals(5, rows.size)` 与 `:49`/`:52` 的下标 `3/4` 在加行后**必红**（新期望按实际行数重算）；`BacklogSummaryTest.kt:25` 的固定文案「离线期间收到 3 条消息」随 `backlogText(count, suspended)` 分流而变；导航用 `ShadowPackageManager` 断言目标组件。**另加一条**：抑制 Toast（同日已提示）时**仍必须调 `consumeBacklog()`** —— 否则 `_backlog` 跨天累积，次日提示会报出跨天累计数。RED ⇒ GREEN ⇒ 提交 `feat(android): 设置页后台状态与白名单自检（G3/D3）`。

---

## Task 13 — 文档收口与全量回归

- `client/AGENTS.md` §11 **逐条订正/新增**（缺任一条都会新旧并存）：
  1. **A9**（`AGENTS:222-223`）：改为「D4 已并入：冷启动也计数」，写明 `wasAway` 第三来源且 `countsAsOfflineBacklog` 签名未变；
  2. **「历史补洞」条**（`AGENTS:112`）「24h 由客户端按历史 timestamp 判定」→ 改为「id 水位线往回补到接上，上限 20 页 & 7 天，断点续传」；
  3. 同条「后台仅最新一条 +1 未读并弹通知、前台不 +1 不弹」→ 按 D7①/② 重写（行级未读计数 + N>1 汇总通知）；
  4. 同条「距上次 ≥60s 节流」→ 补注 force 绕过与「同一分钟一次」；
  5. **2026-10-01 条目 4**（`AGENTS:230`）「补洞判重接线无自动化守卫」→ 订正为「已由 `NoticeRepositoryHistorySyncTest` 守卫」（否则与本 Task 判据自相矛盾）；
  6. **新增** D7③（回前台不再全量置读、改按会话）与 D7①（前台补回也计入徽标）—— AGENTS 现文**并无**「全量置读」约束，属**新增**而非订正；
  7. **新增**打点 tag 约定 `[SUSPEND]/[RESUME]/[RECOVER]`（挂到 `AGENTS:205` 附近的 R12 打点清单）。
- ⚠️ spec §7 曾要求「在 AGENTS 与 **changelog** 记明」—— 仓库内**没有** client changelog；本 Task 明确改为**只改 AGENTS**，并同步删掉 spec §7 的 changelog 字样。
- 全量 JVM 回归：`bash client/android/rebuild-ui.sh :app:testDebugUnitTest --rerun` ⇒ 记录**实际**例数（≥ 403）/ suite / 失败数，写回 spec §6 与本节。
- `assembleRelease` 通过，记录 APK sha256（真机验收要用，且必须与设备侧 `pm path` 拉回的包逐字节一致）。

**验收判据**：回归 0 失败；AGENTS 里**不再存在**"冷启动恒不计数"的旧表述（否则新旧并存，后人会误读）。

---

## Task 14 — 真机验收（K90 / HyperOS 3；COL-AL10 可选对照）

> 前置：装 **release** 包（`adb install -r`，数据保留）；设备锁走 `~/.dsh/skills/real-machine-testing`；**所有 `settings put` 实验项用完必须还原**。

1. **长冻结补收**：打一条 `notice/task` 消息 → 熄屏 **≥12 分钟**（> 阈值 10 分钟）→ 亮屏：**≤3 秒**出现 `[RESUME]`+`[RECOVER]`，**≤30 秒**消息出现在会话里（日志原文 + 会话内容双证）。
2. **短冻结只验结果**：熄屏 ~7 分钟 ⇒ **≤30 秒**内断言消息补回，**不要求** `[SUSPEND]`。
3. **隔周期同文（本地同构）**：本地 `notice-server` + `adb reverse tcp:7777` 造同 topic/同 content、时间戳相差 1 天的两条 ⇒ **都入库**。（真机 `notice/quark` 连续两天只作**长期观察**：依赖外部 cron，**当天不可复现、不能拒**。）
4. **冻结发生在 CONNECTED 时**：连接正常但进程被冻（用 Task 6 的 `clock`/`lastSeen` 注入通道模拟「距上次存活 40 分钟」）⇒ 解冻后**≤30 秒**补回。
5. **无重连风暴**：**主要靠 JVM 用例守**（Task 6 风暴用例 + 用例 #10）；真机只断言「同一分钟内不出现第二行 `[RECOVER]`」——设备上无法保证多入口并发，勿写成「恰好一行」。
6. **无 ANR**：`recover()` 进行中，**10 秒内**点开一个会话能进详情；logcat 无 `ANR in com.notice.android`；发送一条消息不被 `fail_all_contracts()` 打挂（若打挂，文案要写明该语义）。
7. **打点预算（当天可判的代理判据）**：冷启动后静置 1 小时 ⇒ `[SUSPEND]/[RESUME]/[RECOVER]` 新增行数 ≤ 5；并**记录**环形日志当前大小/行数与最早日期，作为「保留期不下降」的留档（16 天保留期**当天无法判定**，只能事后复核）。
8. **D6**：用 `before_id` 直接构造翻页 ⇒ 跨 >24h 空档补齐；**断点续传**用**本地服务端造数据**触发上限（构造 >20 页或 >7 天的消息）——release 包无法 `run-as` 改 prefs，**不要**指望「注入 1 页配额」。
9. **D7**：徽标 = 行级未读数；后台补回 N>1 ⇒ 一条汇总通知、N=1 ⇒ 单条；打开会话才置读该会话。
10. **冷启动路径（D4）**：杀进程/重启 → 打一条消息 → 打开 app ⇒ 出现提示且计数生效。
11. **不可复现时的退路**：若当时设备状态（如 `bucket=5`）根本不冻，只要求出现一次**低频** `[SUSPEND] kind=NONE`，证明判定在跑。
12. **回滚确认**：所有临时 `settings put system` 项恢复原值（逐项 `settings get` 输出留档）。

---

## 验收清单

- [ ] Task 1–13 全部完成，且各自「验收判据」满足
- [ ] **mutation 证据已留档**：#1 对 `existsByFingerprint` 变体变红；#10 对去掉 `Mutex` 的变体变红；**风暴用例（Task 6）** 对去掉限流的变体变红
- [ ] 全量 JVM 单测 **0 失败**，例数 ≥ 403（实际数字写回 spec）
- [ ] `assembleRelease` 通过；APK sha256 记录在案
- [ ] 真机 12 项逐条有**原始输出**（日志 / `dumpsys` / 会话内容），无一条只写"看起来正常"
- [ ] `client/AGENTS.md` §11 的 A9 旧表述已订正
- [ ] 设备 `settings` 实验项全部还原

## 风险（实施视角；spec §7 是完整清单）

1. **阈值边缘**：`gapElapsed` 恰在 10 分钟附近的行为必须有用例（否则"该补的没补"会重现）。
2. **续传是新增状态面**：写坏/丢失必须降级为"多补一次"；Task 2 的损坏值用例守住它。
3. **D7①③ 是用户可见的行为变化**：实施时不要"顺手改回"全量置读或计数器口径。
4. **trim 豁免**：库可能暂时超过 `MESSAGES_LIMIT`，须由下一次常规 trim 收敛（不要把豁免写成永久）。
5. **接线遗漏**：Task 7 的清单要逐项勾；`BACKFILL_ONLY` 与 FGS 降级路径最容易漏。
6. **分批评审的代价（D5 已定为此）**：Wave 内多个 Task 一次性评审 ⇒ 单个 Task 的缺陷可能要到 Wave 末才被发现。缓解：Wave 内任务按**文件不相交**拆开；Lead 每 Wave 结束跑一次全量回归；**Task 5/6/7 所在 Wave 的 diff 要逐行看**（最容易埋下「该补的不补」这类静默缺陷）。