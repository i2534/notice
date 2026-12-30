# Notice Android 客户端 — UI/交互设计 — inner-source

- 日期:2026-09-07
- 状态:设计草稿(基于与用户逐步对齐,并经可交互 HTML 草稿 `docs/superpowers/design/notice-android-ui-mockup-b.html` 验证)
- 关联:
  - 总接入 spec `docs/superpowers/specs/2026-09-04-notice-android-design.md`(spec2,本文是其"UI/Markdown 单独设计"的落地)
  - 内核支撑 spec `docs/superpowers/specs/2026-09-04-notice-core-android-support-design.md`(spec1)
  - 已固化决策 `client/AGENTS.md`(§9 M4 明确"UI 与 Markdown 渲染单独设计")
  - 交互草稿 `docs/superpowers/design/notice-android-ui-mockup-b.html`(自包含 HTML,浏览器可直接打开,交互均实测通过)
- 范围:**Android 宿主 UI/交互层**——信息架构、组织方式(会话式/单列表)、主题、长内容折叠+详情、未读过滤、发送目标选择与附件托盘、Markdown 渲染。**不含**语音/媒体缓存(仍 M4 之后)、按 topic 分未读细分的后台逻辑、厂商角标。

## 1. 定位与约束

- UI 层**只面向 `NoticeRepository` 暴露的 StateFlow**(`messages`/`connection`/`unread`)与 action(`connect`/`sendReply`/…),**不触碰内核/Room 细节**;数据层职责见 spec2。
- **不依赖开源 App 代码或封装**(`com.github.i2534.*`、开源 App 的 Markwon/Coil 用法等),但**第三方开源库可用**(见 §3/§10)。
- 本项目为**通知/会话型**客户端:用户既能**接收订阅通知**,也能**回复**(`topic_for_publish` 映射、消息带 `[我]`/`client`),因此定位为**会话+通知双语义**。
- 数据源约束(沿用 spec2,UI 需适配):
  - `messages: StateFlow<List<NoticeMessageEntity>>`(当前为全量单列表,`recent(MESSAGES_LIMIT)`);需扩展为**支持按 topic 分组**(见 §8)。
  - `unread: StateFlow<Int>`(全局单一未读,不做按 topic 细分——UI 的会话级未读角标由**"该 topic 是否有未读"标志**派生,见 §8)。
  - `connection: StateFlow<NtConnectionState>`。

## 2. 信息架构

```
主界面(单 Activity,片内路由)
├── 顶栏:Logo + 标题 "Notice" + 连接状态徽标 + 全局未读角标(3) + 设置入口(⚙️)
├── 内容区(随"组织方式"切换,见 §3)
│   ├── [会话式] 会话列表 → (点条目) → 会话详情
│   └── [单列表] 消息流(最新在下)
│        └── 任意消息卡片 → (点卡片) → 消息详情页
└── 设置页(独立 view,‹ 返回;非底部 tab 常驻)
    ├── 显示:消息组织方式 / 主题 / 未读过滤形态提示
    ├── 连接:服务器 / 订阅主题
    ├── 通知:消息通知总开关
    └── 设备:省电·自启引导 / 存储 / 清空全部消息
```

- **路由模型**:单 Activity + 轻量"view 切换"(实现可用 Navigation Component 或 ViewModel 驱动的状态切换);层级为主界面 ↔ (会话详情 | 消息详情 | 设置),均为可返回的 push 语义。
- **设置不是底部导航常驻项**:主界面只保留 ⚙️ 入口,设置页独立展开(符合"设置是低频操作,不做一级 tab")。
- 文件/资源:沿用现有 `MainActivity`(代码) + 新增 UI 组件(ViewModel/Fragment/适配器/主题)与资源;不新增 Activity,保持进程级 repository 单例(见 spec2 `NoticeApp.repository`)。

## 3. 组织方式:会话式 / 单列表(设置切换)

用户可在两种**消息组织方式**间切换(存储为偏好,见 §9):

| 维度 | 会话式(默认) | 单列表 |
|---|---|---|
| 主界面 | **会话列表**(每 `topic` 一个条目) | **单一消息流**(全部消息按时间倒序) |
| 消息排序 | 会话列表按**最后消息时间倒序**;会话详情内**最新在下** | **最新在下** |
| 发送栏 | 会话详情页内 | 主界面底部 |
| 未读角标 | 会话列表条目上「**是否有未读**」标志(有=蓝点,无=无;非精确数字,见 §8) | 消息级(每条未读竖条,由 `isRead=false` 派生,见 §8) |
| 回复语义 | 回复落回**当前会话 topic** | 默认发到**过滤器推导主题**(可改) |
| 适用 | 多个订阅 topic、需要"对话"心智 | 单一主题通知流、快速浏览 |

> ⚠ **2026-09-30 用户裁定**:会话列表改为按 **topic 名称序**;单列表 / 会话详情仍「最新在下」。上表「消息排序」行中「会话列表按**最后消息时间倒序**」为历史口径,当前约束见 `client/AGENTS.md` §11 的 2026-09-30 条目。

**实现要点**:
- 会话式/单列表是**同一份 Room 数据的两套视图**,数据源同一(`messages` Flow),仅按需分组/排序;组织方式只是**聚合策略 + 布局差异**,不重复存储。
- 会话式 = 按 `topic` 分组(见 §8 分组查询)+ 每组取最后一条做摘要 + 分组未读计数。
- 单列表 = 现有全量列表 + 底部发送栏。

## 4. 视图/组件结构

| 组件 | 职责 | 依赖 |
|---|---|---|
| `NoticeViewModel` | 暴露 `organize`/`theme`/`filter` StateFlow;桥接 repository 的 `messages`/`connection`/`unread`;提供 `sendTo(topic, content)`/`sendReply(content, filter)` action | repository |
| 会话列表适配器 | `topic` 分组 → 条目(头像/topic/摘要/时间/未读角标) | 分组数据 |
| 消息卡片(单列表/详情) | title / Markdown 正文(折叠)/时间/来源 topic/`[我]`/未读竖条 | Markdown renderer |
| 气�泡(会话详情) | 本机靠右(蓝) / 收到靠左(灰) —— 仅在会话详情使用 | Markdown renderer |
| 消息详情页 | 完整 Markdown、元信息(topic/client/时间)、直接回复 | — |
| `SendToBar`(发送目标行) | 显示当前将发布 topic;点开选择面板(候选+自定义) | `ntIsValidPublishTopic` |
| 附件托盘 | `＋` 展开:文件/录音/图片(本期灰态占位,后续启用) | — |
| 设置页适配器 | 分组列表(显示/连接/通知/设备) | config store |
| 主题控制器 | 明/暗/跟随系统切换、应用语义色 | — |

**职责边界**:ViewModel 不持有内核/Room;repository 不持有 UI 状态;两者通过 StateFlow 解耦。列表渲染、折叠、滚动由 View/Compose 层负责,不污染数据层。

## 5. UI 框架选型(已确认:方案 A)

> 说明:现有依赖为 **View 体系**(`ComponentActivity` + 原生 View,无 Compose/AppCompat/Material)。选型影响依赖增量与后续 Markdown 渲染方案。

### 方案 A(已锁定):View + AppCompat/Material + RecyclerView + Markwon
- 依赖增量:`androidx.appcompat`、`com.google.android.material`、`androidx.recyclerview`、`io.noties.markwon`(Markdown,View 体系成熟)。
- 理由:**与现有代码一致**(当前即是 View 体系,`MainActivity` 已用 View),改动最小、可控、易真机调试;Markwon 在 View 上是久经考验的方案。
- 代价:手写列表适配器/布局;不如 Compose 声明式。

### 方案 B(备选,未采用):Compose + `com.mikepenz:multiplatform-markdown-renderer`(或等效 compose-markdown)
- 依赖增量:Compose BOM、material3、compose-markdown 渲染库。
- 理由:声明式 UI、状态驱动,列表/折叠/主题更自然。
- 代价:**整体迁移成本高**(现有 View 代码要重写),且需评估 compose-markdown 库成熟度与前缀兼容;构建链(Docker 容器)需新增 Compose 依赖,首构时间上升。

**我的建议**:取 **A**——与现有 View 体系连续、风险低、可在本期落地;Compose 作为后续重构选项。请用户在阅读时确认。

## 6. 主题:明 / 暗 / 跟随系统

- 三模式:`浅色`(始终浅色)/`深色`(始终深色)/`跟随系统`(默认,随 `UI_MODE_NIGHT`)。
- 实现:**全链路用语义色变量**(`colorPrimary`/`surface`/`onSurface`/`textPrimary`/…),不硬编码色值;深浅两套资源 + 跟随系统时用 `AppCompatDelegate.setDefaultNightMode(MODE_NIGHT_FOLLOW_SYSTEM)`。
- 持久化:主题偏好存 `NoticeConfigStore`(或独立 prefs,见 §9)。
- 适配点:状态栏/导航栏、列表背景、气泡色、折叠遮罩渐变、Toast、附件托盘。
- 草稿验证:深色模式下卡片/气泡/遮罩/托盘均正确(见 mockup HTML)。

## 7. 数据流与线程

```
内核 on_message(topic, NtNoticeMessage)
  → 宿主切主线程(见 spec2 §L7)
  → repository.handleIncoming(去重入库,IO 线程)
  → _messages 更新(StateFlow)
  → ViewModel 观察 → 展开/折叠/分组 → UI 刷新
未读:repository.unread(StateFlow,全局计数) → 顶栏角标;会话级"是否有未读"角标/单列表未读竖条由 `isRead` 派生(见 §8),非全局计数细分。
```

- **组织方式切换**不重取数据(同一 Flow);仅 ViewModel 做分组/排序/过滤派生。
- **未读过滤**(见 §12)为**内存态过滤**(对已加载列表做 filter),不触发 DB 重查。
- **折叠状态、选中目标 topic 等瞬时 UI 状态**放 ViewModel;长内容**始终折叠**(无就地展开),故不存在"展开状态记忆";消息详情页另为独立视图呈现完整内容。

## 8. Repository / DAO 扩展(按 topic 分组)—— 本期需新增

`MessageDao` 现状:`recent(n)`(全量按时间倒序)、`distinctTopics()`(全部 topic,按**字母序**——不用于会话排序)。会话式需按 topic 分组。**保守最小改动**:

```kotlin
// MessageDao 新增(会话详情定向拉取)
// MessageDao 新增(会话详情定向拉取)
@Query("SELECT * FROM messages WHERE topic = :topic ORDER BY timestamp DESC LIMIT :limit")
suspend fun recentByTopic(topic: String, limit: Int): List<NoticeMessageEntity>

// MessageDao 新增(设置"清空全部消息"支撑;当前无清空方法)
@Query("DELETE FROM messages")
suspend fun deleteAll()
```

- **会话列表** = 基于现有 `recent(MESSAGES_LIMIT)` 在内存按 `topic` 分组(MESSAGES_LIMIT=500 有界,内存分组可行,无需新增聚合查询),每组取最后一条(时间最大)作摘要/时间,并按"最后消息时间倒序"排会话;**不**用 `distinctTopics`(字母序,不符会话排序语义)。
- **会话详情** = `recentByTopic(topic)` 定向拉取。
- **逐消息「已读」标记(需新增,否则未读标志无数据源)**:`NoticeMessageEntity` 尚**无 per-message 已读字段**(仅 `isOutgoing`),且 spec2 的未读是**全局单一计数**。为支撑「会话级该 topic 是否有未读」与「单列表未读过滤」(§8/§12),需给实体新增 `isRead: Boolean`(@ColumnInfo(defaultValue="false"),默认 false)。**置读时机与 DAO 方法(必须明确,否则未读过滤无意义)**:
  - **进入前台**(`setForeground(true)` 时):**当前会话/当前列表已加载的全部消息**置读 → `markAllRead(modelIds: List<String>)`(或按当前可见集)；
  - **进入会话详情**:该会话消息置读 → `markTopicRead(topic)`；
  - **点开单条详情**:该条置读 → `markRead(id)`；
  - 未读标志 = `where isRead=false and isOutgoing=false`(会话级再叠加 `topic=?`)。
- **不**按 topic 细分全局未读(保持 spec2"全局单一未读"——会话角标用「该 topic 是否有未读」标志,而非精确数字,避免与 spec2 冲突)；`isRead` 仅是 UI 过滤/角标的 per-message 数据源,不改动 spec2 的全局未读语义。
- **数据库迁移(MUST,否则老用户升级即崩)**:`NoticeDatabase` 当前 `version=1` 且无 Migration、无 `fallbackToDestructiveMigration`(见 NoticeDatabase.kt)。新增 `isRead` 列必须 **`version` 升到 2** + 提供 `Migration(1,2)`:`ALTER TABLE messages ADD COLUMN isRead INTEGER NOT NULL DEFAULT 0`;并在 `Room.databaseBuilder` 里 `.addMigrations(MIGRATION_1_2)`。**不接受** destructive fallback(会清空用户消息)。

## 9. 偏好持久化

在 `NoticeConfigStore`(或独立 prefs)新增并持久化:
- `organize`: `conv` / `flat`(消息组织方式,默认 `conv`)
- `theme`: `light` / `dark` / `system`(默认 `system`)

读取发生在启动/主界面初始化;写发生在设置页切换。**未读过滤不持久化**(临时态,见 §12)。

## 10. Markdown 渲染

- `content` 字段按 **Markdown** 渲染;`title` 为纯文本。
- 支持:标题/加粗/斜体/行内代码/代码块/引用/列表/链接/**图片占位**;仅渲染**归一化后的 `content`**。"嵌套展开"指内核已把嵌套 JSON 展开进 `content`,**UI 不消费 `extra`**(AGENTS §4 明确 extra 仅保留透传,不展示/不解析),故 UI 渲染对象只有 `content`+`title`。
- 渲染库:方案 A 用 **Markwon**(View);方案 B 用 compose-markdown。**不复制开源 App 的 Markwon 封装**(AGENTS §1),只作为独立库引入。
- **长内容折叠**(见 §11)与 Markdown 渲染协作:折叠是在渲染结果的**容器高度**上做 clamp + 遮罩,而非对原文做字符截断(保留 Markdown 结构)。
- 性能:列表项 Markdown 渲染缓存在 ViewHolder/Composable 层,避免滚动重渲。

## 11. 长内容 + 消息详情页

- **列表内**:长消息**始终折叠**为 `COLLAPSE_LINES` 行(默认 **5** 行,`-webkit-line-clamp` 语义) + 底部渐变遮罩;**无"展开全文"按钮**(已与用户确认移除)。**阈值作为常量 `COLLAPSE_LINES` 定义**(默认 5),便于后续调整;折叠判断与应用由 UI 层统一处理,不散落。
- **点消息卡片**(单列表卡片 / 会话详情气泡,**均可**)→ 跳**消息详情页**(数据源:直接使用已加载列表中的该条 `NoticeMessageEntity` 实体,不做 DB 重查——列表已含全量字段,详情页只做完整展示;若需刷新可 `recentByTopic` 兜底):
  - 完整 Markdown 渲染、无折叠;
  - 元信息:`topic`/来源 `client`/时间;
  - 底部可直接回复(发到该消息主题,可改)。
- 详情页返回回到原列表(会话详情/单列表)。
- **事件隔离**:卡片点击(进详情)与任何子交互不冲突;详情页内不再有折叠入口。

## 12. 未读过滤(临时筛选,非设置)

- 会话列表 & 单列表顶部均有「**全部 / 未读**」分段(临时过滤)。
- 点"未读":会话式只显示**有未读的会话**(该 topic 有 `isRead=false` 标志);单列表只显示**未读消息**(`isRead=false` 且 `isOutgoing=false`)。
- **不持久化**,退出界面或切组织方式后回到"全部";是**内存态 filter**,不触发 DB 重查。

## 13. 发送:目标 topic 选择 + 附件托盘

- **发送栏显示「发送到:<当前目标> ▾」**;点击弹出**目标选择面板**:常用候选(当前会话 topic / `notice` / `notice/reply`)+ **自定义输入框**(可输入**任意**合法可发布 topic)。
- **API 层(需新增/调整,关键)**:
  - **新增 `NoticeRepository.sendReplyTo(topic: String, content: String): Result<Unit>`**:直接发布到**显式 topic**。**必须承接现有 `sendReply` 的全部回环抑制链路**(见 NoticeRepository.kt:224-255,避免踩 AGENTS §11「发送回环」):
    1. `ntIsValidPublishTopic(topic)` 校验(拒绝含 `#`/`+`、空、超长),非法则 `Result.failure`;
    2. `client.publish(topic, content)`;
    3. 记录 `lastSentFp = fingerprint(topic, content)`、`lastSentTs = now`(回环判定依据);
    4. 本地 `dao.upsert` **isOutgoing=true** 记录(回环抑制:不弹通知/不计未读);
    5. `dao.trimToSize(MESSAGES_LIMIT)` + `reloadMessages()`。
  - 现有 `sendReply(content, subscribeFilter)`(从过滤器推导)保留为**便捷包装**:先 `topic_for_publish(filter)` 得 topic,再调 `sendReplyTo(topic, content)` —— 故上述回环逻辑**统一收在 `sendReplyTo`**,`sendReply` 只做推导转发,避免重复入库/通知/未读(回环抑制关键)。
- **附件托盘**:`＋` 展开,含 📄文件 / 🎙录音 / 🖼图片(本期**灰态占位、点击提示"后续版本支持"**,存储/上传/渲染属 M4 之后)。已为扩展预留入口。

## 14. 边界与测试

- **可测纯逻辑**(JVM/Robolectric,沿用现有 32 单测):
  - `topic_for_publish`/`is_valid_publish_topic` 校验边界(空/`#`/`+`/65535 字节/`$` 前缀)。
  - 未读过滤纯函数(会话式分组"是否有未读"、单列表 `isRead=false`/`isOutgoing=false` 判定)。
  - 组织方式切换的聚合(按 `topic` 分组、每组最后一条)。
  - 折叠判定(是否超 `COLLAPSE_LINES` 行阈值)。
- **组件/UI 测试**:组织方式切换、主题切三模式、未读过滤、"发送到"候选/自定义输入、点卡片进详情、折叠/详情呈现。
- **真机冒烟**(沿用 spec2):组织方式切换、主题深浅、未读过滤、发送到自定义 topic 后 broker 收到、折叠/详情、深色下通知/服务。
- **不纳入本期**:语音/媒体上传与缓存、按 topic 分未读的精确计数、厂商角标、Compose 迁移。

## 15. 里程碑

- U1:组织方式框架 + 会话式(分组 DAO + 会话列表)→ 会话详情;单列表视图。
- U2:主题三模式;长内容折叠 + 消息详情页;未读过滤(两处)。
- U3:发送目标选择(`sendReplyTo` + 目标面板)+ 附件托盘占位;设置页整合。
- 每步 JVM/组件测试 + 真机冒烟。

## 用户确认记录(2026-09-07)

1. **§5 UI 框架选型**:确认 **A(View + RecyclerView + Markwon)**;Compose 作为后续重构备选。
2. **§8 会话级未读角标**:接受本期用「该 topic 是否有未读」标志(不细分精确计数)。
3. **§11 折叠阈值**:**作为常量 `COLLAPSE_LINES` 配置**(默认 5 行),便于后续调整。
