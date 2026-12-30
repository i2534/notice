# 知了 —— 详情页「来源」可见性 + 补洞来源透传 + 正文行距/折叠 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 三件事：①让消息详情页的「来源 · 时间」在**首屏可见**（不再被长正文推到折叠线以下）；②让**补洞入库**的消息也能带上 `client`（当前恒为 null ⇒ 显示「来源 -」）；③把**正文行距**拉回设计稿的 `line-height:1.5`（现 2.262em，偏大 51%），并让**折叠在行盒边界截断**（现在会把末行从字形中间切断）。

> ⚠ **订正（2026-09-25，R10 裁定）**：上面「偏大 51%」是**漏了 `font_scale` 的旧值**。本机 `font_scale=1.15`、`text_m=14sp` ⇒ 字号 = 14×3.0×1.15 = **48.3px**，设计值 = 1.5×48.3 = **72.45px** ⇒ 修前 95px 实为**偏大 31%**（台账 §1.5 已就地订正）。**不要**再引用 "63px" 或 "51%"。

**Architecture:** 三件事各改一处边界，都不动协议与 FFI：
1. **R10a（纯布局）**：把 `detailMimeMeta` 从卡片底部**上移到正文之前**（紧跟「主题」行）。判据是**视图在父容器里的顺序**，不是坐标 —— Robolectric 下 inflate 不测量，坐标恒为 0，而「meta 的 index < body 的 index」恰好等价于「长正文无法把它顶出首屏」。
2. **R10b（跨端透传）**：`client` 在**落库**这一步被丢掉（`broker.go` 调 `Save` 时没传、`store.Message` 也没这个字段），于是 `/messages` 不返回它，客户端补洞解析自然拿不到。修法 = 服务端把字段一路带到 `/messages` 输出，客户端在补洞解析里读它。**客户端先改也无害**（字段缺失 ⇒ null ⇒ 与今天行为一致）；**服务端必须先生效**，否则链路依旧断。
3. **R6+R2（正文容器）**：行距从「`mult=1.5` 乘字体自然行高」改为「**1.5 × 字号**」（`setLineSpacing(目标−自然, 1f)`）；折叠从「容器夹 `lines × 估算行高`」改为「单一文本段交给 `TextView.maxLines`（Android 在**行盒边界**截断），多段才退回夹高度」。**这两项必须同任务**：R2 的根因是"预算≠实际排版"，而 R6 要改的正是这个预算的公式。

**Tech Stack:** Kotlin / 原生 View（无 Compose）/ Room / Markwon / Robolectric + JUnit4 / Gradle(AGP 8.7.3, Gradle 8.9) ｜ Go 1.25 / Badger / `go test -race`。

**Spec:** 本计划无独立 spec —— 依据是问题台账 `docs/superpowers/notes/2026-09-25-android-render-and-background-notify-open-issues.md` 的 **§1.10 R10**（来源可见性/透传，含逐层链路表与实测证据）与 **§1.3 R2 / §1.5 R6**（折叠切断 / 行距偏大，含真机像素级实测）；用户 2026-09-25 的口径：**①「来源」可以上移看看 ② R10b 立项并与 R10a 一起做 ③ 落盘本计划 ④ R6+R2「加」**。

## 计划拆分说明（skill 的 scope check）

台账里已登记 9 个渲染/通知问题。用户 2026-09-25 先后给了两批口径（① 来源可上移 / R10b 立项一起做 / 落盘计划；② R6+R2「加」），故本计划拆成两段：

- **第一批（本计划的可执行部分）** = **Task 1–5**：R10a + R10b（含服务端与客户端）+ **R6+R2（行距与折叠）** + 回归验收。
- **后续批次** = §「后续批次任务卡」：其余 7 项**已立项但口径未定**，只登记目标/改动点/验收/待裁定点，**本文件不为其编造步骤** —— 等口径确认后另开计划展开（skill 的 No Placeholders 约束）。

> **为什么不把 R10b 另立一份计划**：仓库既有先例（`2026-09-24-android-ui-experience.md`）按「是否改 `server/` + 发布/回滚粒度」拆分。R10b **确实**改 `server/`，本应另立；但用户 2026-09-25 明确要求「立项**一起做**」，且服务端改动是 3 处字段透传（无 schema 迁移、无契约破坏、老记录兼容），回滚粒度与客户端一致 ⇒ 合并为一份，**但发布顺序在 §依赖关系 里强制约束**。

---

## Global Constraints

以下约束**每个任务都隐含适用**（值逐字取自仓库现状与既有计划）：

- **构建/测试入口（Android）**：命令一律在 `client/android` 下执行；单测 = `./gradlew testDebugUnitTest`；快路径 = `bash client/android/rebuild-ui.sh <task>`（宿主直跑 Gradle，增量秒级；改 `core/` 时才必须回 `build-all.sh`）。SDK 路径在 `local.properties`（`sdk.dir=/home/lan/Android/Sdk`）。
- **构建/测试入口（Go）**：`cd server && go vet ./... && go test -race ./...`（CI `server-go` job 的命令，另含 `staticcheck v0.7.0`）。**`-race` 是门禁，不是可选项。**
- **平台**：`minSdk=29` / `compileSdk=35` / `targetSdk=35`；ABI `arm64-v8a`。
- **不改**：内核 `core/`、MQTT 报文格式、`notice-protocol`、FFI 导出面、Room schema（本计划无迁移）、包名 `com.notice.android`、主题名 `Theme.NoticeSpike`、logcat tag。
- **颜色/尺寸**：本任务**新增**的属性只用 `@color/*` 与 `@dimen/*`。
  （注：既有 `DesignTokenTest` **并不覆盖** `fragment_message_detail.xml` —— 它的使用断言只扫 `item_message.xml` / `item_bubble.xml` / `item_session.xml` / `view_conversation_detail.xml`，反向硬编码断言只扫 `item_message.xml`；该布局现存 `30dp`/`5dp`/`#FFFFFF` 等字面量属**既有**状态，本任务不扩大也不收口。）
- **文案**：用户可见文案的单一来源是 `res/values/strings.xml`。**本任务例外**：`messageSourceLine` 里的 `"来源 "` / `" · "` / `"-"` 沿用 `MessageDetailView.kt:88` 的**既有**硬编码（与全仓库「更早的详情页文案」一致），**本轮不做资源化收口**，以免把一次修 bug 混成一次文案重构。
- **提交**：每任务末尾一次 commit，**不 push**；message 用中文，格式 `<type>(<scope>): <描述>`。
- **真机**：`COL-AL10 / API 29 / 1080×2280 @ density 3.0`（`dp = px / 3`）；已装 release 签名包（`versionName 1.1.0` / `versionCode 3`），**只能用 release 构建覆盖安装**（debug 变体签名不同，`install -r` 必失败）。
- **台账同步**：每个任务完成后把对应条目状态写回台账（R10a/R10b → §1.10 / §3 第 15·16 项 / §4；**R6+R2 → §1.3 / §1.5 / §3 第 7·8 项**），**不留「已完成」而无证据的结论**。
  > ⚠ **R2 只能写「单一文本段已修；含资源 URL 的多段路径未修」**，不得笼统写「已修复」（见 Task 5 的覆盖范围表）。
- **§1.3 R2 的真机证据要写准**：折叠后第 5 行**字形完整**，且**结构证据** = 正文 TextView 高 **362 = 74 + 4×72**（⇒ 是 `maxLines` 行盒截断，不是容器夹高）。
- **`item_bubble.xml` 的注释同步（Ruling R11 并入本任务）**：`client/android/app/src/main/res/layout/item_bubble.xml:49` 仍写「折叠改容器高度裁剪」，Task 5 后**反向失真**（气泡正走 `maxLines` 单段路径）。改成与 `item_message.xml:40-42` 一致的措辞（单段 = `maxLines` 行盒截断；多段 = 夹高度，未修）。
- ⚠ **不要把 `N=57` 与 `fmTop/fmBottom`（差 66）并列成矛盾**：它们是不同的量对（`top/bottom` vs `descent/ascent`）。回写时只需 `N = descent − ascent = 57`、`L = 63`、目标 `T = 72`。
- **真机验收时顺带确认 logcat 干净**：`MessageBodyView` 在 measure 内会 `setLineSpacing` ⇒ 每次绑定最多多 2 次子测量；若出现 `requestLayout() improperly called` 之类告警即为**新问题**，须报告。

## Review Focus

以下是台账 §1.10 隐含、但**任务自己的测试未必覆盖**的五类输入/失败模式（最可能咬人的排前面）：

1. **老记录 / 老归档没有 `client` 字段**：`/messages` 因 `omitempty` 会**整个省略**该键 ⇒ 客户端必须解析成 `null`，不能变成空串、更不能抛异常把整页补洞打成 `null`（那会让**所有**消息都补不进来）。
2. **`client` 是异常值**（超长 / 全空白 / 含控制字符）：服务端 `SanitizeString(req.Client, 64)` 已限长，但客户端仍须**单行 + ellipsize**，不能把「主题」行撑破或换行。
3. **主题名很长**（如 `notice/host_check`）与来源并存：详情页同一屏内的排版不能因此把标题挤成 0 宽或被裁掉。
4. **同一 overlay 切换消息**（`MessageDetailView.show(id)` 可反复调用）：来源必须**每次刷新**，不能停留在上一条消息的值。
5. **live 路径与补洞路径对同一条消息显示不一致**（老数据补洞拿不到 client）：这是已知且可接受的降级，但必须**有据可查**（台账/文档写清），不能当成 bug 反复修。
6. **R6 行距口径与 R2 折叠边界**（Task 5，用户 2026-09-25「加」后追加）：行距必须由 `1.5 × 字号` 钉死（JVM 守 `LINE_HEIGHT_RATIO` + `lineHeightPxFor` 纯函数 + `mult==1`）；折叠必须在**行盒边界**截断 —— **只对"唯一一个文本段"成立**，多段（含资源 URL）路径**未修**（守卫：`maxLines` 配置值 + `measuredHeight` 相对变化；**绝不断言** `layout.lineCount` —— Robolectric 的 shadow layout 不实现该截断，实测 `maxLines=5` 后它仍是 20）。

## File Structure

**Task 1（R10a，Android 布局）**

| 文件 | 职责 | 动作 |
|---|---|---|
| `client/android/app/src/main/res/layout/fragment_message_detail.xml` | 详情页布局：把 `detailMimeMeta` 从卡片底部移到正文之前 | Modify |
| `client/android/app/src/main/java/com/notice/android/ui/MessageDetailView.kt` | 来源文案抽成文件级 `internal fun messageSourceLine(client, timestampMs)`，`show()` 改为调用它 | Modify |
| `client/android/app/src/test/java/com/notice/android/ui/MessageDetailLayoutTest.kt` | 布局结构守卫（顺序 + 单行 ellipsize） | Create |
| `client/android/app/src/test/java/com/notice/android/ui/MessageDetailViewTest.kt` | 来源文案纯函数 3 例（null / 空白 / 正常） | Modify |
| `client/android/app/src/test/java/com/notice/android/ui/MessageDetailSourceTest.kt` | **接线**集成守卫 2 例（`show()` 真走新函数 + 切换消息刷新来源） | Create |

**Task 2（R10b，服务端）**

| 文件 | 职责 | 动作 |
|---|---|---|
| `server/store/store.go` | `Message` 加 `Client`；`TokenStore.Save` / `Manager.Save` 加参并透传 | Modify |
| `server/broker/broker.go` | 落库调用点把 `msg.Client` 传下去（原始报文那条传 `""`） | Modify |
| `server/store/store_test.go` | 新增「Save 持久化 Client」用例（10 处 `Save` 调用点补参） | Modify |
| `server/store/store_archive_test.go` | 7 处 `Save` 调用点补参 | Modify |
| `server/store/store_list_test.go` | 3 处 `Save` 调用点补参 | Modify |
| `server/store/archive_test.go` | 7 处 `Save` 调用点补参 | Modify |
| `server/handlers/api_test.go` | `/messages` 响应含 `client` 断言 + 该文件 `Save` 调用点补参 | Modify |
| `server/handlers/messages_query_handler_test.go` | 4 处 `Save` 调用点补参 | Modify |

**Task 3（R10b，Android 客户端）**

| 文件 | 职责 | 动作 |
|---|---|---|
| `client/android/app/src/main/java/com/notice/android/data/NoticeRepository.kt` | 补洞解析提取为可测纯函数；`HistoryMessage` 加 `client`；`toEntity` 透传 | Modify |
| `client/android/app/src/test/java/com/notice/android/data/NoticeHistoryParseTest.kt` | 补洞解析含/缺 `client` 两条用例（**必须 Robolectric**，理由见 Task 3） | Create |

**Task 5（R6 + R2，正文行距与折叠）**

| 文件 | 职责 | 动作 |
|---|---|---|
| `client/android/app/src/main/java/com/notice/android/ui/markdown/MessageBodyView.kt` | 行距改 `1.5 × 字号`；折叠改「单一文本段走 `maxLines`、多段退回夹高度」 | Modify |
| `client/android/app/src/test/java/com/notice/android/ui/markdown/MessageBodyViewTest.kt` | 改写 1 条折叠守卫 + 新增 3 例（多段退路 / 行高口径 / mult=1） | Modify |
| `client/android/app/src/test/java/com/notice/android/ui/MessageRenderPointsTest.kt` | 预算口径随改动同步 | Modify |

**Task 4（回归与文档）**

| 文件 | 职责 | 动作 |
|---|---|---|
| `docs/superpowers/notes/2026-09-25-android-render-and-background-notify-open-issues.md` | 回写 R10a/R10b 状态与证据 | Modify |
| `client/AGENTS.md` | §11 追加「详情页来源位置」与「补洞 client 口径」两条结论 | Modify |

---

### Task 1: 详情页「来源 · 时间」上移到正文之前（R10a）

**Files:**
- Modify: `client/android/app/src/main/res/layout/fragment_message_detail.xml`
- Modify: `client/android/app/src/main/java/com/notice/android/ui/MessageDetailView.kt`（把来源文案抽成文件级 `internal` 纯函数）
- Test: `client/android/app/src/test/java/com/notice/android/ui/MessageDetailLayoutTest.kt`（Create）
- Test: `client/android/app/src/test/java/com/notice/android/ui/MessageDetailViewTest.kt`（Modify，加 3 例）
- Test: `client/android/app/src/test/java/com/notice/android/ui/MessageDetailSourceTest.kt`（Create，接线集成守卫 2 例）

**Interfaces:**
- Consumes: 无（纯布局 + 纯函数）。
- Produces:
  - `R.id.detailMimeMeta` **id 与语义不变**（`MessageDetailView.kt:87-89` 继续往里写文本），但它在卡片内的**位置**变为「`detailMimeTopicRow` 之后、`detailMimeBody` 之前」。Task 4 的真机验收依赖这个位置。
    > **落点说明（决策保真）**：台账 §3 第 15 项当时列的是 (a) 上移到**详情页头部**、(b) 留在卡片底部但保首屏。本计划选的是**第三个位置** —— 卡片内、主题行之下、正文之前。理由：它同时满足「首屏必可见」与「不新增页面级元素」，且不与头部右侧既有的「详情」标签争位。**用户口径是「可以上移看看」**，故 Task 4 Step 2 要求把实际效果摆到用户面前做目视确认；**若用户更想要 (a)，回退成本 = 把这一个 `TextView` 再挪到头部条即可**（守卫用例同步改一行断言）。
  - `internal fun messageSourceLine(client: String?, timestampMs: Long): String`（文件级，同 `ui/ConnectionStatus.kt` 的纯函数口径）—— 详情页来源文案的**唯一**构造点；Task 3 的 client 归一化是否被正确展示，由它兜底。

- [ ] **Step 1: 写失败测试**

新建 `client/android/app/src/test/java/com/notice/android/ui/MessageDetailLayoutTest.kt`：

```kotlin
package com.notice.android.ui

import android.content.Context
import android.text.TextUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.notice.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R10a 守卫(2026-09-25):详情页「来源 · 时间」必须排在正文**之前**。
 *
 * 背景(台账 §1.10 R10a):`detailMimeMeta` 原先在正文之后,长消息的正文把 ScrollView 撑满后
 * 它被推到折叠线以下 —— 真机实测打开 notice/llama 详情页时该节点**根本不在可访问树里**,
 * 连续上滑 6 次才看到「来源 crons · 2 小时前」⇒ 用户报「详情中来源一直缺失」。
 *
 * 位置断言用**父容器里的次序**而不是坐标:Robolectric 下 inflate 不测量,坐标恒为 0;
 * 而「meta 的 index < body 的 index」恰好就是「长正文无法把它顶出首屏」这个语义。
 * 与 MainTopBarLayoutTest 同款口径。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MessageDetailLayoutTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun inflate(): View =
        LayoutInflater.from(ctx).inflate(R.layout.fragment_message_detail, null, false)

    @Test
    fun sourceMetaComesBeforeBodySoLongContentCannotPushItOffScreen() {
        val root = inflate()
        val meta = root.findViewById<View>(R.id.detailMimeMeta)
        val body = root.findViewById<View>(R.id.detailMimeBody)
        val card = body.parent as ViewGroup

        assertTrue(
            "来源行与正文必须在同一个卡片容器里(card=" + card.javaClass.simpleName + ")",
            meta.parent === card,
        )
        val metaIdx = card.indexOfChild(meta)
        val bodyIdx = card.indexOfChild(body)
        assertTrue(
            "来源行必须排在正文之前,否则长正文会把它顶出首屏: meta=$metaIdx body=$bodyIdx",
            metaIdx in 0 until bodyIdx,
        )
    }

    @Test
    fun sourceMetaIsSingleLineEllipsized() {
        val root = inflate()
        val meta = root.findViewById<TextView>(R.id.detailMimeMeta)
        assertEquals("来源行必须单行", 1, meta.maxLines)
        assertEquals("来源行必须尾部省略", TextUtils.TruncateAt.END, meta.ellipsize)
    }
}
```

同时在 `client/android/app/src/test/java/com/notice/android/ui/MessageDetailViewTest.kt` 末尾追加 3 例（该文件**已 import `org.junit.Assert.assertEquals`，但没有 `assertTrue`** ⇒ **必须新增 `import org.junit.Assert.assertTrue`**，否则编译失败）：

```kotlin
    /**
     * R10a/R10b:来源文案的**唯一**构造点。补洞拿不到 client 时必须是「来源 -」,
     * 不能是「来源 」半截(台账 §1.10 R10b 实测:补洞消息显示「来源 - · 3 分钟前」)。
     */
    @Test
    fun sourceLineShowsDashWhenClientMissing() {
        assertTrue(
            "client=null 必须是「来源 - · <时间>」,实际: " + messageSourceLine(null, 0L),
            messageSourceLine(null, 0L).startsWith("来源 - · "),
        )
    }

    @Test
    fun sourceLineTreatsBlankClientAsMissing() {
        assertTrue(
            "空白 client 不能渲染成空半截,实际: " + messageSourceLine("   ", 0L),
            messageSourceLine("   ", 0L).startsWith("来源 - · "),
        )
    }

    @Test
    fun sourceLineShowsClientVerbatim() {
        assertTrue(
            "有 client 时逐字展示,实际: " + messageSourceLine("crons", 0L),
            messageSourceLine("crons", 0L).startsWith("来源 crons · "),
        )
    }
```

（承上：`import org.junit.Assert.assertTrue` **必须新增** —— 该文件原本只有 `assertEquals`。）

**另外新建** `client/android/app/src/test/java/com/notice/android/ui/MessageDetailSourceTest.kt` —— 这是**接线**守卫（三方复审 B3 / Review Focus #4 的收口）：

```kotlin
package com.notice.android.ui

import android.app.Application
import android.widget.TextView
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.notice.android.R
import com.notice.android.data.FakeConfigCipher
import com.notice.android.data.NoopKernelClient
import com.notice.android.data.NoticeConfigStore
import com.notice.android.data.NoticeDatabase
import com.notice.android.data.NoticeRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 详情页「来源」的**接线**守卫(R10a/R10b,2026-09-25)。
 *
 * 为什么必须有它:`messageSourceLine` 的纯函数用例只证明"函数本身对",
 * **证明不了 `show()` 真的改调了它** —— 漏改 `show()` 时旧内联代码照样编译、
 * 纯函数用例照样全绿(假绿)。旧逻辑 `it.client?.ifEmpty { "-" } ?: "-"` 只兜**空串**、
 * 不兜**全空白**,故用 `client = "   "` 就能把两种实现区分开:
 *   新实现 → 「来源 - · …」;/ 旧实现 → 「来源    · …」。
 * 同一个 fixture 顺带覆盖"切换消息时来源必须刷新"(`show()` 可反复调用)。
 *
 * 构造依赖与 NoticeRepositoryConnectTest 完全一致(Robolectric + 内存 Room + NoopKernelClient)。
 * 已知既有 flake:其 `tearDown` 的 `db.close()` 偶发死锁(与 NoticeRepositoryConnectTest 同款)——
 * 重跑即可,但报告里须如实写明是否重跑过。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MessageDetailSourceTest {

    private lateinit var ctx: Application
    private lateinit var db: NoticeDatabase
    private lateinit var repo: NoticeRepository

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(ctx, NoticeDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = NoticeRepository(
            dao = db.dao(),
            cfg = NoticeConfigStore(ctx, FakeConfigCipher()),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
            context = ctx,
            client = NoopKernelClient(),
            publisher = { _, _ -> },
            validator = { true },
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    /** 走生产 onMessage 路径注入两条消息,返回按时间升序的 id(不硬编码 id —— 仓储可能派生存储键)。 */
    private fun seed(): List<String> = runBlocking {
        repo.injectIncomingForTest(
            topic = "notice/llama", title = "A", content = "a", id = "src-a",
            timestampMs = 1_700_000_000_000L, client = "   ",
        )
        repo.injectIncomingForTest(
            topic = "notice/test", title = "B", content = "b", id = "src-b",
            timestampMs = 1_700_000_100_000L, client = "android-e2e",
        )
        repo.messages.value.sortedBy { it.timestamp }.map { it.id }
    }

    private fun hostOverlay(): MessageDetailView {
        val activity = Robolectric.buildActivity(LogsActivity::class.java).setup().get()
        val overlay = MessageDetailView(activity)
        // NoticeViewModel.messages 直接引用 repository.messages(:71),故 .value 即刻可读,无需收集者。
        overlay.bind(NoticeViewModel(ctx, repo, NoticeConfigStore(ctx, FakeConfigCipher())), onBack = {})
        return overlay
    }

    @Test
    fun showRendersDashForBlankClientProvingItUsesTheNewPath() {
        val ids = seed()
        val overlay = hostOverlay()
        overlay.show(ids[0])
        val text = overlay.findViewById<TextView>(R.id.detailMimeMeta).text.toString()
        assertTrue("全空白 client 必须显示「来源 -」,实际: " + text, text.startsWith("来源 - · "))
    }

    @Test
    fun showRefreshesSourceWhenSwitchingMessages() {
        val ids = seed()
        val overlay = hostOverlay()
        overlay.show(ids[1])
        val text = overlay.findViewById<TextView>(R.id.detailMimeMeta).text.toString()
        assertTrue("切换消息后来源必须刷新为后一条的 client,实际: " + text, text.startsWith("来源 android-e2e · "))
    }
}
```


- [ ] **Step 2: 只加布局守卫，跑出真 RED**

> ⚠ **顺序很重要**（三方复审 B2）：Kotlin 编译是 **source-set 级**的。若此刻已把来源文案 3 例加进去，`unresolved reference: messageSourceLine` 会让 `compileDebugUnitTestKotlin` **整体失败、一个用例都不跑**，布局守卫的 RED 就永远观察不到（等于没有 RED 证据）。
> 故本步**只让 `MessageDetailLayoutTest` 参与** —— 先把 Step 1 的 3 例来源文案用例与 `MessageDetailSourceTest` **注释掉或暂不添加**。

```bash
cd client/android && ./gradlew testDebugUnitTest --tests '*MessageDetailLayoutTest*'
```

Expected: **真断言 FAIL**（不是编译失败）——
- `sourceMetaComesBeforeBody…`：`metaIdx`（卡片最后一个孩子，index 2）> `bodyIdx`（index 1）⇒ 断言失败，消息里能看到实际 index；
- `sourceMetaIsSingleLineEllipsized`：`maxLines` 默认 `Integer.MAX_VALUE`、`ellipsize` 默认 `null` ⇒ 两条都失败。

> 若第一条布局用例**意外通过**，说明 `detailMimeMeta` 已经不在正文之后 —— 先停下核对布局，不要继续。

- [ ] **Step 2b: 加回来源文案 3 例 + 集成守卫，确认编译 RED**

把 3 例与 `MessageDetailSourceTest` 加回后：

```bash
cd client/android && ./gradlew testDebugUnitTest --tests '*MessageDetailViewTest*' --tests '*MessageDetailSourceTest*'
```

Expected: **编译 FAIL** —— `unresolved reference: messageSourceLine`（函数尚不存在）。此步只看编译红。

- [ ] **Step 3: 改布局（把 meta 上移）**

在 `fragment_message_detail.xml` 里做**两处**改动。

**① 从卡片底部删除**这一块（原位置在 `detailMimeBody` 之后、卡片 `</LinearLayout>` 之前）：

```xml
        <TextView
            android:id="@+id/detailMimeMeta"
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:layout_marginTop="@dimen/spacing_s"
            android:textSize="@dimen/text_xs"
            android:textColor="@color/textSecondary"
            android:gravity="end"/>
```

**② 插入到 `detailMimeTopicRow` 的结束标签之后**（即「主题」行与正文之间）：

```xml
        <!-- R10a(2026-09-25):「来源 · 时间」上移到正文之前 —— 原位置在正文之后,长消息会把
             它顶出首屏(真机实测:打开详情页时该节点不在可访问树,须滚到底才见)⇒ 用户报「来源一直缺失」。
             单行 + ellipsize:webhook 路径已把 client 限长 64 字符(SanitizeString),但 MQTT 直发路径
             无清洗(与 title/content 同款既有约定),故显示侧仍须兜住(Review Focus #2)。
             与「主题」行**分行**、不做同行抢宽 —— 长主题名(如 notice/host_check)不会把来源挤没(Review Focus #3)。 -->
        <TextView
            android:id="@+id/detailMimeMeta"
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:layout_marginTop="@dimen/spacing_2xs"
            android:layout_marginBottom="@dimen/spacing_xs"
            android:maxLines="1"
            android:ellipsize="end"
            android:gravity="end"
            android:textSize="@dimen/text_xs"
            android:textColor="@color/textSecondary"/>
```

**③ 把来源文案抽成文件级纯函数**（`MessageDetailView.kt`）：把 `show()` 里 `:87-89` 的内联拼接换成调用，函数放在文件末尾（类外）：

```kotlin
/**
 * 详情页「来源 · 相对时间」文案的**唯一构造点**(R10a/R10b,2026-09-25)。
 *
 * 为什么抽出来:原来这段拼接内联在 `show()` 里,而 `show()` 需要真实 NoticeViewModel
 * (其 StateFlow 派生属集成范围) ⇒ JVM 侧无法覆盖「client 为 null / 空白」这两条最容易出错的输入。
 * 抽成无 Android 依赖的纯函数后,`MessageDetailViewTest` 可直接钉住:
 *  - [client] 为 null 或**全空白** → 统一显示 `-`(补洞老记录没有该字段,见台账 §1.10 R10b);
 *  - 有值时逐字展示,不做任何改写。
 */
internal fun messageSourceLine(client: String?, timestampMs: Long): String {
    val shown = client?.takeIf { it.isNotBlank() } ?: "-"
    return "来源 " + shown + " · " + RelativeTime.format(timestampMs)
}
```

`show()` 内对应改为：

```kotlin
        findViewById<TextView>(R.id.detailMimeMeta).text = m?.let {
            messageSourceLine(it.client, it.timestamp)
        } ?: ""
```

> `MessageDetailView.kt` **没有也不需要** `RelativeTime` 的 import（两者同在 `package com.notice.android.ui`，现有 `:88` 就已在无限定名下使用它）；`messageSourceLine` 与类同包同文件，`show()` 直接调用即可。
>
> ⚠ **必须把 `show()` 里原来那三行内联拼接删掉**（否则新函数只是死代码）。旧逻辑 `it.client?.ifEmpty { "-" } ?: "-"` 只兜**空串**、不兜**全空白** ⇒ 对 `"   "` 会渲染出「来源    · …」，与新口径「来源 - · …」不同。Step 4 有一条 `grep` 守卫专门查这个。

- [ ] **Step 4: 跑测试确认 GREEN + 接线守卫**

```bash
cd client/android && ./gradlew testDebugUnitTest --tests '*MessageDetailLayoutTest*' --tests '*MessageDetailViewTest*' --tests '*MessageDetailSourceTest*'
```

Expected: **PASS**（`MessageDetailLayoutTest` 2 例 + `MessageDetailViewTest` 5 例 + `MessageDetailSourceTest` 2 例 = **9 例**）。

**接线守卫（防"纯函数写了但 `show()` 没改"）** —— 该文件里字面量 `"来源 "` 只允许出现**一次**：

```bash
cd client/android && grep -c '"来源 ' app/src/main/java/com/notice/android/ui/MessageDetailView.kt
```

Expected: **1**（`messageSourceLine` 内部那一处）。若为 **2**，说明 `show()` 的旧内联拼接没删干净 ⇒ **回 Step 3 ③ 修掉再继续**。

- [ ] **Step 5: 跑相关回归**

```bash
cd client/android && ./gradlew testDebugUnitTest --tests '*MessageRenderPointsTest*' --tests '*WindowInsetPaddingTest*' --tests '*MessageBodyViewTest*'
```

Expected: **PASS**（这三类都直接 inflate / 走同一个布局与正文容器，是本次改动的直接下游）。

> 注：**"切换消息时来源刷新"与"`show()` 真的走了新函数"这两条，已由 Step 1 新增的 `MessageDetailSourceTest`（Robolectric + 内存 Room，照 `NoticeRepositoryConnectTest` 的既有 fixture）自动化覆盖** —— 即三方复审 B3 与 Review Focus #4 的收口。Task 4 Step 2 仍保留一次真机复核（自动化只测到 `TextView.text`，测不到"渲染后肉眼可见"）。
> ⚠ 已知既有 flake：该 fixture 与 `NoticeRepositoryConnectTest` 同款，`tearDown` 的 `db.close()` 偶发死锁 —— 重跑即可，报告须如实写明。

- [ ] **Step 6: Commit**

```bash
git add client/android/app/src/main/res/layout/fragment_message_detail.xml \
        client/android/app/src/main/java/com/notice/android/ui/MessageDetailView.kt \
        client/android/app/src/test/java/com/notice/android/ui/MessageDetailLayoutTest.kt \
        client/android/app/src/test/java/com/notice/android/ui/MessageDetailViewTest.kt \
        client/android/app/src/test/java/com/notice/android/ui/MessageDetailSourceTest.kt
git commit -m "fix(android): 详情页来源行上移到正文之前 + 来源文案抽纯函数(R10a)"
```

---

### Task 2: 服务端把 `client` 一路透传到 `/messages`（R10b-server）

**Files:**
- Modify: `server/store/store.go:42-48`（`Message` 结构）、`:238-251`（`TokenStore.Save`）、`:527-541`（`Manager.Save`）
- Modify: `server/broker/broker.go:603`、`:611`（两个落库调用点）
- Test: `server/store/store_test.go`（新增用例 + 10 处调用点补参）
- Test: `server/store/store_archive_test.go`、`server/store/store_list_test.go`、`server/store/archive_test.go`（共 17 处调用点补参）
- Test: `server/handlers/api_test.go`（新增断言 + 该文件调用点补参）、`server/handlers/messages_query_handler_test.go`（4 处补参）

**Interfaces:**
- Consumes: `broker.Message.Client`（已存在：`server/broker/broker.go:38`，webhook 在 `server/handlers/webhook.go:233` 已赋值，空值在 `:223-225` 已默认成 `"webhook"`）。
- Produces:
  - `store.Message.Client string`（JSON 键 `client`，`omitempty`）
  - `func (ts *TokenStore) Save(topic, title, content string, extra any, client string) (*Message, error)`
  - `func (m *Manager) Save(token, topic, title, content string, extra any, client string) (*Message, error)`
  - `/messages` 的每条 message 多出 `client` 键（老记录无此字段 ⇒ `omitempty` 整个省略）。Task 3 依赖这个键名。

- [ ] **Step 1: 写失败测试**

在 `server/store/store_test.go` 末尾追加（沿用文件既有的 `os.MkdirTemp` + `newTokenStore` 写法，见该文件 `TestTokenStore`）：

```go
// R10b(2026-09-25):client 必须在落库时被持久化,否则 /messages 拿不到它,
// 客户端补洞入库的消息会永远显示「来源 -」(台账 §1.10 R10b)。
func TestSavePersistsClient(t *testing.T) {
	tmpDir, err := os.MkdirTemp("", "store-client-*")
	if err != nil {
		t.Fatal(err)
	}
	defer os.RemoveAll(tmpDir)

	ts, err := newTokenStore(tmpDir, "test-token", badgeropts.Params{})
	if err != nil {
		t.Fatal(err)
	}
	defer ts.Close()

	if _, err := ts.Save("notice/test", "T", "C", nil, "crons"); err != nil {
		t.Fatal(err)
	}

	res, err := ts.List(0, 10)
	if err != nil {
		t.Fatal(err)
	}
	if len(res.Messages) != 1 {
		t.Fatalf("messages: got %d, want 1", len(res.Messages))
	}
	if got := res.Messages[0].Client; got != "crons" {
		t.Errorf("Client: got %q, want %q", got, "crons")
	}
}
```

- [ ] **Step 2: 跑测试确认 RED**

```bash
cd server && go test ./store/ -run TestSavePersistsClient -v
```

Expected: **编译失败** —— `too many arguments in call to ts.Save`（当前签名只有 4 个参数 + extra）。这就是 RED。

- [ ] **Step 3: 实现（3 处）**

**① `server/store/store.go` 的 `Message` 结构（:42-48）**：在 `Extra` 之后、`Timestamp` 之前插入一行

```go
	Extra     any       `json:"extra,omitempty"`
	Client    string    `json:"client,omitempty"` // 发送端标识:web / android / cli / crons…;老记录无此字段
	Timestamp time.Time `json:"timestamp"`
```

**② `TokenStore.Save`（:238 起）**：签名加 `client string`，并在构造 `Message` 时赋值

```go
func (ts *TokenStore) Save(topic, title, content string, extra any, client string) (*Message, error) {
	// ...(id/seq 不变)

	msg := &Message{
		ID:        id,
		Topic:     topic,
		Title:     title,
		Content:   content,
		Extra:     extra,
		Client:    client,
		Timestamp: time.Now(),
	}
	// ...(其余不变)
}
```

**③ `Manager.Save`（:527 起）**：签名加 `client string` 并透传

```go
func (m *Manager) Save(token, topic, title, content string, extra any, client string) (*Message, error) {
	// ...(守卫与 GetStore 不变)
	return ts.Save(topic, title, content, extra, client)
}
```

**④ `server/broker/broker.go` 两个调用点**：

```go
// :603 —— 原始报文路径(未经 msg 解析),没有 client 可取
saved, err = h.manager.Save(h.token, pk.TopicName, "", string(pk.Payload), nil, "")

// :611 —— 解析后的路径,带上 client
saved, err = h.manager.Save(h.token, pk.TopicName, msg.Title, msg.Content, msg.Extra, msg.Client)
```

- [ ] **Step 4: 跑测试确认 GREEN**

```bash
cd server && go test ./store/ -run TestSavePersistsClient -v
```

Expected: **PASS**。

- [ ] **Step 5: 补齐**全部**调用点 —— 这是本任务最容易漏的一步**

`TokenStore.Save` / `Manager.Save` 在**测试里用得很广**。改签名后**所有**调用点都要补上 `client`，否则 `go test ./...` 直接编译红。

修前实测（`cd server && grep -rn "\.Save(" --include=*.go .`）共 **35 处**：

| 文件 | 处数 | 补法 |
|---|---|---|
| `server/broker/broker.go` | 2 | **已在 Step 3 改完**（`:603` 传 `""`、`:611` 传 `msg.Client`） |
| `server/store/store.go` | 1 | **已在 Step 3 改完**（`Manager.Save` → `ts.Save` 透传） |
| `server/store/store_test.go` | 10 | 末尾补 `, ""` |
| `server/store/store_archive_test.go` | 7 | 末尾补 `, ""` |
| `server/store/store_list_test.go` | 3 | 末尾补 `, ""` |
| `server/store/archive_test.go` | 7 | 末尾补 `, ""` |
| `server/handlers/messages_query_handler_test.go` | 4 | 末尾补 `, ""` |
| `server/handlers/api_test.go` | 1 | 补 `, "crons"` 并加下面的 `/messages` 断言 |

即 **32 处测试调用点**：其中 **31 处补 `, ""`**（`api_test.go` 那一处补的是 `, "crons"`，见 Step 6）。测试里传 `""` 是**刻意的**：这些用例不关心 client，而 `Client` 是 `omitempty` ⇒ 序列化结果与改动前逐字一致，归档/列表的既有断言不受影响。

> **不要用正则批量替换**：`Manager.Save` 是 5 参、`TokenStore.Save` 是 4 参，实参结尾形态不一（`nil)` / `nil, "")` / `map[string]string{...})` / 变量）。**让编译器逐个列出**最稳：

```bash
cd server && go test ./... 2>&1 | head -80
```

Expected（Step 3 刚改完、测试还没补参时）：**15 条左右** `not enough arguments in call to ...Save`（Go 编译器每包最多列约 10 条），**报错行就是漏改点**。

> ⚠ **不要用 `go vet` 枚举**（三方复审修正）：`go vet ./...` **每个包只报第一条**（本次只有 2 行），必须反复迭代；`go test ./...` 才能一次列出大部分。也不要正则批替 —— `Manager.Save` 是 5 参、`TokenStore.Save` 是 4 参，实参结尾形态不一（`nil)` / `nil, "")` / `map[string]string{...})` / 变量）。

- [ ] **Step 6: 补 `/messages` 输出的断言**（`server/handlers/api_test.go`）

`storeManager.Save(...)` 那一行改成 `, "crons"`：

```go
		_, err := storeManager.Save("test-token", "notice", "Test", "Content", nil, "crons")
```

在同一个 `TestMessages*` 用例、`if len(messages) != 3 { ... }` 之后追加：

```go
	// R10b:/messages 必须把 client 带出来,否则客户端补洞无法显示来源
	first := messages[0].(map[string]any)
	if got := first["client"]; got != "crons" {
		t.Errorf("client: got %v, want %q", got, "crons")
	}
```

- [ ] **Step 7: 全量门禁**

CI 的 `server-go` job（`.gitlab-ci.yml:70-79`）是**三条**命令，本步逐字对齐：

```bash
cd server
go vet ./...
go test -race ./...
go run honnef.co/go/tools/cmd/staticcheck@v0.7.0 ./...
grep -rn "\.Save(" --include=*.go . | wc -l
```

Expected:
- `go vet` → 零输出；
- `go test -race ./...` → 全 `ok`、无 race 报告；
- `grep | wc -l` → **36**（35 是修前；Step 1 新增的 `TestSavePersistsClient` 自带 1 处 `ts.Save(..., "crons")`）；
- ⚠ **staticcheck 在未改动的 HEAD 上就已经红**：

  ```
  resource/sources.go:73:10: m[string(key)] would be more efficient than k := string(key); m[k] (SA6001)
  exit status 1
  ```

  该文件最后改动是 `52aed9a`，**与本计划无关**（本计划不碰 `server/resource/`）。
  ⇒ **判据是「没有新增 staticcheck 报错」，不是「staticcheck 全绿」。** 若想顺手修 SA6001，请**单独提交**，不要混进本次改动。
- 另注：**本机 staticcheck 是 2025.1.1 (0.6.1)，与 CI 钉的 v0.7.0 不等价** ⇒ 以 CI / 上面 `go run ...@v0.7.0` 的口径为准，不要用本机 `staticcheck ./...` 的结果下结论。

- [ ] **Step 8: Commit**

```bash
git add server/store/store.go server/store/store_test.go server/store/store_archive_test.go \
        server/store/store_list_test.go server/store/archive_test.go \
        server/broker/broker.go server/handlers/api_test.go server/handlers/messages_query_handler_test.go
git commit -m "feat(server): 落库与 /messages 透传 client(R10b 服务端半边)"
```

> Diff 复核提示：本次改动里有 **31 行**是纯机械的 `, ""`。**复核时请用 `git diff -U0 | grep -v ', "")'`** 过滤掉机械行，重点看 `store.go` / `broker.go` 的语义改动与 `api_test.go` 的新断言。

---

### Task 3: 客户端补洞解析并入库 `client`（R10b-client）

**Files:**
- Modify: `client/android/app/src/main/java/com/notice/android/data/NoticeRepository.kt`（`:442-469` 解析、`:486-494` 历史路径 `toEntity`、`:521` `HistoryPage` / `:523-529` `HistoryMessage` 两个私有嵌套类）
- Test: `client/android/app/src/test/java/com/notice/android/data/NoticeHistoryParseTest.kt`（Create）

> ⚠ **不要**把这两条用例写进 `NoticeRepositoryTest.kt`：那是**纯 JUnit**（无 `@RunWith`），而 `parseHistoryPage` 走 `org.json`。Android 单测里的 `org.json` 是 `android.jar` 的**桩**，本工程又开了 `unitTests.isReturnDefaultValues = true`（`app/build.gradle.kts:122`）⇒ `JSONObject` 构造**不抛异常但也不解析**，`optBoolean("success")` 恒 `false` ⇒ `parseHistoryPage` 因外层 `try/catch` **恒返回 `null`**，用例会**红**（不是假绿，但测不到真结果）。Robolectric 才提供真实实现。
> 旁证：`grep -rln "org.json" app/src/test` 当前**零命中** —— 既没有任何测试这样用过，也就没人踩过这个坑。

**Interfaces:**
- Consumes: Task 2 产出的 `/messages` 响应键 `client`（可能缺失 —— 老记录）。
- Produces（同文件内可测的纯函数 + 模型，供本任务用例与后续维护使用）：
  - `internal data class HistoryMessage(id, topic, title, content, timestampMs, client: String?)`
  - `internal data class HistoryPage(messages, nextId)`
  - `internal fun parseHistoryPage(body: String): HistoryPage?`

> 该文件已有**文件级顶层纯函数**的约定：`parseRfc3339ToMillis`、`shouldIncludeInHistory`、`unreadDelta`（`NoticeRepository.kt:84/101/111`，均为**无修饰符的 public `fun`**），由 `NoticeRepositoryTest` 直接单测。本任务把 JSON→模型 的映射从 `private fun parsePage`（成员函数，无法在 JVM 里单测）提到同一层级，**行为不变**，只是可测。
> 本计划对新增的三个声明取 **`internal`**（比 public 收敛）：`internal` 顶层声明可被同模块单测访问 —— 可访问性的既有先例见 `ui/markdown/MessageBodyView.kt:448` 的 `internal fun imageDisplayHeightPx`（被 `MessageBodyViewTest` 直接调用）。

- [ ] **Step 1: 写失败测试**

新建 `client/android/app/src/test/java/com/notice/android/data/NoticeHistoryParseTest.kt`：

```kotlin
package com.notice.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 补洞响应解析(R10b,2026-09-25)守卫。
 *
 * **为什么必须挂 Robolectric**:`parseHistoryPage` 走 `org.json`,而 Android 单元测试里的
 * `org.json` 是 `android.jar` 的桩;本工程开了 `unitTests.isReturnDefaultValues = true`
 * (app/build.gradle.kts:122) ⇒ `JSONObject` 构造**不抛异常但也不解析**,
 * `optBoolean("success")` 恒 false ⇒ 外层 try/catch 把它吞成 null,用例必红(测不到真解析结果,但**不是**假绿)。
 * Robolectric 提供真实 Android 运行时实现,故本类不能用普通 JUnit。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NoticeHistoryParseTest {

    @Test
    fun parseHistoryPageReadsClient() {
        val body = """
            {"success":true,"data":{"messages":[
              {"id":"1789000000","topic":"notice/test","title":"T","content":"C",
               "timestamp":"2026-09-25T10:40:00Z","client":"crons"}
            ],"has_more":false}}
        """.trimIndent()
        val page = parseHistoryPage(body)
        assertNotNull("合法响应必须解析成功", page)
        assertEquals(1, page!!.messages.size)
        assertEquals("crons", page.messages.single().client)
    }

    @Test
    fun parseHistoryPageToleratesMissingClient() {
        // 老记录没有 client 字段:服务端 omitempty 会整个省略该键 ⇒ 必须是 null,不能变成空串,
        // 也不能让整页解析失败(否则一条老消息会把整次补洞打成 null)。
        val body = """
            {"success":true,"data":{"messages":[
              {"id":"1789000001","topic":"notice/test","title":"T","content":"C",
               "timestamp":"2026-09-25T10:41:00Z"}
            ],"has_more":false}}
        """.trimIndent()
        val page = parseHistoryPage(body)
        assertNotNull("缺 client 的响应仍须解析成功", page)
        assertNull("缺字段必须是 null(而不是空串)", page!!.messages.single().client)
    }

    /**
     * R10b 的**落库半边**:解析对了但 toEntity 漏传 client,库里的行照样是 null
     * (三方复审 I1:只测解析会假绿)。故 toEntity 必须一并钉住 ——
     * 它已被提升为文件级 internal 扩展函数(Step 3 ③),单测可直接调用。
     */
    @Test
    fun toEntityCarriesClientIntoTheRow() {
        val row = HistoryMessage(
            id = "1789000002", topic = "notice/test", title = "T", content = "C",
            timestampMs = 1_700_000_000_000L, client = "crons",
        ).toEntity(fp = "notice/test|C")
        assertEquals("crons", row.client)
        assertEquals("补洞入库的一律非本机发出", false, row.isOutgoing)
    }
}
```

- [ ] **Step 2: 跑测试确认 RED**

```bash
cd client/android && ./gradlew testDebugUnitTest --tests '*NoticeHistoryParseTest*'
```

Expected: **编译失败** —— `unresolved reference: parseHistoryPage`（函数还不存在）。

- [ ] **Step 3: 实现（3 处）**

**① 把解析提成文件级纯函数**：把 `NoticeRepository` 内 `private fun parsePage(body: String): HistoryPage?`（`:444-466`）整体**移出类**，改成文件级 `internal fun parseHistoryPage(body: String): HistoryPage?`，并在其中加 `client`：

```kotlin
/** 解析 `{"success":true,"data":{"messages":[...],"has_more":..,"next_id":..}}`。 */
internal fun parseHistoryPage(body: String): HistoryPage? {
    return try {
        val root = JSONObject(body)
        if (!root.optBoolean("success", false)) return null
        val data = root.optJSONObject("data") ?: return null
        val arr = data.optJSONArray("messages") ?: JSONArray()
        val msgs = (0 until arr.length()).mapNotNull { i ->
            val o = arr.getJSONObject(i)
            val ts = parseRfc3339ToMillis(o.optString("timestamp")) ?: return@mapNotNull null
            HistoryMessage(
                id = o.optString("id"),
                topic = o.optString("topic"),
                title = o.optString("title"),
                content = o.optString("content"),
                timestampMs = ts,
                // R10b:老记录没有该键 ⇒ optString 得 "";空串一律归一成 null,
                // 免得详情页出现「来源 」这种半截文案(MessageDetailView 只对 null/空串兜底成 "-",
                // 但归一成 null 语义更干净)。
                // ⚠ 只管「缺键」:org.json 的 optString 对**显式 null** 会返回字符串 "null"
                //   (JSONObject$1.toString() 返回字面量 "null"),届时会显示「来源 null」。
                //   当前不可达 —— 服务端是 Go string + omitempty,不会发出该键。
                client = o.optString("client").takeIf { it.isNotBlank() },
            )
        }
        val nextId = if (data.optBoolean("has_more", false)) {
            data.optString("next_id").takeIf { it.isNotBlank() }
        } else {
            null
        }
        HistoryPage(messages = msgs, nextId = nextId)
    } catch (e: Exception) {
        null
    }
}
```

类内调用点 `fetchPage` 里的 `parsePage(body)` 改为 `parseHistoryPage(body)`，并删除类内那份 `private fun parsePage`。

**② `HistoryMessage` / `HistoryPage` 由 `private` 提升为 `internal` 且移到文件级**（现状：`NoticeRepository.kt:521` 是 `HistoryPage`、`:523-529` 是 `HistoryMessage`，两者都是 `NoticeRepository` 的私有嵌套类）。

> ⚠ **必须把类内那两份 `private data class` 删掉**（只新增顶层、忘了删旧的 ⇒ `fetchPage`/`syncHistory` 会解析到嵌套类型，与顶层类型不匹配，编译失败）。同理，类内的 `private fun parsePage`（`:443-469`）与 `private fun HistoryMessage.toEntity` 也要一并删除。

```kotlin
internal data class HistoryMessage(
    val id: String,
    val topic: String,
    val title: String,
    val content: String,
    val timestampMs: Long,
    val client: String? = null,
)

internal data class HistoryPage(val messages: List<HistoryMessage>, val nextId: String?)
```

**③ `HistoryMessage.toEntity` 透传 client，并提升为文件级 `internal` 扩展函数**（提升是为了让 Step 1 的 `toEntityCarriesClientIntoTheRow` 能直接调用它 —— 留在类内则单测不可达，R10b 的落库半边就没有覆盖）：

```kotlin
internal fun HistoryMessage.toEntity(fp: String, storageId: String? = null) = NoticeMessageEntity(
    id = storageId ?: id,
    topic = topic,
    title = title,
    content = content,
    timestamp = timestampMs,
    client = client,
    isOutgoing = false,
    fingerprint = fp,
)
```

- [ ] **Step 4: 跑测试确认 GREEN**

```bash
cd client/android && ./gradlew testDebugUnitTest --tests '*NoticeHistoryParseTest*' --tests '*NoticeRepositoryTest*'
```

Expected: **PASS**（新增 **3 例** + 既有 `NoticeRepositoryTest` 全绿 —— 后者必须一起跑，因为本任务把 `parsePage` 挪出了类，它的既有用例是回归网）。

- [ ] **Step 5: 全量单测（守住 343 例基线不回归）**

```bash
cd client/android && ./gradlew testDebugUnitTest
```

Expected: **全绿**；**本任务时点**应为 **353 例** = Task 1 之后的基线 **350**（实测：50 suite / 350 / 0 失败）+ 本任务 3 例。
> **357 是本计划的终值**（Task 5 再加 4 例后达成），**不是**本任务时点的期望值 —— v1 把终值写在这里，Task 3 实现者实测 353 时对不上（已订正）。已知既有 flake：`NoticeRepositoryConnectTest` 的 `tearDown` 偶发 `db.close()` 死锁，**重跑即可**，但须在报告里如实写明是否重跑过。

- [ ] **Step 6: Commit**

```bash
git add client/android/app/src/main/java/com/notice/android/data/NoticeRepository.kt \
        client/android/app/src/test/java/com/notice/android/data/NoticeHistoryParseTest.kt
git commit -m "fix(android): 补洞解析并入库 client(R10b 客户端半边)"
```

---

### Task 4: 真机验收、回归与文档同步

**Files:**
- Modify: `docs/superpowers/notes/2026-09-25-android-render-and-background-notify-open-issues.md`
- Modify: `docs/superpowers/specs/2026-09-19-android-markdown-resource-rendering-design.md`（**§15.3 折叠语义**：本计划 Task 5 改掉了那里的"`maxHeight` = 5 倍行高 + 裁剪"描述）
- Modify: `client/android/app/src/main/res/layout/item_bubble.xml`（Ruling R11：`:49` 注释反向失真）
- Modify: `client/AGENTS.md`
- Modify: 本计划文件自身（Step 5 要把真机实测值与提交 sha 回填进来）
- Create（证据）: `docs/superpowers/design/2026-09-25-android-render-notify-evidence/`（R10a/R10b/R6R2 的真机截图与 dump）

**Interfaces:**
- Consumes: Task 1 的布局位置、Task 2 的服务端输出、Task 3 的客户端解析、**Task 5 的真机实测值（R6 行距、R2 折叠）**。
- Produces: 台账与 AGENTS 的状态回写；真机证据文件。

- [ ] **Step 1: 构建 release 并覆盖安装**

```bash
cd /home/lan/workspace/rust/simple-notice && bash client/android/rebuild-ui.sh :app:assembleRelease
adb install -r client/android/app/build/outputs/apk/release/app-release.apk
```

Expected: `Success`（release 签名与已装包一致 ⇒ 不卸载、不丢数据）。

> 前置：`client/android/release.keystore` + `client/android/key` 必须在位（两者 gitignore）。缺任一则 release 变体会回落未签名，`install -r` 会签名不匹配失败。

- [ ] **Step 2: 真机验收 R10a（不滚动就要看到来源）**

```bash
# 打开会话列表 → notice/llama(长消息) → 点开第一条气泡进详情
adb shell input tap 170 273   # 会话列表
adb shell input tap 540 1130  # notice/llama 行(按实际 dump 调整)
adb shell input tap 540 600   # 第一条气泡 → 详情
adb shell uiautomator dump /sdcard/r10a.xml >/dev/null && adb shell cat /sdcard/r10a.xml > /tmp/r10a.xml
grep -o 'resource-id="com.notice.android:id/detailMimeMeta"[^>]*text="[^"]*"' /tmp/r10a.xml
```

Expected（判据）：**不做任何滚动**，dump 里就能看到 `detailMimeMeta` 且 text 形如 `来源 crons · N 分钟前`。

- 修前对照（本台账已记录）：同一路径下 `detailMimeMeta` **完全不在 dump 里**，须 `swipe` 6 次滚到底才出现。

**额外手动项（补 Review Focus #4，自动化覆盖不到）**：在**同一个详情 overlay** 里连续打开两条 **client 不同**的消息（例如 `notice/llama` 的 `crons` 与注入的 `notice/test` 的 `android-e2e`），确认来源**跟着变**（不是停在上一条的值）。截图或 dump 留证。

- [ ] **Step 3: 真机验收 R10b（补洞路径带出来源）**

服务端必须先发布（见 §依赖关系），或用本地 `notice-server` + `adb reverse tcp:7777 tcp:7777` 做同构验证。

> **`$SERVER` / `$TOKEN` 的来源（不要写进仓库）**：= 设备所连服务端的 webhook 地址与 Bearer 凭据。
> 从**设备设置页**取（Broker / HTTP / Token 三字段**明文回显**，见 `MainActivity.kt:811`），或用你自己的部署配置；
> 只在当前 shell 里以环境变量传入，用完 `unset`。
> ⚠ **不要用仓库里那个测试 token**（`server/config.yaml` / E2E 脚本 / `client/AGENTS.md` 里出现的那个）—— **线上返回 401**（台账 §1.9 已实测）。本文档一律不写凭据明文。

```bash
# 前置（值自行注入,勿入库）: export SERVER=https://<你的部署>:7777 ; export TOKEN=<从设备设置页或部署配置取得>
adb shell am force-stop com.notice.android
curl -sS -X POST "$SERVER/webhook" -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"title":"notice/test 补洞来源验证2","topic":"notice/test","client":"android-e2e","content":"R10b 验收用"}'
adb shell am start -n com.notice.android/.MainActivity
# 待连接+补洞完成后打开该条消息详情,dump detailMimeMeta
```

Expected：**`来源 android-e2e · …`**；修前为 **`来源 - · …`**。

- [ ] **Step 4: 回归（不得引入新问题）**

```bash
cd client/android && ./gradlew testDebugUnitTest
cd ../../server && go vet ./... && go test -race ./...
```

Expected: 两侧全绿。另做一遍手动冒烟：主界面列表/会话详情/消息详情/设置页/关于页各进出一次，确认无崩溃（`adb logcat -d | grep -iE 'FATAL EXCEPTION|E AndroidRuntime'` → 0 命中）。

- [ ] **Step 5: 回写台账与 AGENTS**

在 `docs/superpowers/notes/2026-09-25-android-render-and-background-notify-open-issues.md`：
- §1.10 R10a / R10b 各加一行 **`状态：已修复（提交 <sha>，证据 <文件>）`**，并补上真机实测文本（修前/修后对照）；
- §3 第 15 项改成：**「实现落点 = 卡片内、主题行之下、正文之前（非台账初列的两案）；已请用户目视确认」** —— **不要**写成"用户裁定"，用户原话是「可以上移看看」，落点是本计划选的（见 Task 1 的落点说明）；
- §3 第 16 项改成：**「口径已定：老记录无该字段 ⇒ 客户端归一为 `null`（修正台账初稿的『空串』说法），展示侧落 `-`」**；
- §4 未验证项相应行更新（含"补洞老记录不会被回填"这条存量限制）；
- **§1.5 R6**：加 `状态：已修复（提交 <sha>）`，写入真机实测 —— **用 R10 订正后的数**：
  单行行距 **95px → 72px**；判据 = `1.5 × 字号`，本机字号 = 14sp × density 3.0 × **fontScale 1.15** = 48.3px ⇒ 目标 **72.45px**。
  **不要**再写 "63px" 或 "偏大 51%"（那是漏了 `font_scale` 的旧值；台账 §1.5 已就地订正为 **+31%**）。
  可一并记：官方 `TextView.setLineHeight(int)` 在本设备实测同为 78px（AOSP 实现等价于 `setLineSpacing(T − paint.getFontMetricsInt(null), 1)`）⇒ 故按**实际排版的自然行距 L** 反推 add；
- **§1.3 R2**：加 `状态：**部分修复**（提交 <sha>）`，**必须写清范围**：
  「**单一文本段**（含纯文本/多段落/硬换行长文本 = 本条复现样本）折叠已在**行盒边界**截断，第 5 行字形完整；
  **含资源 URL 的多段消息仍走旧的夹高度路径 ⇒ 该路径的"行中间下刀"缺陷未修、未验证**」；
  §3 第 7/8 项（R6 口径、R2 是否立项）改为「**R6 = 方案 2 已落地；R2 = 单段已修、多段未修**」——**不得**笼统写"已修复"或"已按真实行盒落地"。
- **渲染 spec §15.3**：把「A2 下改为：给正文容器设 `maxHeight` = 5 倍正文行高 + 裁剪」这条**标注为已被 2026-09-25 的 Task 5 取代**，并补一条**新的已知偏差**：
  「多段（含资源 URL）消息的折叠仍是 `lines × lineHeightPx()` 的高度近似，裁剪线可能落在行盒内 —— R2 只对单一文本段修好」。

在 `client/AGENTS.md` §11 末尾追加**三条**结论（格式与既有条目一致）：
1. **详情页「来源 · 时间」的位置口径**：必须在正文**之前**（`fragment_message_detail.xml` 里紧跟 `detailMimeTopicRow`），否则长正文会把它顶出首屏；守卫 `MessageDetailLayoutTest` + `MessageDetailSourceTest`。
2. **补洞 client 口径**：`/messages` 可能不返回 `client`（老记录），客户端解析归一为 `null`；服务端 `store.Message.Client` 为 `omitempty`。两侧必须同步改，**服务端先发布**；**存量补洞行不会被回填**（去重按 `topic|content` 指纹跳过已存在行）。
3. **回归基线**：全量 JVM 单测 **357 例 0 失败**（51 suite；Task 1 350 → Task 3 353 → Task 5 357）。
4. **已知可接受降级（勿当 bug 反复修）**：同一条消息经 **live 路径**（MQTT 载荷带 `client`）与经**补洞路径**（老记录无字段）拿到的来源可能不同 —— 老数据补洞恒为「来源 -」。这是契约的历史缺口，不是渲染 bug；修完只对**新**消息生效。

- [ ] **Step 6: Commit**

```bash
# 真机证据统一落 docs/superpowers/design/2026-09-25-android-render-notify-evidence/
# （本计划沿用该目录；文件名带 r10a-/r10b- 前缀，与既有证据不重名）
git add docs/superpowers/design/2026-09-25-android-render-notify-evidence/ \
        docs/superpowers/notes/2026-09-25-android-render-and-background-notify-open-issues.md \
        docs/superpowers/plans/2026-09-25-android-detail-source-and-history-client.md \
        docs/superpowers/specs/2026-09-19-android-markdown-resource-rendering-design.md \
        client/AGENTS.md \
        client/android/app/src/main/res/layout/item_bubble.xml
git commit -m "docs(android): 回写 R10 修复证据与来源位置口径"
```

> ⚠ **`git add` 列表须含 brief 初稿漏掉的两个文件**（已按实际提交补入）：`docs/superpowers/specs/2026-09-19-android-markdown-resource-rendering-design.md`（本任务 Step 5 要求改 §15.3）与 `client/android/app/src/main/res/layout/item_bubble.xml`（Ruling R11 要求改注释）。实际提交 `2fa774b` 用的就是这个完整列表（41 files changed）。

#### Task 4 执行记录（回填，2026-09-25）

> **回填写入的 sha 一律是「修该问题的提交」**（Task 4 自身这次提交无法自引用回填自身 sha）。

| 步骤 | 结果 | 关键证据 / 实测值 |
|---|---|---|
| **Step 1 构建 + 覆盖安装** | ✅ DONE | 构建 `bash client/android/rebuild-ui.sh :app:assembleRelease` → `BUILD SUCCESSFUL`（Gradle 报全部输入 `UP-TO-DATE` ⇒ 产物即当前源码；`client/android/app/src/main` 下无文件比 APK 新）。APK sha256 **`e608b0e38cca2c4a0aa2cc0a6c5e2d1d9c6c4324b8399c8a9e401c5a5c8b44f4`**（4 087 099 B，mtime 2026-09-25 15:05:46）。`adb install -r` → **`Success`**（15:14:11→15:14:12）；`firstInstallTime=2026-09-23 15:29:43` **未变** ⇒ 签名一致、未卸载、未丢数据；`lastUpdateTime=2026-09-25 15:14:12`。 |
| **Step 2 R10a** | ✅ **PASS** | 不滚动即见 `detailMimeMeta` text=**`来源 crons · 4 小时前`**（`[72,404][1008,456]`），排在 `detailMimeBody`（`[72,480][1008,1848]`）之前。切换消息刷新：同一 `messageOverlay` 实例先 `crons` 后 `android-e2e`。证据 `r10a-llama-detail-source-firstscreen.{png,xml}` + `r10a-source-switches-between-messages.{png,xml}`。 |
| **Step 3 R10b** | ✅ **PASS（本地同构）** | 本机 `notice-server`(= `8d301d8`) :7777 + `adb reverse tcp:7777 tcp:7777`，**Broker 仍线上** ⇒ 注入消息只能经 `/messages` 补洞。审计日志 `messages_query` 15:19:52 → 详情 **`来源 android-e2e · 刚刚`**（修前 `来源 -`）。设备 HTTP 已改回并确认，证据 `r10b-local-isomorphic-history-source.{png,xml}` / `r10b-existing-row-not-backfilled-source-dash.{png,xml}` / `r10b-device-config-restored.xml`。⚠ **线上端到端 NOT RUN**（服务端未发布）。 |
| **Step 4 回归** | ✅ DONE | Android `./gradlew testDebugUnitTest --rerun-tasks` → **51 suite / 357 tests / 0 failures / 0 errors / 0 skipped**；Go `go vet ./...` 零输出 + `go test -race -count=1 ./...` 全 `ok`。手动冒烟 5 个页面进出无崩溃，`adb logcat -d \| grep -iE 'FATAL EXCEPTION\|E AndroidRuntime'` → **0 命中**；未见 `requestLayout() improperly called` 类告警。 |
| **Step 5 回写** | ✅ DONE | 台账 §1.3 / §1.5 / §1.10(R10a,R10b) / §3 第 4·7·8·15·16 项 / §4 四行；渲染 spec §15.3 + A2-3 表项；`client/AGENTS.md` §11 末尾（四条结论 + 357）；`item_bubble.xml:49`；本计划文件（本表）。 |
| **Step 6 Commit** | ✅ DONE | `docs(android): 回写 R10 修复证据与来源位置口径`（显式列出文件，未 `git add -A`，未 push）。 |

**回填写入的 sha**：R10a = `1b69ac8`(+`9c52efa`)；R10b 服务端 = `8d301d8`、客户端 = `7b3a42f`；R6 = `6c7711c` + `f7ea92e`；R2(单段) = `6c7711c`。

**Task 5 真机实测值（Step 6 要求的回填）**：R6 **≥2 行**（含最常见气泡形态）行距 **95px → 72px**（目标 `1.5 × 14 × 3.0 × 1.15 = 72.45px`，实测均值 72.0px，偏差 **−0.4px**）；R2 折叠后正文 TextView 高 **362 = 74 + 4×72**、5 条行带等高（各 43px）、第 5 行字形完整。证据 `r6r2-verify-final-bubble.{png,xml}` + `r6r2-verify-final-zoom2x.png`。

> ⚠ **订正（2026-09-25 final review 修复轮 R6-fix3）**：上面「95→72」在 `f7ea92e` 那版**只覆盖 `lineCount ≥ 3`**；`lines == 2`（**最常见气泡形态**）实测 **77px**。根因 = 两行分支拿 paint 的 `ascent − top`（主字体 Roboto **7px**）当首行 `includeFontPadding` 垫高，而实际只垫 **2px** ⇒ `add` 多 5。
> **修法 = 基线差** `pitch = (getLineBaseline(lines−1) − getLineBaseline(0)) / (lines−1)`（与 `includeFontPadding` 无关，两/多行**同一公式**）。**不可**改用第二行行盒 `getLineBottom(1) − getLineTop(1)`：AOSP `StaticLayout.out()` 只在 `!lastLine` 时加 `lineSpacingExtra`，末行不含 `add` ⇒ `natural = pitch − add` **迭代发散**。
> 修后真机：两行气泡/详情 **72px**（修前 77）、10 行详情 **72×9**（无回归）⇒ **≥2 行：95 → 72px**。证据 `r6r2-fix3-2line-bubble.png` / `r6r2-fix3-2line-detail.png` / `r6r2-fix3-10line-detail.png` / `r6r2-fix3-zoom2x.png`（APK sha256 `c566471e…`，2026-09-25 16:19）。

---

### Task 5: 正文行距回到设计稿 + 折叠改为**行盒边界**截断（R6 + R2，用户 2026-09-25「加」）

> **为什么两项合成一个任务**：R2 的根因是「折叠预算 ≠ 实际排版高度」，而 R6 恰恰要改这个预算用的行高公式。**先单独改 R6，裁剪线只会漂到别处；先单独修 R2，R6 一改又要重调参数。** 一次改完两边都稳。
> **口径（用户「加」时一并认可；不合意请在执行前提出）**：`line-height = 1.5 × 字号`（CSS 语义）+ 折叠按**行盒**截断。
> **补充口径（2026-09-25 final review 修复轮 R6-fix3）**：行距的**度量**必须取**基线差**（`getLineBaseline` 差），两行与多行**同一公式**；不得用 `getLineTop` 差 ± paint 的 `ascent−top` 反推（真机首行实际垫高 ≠ paint 值），也不得用第二行行盒（末行不含 `lineSpacingExtra`）。见文末「Task 5 真机实测值」下的订正块。

**Files:**
- Modify: `client/android/app/src/main/java/com/notice/android/ui/markdown/MessageBodyView.kt`
- Modify: `client/android/app/src/test/java/com/notice/android/ui/markdown/MessageBodyViewTest.kt`（改写 1 条既有守卫 + **新增 4 例**：③多段退路 / ④占位行不是文本段 / ⑤行高口径 / ⑥`mult=1`）
- Modify: `client/android/app/src/test/java/com/notice/android/ui/MessageRenderPointsTest.kt`（改写 1 条守卫 + 删 `collapseBudgetPx()`）
- Modify（**注释/结论同步**，复审 A-M5 指出这 4 处会在本任务后**反向失真**）：
  `client/android/app/src/main/java/com/notice/android/ui/list/MessageItemView.kt`（`:84-85`）、
  `client/android/app/src/main/java/com/notice/android/ui/ConversationAdapter.kt`（`:95-96`）、
  `client/android/app/src/main/res/layout/item_message.xml`（`:40-41`）、
  `client/android/app/src/test/java/com/notice/android/ui/MessageRenderPointsTest.kt`（`:36`）

**Interfaces:**
- Consumes: 无。
- Produces:
  - `MessageBodyView.LINE_HEIGHT_RATIO = 1.5f`（**替换** `LINE_SPACING_MULTIPLIER`）
  - `MessageBodyView.lineHeightPxFor(textSizePx: Float): Int`（`internal` 纯函数：`(1.5f * textSizePx).roundToInt()`）
  - `setCollapseToLines(n)` 语义改为「**唯一一个文本段**走 `TextView.maxLines`；多段退回夹高度」

**为什么旧实现在行中间下刀（现状取证）**
`onMeasure` 把容器高度夹到 `lines × lineHeightPx()`，而 `setLineSpacing(0f, 1.5f)` 的真实行距 = `1.5 × 字体自然行高`（CJK ≈1.5em）⇒ 两者口径不一致；子 View 仍按全高排版，超出部分被容器裁掉，**裁剪线落在行盒中间**。真机（COL-AL10）实测：硬换行 10 行的消息折叠后第 5 行**下半截整条消失**（台账 §1.3，证据 `colal10-bubble-collapse-cut-zoom2x.png`）。

**修法覆盖范围（**必须如实划界**，复审 A-I2 / B-I6）**

| 正文形态 | 例子 | 本任务的修法 | 覆盖 |
|---|---|---|---|
| **恰好一个文本段** | 纯文本、普通多段落、**硬换行长文本**（= 台账 §1.3 那条复现） | `TextView.maxLines` ⇒ `StaticLayout` 只排到第 N 行，**行盒边界**截断 | ✅ 已修 |
| **多段**（含资源 URL） | 文本 + 图片/音频/文件 | 退回旧的 `maxHeightPx = lines × lineHeightPx()` 夹高度 ⇒ **仍可能切在行盒内** | ❌ **未修**，只登记 |

> 为什么多段不一起修：多段里"5 行"本就无定义（图片按自身高度计入，spec §15.3 已记该近似语义）。要真修得改成"按首个文本子 View 的真实 `layout.getLineBottom(n-1)` 夹取"，涉及 Layout 坐标系与 `includeFontPadding` 的偏移换算，**在 JVM 与真机上都无法离线确证**（Robolectric 的 shadow layout 不实现截断，见下），故本任务**不赌**这条，改为在 spec 与台账里**如实记为未修**。
> **不得**在任何回写里把 R2 笼统写成"已修复"或"已按真实行盒落地"——只能写"**单一文本段已修；多段未修**"。

- [ ] **Step 1: 写失败测试**

在 `MessageBodyViewTest.kt` 里**改写**既有 `collapseToLinesClampsMeasuredHeightAndZeroDisablesIt` 并**新增 3 例**；`MessageRenderPointsTest.kt` 的改写在 Step 4。

**① 删除两个已成死代码的私有辅助函数**
`MessageBodyViewTest.lineHeightPx()`（`:169`，唯一使用点 `:594`）—— 改写后不再被引用，**本步删除**。

`MessageRenderPointsTest.collapseBudgetPx()`（`:55`，使用点 **`:143` 与 `:152`**）—— **推迟到 Step 4 再删**。若在本步就删，整个 test source set 编译失败，Step 2a 要求的"**真断言** RED（不是编译失败）"就无法观察。两处最终都删，与本节终态一致。

新守卫用结构断言（`maxLines` 配置值）+ 相对断言（`collapsed < full` / `full > collapsed`），不再需要"估算行高"这个量。
> ⚠ 不要留着改成"生产口径"版本（v1 计划在这里自相矛盾过，复审 A-M3）。

**② 改写既有折叠守卫**（替换 `collapseToLinesClampsMeasuredHeightAndZeroDisablesIt` 整个函数）：

```kotlin
    @Test
    fun collapseToLinesTruncatesAtLineBoxForSingleTextSegment() {
        val body = MessageBodyView(ctx)
        body.bind(listOf(longText(20)), onNoticeClick = {})
        val full = measure(body)
        assertTrue("20 行必须能测出高度(否则折叠用例恒真): full=" + full, full > 0)

        body.setCollapseToLines(5)
        val tv = body.getChildAt(0) as TextView
        assertEquals("唯一文本段必须靠 maxLines 在**行盒边界**截断", 5, tv.maxLines)
        val collapsed = measure(body)
        assertTrue("折叠后高度必须 > 0,实际 " + collapsed, collapsed > 0)
        assertTrue("折叠后必须明显矮于全文: full=" + full + " collapsed=" + collapsed, collapsed < full)

        body.setCollapseToLines(0)
        assertEquals("不折叠必须显式解除 maxLines", Int.MAX_VALUE, tv.maxLines)
        assertTrue("不折叠必须回到全文高: full=" + full + " uncollapsed=" + measure(body), measure(body) >= full)
    }
```

**③ 新增：多段不得误用 maxLines**（复审 A-M4：**不要依赖** `getMaxLines()` 的默认值，改为先快照再断言"未被改动"）

```kotlin
    @Test
    fun collapseDoesNotUseMaxLinesWhenMultipleSegments() {
        val body = MessageBodyView(ctx)
        body.bind(listOf(longText(20), MessageSegment.Text("第二段")), onNoticeClick = {})
        val before = (body.getChildAt(0) as TextView).maxLines
        body.setCollapseToLines(5)
        assertEquals(
            "多段时不得对单个文本段用 maxLines(否则每段各 5 行,总量失控);且必须保持原值",
            before, (body.getChildAt(0) as TextView).maxLines,
        )
    }
```

**④ 新增：音频/文件占位行**（复审 A-I1：`noticeRow()` **也返回 `TextView`**，不能用类型判"文本段"）

```kotlin
    @Test
    fun collapseDoesNotTreatNoticeRowAsTextSegment() {
        val body = MessageBodyView(ctx)
        // 单条音频占位:childCount == 1 且子 View 是 TextView,但它**不是**正文文本段。
        // 构造方式照抄本文件既有的 Notice 用例(:569/:581 的 relPath + ref() 用法)。
        val seg = MessageSegment.Notice(ResourceKind.AUDIO, relPath, ref(relPath))
        body.bind(listOf(seg), onNoticeClick = {})
        val child = body.getChildAt(0) as TextView

        val before = child.maxLines
        body.setCollapseToLines(5)
        assertEquals("占位行不是正文文本段,不得被设 maxLines", before, child.maxLines)
    }
```

> 该用例复用本文件既有的 `relPath`(`:70`)与 `ref(path)`(`:86`,`ResourceUrl.findAll` 取第一个)两个私有成员，**不新造构造方式**。
> 判据是"`maxLines` **未被改动**"（快照对比），而不是某个具体默认值 —— 见 ③ 的同款理由。

**⑤ 新增：R6 口径纯函数守卫**（`roundToInt` 见复审 A-M6）

```kotlin
    @Test
    fun lineHeightFollowsCssOneAndHalfTimesFontSize() {
        assertEquals("设计稿 .md line-height:1.5 是相对**字号**", 1.5f, MessageBodyView.LINE_HEIGHT_RATIO, 0f)
        assertEquals("42px 字号 → 63px 行高(COL-AL10: density3 × 14sp)", 63, MessageBodyView.lineHeightPxFor(42f))
        assertEquals("10px 字号 → 15px 行高", 15, MessageBodyView.lineHeightPxFor(10f))
        assertEquals("38.5 字号 → 1.5×38.5=57.75 行高,必须四舍五入成 58(截断会得到 57)", 58, MessageBodyView.lineHeightPxFor(38.5f))
    }
```

> ⚠ **⑤ 里的 `42px 字号 → 63px` 是 `font_scale = 1.0` 的算术，不是本机设计值**：本机（COL-AL10）`font_scale = 1.15`、`text_m = 14sp` ⇒ 字号 = 14 × 3.0 × 1.15 = **48.3px** ⇒ 设计值 = `1.5 × 48.3` = **72.45px**（真机实测 72px）。实现后的守卫已把这层口径写进 KDoc（`MessageBodyViewTest.kt:654-656`），本计划与之一致；**不要**再把 63px 当成 COL-AL10 的设计值。

> ⚠ **本步的 ⑤⑥ 与 Step 6 的 R10 有关**：若最终采用 `TextView.setLineHeight(int)`（R10 Step A）且它**不**落成 `mult=1`，则本节的 ⑥ 守卫要改为断言**等价口径**（见 Step 6），⑤ 的纯函数守卫不变。改守卫时必须说明为什么不是弱化 —— **不要**把断言删成空洞。

**⑥ 新增：文本段必须用 `mult=1` 表达行高**

```kotlin
    @Test
    fun textBlockPinsLineHeightWithMultiplierOne() {
        val body = MessageBodyView(ctx)
        body.bind(listOf(MessageSegment.Text("一行")), onNoticeClick = {})
        val tv = body.getChildAt(0) as TextView
        assertEquals(
            "必须用 mult=1 表达 CSS 行高;mult=1.5 会乘字体自然行高(CJK≈1.3em)⇒ 行距偏大 31%",
            1f, tv.lineSpacingMultiplier, 0f,
        )
    }
```

> **JVM 下 `lineSpacingExtra` 必然是负数**（复审 A-I4）：Robolectric 的 `ShadowPaint` REALISTIC 分支把字体度量写死为 `descent−ascent=35`（与字号无关），而 `lineHeightPxFor(14sp×density1.0)=21` ⇒ `add = −14`。**不要**用 JVM 里的 `lineSpacingExtra` 数值推断设备行为 —— pitch 由 `natural + add = lineHeightPx()` 恒等式钉死，与 `add` 的正负无关（重叠需要 target < 字墨高，而 target = 1.5em 有余量）。

- [ ] **Step 2: 跑测试确认 RED（分两步，避免"编译失败盖掉断言失败"）**

**Step 2a —— 只加不需要新 API 的用例，跑真断言 RED**

只保留 ②③④⑥（它们不引用 `LINE_HEIGHT_RATIO` / `lineHeightPxFor`），**暂不添加** ⑤：

```bash
cd client/android && ./gradlew testDebugUnitTest --tests '*MessageBodyViewTest*'
```

Expected: **真断言 FAIL**（不是编译失败）——**恰好这两条**：
- `collapseToLinesTruncatesAtLineBoxForSingleTextSegment`（②）：生产还没设 `maxLines` ⇒ `expected:<5> but was:<2147483647>`；
- `textBlockPinsLineHeightWithMultiplierOne`（⑥）：现在还是 `mult=1.5` ⇒ `expected:<1.0> but was:<1.5>`。

> ⚠ **③（`collapseDoesNotUseMaxLinesWhenMultipleSegments`）与 ④（`collapseDoesNotTreatNoticeRowAsTextSegment`）在本步是绿的** —— 它们断言的是"`maxLines` **未被改动**"（快照对比），是对**新实现过度应用**的守卫，不是"实现前就红"的用例。**不要**把它们当成 RED 证据。
> 它们的**非空洞性**要用一次**临时变异**证明：把 `applyCollapse()` 里的 tag 判定临时换成 `is TextView`，确认 ③/④ 变红，然后 `git checkout --` 还原（变异**不得**进提交）。

**Step 2b —— 再加入 ⑤，确认编译 RED**

```bash
cd client/android && ./gradlew testDebugUnitTest --tests '*MessageBodyViewTest*'
```

Expected: **编译 FAIL** —— `unresolved reference: lineHeightPxFor`。

> 注：此步**不会**让 `MessageRenderPointsTest` 编译失败 —— Step 2 时生产端尚未改动、`LINE_SPACING_MULTIPLIER` 仍在（`MessageBodyView.kt:417`），它照常编译；它是 **Step 3 删掉常量之后**才红，由 Step 4 修好（复审 A-M2 纠正）。

- [ ] **Step 3: 实现（`MessageBodyView.kt`，6 处）**

**① 字段 + 折叠落点**（替换现有 `setCollapseToLines`；`maxHeightPx` 字段保留）

```kotlin
    /** 折叠行数上限;0 = 不折叠(详情页)。 */
    private var collapseLines = 0

    /**
     * 折叠到 [lines] 行;[lines] <= 0 表示不折叠(详情页)。
     *
     * **R2(2026-09-25)**:截断不再统一靠"容器夹高度",而是按正文形态分两路 —— 见 [applyCollapse]。
     */
    fun setCollapseToLines(lines: Int) {
        collapseLines = if (lines <= 0) 0 else lines
        applyCollapse()
        requestLayout()
    }

    /**
     * 折叠的**唯一**落点(R2,2026-09-25)。
     *
     * 旧实现把容器夹到 `lines × 估算行高`,子 View 仍按全高排版 ⇒ 裁剪线落在**行盒中间**
     * (真机实测:硬换行 10 行的消息,第 5 行下半截被整条削掉,台账 §1.3)。
     *
     * 现在:**唯一一个文本段**时,截断交给该 TextView 自己的 `maxLines` ——
     * `StaticLayout` 只排到第 N 行,即在**行盒边界**截断,既不切字形,容器高度也天然贴合
     * (实测:同一 TextView `maxLines=5` 后 `measuredHeight` 从 706 降到 181)。
     *
     * **多段(文本 + 图片/音频/文件)未修**,仍退回旧的夹高度近似 —— "5 行"在多段下本无定义
     * (图片按自身高度计入,spec §15.3 已记该近似语义)。**不要**把这条说成已修。
     */
    private fun applyCollapse() {
        val sole = getChildAt(0)?.takeIf { childCount == 1 && it.tag == TAG_TEXT } as? TextView
        sole?.maxLines = if (collapseLines > 0) collapseLines else Int.MAX_VALUE
        maxHeightPx = if (collapseLines > 0 && sole == null) collapseLines * lineHeightPx() else 0
    }
```

> ⚠ **不能用 `is TextView` 判"文本段"**（复审 A-I1）：`noticeRow()`(`:397-413`)**也返回 `TextView`**，单条音频/文件消息会被误设 `maxLines`。故 `textBlock()` 必须给子 View 打角色 tag。

**② `bind()` 末尾补一行**（`removeAllViews()` 会连 tag 一起丢弃，必须重放）

```kotlin
    fun bind(segments: List<MessageSegment>, onNoticeClick: (MessageSegment.Notice) -> Unit) {
        removeAllViews()
        for (seg in segments) {
            when (seg) {
                is MessageSegment.Text -> addView(textBlock(seg))
                is MessageSegment.Image -> addView(imageBlock(seg))
                is MessageSegment.Notice -> addView(noticeRow(seg, onNoticeClick))
            }
        }
        // 列表复用:同一实例换消息后必须重放折叠(maxLines/tag 随 removeAllViews 丢失)。
        applyCollapse()
    }
```

**③ 行高口径**（替换现有 `lineHeightPx()`）

```kotlin
    /** 正文字号(px,取 [R.dimen.text_m],不硬编码)。 */
    private fun textSizePx(): Float = resources.getDimension(R.dimen.text_m)

    /**
     * 正文行高(px)= 设计稿 `line-height:1.5` 的 **CSS 语义,即 1.5 × 字号**。
     *
     * ⚠ **不能**把这个值喂给 `setLineSpacing` 的 `mult`:官方语义是 *"its height multiplied by mult"*
     * —— `mult` 乘的是**字体自然行高**,不是字号。中文走 CJK 回退字体,自然行高本身≈1.3em
     * (按含 `font_scale` 的实际 1em = 48.3px 计;旧稿按漏 `font_scale` 的 42px em 写成 ≈1.5em)⇒ 再乘 1.5 得到 ≈2.0em(旧稿写 ≈2.26em,同样漏 `font_scale`,已作废)。真机实测
     * (COL-AL10 / density 3.0 / 14sp × `font_scale` 1.15 = 48.3px):单行行距 **95px**,设计值 **`1.5 × 48.3` = 72.45px**,**偏大 31%**(台账 §1.5 订正块;旧稿的「设计值 63px / 偏大 51%」漏了 `font_scale`,已作废)。
     * 故 [textBlock] 用 `setLineSpacing(目标 − 自然, 1f)` 精确钉死。
     *
     * 另有官方 API `TextView.setLineHeight(int)`(API 28+,本项目 minSdk 29 满足),语义即
     * "line height in pixels"。**它是最优先尝试项**:一行代码。但它内部是否也按 paint 的 N 反推 add
     * **未实测**(若同源则与上面的 `add = T − N` 有同一个 6px 偏差)。
     * ⇒ Step 6 的**第一步**就是换上 `setLineHeight(lineHeightPx())` 并在真机量 pitch:
     *   落在目标 ±2 内就采用(更简单,且此时 JVM 守卫改为断言"pitch 口径"而非 `mult==1`);
     *   否则回退到 [applyLineHeightCorrection](按实测 L 反推,机制上必然收敛)。
     * **判据不因难而放宽** —— 见 Step 6。
     */
    private fun lineHeightPx(): Int = lineHeightPxFor(textSizePx())
```

**④ `textBlock()` 的字号与行距**（替换现有 `setTextSize(...)` + `setLineSpacing(0f, LINE_SPACING_MULTIPLIER)` 两行，并加角色 tag）

```kotlin
        tag = TAG_TEXT
        setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx())
        // R6:行距 = 设计稿 line-height:1.5 = **1.5 × 字号**。mult 乘的是**字体自然行高**不是字号,
        // 传 mult=1.5 会得到≈1.97em(真机实测 95px),故走 mult=1 + add。
        // add 的**正确来源是实际排版得到的自然行距 L**,不是 paint 的 (descent − ascent)=N ——
        // 见 applyLineHeightCorrection():真机实测 N=57 而 L=63(CJK fallback 混排),
        // 用 N 会系统性多垫 (L−N)=6px。
        setLineSpacing(0f, 1f)
```

> ⚠ **不新增 `naturalLineHeightPx` 字段**：v1 计划里的裸 `TextPaint()` 版本已按复审 A-I3 去掉，改为上面就地取本 View 的 `paint`。

**④b 行高校正（`onMeasure` 内，每次测量后幂等收敛）**

```kotlin
    /**
     * R6 行高**校正**:把 `add` 从"paint 的自然行距 N"改成"**实际排版**的自然行距 L"。
     *
     * 真机实测(COL-AL10 / density 480 / fontScale 1.15 / `text_m`=14sp):
     *   字号 = 14×3.0×1.15 = **48.3px**;目标 T = 1.5×48.3 = **72.45px**
     *   paint 的 N = `descent − ascent` = **57**(主字体 Roboto ≈1.18em)
     *   layout 的 L = 相邻行顶差(含 **CJK fallback** 混排) = **63**
     *   AOSP 公式:`pitch = L + ceil(add + L×(mult−1))`;mult=1 时 `pitch = L + ceil(add)`
     *   ⇒ 用 `add = T − N = 15` 得 `63 + 15 = 78`(偏大 7.7%);**正确**是 `add = T − L = 9`
     *     ⇒ `63 + ceil(9.45) = 73` ≈ T ✓
     *
     * L **只能排版后拿到**,且**随内容变化**(纯拉丁段 L=N=57,含 CJK 段 L=63)⇒ 必须**逐个文本段**校正。
     * 收敛性:首轮 `add=0` 量得 `pitch = L`,算出 `add = T − L`;次轮 `pitch ≈ T`,再算得的 add 不变 ⇒ 至多两轮。
     */
    private fun applyLineHeightCorrection(): Boolean {
        var again = false
        for (i in 0 until childCount) {
            val tv = getChildAt(i) as? TextView ?: continue
            if (tv.tag != TAG_TEXT) continue
            val l = tv.layout ?: continue
            if (l.lineCount < 2) continue                       // 单行量不出 L
            val pitch = l.getLineTop(1) - l.getLineTop(0)        // = L + ceil(add)
            val L = pitch - ceil(tv.lineSpacingExtra).toInt()    // 反推真实自然行距
            val want = lineHeightPx() - L
            if (abs(want - tv.lineSpacingExtra) >= 1f) {
                tv.setLineSpacing(want.toFloat(), 1f)
                again = true
            }
        }
        return again
    }
```

在 `onMeasure` 的 `super.onMeasure(...)` 之后、取 `finalWidth/finalHeight` 之前插入：

```kotlin
        // R6:行高按**实际排版**的自然行距校正;至多再来一轮,避免无限递归。
        var guard = 0
        while (guard++ < 2 && applyLineHeightCorrection()) {
            super.onMeasure(clampedWidthSpec, heightMeasureSpec)
        }
```

> `ceil` 需 `import kotlin.math.ceil`,`abs` 需 `import kotlin.math.abs`。

**⑤ companion：常量换名 + 暴露纯函数口径**

```kotlin
    companion object {
        /** 设计稿 `.md{line-height:1.5}` 的 CSS 语义:**1.5 × 字号**(非字体自然行高,见 [lineHeightPx])。 */
        const val LINE_HEIGHT_RATIO = 1.5f

        /** 文本段子 View 的角色标记(见 [applyCollapse]:noticeRow 也是 TextView,不能靠类型判)。 */
        private const val TAG_TEXT = "mbv:text"

        /** 行高口径的**纯函数**形式(JVM 守卫用,不依赖字体度量/资源)。 */
        internal fun lineHeightPxFor(textSizePx: Float): Int = (LINE_HEIGHT_RATIO * textSizePx).roundToInt()
```

> `roundToInt` 需 `import kotlin.math.roundToInt`；`TAG_TEXT` 若被 `textBlock()`（成员函数）引用则为 `private const val` 在 companion 中可见。

**⑥ 类 KDoc 同步**（`MessageBodyView.kt:33-37`，现在写的是"本类覆写 onMeasure 把测得高度夹到 maxHeightPx"，本任务后**反向失真**）

```kotlin
 * ## 折叠(spec §15.3)
 * **唯一一个文本段**时用该 TextView 的 `maxLines`(Android 由 `StaticLayout` 在**行盒边界**截断);
 * 多段(含图片/音频/文件)时 `LinearLayout` 没有可用的语义,退回覆写 [onMeasure] 把测得高度夹到
 * [maxHeightPx](`lines × lineHeightPx()`)。**多段路径的"行中间下刀"缺陷未修**(见 spec §15.3)。
 * 38dp 渐变遮罩仍由列表项叠加(不在本类)。
```

- [ ] **Step 4: 同步 `MessageRenderPointsTest`**

该文件的 `collapseBudgetPx()`（`:55`）与两处断言依赖旧公式 ⇒ 完整替换 `listItemCollapseClampsContainerHeightAndZeroDisablesIt`（`:141-153`）并删掉 `collapseBudgetPx()`：

```kotlin
    @Test
    fun listItemCollapseUsesMaxLinesForSingleTextSegment() {
        val item = MessageItemView(ctx, null)

        item.bind(message(longContent()), showFade = true)
        val tv = bodyOf(item).getChildAt(0) as TextView
        assertEquals("单一文本段必须靠 maxLines 在行盒边界截断", COLLAPSE_LINES, tv.maxLines)
        val collapsed = measure(bodyOf(item))
        assertTrue("折叠后高度必须 > 0,实际 " + collapsed, collapsed > 0)

        item.bind(message(longContent()), showFade = false)
        // ⚠ bind() 会 MessageBodyView.removeAllViews() 重建子 View ⇒ 必须**重取**;
        // 上一轮那个 tv 已被摘除、值停在 5,拿它断言必红(实现时实测到)。
        assertEquals(
            "showFade=false 必须解除 maxLines",
            Int.MAX_VALUE, (bodyOf(item).getChildAt(0) as TextView).maxLines,
        )
        val full = measure(bodyOf(item))
        assertTrue("不折叠必须不矮于折叠态: full=" + full + " collapsed=" + collapsed, full > collapsed)
    }
```

> ⚠ **两处**都要改（复审 A-B1 / B-I2）：v1 计划只点了 `:148` 的 `collapsed <= budget`，漏了 `:152` 的 `full > budget`（同在 `:143` 定义的 `budget`）。删掉 helper 后那两行都会编译不过。
> `COLLAPSE_LINES` 的取值以该文件现有常量/字面量为准（照抄既有写法，不要新造）。

- [ ] **Step 5: 跑测试确认 GREEN**

```bash
cd client/android && ./gradlew testDebugUnitTest --tests '*MessageBodyViewTest*' --tests '*MessageRenderPointsTest*' --tests '*MessageDetailLayoutTest*' --tests '*MessageDetailSourceTest*' --tests '*NoticeHistoryParseTest*'
```

Expected: **PASS**。

> ⚠ **`maxLines` 在 Robolectric 下的行为已实测**（本计划 Stage-1 自审的一次性探针，跑完即删）：
> ```
> PROBE full=706(20 行, mult=1 裸 TextView)  max5=181  lineHeight=35
> ```
> - ✅ `maxLines=5` **确实把 `measuredHeight` 从 706 截到 181**（≈5 行）⇒ `collapsed < full` 成立、可测；
> - ⚠ **`layout.lineCount` 仍是 20**（Robolectric 的 shadow layout 不实现截断）⇒ **绝不要断言 `layout.lineCount` / `getLineCount()`**，只断言 `TextView.maxLines`（配置值）与 `measuredHeight`（测量结果）。
> - ⚠ 上面那几个数字（706/181/35）是**示意**，不是 fixture 期望值：它们是 `mult=1` 裸 TextView 的量；本类的 `textBlock` 走 Markwon 且带 includeFontPadding，绝对值不同（复审 A-M1）。

- [ ] **Step 6: 真机验收（R6 用**密度相对**判据、R2 用放大目视）**

前置与 Task 4 Step 1 相同：`client/android/release.keystore` + `client/android/key` 必须在位，否则 release 回落未签名、`install -r` 会签名不匹配失败。

> **设备选择**：用 `adb devices` 里那台在线设备（本次实测为 `9YE0218516009203`，型号 COL-AL10 / API 29 / density 480 = 3.0 —— 与下方判据的密度基准一致）。**不要**把 serial 写死进脚本或断言：serial 会随重连变化（同一工作流里就观察到两个不同 serial）。判据只用**密度**，与 serial 无关。

```bash
cd /home/lan/workspace/rust/simple-notice && bash client/android/rebuild-ui.sh :app:assembleRelease
# 记录构建/安装时间(供 §依赖关系 的串行约束留证)
date -Is; adb install -r client/android/app/build/outputs/apk/release/app-release.apk; date -Is
```

若设备上已无 m4（消息被清过），重新注入：

```bash
# export SERVER=... ; export TOKEN=...   (从设备设置页取;不要用仓库里的测试 token,线上 401)
curl -sS -X POST "$SERVER/webhook" -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"title":"notice/test 行距测量","topic":"notice/test","client":"android-e2e","content":"第 01 行:行距测量用文本 ABCDEFG  \n第 02 行:行距测量用文本 ABCDEFG  \n第 03 行:行距测量用文本 ABCDEFG  \n第 04 行:行距测量用文本 ABCDEFG  \n第 05 行:行距测量用文本 ABCDEFG  \n第 06 行:行距测量用文本 ABCDEFG  \n第 07 行:行距测量用文本 ABCDEFG  \n第 08 行:行距测量用文本 ABCDEFG  \n第 09 行:行距测量用文本 ABCDEFG  \n第 10 行:行距测量用文本 ABCDEFG"}'
```

进 会话列表 → `notice/test` → 该条（**气泡页**，不是详情页）：

```bash
adb exec-out screencap -p > /tmp/r6r2.png
# R2:裁出气泡折叠区并放大 4x,肉眼确认第 5 行字形完整(台账 §1.3 的判法)
.venv/bin/python - <<'PY'
from PIL import Image
im = Image.open("/tmp/r6r2.png")
im.crop((60, 1500, im.width - 60, 1900)).resize(((im.width - 120) * 4, 1600), Image.LANCZOS).save("/tmp/r6r2-zoom4x.png")
print("已出 /tmp/r6r2-zoom4x.png")
PY
```

**R6 判据（密度相对，跨设备可复用）**：

```bash
# 量该截图里正文相邻行带顶边差 Δtop,并与 1.5×字号 比较
.venv/bin/python - <<'PY'
from PIL import Image
im = Image.open("/tmp/r6r2.png"); d = im.info.get("dpi", (0, 0))
import subprocess
dens = float(subprocess.check_output(["adb", "shell", "wm", "density"]).split(b":")[1].split(b"x")[0]) / 160.0
g = im.convert("L"); p = g.load()
bands = []; cur = None
for y in range(1400, min(2100, im.height)):
    on = sum(1 for x in range(90, 1000, 2) if p[x, y] > 110) > 4
    if on and cur is None: cur = [y, y]
    elif on and cur: cur[1] = y
    elif not on and cur:
        if cur[1] - cur[0] >= 8: bands.append(cur)
        cur = None
print("行带顶边:", [b[0] for b in bands])
deltas = [bands[i+1][0] - bands[i][0] for i in range(len(bands) - 1)]
print("Δtop:", deltas)
target = 1.5 * 14 * dens          # 设计稿 1.5 × 14sp
if deltas:
    avg = sum(deltas) / len(deltas)
    print(f"density={dens:.2f} 期望 Δtop={target:.1f}px 实测均值={avg:.1f}px")
    assert abs(avg - target) <= 2, f"行距不符: 实测 {avg:.1f} vs 期望 {target:.1f}"
    print("R6 PASS")
else:
    raise SystemExit("没量到行带 —— 调整 y 量程后重跑,不要跳过这条判据")
PY
```

**判据（已按真机实测订正 —— v1 漏了 `font_scale`）**：

> ⚠ **设备实测 `font_scale = 1.15`**（`settings get system font_scale`），而 `text_m` 是 **sp** ⇒
> 字号 = 14 × density × **fontScale**；设计值 = **1.5 × 字号**。
> COL-AL10（density 3.0 / fontScale 1.15）：字号 **48.3px** ⇒ 目标 **72.45px**。
> ⇒ 判据必须是 `1.5 × 14 × density × fontScale`，**不是** v1 写的 `1.5 × 14 × density`(=63px，漏了字体缩放)。
> **台账 §1.5 的"偏大 51%"也随之订正为 "+31%"**（修前 95px vs 目标 72.45px）—— Task 4 回写时用订正后的数。

```bash
# Step 6 先量 fontScale 并把它并入判据
adb shell settings get system font_scale     # 期望 1.15
adb shell wm density | head -1               # Physical density: 480
```

Expected：`期望 Δtop ≈ 72.45px 实测均值 ∈ [70.4, 74.5]` → **R6 PASS**；修前为 **95px**。
**若第一步 `setLineHeight` 不能达标**，回退 `applyLineHeightCorrection` 后再量一次；**两种做法都不达标**才允许把 R6 记为**部分达标**（写明实测值与偏差），**不得**为了变绿而放宽判据。

**R2 判据**：`/tmp/r6r2-zoom4x.png` 里第 5 行**字形完整**（修前：第 5 行下半截整条消失，证据 `colal10-bubble-collapse-cut-zoom2x.png`）。证据存 `docs/superpowers/design/2026-09-25-android-render-notify-evidence/r6r2-*.png`。
> **多段路径不在本步验收范围**（见上方"修法覆盖范围"）—— 不要用一条"文本+图片"的消息来判 R2 通过与否。

- [ ] **Step 7: 全量回归**

```bash
cd client/android && ./gradlew testDebugUnitTest
```

Expected: **全绿**（基线 **343** + 本计划新增 **14 例** = **357 例**：Task 1 = 7、Task 3 = 3、Task 5 = **4 例新增** + 1 例改写）。

- [ ] **Step 8: Commit**

```bash
git add client/android/app/src/main/java/com/notice/android/ui/markdown/MessageBodyView.kt \
        client/android/app/src/main/java/com/notice/android/ui/ConversationAdapter.kt \
        client/android/app/src/main/java/com/notice/android/ui/list/MessageItemView.kt \
        client/android/app/src/main/res/layout/item_message.xml \
        client/android/app/src/test/java/com/notice/android/ui/markdown/MessageBodyViewTest.kt \
        client/android/app/src/test/java/com/notice/android/ui/MessageRenderPointsTest.kt
git commit -m "fix(android): 行距回到设计稿 1.5×字号 + 折叠改行盒边界截断(R6+R2 单段)"
```

---

## 依赖关系与执行顺序

```
Task 1 (R10a 布局)  ─┐
Task 5 (R6+R2 正文) ─┤─→ Task 4 (真机验收 + 文档)
Task 2 (服务端)   ───┤        ↑
   ↓ 必须先于        │        │
Task 3 (客户端)   ───┘        │
        └────────────────────┘
```

- **Task 1 / Task 5 / Task 2·3 三组完全独立**，可并行：写作用域两两不相交（`res/layout`+`MessageDetailView` vs `ui/markdown/MessageBodyView` vs `server/**`+`data/NoticeRepository`）。
  > ⚠ Task 5 与 Task 1 都碰 `ui/` 目录但**不同文件**（`MessageDetailView.kt` vs `MessageBodyView.kt`），互不干扰。
  > ⚠ **任何两次真机验收之间必须串行**：Task 4 Step 1/2/3 与 Task 5 Step 6 **共用同一份 release APK**，并行会张冠李戴（把 A 的证据落在 B 的 build 上）。每次各自记录构建/安装时间（Task 4 Step 1、Task 5 Step 6 都已要求 `date -Is` 留证）。
- **Task 2 必须先于 Task 3 生效**（否则客户端拿不到字段）。但**代码顺序无强制**：客户端先合也无害（字段缺失 ⇒ null ⇒ 与今天一致，无回归）。
- **发布顺序有强制**：服务端镜像/二进制先上，APK 后上；否则补洞仍显示「来源 -」。
- **Task 4 依赖 1/2/3/5 全部完成**（Step 5 要写入 Task 5 Step 6 的真机实测值：**行距 95px→72px**、折叠第 5 行完整）。
  > ⚠ **v1 在这里写的"95px→63px"是漏 `font_scale` 的旧值** —— 已按 R10 订正为 **72px**（目标 72.45px）。Task 4 实测确认见下方「Task 4 执行记录」。
- **发布顺序有强制**：服务端镜像/二进制先上，APK 后上；否则补洞仍显示「来源 -」。
  > ⚠ **本轮未发布**（发布/部署属对外副作用，已明确排除）。故 Task 4 Step 3 走**本地同构验证**（本地 `notice-server` + `adb reverse`），**不是**线上端到端 —— 线上仍会显示「来源 -」，直到服务端真正发布。

**写作用域（互斥）**

| 任务 | 写作用域 |
|---|---|
| Task 1 | `client/android/app/src/main/res/layout/fragment_message_detail.xml`、`client/android/app/src/main/java/com/notice/android/ui/MessageDetailView.kt`、`client/android/app/src/test/java/com/notice/android/ui/MessageDetailLayoutTest.kt`、`client/android/app/src/test/java/com/notice/android/ui/MessageDetailViewTest.kt`、`client/android/app/src/test/java/com/notice/android/ui/MessageDetailSourceTest.kt` |
| Task 2 | `server/store/store.go`、`server/broker/broker.go`、`server/store/store_test.go`、`server/store/store_archive_test.go`、`server/store/store_list_test.go`、`server/store/archive_test.go`、`server/handlers/api_test.go`、`server/handlers/messages_query_handler_test.go`（**共 8 个**） |
| Task 3 | `client/android/app/src/main/java/com/notice/android/data/NoticeRepository.kt`、`client/android/app/src/test/java/com/notice/android/data/NoticeHistoryParseTest.kt` |
| Task 4 | `docs/superpowers/notes/2026-09-25-*.md`、`docs/superpowers/specs/2026-09-19-android-markdown-resource-rendering-design.md`、`docs/superpowers/plans/2026-09-25-android-detail-source-and-history-client.md`、`client/AGENTS.md`、`docs/superpowers/design/2026-09-25-android-render-notify-evidence/` |
| Task 5 | `client/android/app/src/main/java/com/notice/android/ui/markdown/MessageBodyView.kt`、`client/android/app/src/main/java/com/notice/android/ui/ConversationAdapter.kt`、`client/android/app/src/main/java/com/notice/android/ui/list/MessageItemView.kt`、`client/android/app/src/main/res/layout/item_message.xml`、`client/android/app/src/test/java/com/notice/android/ui/markdown/MessageBodyViewTest.kt`、`client/android/app/src/test/java/com/notice/android/ui/MessageRenderPointsTest.kt` |

---

## 后续批次任务卡（已立项，**口径待裁定**，本文件不展开步骤）

> 以下 **7 项**已在台账登记并有实测/代码级证据，但**修法口径未定** —— 按 skill 的 No Placeholders 约束，**不在此编造步骤**；口径确认后另开计划（或在本文件追加 Task 6+）。
> （原为 9 项；**R2 与 R6 已由用户 2026-09-25「加」提升为本文件的 Task 5**，故表中两项标 ✅ 并移出待裁定。）

| # | 条目 | 证据强度 | 改动面 | 验收判据 | 待裁定 |
|---|---|---|---|---|---|
| 1 | ~~**R2 折叠把末行从字形中间切断**~~ | **已真机复现**（台账 §1.3） | — | — | **✅ 已提升为 Task 5**（用户 2026-09-25「加」） |
| 2 | ~~**R6 正文行距比设计稿大 51%**~~ | 真机像素级（§1.5） | — | — | **✅ 已提升为 Task 5**，口径取「钉死 `1.5 × 字号`」（用户 2026-09-25「加」） |
| 3 | **R7 收到消息与背景区分度 1.214:1（浅色 1.037:1）** | 真机像素级（§1.6） | `values(-night)/colors.xml`、`bg_msg_card.xml` | 目标对比度值 | 调色口径 4 选 1；**且需先判定"实现没照设计稿"还是"设计稿本身不足"** |
| 4 | **R9 H1 标题下凭空一条 `#56595F` 横线** | 真机实测（§1.8） | `ui/markdown/DesignMarkdownTheme.kt`（或 Markwon 默认值处置） | 标题下无横线 | 先 javap 反查来源；再定"去掉/保留" |
| 5 | **B1 Android 15+ dataSync FGS 6h 超时（崩溃级）** | 官方文档 + 代码核对（§2.1） | `AndroidManifest.xml`、`NoticeService.kt`（`onTimeout`） | API 35/36 上缩短超时后不崩、能续跑 | FGS 类型选 `remoteMessaging` 还是 `specialUse` |
| 6 | **B2 BOOT_COMPLETED 禁止起 dataSync FGS** | 官方文档（§2.2） | `BootReceiver.kt`（随 #5 一起收口） | API 35/36 上开机自启生效 | 随 #5 |
| 7 | **B4 通知无自建分组/摘要** | 实测 11 条（§2.4） | `notify/NotificationHelper.kt` | 折叠为一条摘要 | 是否做 |
| 8 | **B5 常驻通知点击无反应 / B6 不定位消息 / B3 进程重启残留** | 代码级（§2.3/2.5/2.6） | `NotificationHelper.kt` | 点击打开 App / 定位消息 / 重进清干净 | 做哪几条 |
| 9 | **R8 消息超出边框（复用相关，未复现）** | K90 截图已坐实（§1.7） | 待定 | 复现后定 | **先加取证打点**（背景尺寸 vs 内容尺寸记日志），不要盲改 |

---

## 两阶段审核记录

### Stage-1（自审，2026-09-25）

把 plan 里**每一段会被工程师逐字执行的代码**与真实源码对了一遍，抓到 **3 处会直接导致执行失败（或产出假绿测试）** 的缺陷并已修：

| # | 缺陷 | 核实方式 | 修法 |
|---|---|---|---|
| **S1-1** | Task 2 只让改 `api_test.go` **一个**调用点，实际 `Save(` 全仓库 **35 处**（其中 **32 处测试**）⇒ `go test ./...` 必然编译红 | `grep -rn "\.Save(" server/ --include=*.go` | 新增 **Step 5**：列出全部文件与处数、要求**由编译器逐个暴露**（不要正则批替）、给出 `git diff -U0 \| grep -v ', "")'` 的复核提示 |
| **S1-2** | Task 3 原来把用例写进 `NoticeRepositoryTest`（**纯 JUnit**），而 `parseHistoryPage` 走 `org.json`；工程开了 `unitTests.isReturnDefaultValues = true` ⇒ 桩类构造**不抛异常但也不解析**、`parseHistoryPage` 恒返回 `null`（措辞经复审订正：用例会**红**，不是假绿，但**测不到真结果**） | `grep -rln "org.json" app/src/test` **零命中**（没人这样用过）+ `app/build.gradle.kts:121-122` | 改为**新建** `NoticeHistoryParseTest.kt`，挂 `@RunWith(RobolectricTestRunner::class) @Config(sdk=[33])`，并把"为什么不能纯 JUnit"写进类注释与 Task 3 的 ⚠ 提示 |
| **S1-3** | 原 Self-Review 声称「切换消息刷新由既有 `MessageDetailViewTest` 覆盖」—— **不实**，该类只有 2 例（insets、返回键） | 读 `MessageDetailViewTest.kt` 全文 | 改为：**文案构造**抽成纯函数用 3 例自动化覆盖；**视图刷新**如实标注"自动化覆盖不到"，由 Task 4 真机手动步骤兜底 |

**复核通过、未改的项**（留痕以便复审对照）：

- **两个基线已实测确认**（不是照抄文档）：
  - 服务端：`cd server && go vet ./... && go test ./...` → **exit 0**，`broker`/`handlers`/`store`/`resource` 等 10 个包全 `ok`；
  - Android：`app/build/test-results/testDebugUnitTest/*.xml` 共 48 个 suite、**343 用例 / 0 失败 / 0 错误 / 0 跳过** ⇒ 该读数支持本计划的基线（**Task 5 追加前**的表述"343 + 新增 7 = 350"即由此而来；Task 5 加入后目标为 **357**，见 Task 3 Step 5 / Task 5 Step 7 / Self-Review 2b 三处）。
    （注：直接跑 `./gradlew testDebugUnitTest` 可能是 `UP-TO-DATE` 而不真跑；要看真实例数须读 JUnit XML 或用 `--rerun-tasks`。）
- `NoticeMessageEntity.client: String? = null` ⇒ Task 3 的 `HistoryMessage.client: String?` 类型一致，`toEntity(client = client)` 可直接编译；
- `RelativeTime.format(0L)` 不抛异常（`diff` 极大 ⇒ 走 `else` 分支的 `SimpleDateFormat`），Task 1 的 `startsWith("来源 - · ")` 断言成立且与 Locale 无关；
- `detailMimeBody` 的父容器就是含 `bg_msg_card` 的那个 `LinearLayout`，`meta.parent === card` 的前提成立；
- `TextUtils.TruncateAt.END`、`TextView.maxLines` 在 Robolectric 下可读；
- 无任何测试对 `store.Message` 做 JSON 精确断言/`DeepEqual`，且 `Client` 是 `omitempty` ⇒ 归档与列表的既有断言不受影响；
- `broker.Message` 本身**已有** `Client` 字段（`server/broker/broker.go:38`）⇒ Task 2 **不**改它，`flexible_time_test.go` 的 marshal 断言不受影响。

### 口径追加（用户 2026-09-25，Stage-2 之后）

Stage-2 复审完成时，计划的**可执行部分**只有 R10a/R10b（Task 1–4）。随后用户就「行间空白还是有点多」给出新口径并**确认「加」**，故追加 **Task 5（R6 + R2）**，口径取本计划推荐方案：

- **R6** = 「按 CSS 语义钉死 `1.5 × 字号`」（不随 ROM 字体漂移）；
- **R2** = 「折叠改为行盒边界截断」，且**与 R6 同任务**（两者共用同一份行高公式，分开改必然互相返工）。

**Task 5 的 Stage-1 自审**（本次）抓到并修掉 3 处：
1. **`maxLines` 的 Robolectric 行为原先只是猜测** ⇒ 用一次性探针实测（`PROBE full=706(fullLines=20) max5=181(max5Lines=20) lineHeight=35`），确认"高度可测、`layout.lineCount` 不可信"，并把"绝不断言 `lineCount`"写进 Step 5；
2. 改写守卫后 `MessageBodyViewTest.lineHeightPx()` 与 `MessageRenderPointsTest.collapseBudgetPx()` 会变成**死代码** ⇒ 计划明确要求删除；
3. 原 Step 5 的"若 `collapsed < full` 为 false 就降级"属于**把不确定性丢给执行者** ⇒ 已换成实测事实 + 真机判据。

**Task 5 的 Stage-2 独立复审（2026-09-25，用户要求「先做1」）**：2 个干净 subagent 并行、各自新上下文，从**不同角度**审同一个对象（① 实现正确性；② 判据与过程）。**合计 5 阻断 / 12 重要 / 12 次要，全部已修**：

| # | 复审发现 | 级别 | 修复 |
|---|---|---|---|
| A-B1 / B-I2 | Task 5 Step 4 删掉 `collapseBudgetPx()` 后，`MessageRenderPointsTest.kt:152` 的 `full > budget` 仍在引用它 ⇒ 编译不过（v1 只点了 `:148`） | 阻断 | Step 4 改为**整函数替换**并给出终稿，同时点明 `:148`/`:152` **两处** |
| A-B2 / B-B1 | Step 4 调用全仓不存在的 `findFirstTextView(...)` ⇒ `unresolved reference` | 阻断 | 改为 `(bodyOf(item).getChildAt(0) as TextView).maxLines` |
| B-B2 | R2 的"多段退路"**未修**，但回写却要求标"已修复/真实行盒落地"；且声称"残留记录在渲染 spec §15.3"是**假指针**（§15.3 无该条） | 阻断 | Task 5 增「**修法覆盖范围**」表（单段✅/多段❌）；回写口径改为"**部分修复：单段已修、多段未修**"；Task 4 Files/写作用域补入渲染 spec，并要求在 §15.3 补记这条新偏差 |
| B-B3 | 依赖关系漏 Task 5（`Task 4 依赖 1/2/3`、Task 4 `Consumes` 只列 1/2/3），而 Task 4 Step 5 要写 Task 5 的实测值；并行约束只覆盖 Task 1 | 阻断 | 依赖改 `1/2/3/5`；`Consumes` 补 Task 5；并行约束改为"**任何两次真机验收之间必须串行**（共用同一份 release APK）" |
| A-I1 | `getChildAt(0) is TextView` **不是**"单一文本段"的判据 —— `noticeRow()` 也返回 `TextView` ⇒ 单条音频/文件消息被误设 `maxLines` | 重要 | `textBlock()` 打角色 tag `TAG_TEXT`，`applyCollapse()` 按 **tag** 判定；新增守卫 `collapseDoesNotTreatNoticeRowAsTextSegment` |
| A-I2 / B-I6 | 多段退路仍"行中间下刀"（预算未计 `includeFontPadding`），而 Step 6 的验收样本是单段、测不到 | 重要 | **不赌这条**：改为如实划界 + spec 补记（见上） |
| A-I3 | R6 的"精确钉死"过头：`naturalLineHeightPx` 用**裸 `TextPaint()`**（`Typeface.DEFAULT`），真机 CJK 受 fallback 字体影响 ⇒ 实际 pitch ≠ 63 | 重要 | 改为取**本 View 自己的 `paint`**；`naturalLineHeightPx` 字段取消。官方 `TextView.setLineHeight(int)`（API 28+，已 `javap` 验证存在于 android-35 且 minSdk 29 满足）作为**已评估未采用**的替代写进 KDoc，并注明理由（其内部乘数语义未实测，而守卫要钉 `mult==1`）——最终判据是真机 pitch 实测 |
| A-I4 | 负数 `extra` 零说明（JVM 下必为负：stub natural=35 与字号无关） | 重要 | Step 1 补注：**不要**用 JVM 的 `lineSpacingExtra` 推断设备行为，pitch 由 `natural + add = lineHeightPx()` 恒等式钉死 |
| B-I1 | Review Focus 5 条全是 R10，R6/R2 未进 | 重要 | 补 **#6**（行距口径 + 折叠边界 + "不断言 `lineCount`"） |
| B-I4 / A-M5 | 6 处结论性注释/文档会**反向失真**：`MessageBodyView.kt:33-37` 类 KDoc、`MessageBodyViewTest.kt:36`、`MessageItemView.kt:84-85`、`ConversationAdapter.kt:95-96`、`item_message.xml:40-41`、渲染 spec:510、`client/AGENTS.md:171`（基线 343） | 重要 | Task 5 Files/写作用域扩到 6 个文件并加 Step 3 ⑥（类 KDoc）；Task 4 负责 spec 与 AGENTS |
| B-I5 | Global Constraints 的"台账同步"只列 §1.10/§3/§4 | 重要 | 补 §1.3/§1.5/§3 第 7·8 项，并写明 R2 **不得**笼统写"已修复" |
| B-I3 | Step 6 的 R6 判据写死 **63px**（density 4.0 上应为 84px）；脚本不算 `Δtop`、无期望输出、量程抄自**详情页** | 重要 | 判据改为 `Δtop ≈ 1.5 × 14 × density`；脚本改为打印 `Δtop` 并**自检断言**；量程改到气泡区；补 4x 放大步骤判 R2 |
| A-M2 / B-N5 | Step 2 的 RED 描述不准（Step 2 时 `LINE_SPACING_MULTIPLIER` 仍在，`MessageRenderPointsTest` 照常编译），且"编译红"会盖掉"断言红" | 次要 | Step 2 拆 **2a（真断言 RED）/ 2b（编译 RED）**，并纠正触发点 |
| A-M3 | `:995`"换成生产口径" 与 `:997`"删除"自相矛盾 | 次要 | 统一为**删除**两个死 helper |
| A-M4 | 新用例③断言 `Int.MAX_VALUE` 依赖 `getMaxLines()` 默认值 | 次要 | 改为**先快照再断言未被改动** |
| A-M6 | `lineHeightPxFor` 用 `toInt()` 截断（38.5→57） | 次要 | 改 `roundToInt()` + 补一条非整除输入用例（25.666667→58） |
| A-M1 | 探针数字（706/181/35）可能被误当 fixture 期望值 | 次要 | Step 5 注明是**示意**、且属 `mult=1` 裸 TextView |
| B-N1 | Stage-1 记录里残留「基线 343 + 新增 7 = 350」 | 次要 | 标注为「**Task 5 追加前**的表述」，与最终目标 **357** 并存不矛盾 |
| B-N2 | 「后续批次」写"9 项口径未定"，而表内 2 项已 ✅ 提升 | 次要 | 改 **7 项**并注明原由 |
| B-N3 / S5-5 | Step 6 用 `python3`，与仓库"用虚拟环境"规则口径不一 | 次要 | 统一 `.venv/bin/python` |
| B-N4 | Step 6 缺 keystore 前置、缺构建/安装时间留证、缺 m4 不在设备时的重注入命令 | 次要 | 三项全补 |
| B-N6 | Task 4 的 Files/写作用域未列本计划文件与证据目录 | 次要 | 已补 |

**A 与 B 都独立核实为"Task 5 确实命中 §1.3 那条复现"**：`MessageSegmenter.split` 只在**资源 URL** 处切段 ⇒ m4「硬换行 10 行」是**单一 `MessageSegment.Text`** ⇒ 走 `maxLines` 路径。（A 另用 `javap` 反编译 Robolectric `ShadowPaint` 复现了探针的 `descent−ascent=35`，与探针数字吻合。）

### Stage-2（干净 subagent 复审，2026-09-25）

> 复审面按模块拆成 **3 个并行 subagent**（Android / Go 服务端 / 计划与台账过程），各自只审自己那一块、新上下文不带本计划作者的推理过程。
> 方法：Go 侧在 `/tmp` **影子副本**上逐字实施本计划后编译+跑测试；Android 侧用 `javap` 反编译 Robolectric android-all jar 核对 `maxLines`/`ellipsize`/`optString` 默认行为；过程侧逐行对源码验证台账 §1.10 的链路表。

**结论：Android 侧 3 阻断 / Go 侧 0 阻断**（Go 侧实施后 `go build` 与 `go test ./store/ ./handlers/ ./broker/` 全绿）。全部已修：

| # | 复审发现 | 级别 | 修复 |
|---|---|---|---|
| A-B1 | `MessageDetailViewTest` 缺 `assertTrue` import，而计划两处自相矛盾（一处写"无需新增"） | 阻断 | Step 1 两处括注统一为"**必须新增** `import org.junit.Assert.assertTrue`" |
| A-B2 | Step 2 的 RED 期望物理上不可能同时出现（同 source-set 编译失败 ⇒ 一个用例都不跑，布局守卫永远没有 RED 证据） | 阻断 | Step 2 拆成 **2 / 2b**：先只加布局守卫跑真断言 RED，再加文案+集成用例跑编译 RED |
| A-B3 | 纯函数用例证明不了 `show()` 真调了它（假绿） | 阻断 | **新增 `MessageDetailSourceTest`**（Robolectric + 内存 Room，照 `NoticeRepositoryConnectTest` 的 fixture）：用 `client = "   "` 区分新旧实现，并覆盖"切换消息刷新来源"（同时收口 RF#4）；Step 4 另加 `grep -c '"来源 '` = 1 的接线守卫 |
| C-B1 | 正文宣称"见下方 Stage-2 结果表"，但表不存在 | 阻断 | 即本表 |
| G-1 | Step 7 门禁漏 `staticcheck`，且 CI 在 HEAD 上**本就红**（`resource/sources.go:73` SA6001） | 重要 | Step 7 与 CI 三条命令逐字对齐；明确"判据是没有新增报错，不是全绿"；SA6001 建议单独提交 |
| G-2 | Step 7 期望 `grep \| wc -l` = 35，实际改后 **36** | 重要 | 改为 36 并说明来源 |
| G-3 / C-I1 | Task 2 的 File Structure / Files / 写作用域表只列 4 个文件，实际 **8 个** | 重要 | 三处补齐（含 4 个测试文件与处数） |
| G-4 | "`go vet` 会列出一堆 not enough arguments" 不实（每包只报 1 条） | 重要 | 改用 `go test ./... \| head -80`（一次列 ~15 条），并写明 `go vet` 每包只报第一条 |
| G-5 | 机械补参口径矛盾：`api_test.go` 补的是 `"crons"`，纯 `, ""` 是 **31** 行不是 32 | 重要 | Step 5/Step 8 改为"31 处 `, ""` + 1 处 `, "crons"`" |
| C-I2 | R10a 落点是台账未列的**第三方案**，Task 4 却要求标"已裁定" | 重要 | Task 1 补"落点说明（决策保真）"：写明是本计划选的、用户口径是"可以上移看看"、Task 4 要目视确认、(a) 案回退成本一行；Task 4 Step 5 禁止写"用户裁定" |
| C-I3 / A-I3 | 把既有顶层函数说成"文件级 internal"（实为 public） | 重要 | 改为"文件级顶层纯函数（本计划取 `internal`，先例 `MessageBodyView.imageDisplayHeightPx`）" |
| C-I4 | 两份文档出现测试 token 明文 | 重要 | 一律改为"仓库里那个测试 token"，不写明文 |
| C-I5 / A-S2 | "已 import `RelativeTime`（同包，无需 import）"自相矛盾 | 重要 | 改为"没有也不需要 import（同包）" |
| A-I1 | Task 3 只测解析，没测 `toEntity` 透传（假绿，而 R10b 落库半边全靠它） | 重要 | `toEntity` 提升为**文件级 `internal`** 扩展函数 + 新增 `toEntityCarriesClientIntoTheRow` 用例 |
| A-I2 | "静默假失败"措辞不准（实际是会红的） | 重要 | 改为"恒返回 null ⇒ 用例必红（测不到真结果，但**不是**假绿）" |
| C-S1/A-S1 | `parsePage` 行号区间 `:444-466` 不含首尾 | 次要 | 改为 `:442-469` |
| C-S2 | `TokenStore.Save` 引作 `:238-251`（实际函数体到 `:277`） | 次要 | 改为 `:238 起` |
| C-S3/A-S3 | RF#3 的设计理由声称写在 XML 注释里，实际没写 | 次要 | XML 注释补"与主题行分行、不做同行抢宽" |
| C-S4 | RF#5 说落在 AGENTS 条目，实际没写降级定性 | 次要 | AGENTS 第 3 条补"已知可接受降级，勿当 bug 反复修" |
| C-S5 | Task 4 声明"真机证据文件"但没给落盘路径与 `git add` | 次要 | Step 6 补证据目录与 `git add` |
| C-S6 | 本机 staticcheck (0.6.1) 与 CI (v0.7.0) 不等价 | 次要 | Step 7 注明以 CI 为准 |
| C-S7 | 台账记"空串"、计划改"null"，偏离未标注 | 次要 | 台账 §1.10 注明"这是对初稿口径的修正" |
| C-S8 | 夸大 `DesignTokenTest` 覆盖（不含 `fragment_message_detail.xml`） | 次要 | Global Constraints 据实改写 |
| C-S9 | 约束说文案单一来源 `strings.xml`，实现却硬编码 | 次要 | Global Constraints 声明本任务**例外**（沿用现状、本轮不资源化） |
| A-S4 | `optString` 对显式 JSON `null` 返回字符串 `"null"` | 次要 | Task 3 注释补"只处理缺键，不处理显式 null"（当前不可达） |
| A-S5 | 未写明必须删除类内旧的 `private data class` | 次要 | Step 3 ② 补 ⚠ 必须删除三处类内旧声明 |

**流程教训（记一笔）**：本次复审期间我改写了计划文件（850 → 859 行），导致复审者的行号基线漂移、需要在报告里重新声明 md5。**下次审核对象必须冻结**（或先落盘、复审期间不再编辑）。

## Self-Review（写完后自查，非子代理）

**1. Spec 覆盖**：台账 §1.10 的 R10a / R10b 各有 Task 1 / Task 2+3 对应；§1.3 R2 与 §1.5 R6 由 **Task 5** 对应（用户已确认「加」）；§3 待裁定第 15/16 项由 Task 1 / Task 2+3 回答；真机验收与文档回写落在 Task 4。**其余 7 项**（R7 对比度 / R9 标题横线 / B1–B6 通知与前台服务 / R8 溢出取证）已按用户口径暂不实施，登记在「后续批次任务卡」而非静默丢弃。**无遗漏；范围扩大仅一次（Task 5），且经用户明示同意。**

**2. Placeholder 扫描**：Task 1–5 的每一步都给了可直接粘贴的代码/命令/期望输出；未出现 "TBD"、"类似 Task N"、"加上适当的错误处理"。后续批次明确标注为**未展开的任务卡**（不是伪装成可执行任务）。
> 口径：**引用仓库既有标识符**（如 `relPath`/`ref()`/`COLLAPSE_LINES`/`bodyOf()`）时要求"照抄既有写法"，**不复述其定义** —— 这是刻意避免与源码重复而漂移，不算 placeholder。v1 曾把这种写法用在一个**不存在**的 `findFirstTextView` 上（复审 A-B2/B-B1 抓到），已改掉；此后 Task 5 只引用**已核实存在**的成员。

**2b. 用例计数一致性**：本计划新增 **14 例** —— Task 1 = 2（`MessageDetailLayoutTest`）+ 3（`MessageDetailViewTest` 来源文案）+ 2（`MessageDetailSourceTest` 接线集成）；Task 3 = 2（`NoticeHistoryParseTest` 解析）+ 1（`toEntity` 透传）；Task 5 = **4**（多段退路 / 占位行不是文本段 / 行高口径 / `mult=1`）+ 改写 1 条既有折叠守卫。基线 **343** ⇒ 目标 **357**。三处出现该数字的地方（Task 3 Step 5、Task 5 Step 7、本节）必须一致。

**3. 类型/签名一致性**：
- `store.Message.Client` / `TokenStore.Save(..., client string)` / `Manager.Save(..., client string)` 在 Task 2 的接口块、实现、测试三处签名一致；
- `parseHistoryPage(body: String): HistoryPage?`、`internal fun HistoryMessage.toEntity(fp: String, storageId: String? = null)`、`HistoryMessage(..., client: String? = null)`、`HistoryPage(messages, nextId)` 在 Task 3 的接口块、实现、用例三处一致；
- `R.id.detailMimeMeta` / `R.id.detailMimeBody` / `R.id.detailMimeTopicRow` 与 `fragment_message_detail.xml` 现状一致（未新增 id，避免 Task 1 的守卫因 R 符号变化而编译失败 —— 这正是 `MainTopBarLayoutTest` 注释里踩过的坑）；
- `MessageBodyView.LINE_HEIGHT_RATIO = 1.5f` / `lineHeightPxFor(Float): Int` / `applyCollapse()` / `TAG_TEXT` 在 Task 5 的接口块、实现、用例三处一致；`LINE_SPACING_MULTIPLIER` 的 3 处引用（`MessageBodyView.kt:105/158/417`、`MessageBodyViewTest.kt:171`、`MessageRenderPointsTest.kt:57`）全部被 Task 5 的 6 个文件覆盖，无遗漏。

**4. Review Focus 逐条落到测试**：
1. 老记录缺 `client` → `parseHistoryPageToleratesMissingClient`（Task 3 Step 1）**+** `sourceLineShowsDashWhenClientMissing` / `sourceLineTreatsBlankClientAsMissing`（Task 1 Step 1，守展示侧）；
2. `client` 异常长 → `sourceMetaIsSingleLineEllipsized`（Task 1 Step 1）+ 服务端 `SanitizeString(..., 64)` 既有约束；
3. 主题名很长 → 通过"meta 移到正文之前 + 单行 ellipsize + 与主题**分行**、无横向竞争"规避；**不新增专门用例**（分行后不存在宽度争抢），设计理由写在 Task 1 Step 3 的 XML 注释里；
4. 切换消息时来源须刷新 → **已自动化覆盖**：`MessageDetailSourceTest.showRefreshesSourceWhenSwitchingMessages`（Task 1 Step 1，Robolectric + 内存 Room）。这条最初被标为"覆盖不到、只能真机手动"，**是三方复审 A-B3 指出"纯函数用例证明不了 `show()` 真调了它"之后补上的**；同一个 fixture 顺带把"接线"也钉住（用 `client = "   "` 区分新旧实现）。Task 4 Step 2 仍保留一次真机目视复核。
5. live 与补洞显示不一致 → 列为**可接受降级**，写在 Task 4 Step 5 的 AGENTS 第 3 条里。
