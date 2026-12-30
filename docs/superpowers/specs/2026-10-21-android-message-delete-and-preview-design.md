# Android 消息删除（单条/多选/清空会话/清空全部）+ 长文三处截断 — 设计 — inner-source

- 日期：2026-10-21（**v3**：吸收独立评审两轮 —— 3 阻断 + 6 重要 + 8 次要，以及复核的 12 个新问题 N1–N12）
- 分支：`feat/android-message-delete`（拟）
- 关联：`client/AGENTS.md` §11；评审报告 `/tmp/review-delete-spec/report.md`
- 状态：设计稿 v3（待人类评审后进入 writing-plans）

## 1. 背景与目标

用户诉求：① **能删除对话中的部分消息**；② **遗留长消息（240K 正文）仍会让手机卡顿**。

### 1.1 卡顿根因（已只读定位）

- 列表气泡：`ConversationAdapter.bind` / `MessageItemView.bind` 把**整篇**交给 Markwon；`setCollapseToLines(5)` 只夹布局行数，解析/span 成本仍是 O(全文)。
- **会话列表摘要**：`SessionListAdapter` → `plainSummary(content)` 对整篇跑 11 个正则（评审实测 x86 JVM 240K = 31ms/次）。
- **通知路径**：`NotificationHelper` 对同一 content 调**两次** `plainSummary`。
- 详情页 `setCollapseToLines(0)` 全量渲染（**D1 裁定本轮不改**）。

### 1.2 目标

- **A1 三处截断**：列表气泡（`PREVIEW_MARKDOWN_LIMIT = 2000`）、会话摘要与通知（`PREVIEW_PLAIN_LIMIT = 500`）。
- **B1–B4**：单条 / 多选批量 / 清空会话 / 清空全部；**全部写墓碑**（D4）。
- 被删消息不被实时重投递、不被补洞补回；**服务端 id 复用也不误伤新消息**（N1）。
- 删除后：未读徽标自动、列表/摘要刷新、设置页条数刷新、**提醒排期重算**（未读重要行删光则撤 1003）。

## 2. 非目标

- 详情页超长保护（A2，D1）。服务端删除（服务端**无**删除路由）。撤销/回收站。
- **不处理媒体文件**：本机不落盘媒体（Coil 按签名 URL 缓存），删行不影响服务端资源（M7）。

## 3. 数据模型（DB v3 → v4）

```sql
CREATE TABLE IF NOT EXISTS deleted_msgs (
  key_kind   TEXT NOT NULL,      -- 'id' = 服务端数值 id；'fp' = topic|content 指纹
  key_value  TEXT NOT NULL,
  fp         TEXT,               -- 仅 key_kind='id' 时写：该消息的指纹，用于识别"id 被复用"
  deleted_at INTEGER NOT NULL,
  PRIMARY KEY(key_kind, key_value)
)
```

### 3.1 键与写入规则（评审 B1 + 复核 N1/N2/N8）

| 被删行的形态 | 写什么 | 匹配规则 |
|---|---|---|
| 有**服务端数值 id**（`^d+$`，或行 id 形如 `^d+#d+$` 取前缀） | `('id', id, fp=该消息指纹)` —— **1 行** | 命中 `('id', incomingId)` 且 **`fp` 相等** ⇒ 拦；`fp` **不等** ⇒ 判定 **id 被复用**（服务端 badger Sequence 随 `data/` 重建，见 `NoticeRepository` 的 `storageId` KDoc）⇒ **不拦**，照常入库并打点 `[TOMBSTONE] id-reuse id=…` |
| **本机发送行**（`local-<now>`，永远不知道服务端 id） | `('fp', fingerprint, NULL)` —— **1 行** | 匹配 `('fp', incomingFp)` 且 `deleted_at >= now - 7 天` ⇒ 拦（拦住回声/补洞复活） |
| 指纹兜底行（id 非数值） | `('fp', fingerprint, NULL)` | 同上 |

- **fp 只对本机发送行/兜底行写**（N2）：否则一条 240K 正文就会让墓碑表膨胀到 GB 级。有数值 id 的行靠 `id + fp` 自校验即可。
- **id 前缀剥离只认 `^d+#d+$`**（N8）：内容里带 `#` 的指纹兜底 id（如 `notice/x|修复 #123`）**不会被**截断。
- **7 天窗的正面副作用必须知道**（N3）：删除本机发送的消息后 7 天内，**同 topic+content** 的入库会被静默丢弃（含他人发来的同文；本仓 `isSameMessage` KDoc 已登记"定时签到正文恒定"这类场景）。7 天后同文按新消息处理。两种方向都写进 §9。

### 3.2 上限与清理（评审 I4 + 复核 N4/N12）

- 行体积：`('id', …)` 约 40 字节；`('fp', …)` 约 = 指纹长度（仅本机发送行，通常 < 1KB）。
- **上限 20000 行**（**已确认**；约 ≤ 800KB）：一次 `clearAll`（本机最多约 1500 行，见 `MESSAGES_LIMIT` 的批次豁免）只写约 1500 行 ⇒ 5000 上限下"连续清空 3–4 次"就会开始淘汰最旧的，与"永久"承诺不符；20000 可支撑约 13 次。
- **仅在 `COUNT(*) > 20000` 时清理**（避免每批都跑）：`DELETE ... WHERE (key_kind,key_value) NOT IN (SELECT key_kind,key_value FROM deleted_msgs ORDER BY deleted_at DESC, rowid DESC LIMIT 20000)`；`rowid DESC` 是**同毫秒 tie-break**（保留最新插入；无 tie-break 实测会保留最早插入的）。
- **SQL 必须在 Room 内存库上跑一遍**（N12）：不要只信桌面 `sqlite3`；minSdk 29 的框架 SQLite 版本更低。

### 3.3 迁移与接线（评审 M3 补漏）

- `MIGRATION_3_4` 建表；**`DeletedMsgEntity` 加进 `@Database(entities = [...])`** 并注册生产 builder。
- 迁移断言**三处**：`MessageDaoTest` 的 `user_version`、`NoticeMigrationV2ToV3Test` 的两处（v2→v3、v1→v2→v3 串联）；**两处 `.addMigrations(...)` 也必须加 `MIGRATION_3_4`**（否则打开 v1/v2 旧库会因缺 3→4 迁移抛异常）。
- 新增 v2→v4 连续迁移用例（含 `deleted_msgs` 表存在）。

## 4. 删除语义（仓库层单一入口，DAO 事务）

`NoticeRepository.deleteMessages(ids: List<String>): Int`
1. 按 **500 一批**调 `DeletedMsgDao.deleteWithTombstones(batch, nowMs)` —— 该方法带 **`@Transaction`**（单 DAO 同时访问 `messages` 与 `deleted_msgs`，Room 允许），内部：`findByIds` →（非空）写墓碑 → `deleteByIds`；**空则不动任何东西**。
   - ⚠ 事务必须走 **DAO 的 `@Transaction`**，不能用 `db.withTransaction`：`NoticeRepository` 只持 `dao`，`NoticeApp` 建完 db 就丢（复核 N6）。
2. 循环结束后：`reloadMessages()`；`onReminderStateChanged()`；`refreshSettingsRows()`；返回累计删除条数。

`clearTopic(topic)`：同上（`WHERE topic` 范围，500 一批，**同样 `@Transaction`** —— 复核 I4）。
`clearAll()`：**改为同样写墓碑**（D4）。

> ⚠ 语义变化：清空全部后补洞**不会**补回这些消息（真清空）。既有确认框「(不影响 broker 端已发布内容)」文案必须改，并同步 `androidTest`（`UiInteractionTest` 整句断言）与 `SettingsRows` 描述行（评审 I6）。

`NoticeViewModel`：新增 `deleteMessages(ids)` / `clearTopic(topic)`；`clearAll()` 改为写墓碑。

## 5. 墓碑拦截（两条入库路径，写入面只有 `:552` 与 `:863` 两处）

- DAO：`findTombstoneByIds(ids)`、`findTombstoneByFingerprints(fps, sinceMs)`。
- **实时** `handleIncoming` 与**补洞** `historySync`：插入前按 §3.1 规则匹配 ⇒ 命中即 `SKIP`（不弹通知、不计未读、不写库），打点 `[TOMBSTONE] skip=kind:value` / `[TOMBSTONE] id-reuse id=…`。

### 5.1 水位线（评审 B2 修复 + 复核 N1/N11）

**事实**：水位线写入侧是 `stats.setWatermarkId(dao.newestNumericId())`（从 `messages` 表推导，`NoticeRepository` 约 :822）⇒ 删最新行会让它**回退**；且"接上即停"嵌在 `duplicate` 分支（约 :910-918）⇒ 删除使 duplicate 恒 false 时该路径**永不触发**，清空全部后每小时重扫最新 20 页并打满页预算（`PAGE_BUDGET_PER_HOUR = BACKFILL_MAX_PAGES = 20`）。

**修复**：
1. **单调不降 + 只在入库成功后推进（v4）**：`observeWatermark(id)` 仅当 `prev == null || n > prev` 时写（语义 = "已见过的最大 id"）；**补洞路径必须在 `dao.upsertAll(...)` 成功之后**对实际写入行逐行推进（崩溃方向必须落在"水位线偏低"的安全侧，Task 5 评审 I-2）。读-改-写用锁保护（IO/Main 并发）。
2. **"接上即停"改为证据驱动（v4 更正，推翻 v3 的"纯数值"口径）**：只有当该行是**已知证据** —— 判重命中（`duplicate`）**或**命中墓碑（`id-reuse` 不算）—— **且** `id <= effectiveWatermark` 时才结束 Phase 1；若该已知行之后本页仍有**未知**行，则边界作废（未知行即使 id ≤ 水位线也照常入库）。Phase 1 起点仍恒为 `null`（"终止边界不是起点"不变）。
   > ⚠ v3 原文是"页内出现 `id <= watermark` 即停，**无论**是否 duplicate / 被墓碑过滤"——**该口径是错的**（Task 5 评审 I-1）：实时入库会推进水位线，纯数值比较下"缺口 101..199 + 实时收到 200"会让下次补洞在首页第一条就 break，缺口**永久漏补**。
3. **id 空间重置检测**（N1）：Phase 1 首页若 `maxIdOnPage < watermark`（且页非空）⇒ 判定服务端 id 被重建 ⇒ `setWatermarkId(maxIdOnPage)` 并打点 `[BACKFILL] watermark reset from=… to=…`；页空则**不动**。
4. **预算**：仍 20 页/小时。修复后：清空全部 ⇒ 首页即接上（**1 次请求**，需用例钉住）；watermark 为 `null`（首次/重置后）⇒ 恢复"某页全已存在即停"的旧路径（**不保证 1 页**，N11 修正 v2 的说法）。
5. **注释同步**（N11）：`FreezeStats` 的水位线 KDoc（"= 本地最新的数值 id"）、`FreezeStatsTest` 对应断言文案、`NoticeRepository` 的水位线注释都要改成"已见过的最大 id"。

## 6. UI 交互

### 6.1 详情页单条删除
- 头部（`detailMimeCopy` 旁）加 `detailMimeDelete`（文案「删除」，用 `@color/colorPrimary`；不借用 `logError`）。
- 点击 → `AlertDialog`「删除这条消息？」+「删除后不会再从服务端补回」[取消/删除]。
- 确认 → **先关详情页**（`onBack`）**再** `vm.deleteMessages(listOf(id))`（复核 M5：`show()` 只在 `openMessage` 调一次、无 collector 重放，故不存在"闪过期"；先关再删只是避免删除后列表项消失的空窗）。
- **布局守卫**：`MessageDetailLayoutTest` 断言删除按钮存在、在返回条内、顺序在「复制」之后。

### 6.2 列表多选（会话详情 + 主列表单列表）
- 状态：`ui/SelectionState.kt` 纯函数 —— `mode: Boolean` + `selected: Set<String>`，`toggle/clear/enter/exit`。
- **长按进入多选，但仅在列表侧**：在 `MessageBodyView.textBlock()`/`noticeRow()` 里给子 View 加**长按转发** `setOnLongClickListener { this@MessageBodyView.performLongClick() }`（与既有 F20 的 click 转发同构，**必须 return 容器的结果**，N10），并且**只在 `textSelectable == false`（列表）时安装**（复核 N7：详情页「长按选段」是已交付能力，无条件装长按会与 Editor 选区竞争）。
- 两个适配器同时给 `body` 与 `itemView` 挂长按监听；点条目 = 切换勾选；**多选模式下已选 0 条时「删除」置灰**。
- **返回键**：只看 `selection.mode`（I2）—— 多选态按返回 ⇒ 退出多选并消费，不关页面。

### 6.3 返回键挂载点（评审 I1 + 复核 N5）
`OverlayStack` 现有 `dismissTransient`（U7 发送栏占用）+ `register(layer, afterHide)`，`handleBack()` = `transient → 栈顶关闭`。**主列表不是覆盖层**（全仓仅 3 处 register：会话详情/消息详情/设置页）⇒ 两处挂载：
1. **会话详情**（是覆盖层）：`register` 增加可选 `beforeHide: (() -> Boolean)?`，`handleBack()` 顺序改为 **栈顶可见层 `beforeHide` → `dismissTransient` → 关闭栈顶**（多选 > 发送栏 > 关层）。
2. **主列表单列表**（不是层）：在 `MainActivity` 的返回入口里、调 `overlayStack.handleBack()` **之前**先问列表多选态（`if (listSelection.mode) { exit(); return true }`）。

### 6.4 清空该会话 / 清空全部
- 会话详情返回条右侧（`detailConnChip` 之后）加 `detailMoreBtn`（「⋮」）→「清空该会话」；宽度不足时改返回条下方操作栏（窄屏实测）。
- 清空全部沿用既有入口，文案随墓碑语义更新（§4 警告）。

## 7. A1 三处截断

```kotlin
const val PREVIEW_MARKDOWN_LIMIT = 2000   // 列表气泡
const val PREVIEW_PLAIN_LIMIT = 500       // 会话摘要 / 通知
fun previewMarkdown(content: String): String
fun previewPlain(content: String): String
```

- 截断在 `Markdown.normalize` / 正则**之前**（省成本）；切点**回退到最后一个换行**，并剥掉未闭合的 ``` 围栏 / 行内 `` ` `` / `**`（M1 补全）。
- 不切断 UTF-16 代理对；末尾加「…」。
- 三处调用：`ConversationAdapter.bind`、`MessageItemView.bind`（Markwon）；`SessionListAdapter`（`plainSummary`）、`NotificationHelper`（两处 `plainSummary`）走 `previewPlain`。
- `shouldCollapse` / `setCollapseToLines` 仍按**原文**；详情页仍全文（D1）。

## 8. 测试策略（TDD；★ = 评审/复核指出的关键守卫）

**数据层**
1. `MIGRATION_3_4`：v3→v4 建表/老数据保留/`user_version == 4`；**v2→v4 连续迁移**；两处 `.addMigrations` 覆盖。
2. 墓碑双维规则：`id + fp` 自校验（**fp 不等 ⇒ id 复用不拦**）；`fp` 7 天窗；前缀剥离只认 `^\d+#\d+$`（内容含 `#` 不被截断）。
3. 上限：**Room 内存库上跑真实 SQL**（N12）、`rowid DESC` tie-break、仅 `COUNT>20000` 才清理。
4. `deleteMessages`：`@Transaction` 内写墓碑+删行、返回条数、**空集 return 0 且不动墓碑**、500 分批。
5. ★ `clearAll` 端到端不可逆：clearAll → 注入含这些 id 的 `/messages` 页 → `inserted == 0` 且表仍空。
6. ★ 删本机发送行：回声（STORE_ONLY）不再插入；补洞同内容 7 天内不复活、**7 天后按新消息入库**（N3 双向）。
7. ★ 水位线：删最新数值行后 `watermarkId` **不下降**；整页墓碑/全已存在时在 `id <= watermark` 处**停**；**服务端 id 重置 ⇒ 打点并回退水位线**（N1）。
8. ★ 删未读重要行 ⇒ `onReminderStateChanged` 被调用、无未读重要行时 `cancel(1003)`。
9. ★ 清空全部后的补洞**请求数 == 1 页**（钉住"1 次请求"）。

**UI 层**
10. `SelectionState` 纯函数（进入/切换/退出/计数/0 条边界）。
11. ★ 长按转发：**内层文本段** `performLongClick()` 触发容器监听（不允许 `itemView.performLongClick()` 假绿）；★ **详情页文本段 `isLongClickable == false`**（N7 回归守卫）。
12. 多选接入：长按进多选、点切换、返回键在**多选态无论选中数**都消费退出、0 条时删除置灰；主列表与覆盖层两个挂载点各一例。
13. 详情页删除：点击弹确认、确认后**先关页再删**；布局守卫（§6.1）。

**A1**
14. `previewMarkdown`/`previewPlain`：短文本原样、超长截断+「…」、代理对、切点回退到换行、剥未闭合围栏/行内代码。
15. 接线：两个 Markwon 渲染点 + `plainSummary` 两处调用都用截断值。

**回归**：全量 JVM 单测（基线 77 suite / 601 例）全绿；已知 flake `NoticeRepositoryConnectTest` 单跑。

## 9. 风险与限制（含双向副作用）

- **清空全部不可逆**（D4）：补洞不再恢复这些消息 —— 需在 `RELEASE.md`/`AGENTS.md` 记录。
- **fp 7 天窗双向（已接受，D6）**：删除本机发送消息后 7 天内，同 topic+content 的入库会被静默丢弃（含他人的同文，定时签到类主题尤其易命中）；7 天后同文按新消息处理。
- **id 复用**：已用 `id + fp` 自校验兜住；若服务端复用 id 且**内容也完全相同**，仍会被判为旧消息（理论极端，可接受）。
- **上限淘汰**：20000 行（约 800KB）；删超 20000 行（约 13 次 clearAll）时最早删的 id 可能回来。
- **A1 只治列表/摘要/通知**：详情页 240K 仍慢（D1，A2 后续）。
- 未验证（需真机）：240K 滚动/摘要改善幅度、多选手感、删除后 1003/1001 退场、ARM 下 `plainSummary` 耗时、长按与选区在真机的竞争（N7 为代码级推断）。

## 10. 决策记录

| 编号 | 裁定 | 日期 |
|---|---|---|
| D1 | 只做 A1（三处截断），不做 A2（详情页保护） | 2026-10-21 |
| D2 | 删除做全套：单条 + 多选 + 清空会话 + 清空全部 | 2026-10-21 |
| D3 | 墓碑永久保留 + 上限 **20000 行**（原 5000，按新体积估算改为 20000，约 ≤800KB） | 2026-10-21 |
| D4 | **表现一致**：所有删除入口（含清空全部）都写墓碑 | 2026-10-21 |
| D5 | 墓碑用 `id + fp` 自校验（防 id 复用误伤）；fp 仅本机发送行/兜底行写；水位线单调不降 + id 重置检测 + "接上即停"与 duplicate 解耦；长按转发仅限列表侧 | 2026-10-21 |
| D6 | 接受 fp 7 天窗的双向副作用（同文 7 天内被静默丢弃） | 2026-10-21 |
