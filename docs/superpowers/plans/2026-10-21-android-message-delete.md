# Android 消息删除 + 长文三处截断 实施计划（v2）

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让用户能删除单条/多选/清空会话/清空全部消息（删了不再被补洞或重投递补回），并让 240K 这类长消息不再拖慢列表、会话摘要与通知。

**Architecture:** 墓碑表并入既有 Room DB（v4）。**不新建 DAO** —— 墓碑查询与三个 `@Transaction` 删除组合都加进 `MessageDao`（同一个 `@Dao` 可访问任意表），避免改动 21 处 `NoticeRepository(` 构造点。墓碑用 `id + fp` 自校验（防服务端 id 复用误伤新消息），`fp` 行只对本机发送行/指纹兜底行写（7 天窗）。实时与补洞两条入库路径在写库前拦截。补洞的"接上即停"从 `duplicate` 分支解耦；水位线单调不降并加 id 重置检测。长文侧新增 `PreviewText` 纯函数，在三处先截断再解析。

**Tech Stack:** Kotlin / Room / Robolectric（`@Config(sdk = [33])`）/ Markwon 4.6.2 / JUnit4 / kotlinx-coroutines-test。

**Spec:** `docs/superpowers/specs/2026-10-21-android-message-delete-and-preview-design.md`（v3 定稿，`f0ddf0a`）

## Global Constraints

- 测试：`bash client/android/rebuild-ui.sh :app:testDebugUnitTest --tests "<FQCN>"`；Robolectric 一律 `@Config(sdk = [33])`。
- 全量回归：`bash client/android/rebuild-ui.sh :app:testDebugUnitTest --rerun`（无 `--tests` 过滤），从 `app/build/test-results/testDebugUnitTest/TEST-*.xml` 聚合；已知 flake `NoticeRepositoryConnectTest` 若死锁则单跑确认。
- 数值：墓碑上限 **20000** 行、`fp` 窗 **7*24*3600*1000 ms**、分批 **500**、Markdown 截断 **2000**、纯文本截断 **500**。
- 日志只用 `NoticeLog`，前缀 `[TOMBSTONE]` / `[BACKFILL]`，**不得**打印正文。
- 详情页不装长按转发（保留"长按选段"）；A2（详情页超长保护）不做。
- 所有删除入口（含 `clearAll`）写墓碑；`trimToSize()` 容量淘汰**不写**墓碑。
- git message 中文；**不 push**（未获授权）。

## Review Focus

1. **服务端 id 复用/回退**：id 墓碑命中但指纹不符必须**放行**，否则新消息被永久吞掉；水位线要能检测回退并重置。
2. **清空全部后再次同步**：不得重扫 20 页、不得让 Phase 1 永不完成（请求数 == 1）。
3. **本机发送消息被删后**：回声不得复活、补洞不得以未读「收到」回来（7 天内）。
4. **详情页长按选段**不得被列表的多选长按转发破坏。
5. **240K 正文的会话摘要/通知**不得再整篇跑正则。

---

## File Structure

| 文件 | 职责 |
|---|---|
| `data/NoticeMigrations.kt`（新） | `MIGRATION_3_4` + `NoticeMigrations.ALL`（三类迁移的唯一清单） |
| `data/DeletedMsgEntity.kt`（新） | 墓碑实体 |
| `data/TombstoneKeys.kt`（新） | **纯函数**：行 → 墓碑行；命中判定（含 id 复用） |
| `data/MessageDao.kt`（改） | 墓碑查询 + 三个 `@Transaction` 删除组合 + 枚举查询 |
| `data/NoticeDatabase.kt`（改） | `version = 4`、entities、`deletedMsgDao` **不需要** |
| `NoticeApp.kt`（改，路径 `com/notice/android/NoticeApp.kt`） | 用 `addMigrations(*NoticeMigrations.ALL)`（**B1：漏注册 = 真机打不开库**） |
| `data/NoticeRepository.kt`（改） | 删除入口、两条路径拦截、水位线修复 |
| `ui/NoticeViewModel.kt`（改） | 暴露删除方法 |
| `ui/markdown/PreviewText.kt`（新） | **纯函数**：`markdown()` / `plain()` |
| `ui/markdown/MessageBodyView.kt`（改） | 列表侧长按转发（`!textSelectable` 才装；setter 里传 true 时摘掉） |
| `ui/SelectionState.kt`（新） | **纯函数**：多选态 |
| `ui/SelectionBar.kt`（新） | 多选工具条渲染（两个页面共用） |
| `ui/OverlayStack.kt`（改） | `register` 增 `beforeHide` |
| `ui/ConversationAdapter.kt`、`ui/list/MessageItemView.kt`、`ui/MessageAdapter.kt`（改） | 预览截断 + 长按 + 勾选态（**主列表是 `MessageAdapter`**） |
| `ui/SessionListAdapter.kt`、`notify/NotificationHelper.kt`（改） | 摘要走 `previewPlain`（具名接缝 `summaryOf` / `bodyPreview`） |
| `ui/MessageDetailView.kt` + `res/layout/fragment_message_detail.xml`（改） | 「删除」按钮 + 确认 |
| `ui/ConversationDetailView.kt` + `res/layout/view_conversation_detail.xml`（改） | 多选工具条 + 「⋮→清空该会话」；`load(...)` 增 `onClearTopic` 参数 |
| `MainActivity.kt`（改） | 主列表多选返回挂载点、`:274` 的覆盖层注册加 `beforeHide`、确认框文案 |
| `res/values/strings.xml`（改） | 新增 6 条文案 |
| `ui/SettingsRows.kt`、`androidTest/.../UiInteractionTest.kt`（改） | 文案断言同步 |

---

## Task 1: DB v4 + 墓碑实体 + 迁移清单与注册

**Files:** Create `data/DeletedMsgEntity.kt`、`data/NoticeMigrations.kt`、`app/src/test/java/com/notice/android/data/NoticeMigrationV3ToV4Test.kt`、`app/src/test/java/com/notice/android/data/MigrationRegistryTest.kt`; Modify `data/NoticeDatabase.kt`、`com/notice/android/NoticeApp.kt`、`data/MessageDaoTest.kt`（`:249`/`:254` 的版本断言）、`data/NoticeMigrationV2ToV3Test.kt`（`:82`/`:111` 的 `.addMigrations` 与 `:86`/`:114` 断言）

**Interfaces — Produces:**
```kotlin
@Entity(tableName = "deleted_msgs", primaryKeys = ["key_kind", "key_value"])
data class DeletedMsgEntity(
    @ColumnInfo(name = "key_kind") val keyKind: String,      // "id" | "fp"
    @ColumnInfo(name = "key_value") val keyValue: String,
    @ColumnInfo(name = "fp") val fp: String? = null,
    @ColumnInfo(name = "deleted_at") val deletedAt: Long,
)
object NoticeMigrations {
    val MIGRATION_3_4: Migration = object : Migration(3, 4) { override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS `deleted_msgs` (`key_kind` TEXT NOT NULL, `key_value` TEXT NOT NULL, `fp` TEXT, `deleted_at` INTEGER NOT NULL, PRIMARY KEY(`key_kind`, `key_value`))")
    } }
    val ALL: Array<Migration> = arrayOf(/* 既有的 MIGRATION_1_2 / MIGRATION_2_3 */, MIGRATION_3_4)
}
```
`NoticeDatabase`：`version = 4`、`entities = [NoticeMessageEntity::class, DeletedMsgEntity::class]`；**不新增 dao getter**（墓碑查询在 `MessageDao`，Task 2）。
`NoticeApp`（`com/notice/android/NoticeApp.kt`）：`.addMigrations(*NoticeMigrations.ALL)`（替换现在的逐个 addMigrations）。

- [ ] **Step 1: 写失败用例**
  - `NoticeMigrationV3ToV4Test`：手工建 v3（`user_version = 3`，DDL 见 Step 3 注释区）→ 应用 `MIGRATION_3_4` → 断言 `user_version == 4`、`deleted_msgs` 存在于 `sqlite_master`、`messages` 行数不变。
  - `MigrationRegistryTest`：断言 `NoticeMigrations.ALL.map { it.startVersion to it.endVersion } == listOf(1 to 2, 2 to 3, 3 to 4)`；**并扫描源码**断言 `NoticeApp.kt` 含 `addMigrations(*NoticeMigrations.ALL)`（B1：这是唯一能拦住"漏注册"的守卫，Robolectric 不覆盖生产 builder）。
- [ ] **Step 2: 跑红** `--tests "com.notice.android.data.NoticeMigrationV3ToV4Test"`、`--tests "com.notice.android.data.MigrationRegistryTest"` ⇒ FAIL（类不存在）。
- [ ] **Step 3: 实现** 上述三个文件；`MessageDaoTest`/`NoticeMigrationV2ToV3Test` 的断言与 `.addMigrations` 同步到 v4，并加 v2→v4 连续迁移用例（含 `deleted_msgs` 存在）。v3 手工建库 DDL 必须与 v3 实体逐列一致（`messages` 全列 + `id` PK）。
- [ ] **Step 4: 跑绿**：`NoticeMigrationV3ToV4Test`、`MigrationRegistryTest`、`MessageDaoTest`、`NoticeMigrationV2ToV3Test`。
- [ ] **Step 5: 提交** `git commit -m "feat(android): DB v4 墓碑表、迁移清单与生产注册"`。

## Task 2: 墓碑键规则（纯函数）+ MessageDao 墓碑面 + 上限清理

**Files:** Create `data/TombstoneKeys.kt`、`app/src/test/java/com/notice/android/data/TombstoneKeysTest.kt`、`app/src/test/java/com/notice/android/data/MessageDaoTombstoneTest.kt`; Modify `data/MessageDao.kt`

**Interfaces — Produces:**
```kotlin
object TombstoneKeys {
    const val KIND_ID = "id"; const val KIND_FP = "fp"
    const val FP_WINDOW_MS = 7L * 24 * 60 * 60 * 1000
    const val CAP = 20000
    private val NUMERIC_ID = Regex("^\\d+$")
    private val ID_WITH_TS = Regex("^(\\d+)#\\d+$")
    fun of(rowId: String, fingerprint: String, nowMs: Long): List<DeletedMsgEntity>
    fun decide(incomingFp: String, idRow: DeletedMsgEntity?, fpRow: DeletedMsgEntity?): Hit?
    data class Hit(val kind: String, val value: String)   // "id" | "id-reuse" | "fp"
}
// MessageDao 新增
@Query("SELECT * FROM deleted_msgs WHERE key_kind = 'id' AND key_value IN (:ids)") suspend fun findTombstonesByIds(ids: List<String>): List<DeletedMsgEntity>
@Query("SELECT * FROM deleted_msgs WHERE key_kind = 'fp' AND key_value IN (:fps) AND deleted_at >= :sinceMs") suspend fun findTombstonesByFingerprints(fps: List<String>, sinceMs: Long): List<DeletedMsgEntity>
@Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertTombstones(rows: List<DeletedMsgEntity>)
@Query("SELECT COUNT(*) FROM deleted_msgs") suspend fun tombstoneCount(): Int
@Query("DELETE FROM deleted_msgs WHERE (key_kind, key_value) NOT IN (SELECT key_kind, key_value FROM deleted_msgs ORDER BY deleted_at DESC, rowid DESC LIMIT :keep)") suspend fun trimTombstones(keep: Int): Int
```
`of`：行 id 匹配 `ID_WITH_TS` ⇒ `("id", group1, fp=fingerprint)`；匹配 `NUMERIC_ID` ⇒ `("id", rowId, fp=fingerprint)`；否则 `("fp", fingerprint, fp=null)`。
`decide`：**先判 id**：`idRow != null && idRow.fp == incomingFp` ⇒ `Hit("id")`；`idRow != null && idRow.fp != incomingFp` ⇒ `Hit("id-reuse")`（**短路，不再看 fp**）；否则 `fpRow != null` ⇒ `Hit("fp")`；否则 `null`。

- [ ] **Step 1: 写失败用例**
  - `TombstoneKeysTest`：① `"123#1700000000"` ⇒ 1 行 `("id","123",fp)`；② `"123"` ⇒ `("id","123",fp)`；③ `"local-123"` ⇒ `("fp",fp,null)`；④ 指纹兜底 id `"notice/x|修复 #123"` ⇒ `("fp", 该 id, null)`（**不得截断**）；⑤ `decide` 三分支 + `id-reuse` 短路（fpRow 非空也不改判）。
  - `MessageDaoTombstoneTest`（内存 Room）：⑥ `findTombstonesByFingerprints` 的 7 天窗（`deleted_at == now - FP_WINDOW_MS` 命中、早 1ms 不命中）；⑦ `trimTombstones` 真实 SQL：插 `CAP+300` 行（不同 `deleted_at`）⇒ 保留最新 `CAP`；同 `deleted_at` 插 10 行 ⇒ 保留**后插入**的（`rowid DESC` tie-break）。
- [ ] **Step 2: 跑红**。
- [ ] **Step 3: 实现** `TombstoneKeys` + `MessageDao` 五个新方法。
- [ ] **Step 4: 跑绿**。
- [ ] **Step 5: 提交** `git commit -m "feat(android): 墓碑双维键规则、DAO 墓碑面与上限清理"`。

## Task 3: 删除入口（DAO 事务 + 仓库 + ViewModel）

**Files:** Modify `data/MessageDao.kt`、`data/NoticeRepository.kt`、`ui/NoticeViewModel.kt`; Create `app/src/test/java/com/notice/android/data/NoticeRepositoryDeleteTest.kt`

**Interfaces — Produces:**
```kotlin
// MessageDao（@Transaction 方法；Room 允许一个 DAO 访问多表）
@Query("SELECT * FROM messages WHERE topic = :topic") suspend fun allByTopic(topic: String): List<NoticeMessageEntity>
@Query("SELECT * FROM messages") suspend fun allMessages(): List<NoticeMessageEntity>
@Transaction suspend fun deleteWithTombstones(ids: List<String>, nowMs: Long): Int
@Transaction suspend fun clearTopicWithTombstones(topic: String, nowMs: Long): Int
@Transaction suspend fun clearAllWithTombstones(nowMs: Long): Int
// 三者共同形态：枚举行 → 空则 return 0 → insertTombstones(rows.flatMap { TombstoneKeys.of(it.id, it.fingerprint, nowMs) }) → 删行 → if (tombstoneCount() > CAP) trimTombstones(CAP)
// NoticeRepository
suspend fun deleteMessages(ids: List<String>): Int      // 500 一批
suspend fun clearTopic(topic: String): Int
suspend fun clearAll()                                   // 改为写墓碑，签名不变
// NoticeViewModel
fun deleteMessages(ids: List<String>)
fun clearTopic(topic: String)
```
仓库三方法结尾统一：`reloadMessages()` + `onReminderStateChanged()`。

- [ ] **Step 1: 写失败用例** `NoticeRepositoryDeleteTest`：① 删 2 条 ⇒ 返回 2、`messages` 少 2、`deleted_msgs` 有 `("id", id, fp)`；② 再删同 ids ⇒ 返回 0 且墓碑 `deleted_at` 不变；③ 删本机发送行（`isOutgoing=true`，`id="local-…"`）⇒ 只有 `("fp", fingerprint, null)`；④ 600 条 ⇒ 两批全删；⑤ `clearAll` ⇒ 表空 + 墓碑条数 == 原条数（**端到端**）；⑥ `clearTopic` 只删该 topic；⑦ ★ **删一条未读重要行 ⇒ `onReminderStateChanged` 回调被触发**（用仓库上**既有的可赋值接缝** `onReminderStateChanged: (() -> Unit)?` 计数；1003 的实际退场由 Task 11 真机验收覆盖，`ReminderWiringTest` 的字段是私有的、不跨类复用）。
- [ ] **Step 2: 跑红**。
- [ ] **Step 3: 实现**。若 Room 拒绝 Kotlin 接口默认实现上的 `@Transaction`（无法核实，见风险），退化方案：把组合逻辑放在 `MessageDao` 的 `@Transaction` **抽象方法 + default 实现**（Room 2.6 支持），仍不引入 `db`。
- [ ] **Step 4: 跑绿** + `NoticeRepositoryConnectTest` 单跑。
- [ ] **Step 5: 提交** `git commit -m "feat(android): 消息删除入口(写墓碑 + DAO 事务)"`。

## Task 4: 实时路径拦截（只拦入站）

**Files:** Modify `data/NoticeRepository.kt`（`handleIncoming`，两处 `dao.upsert`：约 `:587`/`:610`）; Create `app/src/test/java/com/notice/android/data/NoticeTombstoneLiveTest.kt`

- [ ] **Step 1: 写失败用例**（走既有 `injectIncomingForTest`，它就是 `handleIncoming` 直通）：① 已删消息（id 墓碑）再次注入 ⇒ 不写库、未读不增；② 同 id **不同内容**（id 复用）⇒ 正常入库、内容为新内容（判 id-reuse 放行）；③ 本机发送行删除后，回声（同 topic+content）⇒ 不写库。**不断言"不弹通知"**（该层没有 notifier 注入点；由 Task 11 真机验收覆盖）。
- [ ] **Step 2: 跑红**。
- [ ] **Step 3: 实现**：在构造候选实体后、`dao.upsert` 前批量查两条墓碑并 `TombstoneKeys.decide(...)`；`Hit` 且 `kind != "id-reuse"` ⇒ `NoticeLog.i("TOMBSTONE", "skip=" + hit.kind)` 并 return。`sendReplyTo` 不拦。
- [ ] **Step 4: 跑绿** + `NoticeRepositoryIncomingTest`/`NoticeRepositoryPriorityTest` 全绿。
- [ ] **Step 5: 提交** `git commit -m "feat(android): 实时入库前拦截墓碑"`。

## Task 5: 补洞拦截 + 水位线修复

**Files:** Modify `data/NoticeRepository.kt`（`historySync` 约 `:747`、`runPagePhase` 约 `:863`、水位线写入约 `:820`、注释 `:937`）、`data/FreezeStats.kt`（KDoc `:61`）、`app/src/test/.../NoticeRepositoryWatermarkTest.kt`（新建）、`data/FreezeStatsTest.kt`（文案）

**Interfaces — Produces:**
```kotlin
// NoticeRepository（私有）
private fun observeWatermark(id: String?)   // 数值 id 入库成功后调用：prev==null 或 n>prev 时 setWatermarkId(n)
// runPagePhase 内部
var effectiveWatermark: String? = watermark   // 初值 = 入参 watermark；重置时置 null
```
**水位线语义（v3 修订，取代"从表推导 + 收尾单调写回"）**：水位线 = **已见过的最大数值 id**。
- 每次**数值 id 行入库成功后**调 `observeWatermark(id)`（实时入库与补洞入库**都调**）⇒ 不再读 `newestNumericId()`，**不会**被库里遗留的旧高 id 行抬回去（这正是上一版 B4 的缺陷）。
- **唯一允许写低值的地方** = 重置检测（见 Step 3.1）。

- [ ] **Step 1: 写失败用例** ① 删掉本地最新数值行后 sync ⇒ `watermarkId` **不下降**；② 整页被墓碑过滤 ⇒ 在 `id <= watermark` 处停（请求数 == 1）；③ `clearAll` 后 sync ⇒ `inserted == 0`、**请求数 == 1**、表仍空；④ id 重置（注入首页 maxId < watermark）⇒ 水位线**写成 maxId**（回退生效）；⑤ `watermark == null`（首装）⇒ 走"某页全已存在即停"旧路径；⑥ ★ fp 窗**过期后**同内容注入 ⇒ **放行入库**（与"窗内拦截"成对）。
- [ ] **Step 2: 跑红**。
- [ ] **Step 3: 实现**（顺序即执行顺序）：
  1. **重置检测**（`runPagePhase` 内、`stopAtWatermark == true` 的**首页**、未处理任何消息前）：`val maxPageId = page.messages.mapNotNull { it.id.toLongOrNull() }.maxOrNull()`；`val old = effectiveWatermark?.toLongOrNull()`；若 `maxPageId != null && old != null && maxPageId < old` ⇒ `effectiveWatermark = null`、`stats.setWatermarkId(maxPageId.toString())`、`NoticeLog.i("BACKFILL", "watermark reset from=$old to=$maxPageId")`。**这是唯一允许把水位线写低的地方**；因为收尾不再"从表推导"，写入后不会被抬回。
  2. **接上即停**：把现在嵌在 `if (duplicate)` 里的判据提到**每条消息的最前面**：`if (stopAtWatermark && effectiveWatermark != null && idAtOrBelowWatermark(m.id, effectiveWatermark!!)) { reachedBoundary = true; break }`。
  3. **墓碑过滤**：每行入库前 `decide` 命中 ⇒ 跳过入库并 `pageAllExist = false`（被删 ≠ 已存在）；停止只依赖第 2 步与 `pageAllExist`。
  4. **水位线推进**：**删掉** Phase 1 结束处原来"读 `dao.newestNumericId()` 再写回"的整段（约 `:820`），改为在**每次入库成功后**调 `observeWatermark(row.id)`；补洞批量入库循环里逐行调用。
  5. 注释/KDoc/测试文案改为"已见过的最大 id"。
- [ ] **Step 4: 跑绿** + `NoticeRepositoryHistorySyncTest` **25** 例全绿（尤其 `:533`）。
- [ ] **Step 5: 提交** `git commit -m "fix(android): 补洞水位线单调不降+接上即停解耦+id 重置检测+墓碑过滤"`。

## Task 6: `PreviewText` 纯函数

**Files:** Create `ui/markdown/PreviewText.kt`、`app/src/test/java/com/notice/android/ui/markdown/PreviewTextTest.kt`

**Interfaces — Produces:**
```kotlin
object PreviewText {
    const val MARKDOWN_LIMIT = 2000
    const val PLAIN_LIMIT = 500
    fun markdown(content: String): String = Markdown.normalize(truncate(content, MARKDOWN_LIMIT))
    fun plain(content: String): String = truncate(content, PLAIN_LIMIT)
    internal fun truncate(content: String, limit: Int): String
}
```
**契约（I2）**：`markdown()` **必须**仍调 `Markdown.normalize`（否则丢 HTML/autolink 行为，属回归）；截断发生在 normalize **之前**。

- [ ] **Step 1: 写失败用例** ① 短文本两函数原样（`markdown` 结果 == `Markdown.normalize(原文)`）；② 超长 ⇒ `length <= limit + 1` 且以「…」结尾；③ 切点回退到最后一个换行（构造切点前 5 字符无换行、前 50 字符有换行 ⇒ 断点在后者）；④ 不切断代理对；⑤ 未闭合 ``` 围栏在截断后被剥掉（结果不以落单 ``` 结尾）。
- [ ] **Step 2: 跑红** / **Step 3: 实现** / **Step 4: 跑绿** / **Step 5: 提交** `git commit -m "feat(android): 长文预览截断纯函数"`。

## Task 7: A1 接线（三处，具名接缝）

**Files:** Modify `ui/ConversationAdapter.kt:89`、`ui/list/MessageItemView.kt:77`、`ui/SessionListAdapter.kt:24`（抽 `summaryOf`）、`notify/NotificationHelper.kt:135-136`（抽 `bodyPreview`）; Create `app/src/test/java/com/notice/android/ui/PreviewWiringTest.kt`

- [ ] **Step 1: 写失败用例**（**必须经真实绑定路径**，勿自己 split —— I1；范式见 `MessageRenderPointsTest:162-209`）：
  ① `MessageItemView(ctx).bind(huge240k)` ⇒ 正文第 1 个文本子 View 的 `text.length <= 2001`；
  ② `SessionListAdapter.summaryOf(huge) == plainSummary(PreviewText.plain(huge))`；
  ③ `NotificationHelper.bodyPreview(huge) == plainSummary(PreviewText.plain(huge))`（默认 `maxChars=120`）；**第二处不能复用 `bodyPreview`**（那会先截到 120，200 被吃掉）：改为 `plainSummary(PreviewText.plain(entity.content), 200)`，并加断言 `plainSummary(PreviewText.plain(huge), 200).length <= 200`（I3）。
- [ ] **Step 2: 跑红** / **Step 3: 实现** / **Step 4: 跑绿**（+ `MessageRenderPointsTest`/`MessageBodyViewTest`）/ **Step 5: 提交** `git commit -m "perf(android): 列表/摘要/通知三处长文截断"`。

## Task 8: 多选态 + 长按转发（仅列表侧）

**Files:** Create `ui/SelectionState.kt`、`app/src/test/java/com/notice/android/ui/SelectionStateTest.kt`、`app/src/test/java/com/notice/android/ui/LongPressForwardTest.kt`; Modify `ui/markdown/MessageBodyView.kt`（`textBlock:307`、`imageBlock:394`、`noticeRow:562`、`textSelectable` setter）

**Interfaces — Produces:**
```kotlin
class SelectionState(val mode: Boolean = false, selected: Set<String> = emptySet()) {   // 构造处 selected.toSet() 防御性拷贝；手写 equals/hashCode/toString（无 copy()/componentN()）
    val count: Int get() = selected.size
    fun enter(id: String): SelectionState
    fun toggle(id: String): SelectionState
    fun exit(): SelectionState
}
```
转发规则：三处子 View 在 `!textSelectable` 时 `setOnLongClickListener { this@MessageBodyView.performLongClick() }`（**return 容器的结果**）；`textSelectable` setter 收到 `true` 时对已有子 View `setOnLongClickListener(null)`（详情页形态不装）。

- [ ] **Step 1: 写失败用例**
  - `SelectionStateTest`：enter/toggle/exit/count/0 条边界。
  - `LongPressForwardTest`：① `textSelectable=false` bind 一段 markdown ⇒ 内层 TextView `performLongClick()` ⇒ **容器监听被调用**（计数 lambda）；② `textSelectable=true`（详情页形态）bind ⇒ 内层 `performLongClick()` ⇒ **容器监听未被调用**（B5：不要断言 `isLongClickable`，`setTextIsSelectable(true)` 内部会 `setLongClickable(true)`，恒假）。
- [ ] **Step 2: 跑红** / **Step 3: 实现** / **Step 4: 跑绿**（+ `MessageDetailCopyTest` 13 例）/ **Step 5: 提交** `git commit -m "feat(android): 多选状态与列表侧长按转发"`。

## Task 9: 列表多选接线 + 返回键两个挂载点

**Files:** Modify `ui/OverlayStack.kt`、`ui/ConversationAdapter.kt`、`ui/list/MessageItemView.kt`、`ui/MessageAdapter.kt`、`ui/ConversationDetailView.kt`、`res/layout/view_conversation_detail.xml`（真实文件名；`ConversationDetailView.kt:58` 的 inflate）、`res/layout/activity_main.xml`（主列表工具条 `listSelectionBar`）、`MainActivity.kt`（`:274` 注册、`:355`/`:766` 返回入口、`:217`/`:413-416` 的 `messageAdapter`）、`res/values/strings.xml`; Create `app/src/test/java/com/notice/android/ui/SelectionWiringTest.kt`、`app/src/test/java/com/notice/android/ui/OverlayStackBeforeHideTest.kt`

**Interfaces — Produces:**
```kotlin
// OverlayStack
fun register(layer: T, afterHide: (T) -> Unit = {}, beforeHide: (T) -> Boolean = { false })
fun handleBack(): Boolean   // 顺序：栈顶可见层 beforeHide → dismissTransient → 关闭栈顶
// 三个适配器
var selection: SelectionState                       // setter 内 notifyDataSetChanged()
var onSelectionToggle: ((NoticeMessageEntity) -> Unit)?
var onDeleteSelected: (() -> Unit)?
// 覆盖层注册（MainActivity:274）
// ConversationDetailView 新增（供 OverlayStack<View> 无强转使用）
var selection: SelectionState
fun exitSelection()
fun onBackIntercept(): Boolean = if (selection.mode) { exitSelection(); true } else false
// MainActivity:274（conversationOverlay 需提升为字段；register 的 T = View，故用字段引用而非参数）
overlayStack.register(conversationOverlay, beforeHide = { conversationOverlay.onBackIntercept() })
// MainActivity 主列表（单列表）持有者与返回分支
private var listSelection = SelectionState()      // messageAdapter.selection = listSelection
// :355 与 :766 两处 handleBack 调用前：if (listSelection.mode) { listSelection = listSelection.exit(); renderListSelection(); return }
```
**多选工具条 layout 落点（定死）**：
- `view_conversation_detail.xml`：返回条下方插 `selectionBar`（`LinearLayout`、`visibility=gone`，含 `selectionCount`/`selectionDelete`/`selectionCancel`）；
- `activity_main.xml`：在 `listView` **上方**插同名 `listSelectionBar`（同三子 View）；
- 两个适配器/页共用 `internal fun renderSelectionBar(bar: View, state: SelectionState)`（`ui/SelectionBar.kt`，新文件）避免重复。

- [ ] **Step 1: 写失败用例** ① `OverlayStackBeforeHideTest`：`beforeHide` 返回 true ⇒ `handleBack()` 为 true 且层未关；false ⇒ 层关闭；`dismissTransient` 在 `beforeHide==false` 时仍生效。② `SelectionWiringTest`：长按进多选、点条目切换、**0 条时按返回仍退出多选**（`beforeHide` 必须**执行 exit 并返回 true**，不能只返回 `selection.mode` —— I10）、0 条时删除按钮禁用、`onDeleteSelected` 触发调用。
- [ ] **Step 2: 跑红** / **Step 3: 实现** / **Step 4: 跑绿**（+ `OverlayStackTest` 6 例 + `MessageDetailViewTest` + 返回键组合守卫 `MainActivityBackNavigationGuardTest:166-187`）/ **Step 5: 提交** `git commit -m "feat(android): 列表多选与返回键优先级"`。

## Task 10: 详情页删除 + 清空会话 + 文案同步

**Files:** Modify `ui/MessageDetailView.kt`、`res/layout/fragment_message_detail.xml`、`ui/ConversationDetailView.kt`（`load(...)` 增 `onClearTopic: (() -> Unit)? = null`，`ConversationDetailView.kt:92`）、`res/layout/view_conversation_detail.xml`（返回条插 `detailMoreBtn`；`ConversationDetailView.kt:58` 的真实布局）、`MainActivity.kt`（`:703` 调用点、`:1035` 确认框文案）、`res/values/strings.xml`、`androidTest/.../UiInteractionTest.kt`（`:118-130` 整句）、`ui/SettingsRows.kt`（`:193`）；Modify `app/src/test/java/com/notice/android/ui/MessageDetailLayoutTest.kt`; Create `app/src/test/java/com/notice/android/ui/MessageDeleteDialogTest.kt`

**新增文案（唯一来源 = `strings.xml`）**：
```xml
<string name="selection_count">已选 %1$d 条</string>
<string name="action_delete">删除</string><string name="action_cancel">取消</string>
<string name="delete_confirm_title">删除这条消息？</string>
<string name="delete_confirm_msg">删除后不会再从服务端补回。</string>
<string name="clear_topic_confirm_msg">删除后不会再从服务端补回。确定清空该会话？</string>
<string name="clear_all_confirm_msg">将删除本地全部消息记录，且删除后不会再从服务端补回。确定？</string>
```

- [ ] **Step 1: 写失败用例** ① `MessageDetailLayoutTest`：`detailMimeDelete` 存在、在返回条内、在 `detailMimeCopy` 之后。
①b `ConversationDetailLayoutTest`（新）：`detailMoreBtn` 存在、在返回条内、在 `detailConnChip` 之后；点击它弹出含「清空该会话」一项的 `PopupMenu`。② `MessageDeleteDialogTest`：点删除 ⇒ `ShadowAlertDialog` 最新弹窗 title 含「删除」（走 `strings.xml` 资源而非硬编码）；确认 ⇒ 记录数组断言顺序 **`onBack` 先、`deleteMessages` 后**。③ 文案：断言 `MainActivity` 与 `UiInteractionTest` 中**不再**出现旧整句「不影响 broker 端已发布内容」（真正含该词的是 `MainActivity.kt:1035` 与 `UiInteractionTest.kt:124`；`SettingsRows.kt:193` 是「不影响 broker 端内容」，要按实际字符串改，I4）。
**文案新整句（照抄）**：
- `SettingsRows.kt:193`：`SettingsRow.Action("清空全部消息", "删除本地全部消息记录,删除后不会再从服务端补回", onClearAll, icon = R.drawable.ic_ms_delete)`
- `MainActivity.kt:1035`：`setMessage("将删除本地全部消息记录，删除后不会再从服务端补回。确定？")`
- `UiInteractionTest.kt:124`：断言该整句（与上面逐字一致）。

**清空该会话入口（定死）**：`view_conversation_detail.xml` 返回条在 `detailConnChip` 之后插 `detailMoreBtn`（`TextView`「⋮」、`contentDescription=@string/clear_topic`）→ 点击 `PopupMenu` 单项「清空该会话」→ 二次确认 `clear_topic_confirm_msg` → `vm.clearTopic(topic)`；窄屏放不下时降级为返回条下方单独一行操作栏（spec 兜底）。

- [ ] **Step 2: 跑红** / **Step 3: 实现**（按钮 + 弹窗 + 顺序 + 「⋮→清空该会话」+ 文案；`clearAll` 后调 `refreshSettingsRows()` —— 该调用 `:1039` 已有，**新删除路径**才需要补）/ **Step 4: 跑绿** + `:app:compileDebugAndroidTestKotlin` / **Step 5: 提交** `git commit -m "feat(android): 详情页删除与清空会话入口，文案随墓碑语义更新"`。

## Task 11: 文档沉淀 + 全量回归

**Files:** Modify `client/AGENTS.md`（§11 新段）、`RELEASE.md`

- [ ] **Step 1: 全量回归** `bash client/android/rebuild-ui.sh :app:testDebugUnitTest --rerun` ⇒ 从 XML 聚合 suite/例数/失败数并记录。
- [ ] **Step 2: AGENTS §11**：墓碑 `id+fp` 自校验与 id 复用放行、fp 仅本机发送行/兜底行且 7 天窗双向、上限 20000、水位线单调+解耦+重置、A1 三处截断、长按仅列表侧、`trimToSize` 不写墓碑、清空全部不可逆。**并登记本轮未验证项**：真机 240K 滚动/摘要改善、多选手感、删除后 1003 退场、ARM 下 `plainSummary` 耗时、长按与选区在真机的竞争。
- [ ] **Step 3: RELEASE.md** 补一行口径（下次发布时并入）。
- [ ] **Step 4: 提交** `git commit -m "docs(client): 登记消息删除与长文截断的耐久结论"`。

---

## 风险（无法核实项，实现时若撞上按此退化）

- **Room 2.6.1 + Kotlin 接口 default 方法的 `@Transaction`**：未验证能否生成。若编译失败 ⇒ 把组合逻辑写成 `@Transaction` 抽象方法 + `default` 实现（Room 2.6 支持），仍不引入 `db`。
- **row-value `NOT IN (...) LIMIT`** 能否过 Room 编译器校验：未验证；若被拒 ⇒ 改成两步（`SELECT` 出要保留的键 → `DELETE` 其余）或 `trimTombstones` 改为 Kotlin 侧计算后按 id 删。
- **`NoticeLog` 无注入 sink**：打点类断言一律不做，靠真机日志验收。
- **`performLongClick` 在"可选中但无监听"时的返回值**：不做断言，只断言"容器监听是否被调用"。

## Self-Review

- **Spec 覆盖**：§3→Task 1–2；§4→Task 3；§5→Task 4–5；§5.1→Task 5；§6.1→Task 10；§6.2→Task 8–9；§6.3→Task 9；§6.4→Task 10；§7→Task 6–7；§8 的 15 条 → 分散在 Task 1–10（★ 三条：删除未读重要行→Task 3⑦、fp 窗过期放行→Task 5⑥、trimTo 真实 SQL→Task 2⑦）；§9→Task 11。
- **接口一致性**：`TombstoneKeys.of/decide`、`MessageDao.*`（无独立墓碑 DAO）、`SelectionState.*`、`PreviewText.*`、`OverlayStack.register`、三个适配器的 `selection` 跨任务一致。
- **TDD**：每个"写红"都给了会红的具体断言；三处假绿风险已消除（长按走真实绑定/断言监听被调用、预览走真实 bind 路径、文案断言指向真正含该词的文件）。
- **比例**：约 300 行 vs spec 177 行，未抄实现体。
