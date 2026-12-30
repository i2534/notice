# Android 判重时间窗(A 案) + 会话列表改按 topic 名称序 实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.
>
> 修订历史:
> - **v1**(2026-09-30)初稿。
> - **v2**(2026-09-30)两阶段审核后修订:独立只读审核 ×2(技术正确性 / 完整性与口径),去重后共 **2 Critical + 11 Important + 8 Minor**(逐条见文末「两阶段审核记录」),逐条实测核对属实后落地。v2 的实质变化:① **Task 重排**——仓库级断言红提到实现之前(原顺序自上而下拿不到红,审核 I1);② Task 4 片段修掉**编译不过**的 smart cast(审核 C1);③ DAO 由"时间戳最大"改**最小 |Δt|**(审核 I4,兼解 I5b);④ 显式登记 **id 权威的残余静默丢弃**(审核 C2/I5a)并立为**决策点 D1**;⑤ 风险章由 5 条补到 8 条并修正"重复入库一次"的低估(实际还会 +未读/弹通知);⑥ 文档收口从"只改状态行"扩到 AGENTS.md 现行约束条、bug 文档 H1/§6、"存量不自愈"改条件表述;⑦ 真机验收改 **release** 包(debug 与设备已装 release 签名冲突)。
> - **v2.1**(2026-09-30)决策点 D1 由用户裁定为「**保留**」(id 权威),plan 定稿,可交付实施。

**Goal:**
① 修掉 Android「正文逐字节恒定的重复消息被指纹去重静默丢弃」(见 `docs/superpowers/notes/2026-09-30-android-dedup-identical-content-bug.md`)——采用用户拍板的 **A 案:保留指纹定义 `topic|content`,只给判重加 5s 时间窗**,与 Web `server/web/src/lib/dedupe.js` 的 `DEDUPE_WINDOW_MS` 同值;
② 会话列表从「最后消息时间倒序」改为「topic 名称序」(用户拍板 1.1),消除「会话列表最新在上 / 单列表·详情最新在下」这一对相反序造成的观感矛盾。

**用户拍板口径(2026-09-30):**

| 问题 | 选项 | 裁定 |
|---|---|---|
| 会话列表排序 | 1.1 纯 topic 名称序 / 1.2 未读优先+名称序 / 1.3 保持现状 | **1.1 纯 topic 名称序** |
| 去重修复 | A 案(指纹不动 + 5s 窗) / B 案(指纹改 `topic\|title\|content` + Room 迁移回填) | **A 案** |

**为什么是 A 案:** B 案把指纹改成 `topic|title|content` 后,库里所有老行的 `fingerprint` 列取值失效,必须加 Room v3 迁移回填(`UPDATE messages SET fingerprint = topic || '|' || title || '|' || content`),否则老行与新口径查不到一起、补洞可能重复入库。A 案不动指纹列 ⇒ **零迁移、零 schema 变更、老行继续有效**(`NoticeDatabase.kt:14` `version = 2`,未改 `@Entity`),bug 根因(「指纹命中即丢、没有时间维度」)同样被 5s 窗解决。

## 决策点 D1(2026-09-30 **用户裁定:保留**)

**D1. `sameIdRow`(同 id 且同指纹 ⇒ 同一条,不看时间窗)** —— 裁定**保留**(= 本计划写法,与 Web `dedupe.js`、bug 文档 §6.1「服务端 id 权威」一致)。理由与已接受的代价如下,实施时不得再改口径:

- 保留的理由(实测场景):发送方载荷**不含 timestamp** 时,内核在**每次解析**时用 `Timestamp::now_ms()` 兜底(`core/notice-protocol/src/model.rs:20,126-127`)⇒ 离线重连后 **live 份(接收时刻)与历史补洞份(服务端保存时刻)时间差可以很大**,只靠 5s 窗会把同一条消息入库两次(重复行 + 重复通知)。服务端会给 JSON 载荷注入数字 id(`server/broker/payload.go:47-58`),两侧 id 相同 ⇒ `sameIdRow` 正好兜住。
- 代价(风险 6):**broker 存储被清理/从旧备份恢复导致 id 回退,且新消息与本地同 id 旧行「同 topic 同正文」**时,会被判成重投递而**静默丢弃**——即本 bug 的未覆盖子类。注意:旧代码同样丢弃(指纹命中即 SKIP),**不是回归**。
- **已裁决**:保留 id 权威(2026-09-30,用户确认)。备选方案(**未采纳**,仅留档):去掉 `sameIdRow` 或给它加时间上界 ⇒ 可消除风险 6,但上述「离线重连 + 无载荷时间戳」场景会退化为重复入库 + 重复通知;若将来要改口径,须同时反转 Task 1 的第三条守卫并删除 Task 4 的 `sameIdRow` 行,且重走评审。

**Architecture / 根因(代码位置已逐条核对):**

| 现象 | 位置 | 现状 |
|---|---|---|
| 判重无时间维度 | `data/NoticeRepository.kt:52` `fingerprint(topic, content)`;:58-62 `dedupAction` | `existsFp -> SKIP`,指纹命中即丢 |
| 实时路径 | `data/NoticeRepository.kt:404-413` `handleIncoming` | `dao.existsByFingerprint(fp)` 布尔判定 |
| 补洞路径 | `data/NoticeRepository.kt:523-525` `historySync` | 同一布尔判定,`continue` 跳过 |
| DAO | `data/MessageDao.kt:29-31` | 只有 `existsByFingerprint(Boolean)`,**拿不到已入库行的时间戳** |
| Web 对照 | `server/web/src/lib/dedupe.js:14,20-36` + `mqtt.js:188`/`store.js:75` | `DEDUPE_WINDOW_MS = 5000`;服务端数字 id 权威;其余 `topic|title|content` + 时间窗;**对已存在集合逐条比** |

**因果链:** 某主题正文恒定(如 `notice/quark` 的 `✅ 签到成功！  `)⇒ 第一条入库后,之后每一条都在 `existsFp -> SKIP` 被丢,无论在线与否、补洞是否覆盖。**影响仅 Android;Web 端不受影响。**

**修复策略(A 案):**

- 新增纯函数 `isSameMessage(sameIdRow, existingTs, incomingTs, windowMs = DEDUPE_WINDOW_MS)`(命名对齐 Web 的 `sameMessage`,避免与 `dedupAction` 形参 `isDuplicate` 撞名):
  - `sameIdRow == true`(库里存在**同 id 且同指纹**的行 ⇒ 重投递/回灌)⇒ 同一条,**不看时间窗**(取舍见 D1);
  - 否则:距来件**最近**的一条同指纹行与来件的时间差 `<= windowMs` ⇒ 同一条;
  - 都不满足 ⇒ 新消息(跨天/跨小时同文不再被吞)。
- `dedupAction` 入参 `existsFp` → `isDuplicate`,三态(回环优先 `STORE_ONLY`)不变。
- **指纹定义、`NoticeMessageEntity.fingerprint` 列、`fingerprintOf`、`storageId`(id 撞号派生主键)一律不动** ⇒ `NoticeRepositorySendTest:78` 的 `"notice|hi"` 断言继续成立。
- 会话列表:`groupSessions` 末行 `sortedByDescending { it.timestamp }` ⇒ `sortedBy { it.topic }`。

**明确不做(防范围膨胀):**

- ❌ 不改 Web 端 / `core/` / `server/`(服务端本就存重复,见 bug 文档 §1);❌ 不改单列表/会话详情「最新在下」(设计稿 `notice-android-ui-mockup-b.html:182,289`);❌ 不做未读优先/置顶;❌ 不改 `ECHO_WINDOW_MS = 60s` 回环抑制;❌ 不动 `storageId` 与 id 撞号语义(2026-09-18 回归修复);❌ 不删历史 spec 文档。

**Tech Stack:** Kotlin + Room + Robolectric(JVM 单测)。

**测试环境前置(gitignored,新 worktree 会直接不可用):** `bash client/android/rebuild-ui.sh` 需要 `client/android/local.properties`(本 checkout: sdk.dir=/home/lan/Android/Sdk)与 `client/android/app/src/main/jniLibs/arm64-v8a/libnotice_ffi.so`;当前**均已满足**,且 `core/` 无比 .so 更新的 `*.rs` ⇒ 纯 Kotlin 改动走它成立。release 打包另需 `client/android/release.keystore` + `client/android/key`(均在)。

**测试基线(引用 client/AGENTS.md R12 段;审核方已从磁盘 `app/build/test-results/testDebugUnitTest/*.xml` 实测复核):** 全量 JVM 单测 **389 例 / 59 suite / 0 失败**。本计划新增 **12 例**(仓库级 3 + 纯函数 4 + DAO 3 + 会话排序 2;被改写的既有用例不计入)⇒ **401**。

**File Structure(改动锁定):**

| 文件 | 责任 | 任务 |
|---|---|---|
| `…/data/NoticeRepository.kt` | `DEDUPE_WINDOW_MS` + `isSameMessage` + `dedupAction` 签名;实时/补洞两处接线 | Task 2/4/5 |
| `…/data/MessageDao.kt` | 新增 `nearestByFingerprint` / `findById`;改类注释 | Task 3 |
| `…/ui/NoticeViewModel.kt` | `groupSessions` 排序改名称序 + 注释 | Task 6 |
| `…/test/…/data/NoticeRepositoryTest.kt` | 纯函数守卫(改写 3 + 新增 4) | Task 2 |
| `…/test/…/data/MessageDaoTest.kt` | 新 DAO 方法守卫(3) + 头注释 | Task 3 |
| `…/test/…/data/NoticeRepositoryIncomingTest.kt` | 仓库级守卫(新增 3 + 改写 1) | Task 1 |
| `…/test/…/ui/NoticeViewModelTest.kt` | 会话排序守卫(改写 1 + 新增 2 + 头注释) | Task 6 |
| `…/test/java/com/notice/android/**repository**/NoticeRepositorySendTest.kt` | **不改**;仅作为"指纹未变"证据(`assertEquals("notice|hi", …)`)。⚠ 包名是 `com.notice.android.repository`,**不在 `data/` 下**(审核 M5) | 证据 |
| `client/AGENTS.md` §11 | 订正现行两条约束(第 110-111 行)+ 追加落地结论 | Task 7 |
| `docs/superpowers/notes/2026-09-30-android-dedup-identical-content-bug.md` | H1 标题 / 状态行 / §6 抬头 / §5 条件化 | Task 7 |
| `client/android/e2e/README.md:60`、`client/android/e2e/run-e2e.sh:165` | 「重复同一条会被 SKIP」口径补时间窗 | Task 7 |

---

## Task 0(可选,建议):建分支

- [ ] `git switch -c feat/android-dedupe-window-and-session-order`。

## Task 1:先写仓库级 RED 用例(断言级红,先于一切实现)

> 顺序说明(审核 I1):这三条用例只调用既有接缝 `injectIncomingForTest`(`NoticeRepository.kt:468-477`),`timestampMs` 可显式传入 ⇒ **能编译、能真的看到红**,是本计划唯一的断言级 RED。纯函数用例(Task 2)与 DAO 用例(Task 3)在实现前只能编译失败,属「编译失败型 RED」。

- [ ] **1.1** `NoticeRepositoryIncomingTest.kt` 新增:
  - `identicalContentDaysApartIsNotDropped` **`[真RED]`** —— **本 bug 正身**:同 topic、同正文、id 不同、`timestampMs` 相差 24h ⇒ 断言 `messages.value.size == 2`(修前:旧代码 `existsFp -> SKIP` ⇒ 1 行)。
  - `identicalContentWithinWindowIsStillSkipped` **`[回归守卫]`**(修前也绿)—— 同 topic、同正文、id 不同、`timestampMs` 相差 1_000ms ⇒ 断言 1 行。
  - `sameServerIdSameContentFollowsIdAuthority` **`[回归守卫 + 决策点 D1 的固化]`**(修前也绿)—— 同 id、同正文、`timestampMs` 相差 1h ⇒ 断言 1 行;用例内**必须写明注释**:这是 D1 有意取舍(id 权威优先),不是漏洞固化后的期望行为。
- [ ] **1.2** 改写既有 `duplicateFingerprintIsSkippedEvenWithDifferentId`(第 82-89 行):两次注入**显式传** `timestampMs = T0` / `T0 + 10`(审核 I5:原实现依赖两次 `System.currentTimeMillis()` 落在 5s 内,CI 卡顿即 flaky)。
- [ ] **1.3 记录 RED。** 跑 `bash client/android/rebuild-ui.sh :app:testDebugUnitTest` ⇒ 期望 **1 条红**(`identicalContentDaysApartIsNotDropped`)且其余绿。把命令与原始输出记入执行记录(这是"守卫有效"的证据)。

## Task 2:判重纯函数 + 时间窗

- [ ] **2.1 先改守卫(`[编译失败型RED]`)。** `data/NoticeRepositoryTest.kt`:
  - 改写 `dedupActionEchoStoresOnly`(第 44-49 行)、`dedupActionSkipsOnlyOnFingerprintHit`(第 51-55 行,同时改名 `dedupActionSkipsOnlyOnDuplicate`)、`dedupActionDoesNotSkipOnIdCollisionAlone`(第 64-67 行):命名实参 `existsFp = x` ⇒ `isDuplicate = x`。
  - 新增 4 例:`isSameMessageWithinWindowHitsBoundary`(`isSameMessage(false, 1_000L, 6_000L) == true`,边界 5000 命中,与 Web `dedupe.js:36` 的 `<=` 一致)、`isSameMessageOutsideWindowIsNewMessage`(`6_001L ⇒ false`)、`isSameMessageTrueWhenSameIdRowEvenFarApart`(`true, 1_000L, 1_000_000L ⇒ true`)、`isSameMessageFalseWhenNoExistingRow`(`false, null, 1L ⇒ false`)。
  - 改头部注释(第 13-15 行:指纹 / dedupAction / isEcho 三条说明)。
- [ ] **2.2 实现。** `NoticeRepository.kt` 顶部纯函数区:
  - `const val DEDUPE_WINDOW_MS = 5_000L`(注释:与 `server/web/src/lib/dedupe.js:14` 同值)。
  - `fun isSameMessage(sameIdRow: Boolean, existingTs: Long?, incomingTs: Long, windowMs: Long = DEDUPE_WINDOW_MS): Boolean = sameIdRow || (existingTs != null && abs(incomingTs - existingTs) <= windowMs)`(统一默认值写法,审核 M4)。
  - `dedupAction` 首参 `existsFp` ⇒ `isDuplicate`(三态与优先级不变),KDoc 同步。
  - `fingerprint(...)`、`ECHO_WINDOW_MS` **不动**。
- [ ] **2.3 验证。** 全量单测:应仍只有 Task 1 那 1 条红(本任务用例转绿)。

## Task 3:DAO 取回可比行

- [ ] **3.1** `data/MessageDao.kt` 新增(置于 `existsByFingerprint` 之后):
  ```kotlin
  /** 距 [ts] **最近**的一条同指纹行(按 |timestamp - ts| 取最小)。
   *  为什么不是 ORDER BY timestamp DESC:补洞/重放是乱序的,`最大时间戳` ≠ `时间上最近`
   *  (已存 T0 与 T0+100s、来件 T0+3s 时,取后者会差 97s 而误判为新消息)。 */
  @Query("SELECT * FROM messages WHERE fingerprint = :fp ORDER BY ABS(timestamp - :ts) ASC LIMIT 1")
  suspend fun nearestByFingerprint(fp: String, ts: Long): NoticeMessageEntity?

  /** 按 id 取单行(判「同 id 同指纹 = 重投递/回灌」用;无则 null)。 */
  @Query("SELECT * FROM messages WHERE id = :id LIMIT 1")
  suspend fun findById(id: String): NoticeMessageEntity?
  ```
  - `existsByFingerprint` **保留**(MessageDaoTest:72/73/84 仍在用),改 KDoc;同时改**类注释 `MessageDao.kt:12`**(判重依据已不是它)与 `MessageDaoTest.kt:21` 头注释(审核 M3)。
  - 不加索引:表被 `MESSAGES_LIMIT = 500`(`NoticeRepository.kt:622`)限死,全表扫可接受。
  - `nearestByFingerprint` 返回 null ⟺ 库中无同指纹行 ⇒ 与旧 `existsByFingerprint=false` 等价,故调用点的等价改写成立。
- [ ] **3.2 守卫(`[编译失败型RED]`)。** `data/MessageDaoTest.kt` 新增 3 例:`nearestByFingerprintPicksClosestByAbsDiff`(同指纹三条 ts=1/9/5,来件 ts=6 ⇒ 返回 5 而不是 9)、`nearestByFingerprintNullWhenAbsent`、`findByIdReturnsRowOrNull`。
- [ ] **3.3 验证。** 全量单测:仍只剩 Task 1 的 1 条红。

## Task 4:实时接收路径接入(`handleIncoming`)

- [ ] **4.1** `NoticeRepository.kt:404-413` 替换为:
  ```kotlin
  val serverId = m.id ?: fingerprint(topic, m.content)   // 原样保留(派生主键要用)
  val fp = fingerprint(topic, m.content)
  val existsId = dao.existsById(serverId)                // 原样保留:不是 existsById(m.id);无 id 时按指纹兜底查
  // ⚠ NtNoticeMessage.id 是 uniffi 生成的 **var**(notice_ffi.kt:2171)⇒ 必须先取局部 val,否则 smart cast 不成立(编译不过)。
  val incomingId = m.id
  val sameIdRow = incomingId != null && dao.findById(incomingId)?.fingerprint == fp
  val existing = dao.nearestByFingerprint(fp, m.timestampMs)
  val action = dedupAction(
      isDuplicate = isSameMessage(sameIdRow, existing?.timestamp, m.timestampMs),
      isEcho = isEcho(m.timestampMs, fp, lastSentFp, lastSentTs),
  )
  ```
  - 第 414-418 行日志条件 `existsId && !existsFp` ⇒ `existsId && existing == null`(逻辑等价,标签 `idCollision->derivedKey` 不变);`existsFp` 变量删除(否则编译不过)。
  - `DedupAction.STORE_ONLY` 分支 `if (!existsFp)` ⇒ `if (existing == null)`(等价)。
  - `DedupAction.NOTIFY` 分支、`storageId(serverId, existsId, m.timestampMs)` **不动**(id 撞号派生键的回归修复不得回退)。
  - `sameIdRow` 刻意**不加**「仅十进制数字 id」判定(与 Web `isServerId` 不同):Android 把 `id` 当主键用,「同 id + 同指纹」在任何 id 形态下都只能是同一条。取舍见 D1。
- [ ] **4.2 验证。** `NoticeRepositoryIncomingTest` 现有 5 例 + Task 1 三条全绿;尤其 `idCollisionWithDifferentContentKeepsBothUnderDerivedKey`(第 91-101 行)不得破。

## Task 5:补洞路径接入(`historySync`)

- [ ] **5.1** `NoticeRepository.kt:520-531` 的判定改为与实时路径同源:
  ```kotlin
  val fp = fingerprint(m.topic, m.content)
  val sameIdRow = dao.findById(m.id)?.fingerprint == fp      // HistoryMessage.id 是 val String(NoticeRepository.kt:117-126),可直接用
  val existing = dao.nearestByFingerprint(fp, m.timestampMs)
  if (isSameMessage(sameIdRow, existing?.timestamp, m.timestampMs)) continue
  pageAllExist = false
  ```
  - `pageAllExist` 语义不变;**注意**:修前「跨天同文」会让整页判为全已存在而提前 `break` —— 修后这类消息不再算重复(本 bug 的另一半)。
  - 第 527 行 `storageId(m.id, dao.existsById(m.id), m.timestampMs)` 保持。
- [ ] **5.2 验证。** 全量单测 0 红(Task 1 的三条也应全绿)。

## Task 6:会话列表改 topic 名称序

- [ ] **6.1 先改守卫(`[真RED]`)。** `ui/NoticeViewModelTest.kt`:
  - 第 36-45 行 `groupTakesLatestPerTopicSortedDesc` ⇒ 改名 `groupTakesLatestPerTopicSortedByName`;断言由 `listOf("t2","t1","t3")` 改 `listOf("t1","t2","t3")`;「组内取最后一条」断言改 `assertEquals(3L, s[0].timestamp)`。**必须保留原有时间戳赋值(1/5/3/2)** ⇒ 旧实现下是 `t2,t1,t3`,新实现是 `t1,t2,t3`,真 RED。
  - 新增 `sessionOrderIsStableWhenNewMessageArrives`:同一 topic 集合,追加一条**最新时间**的新消息 ⇒ 顺序不变(旧实现会把它顶到首位)。
  - 新增 `sessionOrderIsDeterministicWithSlashTopics`:主题 `notice/quark`/`notice`/`notice/opencode`,**时间戳按名序的反序给**(审核 M2:否则旧 `sortedByDescending` 也可能通过 ⇒ 假绿)⇒ 断言 `listOf("notice","notice/opencode","notice/quark")`。
  - 改头部注释第 17 行「按最后消息时间倒序」(审核 M1)。
- [ ] **6.2 实现。** `ui/NoticeViewModel.kt`:第 31 行注释改「按 topic 名称序(2026-09-30 起);组内仍取时间最大的一条做摘要」;第 43 行 `sortedByDescending { it.timestamp }` ⇒ `sortedBy { it.topic }`。`SessionItem.timestamp`/`hasUnread`/`sessionsFilter`/`filterUnread` **不动**。
- [ ] **6.3 说明(供评审)。** 名称序下「新消息只在未读角标体现、列表不重排」是有意为之(用户 1.1 裁定);单列表/会话详情仍「最新在下」,与设计稿一致。

## Task 7:回归、release 打包、真机验收与文档收口

- [ ] **7.1 全量回归:** `bash client/android/rebuild-ui.sh :app:testDebugUnitTest` ⇒ 期望 **401 例 / 0 失败**;由 `app/build/test-results/testDebugUnitTest/*.xml` 聚合复核(勿引用旧数字)。
- [ ] **7.2 打包:** `bash client/android/rebuild-ui.sh :app:assembleRelease`（**不是 debug**）。理由:COL-AL10 上装的是 **release** 包(AGENTS.md R12 §5),debug/release 签名不同 ⇒ `adb install -r` 必失败;`release.keystore` + `key` 本 checkout 齐备,宿主可直出 release(审核 I6)。
- [ ] **7.3 真机验收(需授权;有副作用):**
  - **前置授权**:升级安装用 `adb install -r`;**若签名冲突需 `adb uninstall`(清数据)** —— 这一步必须单独获得用户授权(AGENTS.md U2–U7「未验证/留档①」已记录该冲突)。
  - 会话列表顺序 = topic 名称序(证据:`adb shell uiautomator dump /sdcard/d.xml` 后按文档序读 `sessionTopic`);单列表 / 会话详情仍「最新在下」(回归)。
  - **bug 正身**:同一主题连发两条**逐字节相同**的正文,间隔 >5s ⇒ 两条都入库、都通知;间隔 <5s ⇒ 只入库一条。⚠ 会向真实主题投递消息,**须单独授权**。
  - 说明:补洞侧可顺带验证「修复后 24h 窗内被丢的那条会不会被补回」(见风险 8)。
- [ ] **7.4 文档收口(三处,不止状态行):**
  - **`client/AGENTS.md` §11**:① **订正现行约束**——第 110 行「须按『`id` 或 `topic|content` 指纹』去重/时间窗抑制」与第 111 行「`topic|content` 指纹双去重」已不准确,按该文件对历史口径的既有做法标注「**2026-09-30 起被『指纹 + 5s 时间窗 + 同 id 同指纹』取代**」;② 追加落地条(判重口径、会话列表 topic 名称序、单列表/详情仍最新在下、D1 取舍)。
  - **bug 文档**:H1 标题(:1)去掉「未修」、状态行(:4)改「**已修(A 案)**」并附实测、§6 抬头(:87)标注为「历史决策记录(2026-09-30 采纳方向 1 的 A 案实现)」、§5(:82-85)改**条件表述**(见风险 8)。
  - **`client/android/e2e/README.md:60` 与 `run-e2e.sh:165`**:把「仓储按 `topic|content` 指纹去重,重复同一条会被 SKIP」补成「指纹 + 5s 时间窗(2026-09-30 起);脚本仍每轮发唯一正文」。
- [ ] **7.5 提交:** 只做本地提交,中文 commit message;push 需另行授权。

---

## 风险与已知缺口(如实登记;勿写成"已解决")

1. **双来源时间语义**:实时份用载荷时间戳(缺省时内核 `now_ms()`)、历史份用服务端保存时间(`docs/superpowers/notes/2026-09-10-notice-send-paths-webhook-vs-mqtt-note.md:79`),两侧可能相差 >5s ⇒ 该条会被判为新消息:后果**不只是重复一行**,而是 `NOTIFY` 分支的 **+未读并发射「新消息」事件**(前台不弹、后台弹,见 `NoticeRepository.kt:437-455`)⇒ 用户看到**重复通知/未读**。兜底:**他人消息**常规路径两侧 id 相同(`sameIdRow`)才成立;⚠ **本机自发消息这一兜底不成立** —— 本地行主键是 `local-<now>`、时间戳用设备墙钟,服务端 / 实时回环给的是**数字服务端 id + 另一侧时间戳**,`sameIdRow` **恒 false**,只剩 5s 窗;设备/服务端时钟偏差、离线补发、QoS1 晚到回环都会让 |Δt| > 5s ⇒ 必须靠 `existingIsOutgoing` 认领(见风险 9)。
2. **无 id 报文的双来源去重退化**(审核 I3):实时份无 id 时主键=fingerprint(`NoticeRepository.kt:586`),此时 `sameIdRow` 恒为 false ⇒ 只能靠 5s 窗;历史份带数字 id 且时间差 >5s 时 ⇒ 重复入库 + 重复通知。**旧代码不会重复**(无条件指纹跳过)⇒ **这是 A 案引入的已知回归**;仅非 JSON 载荷(服务端不注入 id)才可能命中。
3. **`trimToSize` 可能淘汰最后一条同指纹行**(`MessageDao.kt:38-39`,`MESSAGES_LIMIT=500`):此后晚到的重投递会被当新消息 ⇒ 重复行 + 重复通知。环形窗口的固有代价,不修。
4. **只比「最近一条同指纹行」而非 Web 的「逐条比全集合」**(审核 I5b):同指纹存在多行、且与来件都不在 5s 窗内时,晚到的旧重复会被再入库一次。已用 `nearestByFingerprint`(最小 |Δt|)缓解,未消除。
5. **回环抑制不动**(60s 窗 + 指纹);若后续有人把 `ECHO_WINDOW_MS` 与 `DEDUPE_WINDOW_MS` 合并需重走评审。
6. **id 权威的残余静默丢弃**(审核 C2/I5a,**决策点 D1**):broker 存储重置 ⇒ id 回退,若新消息与本地同 id 旧行**同 topic 同正文**,`sameIdRow` 会把它判成重投递 ⇒ **静默丢弃**,与旧代码表现相同(非回归,但是本 bug 的未覆盖子类)。要彻底消除须接受风险 1/2 的重复通知。
7. **A 案指纹不含 `title`(Web 含)**:「同 topic + 同正文 + 不同 title、且相隔 ≤5s」会被并成一条,Web 会判两条。概率极低,登记为已知差异;完全对齐须走 B 案。
8. **存量影响的准确口径**(审核 I4):修复后首次 `historySync` 时,**仍落在 24h 窗内**的被丢消息(`HISTORY_WINDOW_MS`,`NoticeRepository.kt:41`/`:112`/`:522`)会被判为新消息并**补回**;窗外的不会。bug 文档 §5 原写「4 条 quark 仍缺、只对新消息生效」是**绝对结论,不成立**,Task 7.4 要求改条件表述。
9. **自发消息的同指纹认领(`existingIsOutgoing`)及其代价**(2026-10-01 终审修复波 F1):`isSameMessage` 增加 `existingIsOutgoing` 短路 —— 已存同指纹行是**本机发出**时一律判为同一条(不看时间窗),恢复「本机自发消息经补洞/回环不重复入库、不误报未读/通知」的旧行为(本分支此前是净回归)。**代价**:与自发内容逐字相同的**他人**新消息会被判重(旧代码亦如此,非新增回归);该短路只在「本机曾发过完全相同的 `topic|content`」时生效。

## 验收清单

- [ ] `DEDUPE_WINDOW_MS = 5000`,与 `server/web/src/lib/dedupe.js:14` 同值;边界 `<=`
- [ ] 同主题、同正文、相隔 24h 的两条消息**都入库**(Task 1 的断言级红 → 绿,已记录原始输出)
- [ ] 相隔 ≤5s 的同文(双来源/回环)仍只入库一条
- [ ] 同 id 同指纹的晚到重投递仍只入库一条(D1 有意取舍,用例内已注明)
- [ ] id 撞号 + 内容不同 ⇒ 两条都留且新行用派生主键(既有回归不破)
- [ ] 指纹定义 / `fingerprint` 列 / Room 版本**未变**(`NoticeRepositorySendTest:78` 仍绿);指纹仍不含 `title`(风险 7)
- [ ] `groupSessions` 输出为 topic 名称序;新消息到达后顺序不变
- [ ] 单列表 / 会话详情仍「最新在下」(真机 dump 复核)
- [ ] 全量 JVM 单测 0 失败;数字按实际运行结果写文档

## 两阶段审核记录(2026-09-30)

独立只读审核 ×2(新上下文、未携带对话背景、未改任何文件),结论已逐条**实测复核**后落地:

| 编号 | 级别 | 发现 | 处理 |
|---|---|---|---|
| C1 | Critical | Task 4 片段对 `var id`(uniffi 生成,`notice_ffi.kt:2171`)做 smart cast ⇒ 编译不过 | 已改:先取 `val incomingId = m.id`;并在片段处写明原因 |
| C2 | Critical | `sameIdRow` 无界 ⇒ id 回退 + 同正文时静默丢弃 | 保留默认 + 显式登记为风险 6 + 立为**决策点 D1** + 用例注明取舍 |
| I1 | Important | RED 顺序自相矛盾,自上而下拿不到红 | Task 重排:仓库级 RED 提为 Task 1(唯一断言级红) |
| I2 | Important | AGENTS.md §11 现行两条约束未订正,只追加会新旧并存 | Task 7.4 增加"订正第 110/111 行" |
| I3 | Important | bug 文档只改状态行 ⇒ 标题/§6 与状态互相矛盾 | Task 7.4 扩为改 H1 + 状态 + §6 抬头 |
| I4 | Important | 「存量不自愈」是绝对结论,24h 窗内那条会被补回 | 风险 8 + Task 7.4 改条件表述 |
| I5b | Important | 只比最近一条,Web 是逐条比全集合 | DAO 改 `nearestByFingerprint`(最小 \|Δt\|),风险 4 登记残留 |
| I5c | Important | `trimToSize` 淘汰同指纹行 | 风险 3 登记 |
| I5d | Important | 风险 1 低估:还有 +未读/弹通知 | 风险 1 改写 |
| I6 | Important | 真机验收用 debug 会撞设备已装 release 签名 | Task 7.2 改 `assembleRelease`;7.3 标注卸载清数据须授权 |
| I5(R1) | Important | 既有用例依赖墙钟 <5s,flaky | Task 1.2 显式传 `timestampMs` |
| I4(R1) | Important | `ORDER BY timestamp DESC` 是"最大"不是"最近" | Task 3.1 改 `ORDER BY ABS(timestamp - :ts)` |
| I3(R1) | Important | 无 id 报文的双来源去重退化(旧代码不会重复,新代码可能重复一次) | 风险 2 显式登记为 A 案引入的已知回归 |
| M1-M5 / M1-M4 | Minor | 测试头注释、e2e 口径、`windowMs` 默认写法、`NoticeRepositorySendTest` 路径、Task 2/3 RED 性质、slash 用例时间戳、副作用授权标注 | 均已写进对应 Task |
| 正面 | — | 路径/行号/函数名全部属实;基线 389/59/0 与 401 自洽;"只改 Android"在代码层成立;`rebuild-ui.sh` 前置在本 checkout 满足 | 计划中已补前置说明 |

## 证据(2026-09-30 真机取证,COL-AL10 / 1.1.2 / versionCode 5)

```text
# 会话列表(最新在上 → 改成名称序后应由 notice 打头)
notice/quark(12 分钟前) → notice/opencode(13h) → notice/llama(14h) → notice/golden(14h)
→ notice(09-27 17:56) → notice/security(09-27 07:30) → notice/test(09-25 15:55) → notice/host_check(09-25 10:20)

# 单列表(最新在下,保持不动)
crons llama.cpp 更新日志 / notice/llama 14h → crons opencode 更新日志 / notice/opencode 13h
→ crons 夸克网盘签到结果 / notice/quark 13 分钟前

# 会话详情 notice/test(最新在下,保持不动)
bubble 09-25 12:24 → 12:24 → 12:39 → 15:19 → 15:55
```

对照证据:`docs/superpowers/design/notice-android-ui-mockup-b.html:182`(`▼ 最新在下 · 单列表`)、`:289`(`单列表:单一消息流(最新在下、卡片式)`);`docs/superpowers/specs/2026-09-07-notice-android-ui-design.md:48-49`(第 48 行「全部消息按时间倒序」与第 49 行「最新在下」**自相矛盾**,本次以设计稿为准并在 `client/AGENTS.md` 收敛口径)。
