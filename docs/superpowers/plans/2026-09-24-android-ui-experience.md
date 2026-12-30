# Android UI 体验优化 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 按已评审定稿的设计规格，把 Android 客户端的 UI 体验问题逐条落地：设置页文案去重、连接项说明、发送栏展开收起、图标体系矢量统一、返回键导航统一建模、「关于」页。

**Architecture:** 沿用既有「单 Activity + 程序化 View + 纯函数层」结构。新增能力一律**先落成可在纯 JVM 上单测的纯单元**（行模型 `SettingsRows`、连接项文案 `ConnectionField`、导航 `OverlayStack`、发送栏状态机 `ComposerController`），再由 MainActivity/View 接线 —— 每条行为都有守卫用例，而不是只靠真机肉眼。

**Tech Stack:** Kotlin / 原生 View（无 Compose）/ RecyclerView / Markwon / Room / Gradle(AGP) / JUnit4 + Robolectric + Espresso。

**Spec:** `docs/superpowers/specs/2026-09-24-android-ui-experience-design.md`（本计划逐条实现其 U2–U7；U1/U9 已实现并验证）

## 计划拆分说明（skill 的 scope check）

spec 覆盖**两个互不依赖的子系统**，故拆成两份计划：

- **本计划 = Android UI 体验（U2–U7 + 回归）**；
- **U8（与上游脱钩 + Web 控制台品牌统一）另立一份计划** —— 它改 `server/`、`server/web` 前端与发布链路，回滚粒度与 UI 改动不同（spec §5 R7 已定「必须独立任务 + 独立提交」），混在一起会让两者验收标准互相污染。

## Global Constraints

以下约束**每个任务都隐含适用**（值逐字来自 spec）：

- **构建/测试入口**：gradle 命令一律在 `client/android` 下执行；单测 = `./gradlew testDebugUnitTest`。SDK 路径在 `local.properties`（`sdk.dir=/home/lan/Android/Sdk`）。
- **平台**：`minSdk=29` / `compileSdk=35` / `targetSdk=35`；ABI `arm64-v8a`。
- **不改**：内核 `core/`、`server/`、协议、主题名 `Theme.NoticeSpike`、logcat tag、包名 `com.notice.android`。
- **颜色/尺寸**：只用 `\@color/*` 与 `\@dimen/*`，禁止内联字面量。
- **图标口径（U6）**：图标盒 30dp、内部矢量 18dp、**单色 + tint**（列表行 `textSecondary`、可点击/品牌位 `colorPrimary`）；工具图标不再用 emoji（会话头像 `TopicEmoji` 与附件托盘按 spec §1 非目标排除）。
- **发送栏（U7）**：消息详情常驻；会话详情 + 主界面收起；点圆钮**只展开、不弹键盘**；**发送成功才收起、才清空**，失败保持展开且保留输入；**草稿与「发送到」目标不得因收起丢失**；滚动**不触发**收起。
- **图标几何（U1/U9，已生效）**：可见区 = 中心 72×72、圆蒙版 r=36、安全圆 r=33；新图标素材沿用 `IconSafeZoneTest` 口径。
- **文案**：一律取自 spec §3 各条的表格，不得自创同义表述。
- **提交**：每任务末尾一次 commit，**不 push**；message 用中文，格式 `<type>(<scope>): <描述>`。

---

## File Structure

**新建（生产代码）**

| 文件 | 职责 |
|---|---|
| `ui/SettingsRows.kt` | 设置页行模型的纯函数构建（显示组/设备组），分段分派显式化为 `SegmentAction` |
| `ui/settings/ConnectionField.kt` | 四个连接输入项的文案/图标单一来源（label、说明、hint 示例值） |
| `ui/OverlayStack.kt` | 覆盖层导航栈的纯逻辑（按 z 序，返回键只关栈顶可见层） |
| `ui/MessageDetailView.kt` | 消息详情页；由 Fragment 改为与设置页/会话详情同构的覆盖层 View |
| `ui/ComposerController.kt` | 发送栏展开/收起状态机 + 草稿保留语义 |
| `ui/AboutActivity.kt`、`res/layout/activity_about.xml` | 「关于」页 |
| `ui/about/AboutNotices.kt` | 清单解析/渲染纯函数 |
| `res/raw/notice_license.txt`、`res/raw/about_manual_notices.txt` | MIT 全文（与根 `LICENSE` 同源）+ 手工署名 |
| `tools/gen-material-icons.sh` | 从 Material Symbols 上游生成 `res/drawable/ic_ms_*.xml` |

**新建（测试）**

| 文件 | 覆盖 |
|---|---|
| `ui/SettingsRowsTest.kt` | 显示组无副标题 + 显式 action + 文案 |
| `ui/SettingsAdapterDispatchTest.kt` | 分段点击**按 action 分派**（不再按标题字符串） |
| `ui/settings/ConnectionFieldTest.kt` | 四条说明与 hint 与 spec 逐字一致 |
| `ui/OverlayStackTest.kt` | 栈顶优先、transient 优先、无层可退返回 false |
| `ui/ComposerControllerTest.kt` | 展开/收起触发集 + 草稿保留 + 失败不收起 |
| `ui/IconWiringTest.kt` | 无 emoji 作图标；被引用图标资源存在且为矢量 |
| `ui/about/AboutNoticesTest.kt` | 清单解析/渲染 + 手工署名 |

**修改**：`MainActivity.kt`（接线点）、`ui/SettingsAdapter.kt`（Segment 增 action、icon 改 `\@DrawableRes`）、`ui/ConversationDetailView.kt`（onSend 带回执）、`res/layout/activity_main.xml`、`view_conversation_detail.xml`、`activity_logs.xml`、`ui/LogsActivity.kt`、`AndroidManifest.xml`、`app/build.gradle.kts`、`androidTest/UiInteractionTest.kt`、`test/ui/WindowInsetPaddingTest.kt`。

**删除**：`ui/MessageDetailFragment.kt`（Task 4 迁移到 `MessageDetailView`）。

---

### Task 1: 设置页文案去重 + 拆字符串分派（spec U2）

**Files:**
- Create: `client/android/app/src/main/java/com/notice/android/ui/SettingsRows.kt`
- Modify: `client/android/app/src/main/java/com/notice/android/ui/SettingsAdapter.kt`（Segment 增 `action`；删 `when (row.title)`）
- Modify: `client/android/app/src/main/java/com/notice/android/MainActivity.kt:638-686`
- Test: `client/android/app/src/test/java/com/notice/android/ui/SettingsRowsTest.kt`、`.../ui/SettingsAdapterDispatchTest.kt`

**Interfaces:**
- Produces: `enum class SegmentAction { ORGANIZE, THEME }`
- Produces: `object SettingsRows { fun displayRows(organize: Organize, theme: ThemeMode): List<SettingsRow>; fun deviceRows(messageCount: Int, onAppDetails: () -> Unit, onBattery: () -> Unit, onClearAll: () -> Unit, onLogs: () -> Unit): List<SettingsRow> }`
- Produces: `SettingsRow.Segment(title, options, selectedIndex, icon, subtitle = null, action: SegmentAction)`
- Consumes: `Organize` / `ThemeMode`（同包，定义在 `ui/NoticeViewModel.kt:22-23`）

- [ ] **Step 0: 先读现状**

读 `ui/SettingsAdapter.kt`（`Segment` 在 27-33 行、`Info`/`Action` 在 35-41 行、`VH` 在 74 行、点击分派在 186-192 行、`segmentView` 在 135-148 行）与 `MainActivity.kt:638-686`。**只做本任务范围**。

- [ ] **Step 1: 写失败测试**

`app/src/test/java/com/notice/android/ui/SettingsRowsTest.kt`：

~~~kotlin
package com.notice.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SettingsRowsTest {

    @Test
    fun displayRows_haveNoSubtitle_andCarryExplicitAction() {
        val rows = SettingsRows.displayRows(Organize.CONV, ThemeMode.SYSTEM)
        assertEquals(2, rows.size)

        val organize = rows[0] as SettingsRow.Segment
        val theme = rows[1] as SettingsRow.Segment

        // U2 裁定:副标题删掉 —— 它把右侧分段选项逐字又列了一遍
        assertNull("组织方式行不得带副标题", organize.subtitle)
        assertNull("主题行不得带副标题", theme.subtitle)

        // 分派改为显式 action(原先按标题字符串分派, 改文案会静默改坏功能)
        assertEquals(SegmentAction.ORGANIZE, organize.action)
        assertEquals(SegmentAction.THEME, theme.action)

        assertEquals("消息组织方式", organize.title)
        assertEquals(listOf("会话列表", "单列表"), organize.options)
        assertEquals("主题", theme.title)
        assertEquals(listOf("浅色", "深色", "跟随系统"), theme.options)
        assertEquals(Organize.CONV.ordinal, organize.selectedIndex)
        assertEquals(ThemeMode.SYSTEM.ordinal, theme.selectedIndex)
    }

    @Test
    fun deviceRows_keepExistingCopyAndRouteEachAction() {
        var app = 0
        var battery = 0
        var clear = 0
        var logs = 0
        val rows = SettingsRows.deviceRows(
            messageCount = 42,
            onAppDetails = { app++ },
            onBattery = { battery++ },
            onClearAll = { clear++ },
            onLogs = { logs++ },
        )
        assertEquals(5, rows.size)
        assertEquals(
            "本地存储:当前 42 条 / 上限 500 条(Room 自动清理最旧)",
            (rows[2] as SettingsRow.Info).text,
        )

        listOf(0, 1, 3, 4).forEach { i -> (rows[i] as SettingsRow.Action).onClick() }
        assertEquals(1, app)
        assertEquals(1, battery)
        assertEquals(1, clear)
        assertEquals(1, logs)
    }
}
~~~

- [ ] **Step 2: 跑测试确认失败**

Run: `cd client/android && ./gradlew testDebugUnitTest --tests 'com.notice.android.ui.SettingsRowsTest'`
Expected: 编译失败 —— `unresolved reference: SettingsRows`

- [ ] **Step 3: 实现最小代码**

新建 `ui/SettingsRows.kt`（文案逐字照搬 `MainActivity.refreshSettingsRows`，勿改字）：

~~~kotlin
package com.notice.android.ui

/** 分段控件的**显式分派键**(U2):不再用 when (row.title) 按标题字符串分派。 */
enum class SegmentAction { ORGANIZE, THEME }

/** 设置页行模型的纯函数构建 —— 与 Activity 解耦, 便于单测(U2)。 */
object SettingsRows {

    /** 显示分组。**不带副标题**:副标题与右侧分段选项逐字重复(U2 裁定)。 */
    fun displayRows(organize: Organize, theme: ThemeMode): List<SettingsRow> = listOf(
        SettingsRow.Segment(
            title = "消息组织方式",
            options = listOf("会话列表", "单列表"),
            selectedIndex = organize.ordinal,
            icon = "🧩",
            action = SegmentAction.ORGANIZE,
        ),
        SettingsRow.Segment(
            title = "主题",
            options = listOf("浅色", "深色", "跟随系统"),
            selectedIndex = theme.ordinal,
            icon = "🎨",
            action = SegmentAction.THEME,
        ),
    )

    /** 设备分组。文案与顺序照搬既有实现。 */
    fun deviceRows(
        messageCount: Int,
        onAppDetails: () -> Unit,
        onBattery: () -> Unit,
        onClearAll: () -> Unit,
        onLogs: () -> Unit,
    ): List<SettingsRow> = listOf(
        SettingsRow.Action("自启 / 后台运行引导", "打开系统应用详情,允许自启动/后台运行", onAppDetails, icon = "⚡"),
        SettingsRow.Action("忽略电池优化", "厂商省电策略可能杀死后台服务", onBattery, icon = "🔋"),
        SettingsRow.Info("本地存储:当前 " + messageCount + " 条 / 上限 500 条(Room 自动清理最旧)"),
        SettingsRow.Action("清空全部消息", "删除本地全部消息记录,不影响 broker 端内容", onClearAll, icon = "🗑"),
        SettingsRow.Action("运行日志", "查看/按日期筛选/复制/分享最近日志(已脱敏,不含 token 明文)", onLogs, icon = "📄"),
    )
}
~~~

`ui/SettingsAdapter.kt` 的 `Segment` 增字段（放在 `subtitle` 之后，保持既有调用点兼容）：

~~~kotlin
    data class Segment(
        val title: String,
        val options: List<String>,
        val selectedIndex: Int,
        val icon: String = "",
        val subtitle: String? = null,
        // 刻意**不给默认值**:本任务就是为了消灭"静默错派",漏传必须编译报错。
        // 全仓构造点只有 SettingsRows 与 MainActivity:638-686(Task 1 后只剩 SettingsRows)。
        val action: SegmentAction,
    ) : SettingsRow()
~~~

点击分派（现 187-190 行）由标题字符串改为 action：

~~~kotlin
                    setOnClickListener {
                        when (row.action) {
                            SegmentAction.ORGANIZE -> onOrganize(Organize.entries[idx])
                            SegmentAction.THEME -> onTheme(ThemeMode.entries[idx])
                        }
                    }
~~~

- [ ] **Step 4: 跑测试确认通过**

Run: `cd client/android && ./gradlew testDebugUnitTest --tests 'com.notice.android.ui.SettingsRowsTest'`
Expected: PASS（2 例）

- [ ] **Step 5: 写分派守卫测试（Robolectric）**

`app/src/test/java/com/notice/android/ui/SettingsAdapterDispatchTest.kt`：

~~~kotlin
package com.notice.android.ui

import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 守卫:分段点击按 [SegmentAction] 分派 —— 改标题文案不得影响行为(U2)。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SettingsAdapterDispatchTest {

    @Test
    fun clickingSecondOption_dispatchesByAction() {
        var organized: Organize? = null
        var themed: ThemeMode? = null
        // SettingsAdapter 的三个参数都没有默认值,必须全传
        val adapter = SettingsAdapter(
            onOrganize = { organized = it },
            onTheme = { themed = it },
            onClearAll = {},
        )
        adapter.submit(SettingsRows.displayRows(Organize.CONV, ThemeMode.LIGHT))

        val parent = FrameLayout(ApplicationProvider.getApplicationContext())
        val holder = adapter.onCreateViewHolder(parent, 0)
        adapter.onBindViewHolder(holder, 0)

        // 层级(务必照抄,写错一层就 ClassCastException):
        //   holder.itemView == VH.root(整行) → [segmentView]; segmentView → [图标盒][标题容器][分段容器]
        val row = holder.itemView as LinearLayout
        val segmentRow = row.getChildAt(row.childCount - 1) as LinearLayout
        val segment = segmentRow.getChildAt(segmentRow.childCount - 1) as LinearLayout
        (segment.getChildAt(1) as TextView).performClick()   // 第 2 个选项 = 单列表 = Organize.FLAT

        assertEquals(Organize.FLAT, organized)
        assertNull(themed)
    }
}
~~~

- [ ] **Step 6: 跑测试确认通过**

若 `SettingsAdapter` 构造参数名与上面不符，**按现有签名改测试**（不要改生产签名）。

Run: `cd client/android && ./gradlew testDebugUnitTest --tests 'com.notice.android.ui.SettingsAdapterDispatchTest'`
Expected: PASS（1 例）

- [ ] **Step 7: 接线 MainActivity**

~~~kotlin
    private fun refreshSettingsRows() {
        displayAdapter.submit(SettingsRows.displayRows(viewModel.organize.value, viewModel.theme.value))
        deviceAdapter.submit(
            SettingsRows.deviceRows(
                messageCount = viewModel.messages.value.size,
                onAppDetails = ::openAppDetails,
                onBattery = ::openBatterySettings,
                onClearAll = ::confirmClearAll,
                onLogs = ::openLogs,
            )
        )
    }
~~~

- [ ] **Step 8: 全量单测 + 提交**

Run: `cd client/android && ./gradlew testDebugUnitTest`
Expected: BUILD SUCCESSFUL（基线 **302 例** = `src/test` 里 298 个 `@Test` + `DesignMarkdownThemeNightTest` 继承 `DesignMarkdownThemeTest` 的 4 例；+ 新增 3 例）

~~~bash
cd /home/lan/workspace/rust/simple-notice
git add client/android/app/src/main/java/com/notice/android/ui/SettingsRows.kt \
        client/android/app/src/main/java/com/notice/android/ui/SettingsAdapter.kt \
        client/android/app/src/main/java/com/notice/android/MainActivity.kt \
        client/android/app/src/test/java/com/notice/android/ui/SettingsRowsTest.kt \
        client/android/app/src/test/java/com/notice/android/ui/SettingsAdapterDispatchTest.kt
git commit -m "refactor(android): 设置页行模型抽成纯函数并去掉重复副标题(U2)"
~~~

---

### Task 2: 连接分组补说明 + hint 改示例值（spec U3）

**Files:**
- Create: `client/android/app/src/main/java/com/notice/android/ui/settings/ConnectionField.kt`
- Modify: `client/android/app/src/main/java/com/notice/android/MainActivity.kt`（`connectionRow` `862-874`、以及 `labeledEdit` 的**四处调用点** `563-570`；`labeledEdit` 本身 `818-834` **不改**）
- Test: `client/android/app/src/test/java/com/notice/android/ui/settings/ConnectionFieldTest.kt`

**Interfaces:**
- Produces: `enum class ConnectionField(val icon: String, val label: String, val desc: String, val hint: String) { BROKER, HTTP, TOKEN, TOPIC }`
- Consumes: 无（本任务独立）

- [ ] **Step 0: 先读现状**

读 `MainActivity.kt:562-572`（四个 `connectionRow` 调用与插入顺序）、`818-834`（`labeledEdit`）、`862-874`（`connectionRow`）。确认 `iconBox(...)` 与行距 `dp(...)` 的现有写法，接线时沿用。

- [ ] **Step 1: 写失败测试**

`app/src/test/java/com/notice/android/ui/settings/ConnectionFieldTest.kt`：

~~~kotlin
package com.notice.android.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ConnectionFieldTest {

    @Test
    fun descriptionsMatchSpec() {
        assertEquals("MQTT 接入地址,支持 tcp / tls / ws / wss", ConnectionField.BROKER.desc)
        assertEquals("历史补洞与消息内图片的 HTTP 基址", ConnectionField.HTTP.desc)
        assertEquals("broker 与 HTTP 接口共用的鉴权 token;留空回落 notice123", ConnectionField.TOKEN.desc)
        assertEquals("支持 #、+ 通配符", ConnectionField.TOPIC.desc)
    }

    @Test
    fun tokenHintStatesFallbackValue() {
        // U3 硬要求:说明里必须写明"留空回落 notice123"
        assertEquals("notice123", ConnectionField.TOKEN.hint)
        assertEquals(true, ConnectionField.TOKEN.desc.contains("notice123"))
    }

    @Test
    fun hintsAreExampleValues_notRepeatedLabels() {
        assertEquals("tcp://10.0.0.1:1883", ConnectionField.BROKER.hint)
        assertEquals("http://10.0.0.1:9090", ConnectionField.HTTP.hint)
        assertEquals("notice/#", ConnectionField.TOPIC.hint)
        ConnectionField.entries.forEach {
            assertNotEquals("hint 不得与 label 相同(" + it.name + ")", it.label, it.hint)
        }
    }

    @Test
    fun labelsStayShort() {
        assertEquals(listOf("Broker", "HTTP", "Token", "订阅主题"), ConnectionField.entries.map { it.label })
    }
}
~~~

- [ ] **Step 2: 跑测试确认失败**

Run: `cd client/android && ./gradlew testDebugUnitTest --tests 'com.notice.android.ui.settings.ConnectionFieldTest'`
Expected: 编译失败 —— `unresolved reference: ConnectionField`

- [ ] **Step 3: 实现**

`ui/settings/ConnectionField.kt`：

~~~kotlin
package com.notice.android.ui.settings

/**
 * 连接分组四个输入项的文案单一来源(U3)。
 *
 * - [desc] 显示在标签行**右侧**的灰字:讲清"这一项是什么",不重复标签,也不增行高;
 * - [hint] 是**示例值**,不是"XX 地址"这类与标签重复的话;Token 的 hint 即其回落值。
 *
 * 文案逐字取自 spec §3 U3 表格(每条都注明了语义来源),改动前请先改 spec。
 */
enum class ConnectionField(
    val icon: String,
    val label: String,
    val desc: String,
    val hint: String,
) {
    BROKER("🖥", "Broker", "MQTT 接入地址,支持 tcp / tls / ws / wss", "tcp://10.0.0.1:1883"),
    HTTP("🔌", "HTTP", "历史补洞与消息内图片的 HTTP 基址", "http://10.0.0.1:9090"),
    TOKEN("🔑", "Token", "broker 与 HTTP 接口共用的鉴权 token;留空回落 notice123", "notice123"),
    TOPIC("📡", "订阅主题", "支持 #、+ 通配符", "notice/#"),
}
~~~

- [ ] **Step 4: 跑测试确认通过**

Run: `cd client/android && ./gradlew testDebugUnitTest --tests 'com.notice.android.ui.settings.ConnectionFieldTest'`
Expected: PASS（4 例）

- [ ] **Step 5: 接线（标签行 = 标题 + 右侧灰字说明）**

`connectionRow` 改为接收 `ConnectionField`，标签行由「单个 TextView」改为「水平容器」：

~~~kotlin
    /** 连接组行: [图标盒] + [标签行(标题 + 右侧灰字说明) + 输入框]。U3:说明占用标签行右侧空白,不新增行高。 */
    private fun connectionRow(field: ConnectionField, edit: EditText): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            addView(iconBox(field.icon))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    addView(rowTitle(field.label))
                    addView(TextView(this@MainActivity).apply {
                        text = field.desc
                        textSize = 12f   // spec §3 U3 明写 12sp
                        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.textSecondary))
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        gravity = android.view.Gravity.END
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                            .apply { marginStart = dp(8) }
                    })
                })
                addView(edit)
            })
        }
~~~

四处调用点（`562-572`）改为：

~~~kotlin
            // 只改第一个实参(hint);第二个实参**原样保留**现有的 ifEmpty 默认值,别丢
            brokerInput = labeledEdit(ConnectionField.BROKER.hint, configStore.load().brokerUrl.ifEmpty { "tcp://127.0.0.1:9091" })
            addView(connectionRow(ConnectionField.BROKER, brokerInput))
            httpInput = labeledEdit(ConnectionField.HTTP.hint, configStore.load().httpUrl.ifEmpty { "http://127.0.0.1:9090" })
            addView(connectionRow(ConnectionField.HTTP, httpInput))
            tokenInput = labeledEdit(ConnectionField.TOKEN.hint, configStore.load().token)
            addView(connectionRow(ConnectionField.TOKEN, tokenInput))
            topicInput = labeledEdit(ConnectionField.TOPIC.hint, configStore.load().subscribeTopic)
            addView(connectionRow(ConnectionField.TOPIC, topicInput))
~~~

`labeledEdit` 的现有签名是 `(label: String, value: String): EditText`，其中**第一个参数进了 `hint`**（第二参是初始值）。本任务只动第一个实参（改成 `field.hint` 示例值），**第二参连同 `ifEmpty` 默认值一律原样保留**。

- [ ] **Step 6: 真机/模拟器目视确认一行不换行**

Run: `cd client/android && ./gradlew assembleDebug` 后安装，打开设置页连接分组
Expected: 四行的说明都在标签行右侧一行内显示；窄屏上被 ellipsize 截断而不是换成两行

- [ ] **Step 7: 全量单测 + 提交**

Run: `cd client/android && ./gradlew testDebugUnitTest`
Expected: BUILD SUCCESSFUL

~~~bash
cd /home/lan/workspace/rust/simple-notice
git add client/android/app/src/main/java/com/notice/android/ui/settings/ConnectionField.kt \
        client/android/app/src/main/java/com/notice/android/MainActivity.kt \
        client/android/app/src/test/java/com/notice/android/ui/settings/ConnectionFieldTest.kt
git commit -m "feat(android): 连接分组补说明并把 hint 改为示例值(U3)"
~~~

---

### Task 3: 覆盖层导航栈（spec U5-P2 第一步）

**Files:**
- Create: `client/android/app/src/main/java/com/notice/android/ui/OverlayStack.kt`
- Modify: `client/android/app/src/main/java/com/notice/android/MainActivity.kt`（`:251-267` 返回回调体、`:606-613` `ensureSettingsView` 补注册）。**注**：`openConversation` 的 ‹ 按钮（`:453` 内联 `onBack = { detailView.visibility = View.GONE }`）**本任务不改** —— Step 5 的可执行代码没有它，且当前改与不改行为等价；「‹ 是否应与系统返回键一致（先收起 transient 层）」作为 **Task 6 的实现决策**（见 ledger Ruling K）。
- Test: `client/android/app/src/test/java/com/notice/android/ui/OverlayStackTest.kt`

**Interfaces:**
- Produces: `class OverlayStack<T : Any>(isVisible: (T) -> Boolean, hide: (T) -> Unit)`，方法 `register(layer: T, afterHide: (T) -> Unit = {})`、`topMostVisible(): T?`、`handleBack(): Boolean`，属性 `var dismissTransient: (() -> Boolean)?`
- Produces: MainActivity 私有字段 `private val overlayStack = OverlayStack<View>(...)`（Task 4/6 复用）
- Consumes: 无

- [ ] **Step 0: 先读现状**

读 `MainActivity.kt` 的 `registerBackHandler()`（`:251-267`，现在是三支 `when`）、`bindViews()`（`:203`）、`ensureSettingsView()/showSettings()/hideSettings()/toggleSettings()`（`:606-634`）、`onCreate` 里 `padRoot(findViewById(R.id.root))`（`:172`）、`settingsView` 字段（`:126`）与 `activity_main.xml` 的 root 子 View 顺序（`:16` 主 LinearLayout、`:325-329` conversationDetail）。

**为什么先做这一步:** 现存的返回键分支是 `if (settingsView.visibility == VISIBLE) ... else if (detailView.visibility == VISIBLE) ...` —— 分支顺序与视觉层级**手工维持**，新增一层就要改返回逻辑（本轮审核已定位到该机制导致的错位 bug）。先抽出栈，再让消息详情入栈（Task 4），最后 U7 的 transient 层插到栈前（Task 6）。

- [ ] **Step 1: 写失败测试（纯 JVM，不依赖 Android）**

`app/src/test/java/com/notice/android/ui/OverlayStackTest.kt`：

~~~kotlin
package com.notice.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayStackTest {

    private class Layer(val name: String, var visible: Boolean = false)

    /** 注册顺序 = 视觉 z 序（后注册者在上）。 */
    private fun stackOf(vararg names: String): Pair<OverlayStack<Layer>, List<Layer>> {
        val layers = names.map { Layer(it) }
        val stack = OverlayStack<Layer>({ it.visible }, { it.visible = false })
        layers.forEach { stack.register(it) }
        return stack to layers
    }

    @Test
    fun noVisibleLayer_returnsFalse() {
        val (stack, _) = stackOf("settings", "detail")
        assertNull(stack.topMostVisible())
        assertFalse(stack.handleBack())
    }

    @Test
    fun hidesOnlyTopMostVisibleLayer() {
        val (stack, layers) = stackOf("settings", "detail")
        layers[0].visible = true
        layers[1].visible = true
        assertEquals(layers[1], stack.topMostVisible())

        assertTrue(stack.handleBack())
        assertFalse("高 z 层应被关闭", layers[1].visible)
        assertTrue("被压住的低 z 层必须保持不变", layers[0].visible)
    }

    @Test
    fun lowerLayerAloneIsClosed() {
        val (stack, layers) = stackOf("settings", "detail")
        layers[0].visible = true
        assertTrue(stack.handleBack())
        assertFalse(layers[0].visible)
    }

    @Test
    fun transientDismissWinsWhenItConsumes() {
        val (stack, layers) = stackOf("settings")
        layers[0].visible = true
        stack.dismissTransient = { true }          // 例如 U7 展开中的发送栏

        assertTrue(stack.handleBack())
        assertTrue("transient 消费后不得再关覆盖层", layers[0].visible)
    }

    @Test
    fun transientNotConsuming_fallsThroughToOverlay() {
        val (stack, layers) = stackOf("settings")
        layers[0].visible = true
        stack.dismissTransient = { false }

        assertTrue(stack.handleBack())
        assertFalse(layers[0].visible)
    }

    @Test
    fun afterHideRunsOnlyForTheClosedLayer() {
        val layers = listOf(Layer("settings"), Layer("detail"))
        var settingsRefreshed = 0
        var detailRefreshed = 0
        val stack = OverlayStack<Layer>({ it.visible }, { it.visible = false }).apply {
            register(layers[0]) { settingsRefreshed++ }
            register(layers[1]) { detailRefreshed++ }
        }
        layers[0].visible = true
        layers[1].visible = true                 // detail 在栈顶
        assertTrue(stack.handleBack())
        assertEquals("只应触发被关层(detail)的 afterHide", 1, detailRefreshed)
        assertEquals("被压住的 settings 不得触发 afterHide", 0, settingsRefreshed)
    }
}
~~~

- [ ] **Step 2: 跑测试确认失败**

Run: `cd client/android && ./gradlew testDebugUnitTest --tests 'com.notice.android.ui.OverlayStackTest'`
Expected: 编译失败 —— `unresolved reference: OverlayStack`

- [ ] **Step 3: 实现**

`ui/OverlayStack.kt`：

~~~kotlin
package com.notice.android.ui

/**
 * 覆盖层导航栈(U5-P2)。
 *
 * **背景(已定位的 bug)**:设置页 / 会话详情是 主界面根容器的子 View,靠 visibility 开合;
 * 消息详情原先走 Fragment 返回栈。两套机制各自处理返回键 ⇒ 当消息详情压住会话详情时,
 * 返回键先把**被盖住**的会话详情隐藏(屏幕无任何变化),要按两次才退回去。
 *
 * **设计**:按**视觉 z 序**注册(注册顺序 = 层级顺序),返回键只关**栈顶可见层**。
 * 新增一层只需 `register` 一次,**不需要修改返回逻辑** —— 这就是本任务的验收点。
 *
 * 泛型化只为让纯逻辑可在 JVM 上单测:生产侧用 `OverlayStack<View>`,测试用普通对象。
 */
class OverlayStack<T : Any>(
    private val isVisible: (T) -> Boolean,
    private val hide: (T) -> Unit,
) {
    private val entries = mutableListOf<Pair<T, (T) -> Unit>>()

    /**
     * transient 层(如 U7 展开中的发送栏):它不是覆盖层、不占栈,
     * 但返回键应**优先**收起它。返回 true 表示已消费。
     */
    var dismissTransient: (() -> Boolean)? = null

    /** 注册一层。注册顺序即视觉 z 序(先注册者在下)。[afterHide] 用于关闭时的附带动作(如刷新设置行)。 */
    fun register(layer: T, afterHide: (T) -> Unit = {}) {
        entries += layer to afterHide
    }

    /** 栈顶 = 最高 z 的**可见**层;没有则 null。 */
    fun topMostVisible(): T? = entries.lastOrNull { isVisible(it.first) }?.first

    /**
     * 处理返回键。顺序:transient → 覆盖层栈顶。
     * @return true 表示已消费(调用方不得再走默认行为)
     */
    fun handleBack(): Boolean {
        dismissTransient?.let { if (it()) return true }
        val top = entries.lastOrNull { isVisible(it.first) } ?: return false
        hide(top.first)
        top.second(top.first)
        return true
    }
}
~~~

- [ ] **Step 4: 跑测试确认通过**

Run: `cd client/android && ./gradlew testDebugUnitTest --tests 'com.notice.android.ui.OverlayStackTest'`
Expected: PASS（6 例）

- [ ] **Step 5: 接线 MainActivity（设置页 + 会话详情入栈）**

加字段（与 `settingsView`/`detailView` 同处）：

~~~kotlin
    /** U5-P2:覆盖层的 z 序即注册顺序(先注册者在下),返回键只关栈顶可见层。 */
    private val overlayStack = OverlayStack<View>(
        isVisible = { it.visibility == View.VISIBLE },
        hide = { it.visibility = View.GONE },
    )
~~~

**注意 `settingsView` 是懒加载的**（`lateinit`，只在 `ensureSettingsView()` 里创建），`onCreate` 阶段直接 `register(settingsView)` 会抛 `UninitializedPropertyAccessException`。因此分两处注册：

1. `detailView`（XML 里的子 View）在 `bindViews()`（`MainActivity:203`）之后注册，即紧接上面的字段与 `bindViews()` 调用；
2. `settingsView` 在 `ensureSettingsView()` 里**创建之后**注册（见下方代码）。

~~~kotlin
        // 注册顺序必须与真实 z 序一致(先注册 = 低 z)。
        // 实测 z 序:conversationDetail 是 activity_main.xml:325-329 的 XML 子 View(子 1),
        // 而 settingsView 由 ensureSettingsView() 追加到同一父容器(MainActivity:609)成为**子 2** ⇒ 设置页在会话详情之上。
        // 所以:先注册 detailView,再注册 settingsView。
        // 另:仓库里**没有** hideConversationDetail();关闭会话详情就是 detailView.visibility = GONE
        // (现在写在 openConversation 的 onBack 里,MainActivity:453),与 OverlayStack 的通用 hide 等价 ⇒ 这里不需要 afterHide。
        overlayStack.register(detailView) { }
~~~

把 `registerBackHandler()`（`206` 调用，`252-267` 实现）的回调体替换为：

实现保持**现有的匿名对象写法**（最小改动，不引入 KTX 尾随 lambda），只把 `when` 体换成栈：

~~~kotlin
    private fun registerBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // U5-P2:覆盖层栈统一处理(栈顶可见层);处理不了 ⇒ 禁用自身并重分发,走系统默认(退出 App)。
                // 重分发后必须重新启用,否则回调永久禁用 → 之后按返回直接退出应用。
                if (!overlayStack.handleBack()) {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })
    }
~~~

`ensureSettingsView()` 里创建之后补注册（这是 settingsView 唯一的注册点）：

~~~kotlin
    private fun ensureSettingsView() {
        if (!::settingsView.isInitialized) {
            settingsView = buildSettingsView()
            (detailView.parent as ViewGroup).addView(
                settingsView,
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )
            // U5-P2:设置页在会话详情之上(它是后加的子 View) ⇒ 最后注册 = 栈顶
            overlayStack.register(settingsView) { refreshSettingsRows() }
        }
    }
~~~

注意:此时**先不要**动消息详情(Fragment 尚在返回栈里)—— Task 4 再迁移。本步完成后，设置页/会话详情两层的返回顺序已由栈决定，行为应与现在一致。

- [ ] **Step 6: 全量单测 + 真机冒烟**

Run: `cd client/android && ./gradlew testDebugUnitTest`
Expected: BUILD SUCCESSFUL（302 + 3 + 4 + 6 = 315 例）

真机冒烟（模拟器亦可）：打开设置页 → 返回 → 回到列表；列表 → 会话详情 → 返回 → 回到列表。两步都必须**一次返回**生效。

~~~bash
cd /home/lan/workspace/rust/simple-notice
git add client/android/app/src/main/java/com/notice/android/ui/OverlayStack.kt \
        client/android/app/src/main/java/com/notice/android/MainActivity.kt \
        client/android/app/src/test/java/com/notice/android/ui/OverlayStackTest.kt
git commit -m "refactor(android): 抽出覆盖层导航栈,返回键只关栈顶可见层(U5-P2 第一步)"
~~~

---

### Task 4: 消息详情由 Fragment 改为覆盖层 View（spec U5-P2 第二步）

**Files:**
- Create: `client/android/app/src/main/java/com/notice/android/ui/MessageDetailView.kt`
- Modify: `client/android/app/src/main/java/com/notice/android/MainActivity.kt:463-474`（`openMessage` / `showList`）
- Modify: `client/android/app/src/main/res/layout/fragment_message_detail.xml:1-4`（头注释：不再由 Fragment 展示）
- Delete: `client/android/app/src/main/java/com/notice/android/ui/MessageDetailFragment.kt`
- Test: `client/android/app/src/test/java/com/notice/android/ui/WindowInsetPaddingTest.kt:111-123`（迁移）、新增 `.../ui/MessageDetailViewTest.kt`

**Interfaces:**
- Produces: `class MessageDetailView(context, attrs) : FrameLayout`；`fun bind(vm: NoticeViewModel?, onBack: () -> Unit, onReply: ((String, String) -> Unit)? = null)`；`fun show(id: String)`；`companion object { const val TAG = "MessageDetail" }`
- Consumes: `OverlayStack<View>`（Task 3）、`R.layout.fragment_message_detail`、`MessageSegmenter`、`MessageBodyView`、`AttachTrayView`、`SendToPicker`、`WindowInsetPadding`、`RelativeTime`、`Markdown`

**迁移后各层 z 序（注意两级父容器）**：
- `R.id.root` 内：`conversationDetail`（activity_main.xml:325-329，XML 子 1）→ `settingsView`（`ensureSettingsView()` 追加，子 2）⇒ **先注册 detail、后注册 settings**；
- 消息详情挂在 `android.R.id.content`，它是 `R.id.root` 的**容器** ⇒ 天然盖住 root 内所有覆盖层，注册在最后。

最终注册顺序 = `detailView → settingsView → messageOverlay`，与真实 z 序一致；返回键一次只关最上面那个可见层。

- [ ] **Step 1: 写失败测试**

`app/src/test/java/com/notice/android/ui/MessageDetailViewTest.kt`：

~~~kotlin
package com.notice.android.ui

import android.view.ViewGroup
import android.widget.TextView
import com.notice.android.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MessageDetailViewTest {

    private fun host() = Robolectric.buildActivity(LogsActivity::class.java).setup().get()

    /** 接线守卫:本页是 R.id.root 的兄弟,必须自己调 padRoot(原守卫针对 Fragment,迁移后针对本 View)。 */
    @Test
    fun padsItsOwnRoot() {
        val activity = host()
        val overlay = MessageDetailView(activity)
        activity.addContentView(
            overlay,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        ViewCompatDispatch.dispatchTopBottom(overlay, top = 126, bottom = 130)
        assertEquals("返回条必须让开状态栏/刘海", 126, overlay.paddingTop)
        assertEquals("回复栏必须让开导航栏", 130, overlay.paddingBottom)
    }

    /** 返回按钮必须走注入的 onBack(不再直连 MainActivity.showList)。 */
    @Test
    fun backButtonInvokesInjectedCallback() {
        var backed = 0
        val overlay = MessageDetailView(host())
        overlay.bind(null, onBack = { backed++ })
        overlay.findViewById<TextView>(R.id.detailMimeBack).performClick()
        assertEquals(1, backed)
    }
}
~~~

`ViewCompatDispatch` 是顺手加在测试源里的复用工具（把 `WindowInsetPaddingTest` 里私有的 insets+dispatch helper 抽出来）：

~~~kotlin
package com.notice.android.ui

import android.graphics.Insets
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/** 测试用:给某个 View 派发一组顶部/底部系统栏 inset。 */
object ViewCompatDispatch {
    fun dispatchTopBottom(view: View, top: Int, bottom: Int) {
        ViewCompat.dispatchApplyWindowInsets(
            view,
            WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, top, 0, bottom))
                .build(),
        )
    }
}
~~~

- [ ] **Step 2: 跑测试确认失败**

Run: `cd client/android && ./gradlew testDebugUnitTest --tests 'com.notice.android.ui.MessageDetailViewTest'`
Expected: 编译失败 —— `unresolved reference: MessageDetailView`

- [ ] **Step 3: 实现 MessageDetailView（逻辑自 Fragment 原样搬迁）**

~~~kotlin
package com.notice.android.ui

import android.content.Context
import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.notice.android.R
import com.notice.android.ui.markdown.MessageBodyView
import com.notice.android.ui.markdown.MessageSegmenter
import com.notice.android.util.NoticeLog

/**
 * 消息详情页 —— 原 MessageDetailFragment 迁移为**覆盖层 View**(U5-P2 第二步)。
 *
 * 迁移理由:返回顺序以前由「Fragment 返回栈」+「Activity 里手写的 if 顺序」两套机制拼成 ——
 * 消息详情压住会话详情时,返回键会先去隐藏**被盖住**的会话详情(屏幕无变化,要按两次)。
 * 现在本页与设置页/会话详情同为覆盖层,返回顺序统一由 [OverlayStack] 决定。
 *
 * 用 FrameLayout 承载:布局根是 match_parent 的 LinearLayout,直接作为子 View 挂载 ——
 * 既保留既有布局与全部 id(单测/Espresso 依赖),也不改动布局根结构。
 */
class MessageDetailView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    private var viewModel: NoticeViewModel? = null
    private var onBack: (() -> Unit)? = null
    private var onReply: ((String, String) -> Unit)? = null

    init {
        LayoutInflater.from(context).inflate(R.layout.fragment_message_detail, this, true)
        // 2026-09-23:本页挂在 android.R.id.content 下,是已加 insets padding 的 R.id.root 的**兄弟**,
        // 不继承安全区 ⇒ 必须自己接线,否则返回条压进状态栏/刘海、回复栏压进导航栏/键盘。
        // 非 edge-to-edge 机型 inset 已被 DecorView 消费 ⇒ 收到 0,严格 no-op(与主界面/日志页同款)。
        WindowInsetPadding.padRoot(this)
    }

    /** 注入依赖与返回动作(在 show 之前调用一次)。返回键**在这里**接线,不放在 show() 里 —— show() 在 vm 为 null 时会提前 return。 */
    fun bind(vm: NoticeViewModel?, onBack: () -> Unit, onReply: ((String, String) -> Unit)? = null) {
        this.viewModel = vm
        this.onBack = onBack
        this.onReply = onReply
        findViewById<TextView>(R.id.detailMimeBack).setOnClickListener { onBack?.invoke() }
    }

    /** 渲染指定消息。同一实例可反复调用(切换消息)。 */
    fun show(id: String) {
        val vm = viewModel ?: return
        val m = vm.messages.value.firstOrNull { it.id == id }

        findViewById<TextView>(R.id.detailMimeTitle).text = m?.title ?: "该消息已过期"
        findViewById<TextView>(R.id.detailMimeTopic).text = m?.topic ?: ""

        val bodyTv = findViewById<MessageBodyView>(R.id.detailMimeBody)
        bodyTv.bind(MessageSegmenter.split(Markdown.normalize(m?.content ?: ""))) { notice ->
            NoticeLog.i(TAG, "点击资源段: " + notice.url)
        }
        bodyTv.setCollapseToLines(0)          // 详情页不折叠

        findViewById<TextView>(R.id.detailMimeMeta).text = m?.let {
            "来源 " + (it.client?.ifEmpty { "-" } ?: "-") + " · " + RelativeTime.format(it.timestamp)
        } ?: ""
        // 返回键已在 bind() 里接线(见上),此处不再重复设置。

        // ---- 回复栏对齐主界面: + 托盘 + 发送目标行(默认 = 该消息 topic) ----
        val attachTray = findViewById<LinearLayout>(R.id.detailMimeAttachTray)
        if (attachTray.childCount == 0) {     // 同一实例复用时只填充一次,避免重复 addView
            attachTray.addView(
                AttachTrayView(context),
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        val targetRow = findViewById<TextView>(R.id.detailMimeTargetRow)
        var target = m?.topic ?: "notice"
        targetRow.text = renderTargetRow(target)
        // 附件入口已隐藏(2026-09-15 决策, AGENTS.md §11):detailMimeAddBtn 置 gone、托盘恒收起
        targetRow.setOnClickListener {
            SendToPicker.show(context, target, listOfNotNull(m?.topic, "notice", "notice/reply")) { tp ->
                target = tp
                targetRow.text = renderTargetRow(target)
            }
        }
        findViewById<View>(R.id.detailMimeSend).setOnClickListener {
            val input = findViewById<EditText>(R.id.detailMimeInput)
            val c = input.text.toString().trim()
            if (c.isNotEmpty() && m != null) {
                val reply = onReply
                if (reply != null) reply(target, c) else vm.sendTo(target, c)
                input.setText("")
            }
        }
    }

    /** 发送目标行 span 渲染(与 MainActivity/ConversationDetailView 一致)。 */
    private fun renderTargetRow(tp: String): SpannableString {
        val secondary = ContextCompat.getColor(context, R.color.textSecondary)
        val primary = ContextCompat.getColor(context, R.color.colorPrimary)
        val label = "发送到: "
        val chev = " ▾"
        val s = SpannableString(label + tp + chev)
        var start = label.length
        s.setSpan(ForegroundColorSpan(secondary), 0, start, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        s.setSpan(ForegroundColorSpan(primary), start, start + tp.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        s.setSpan(StyleSpan(Typeface.BOLD), start, start + tp.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        start += tp.length
        s.setSpan(ForegroundColorSpan(secondary), start, s.length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        return s
    }

    companion object {
        /** 日志 tag(音频/文件段点击)。 */
        const val TAG = "MessageDetail"
    }
}
~~~

- [ ] **Step 4: 跑测试确认通过**

Run: `cd client/android && ./gradlew testDebugUnitTest --tests 'com.notice.android.ui.MessageDetailViewTest'`
Expected: PASS（2 例）

- [ ] **Step 5: 迁移 WindowInsetPaddingTest 的旧 Fragment 用例**

`test/ui/WindowInsetPaddingTest.kt:111-123` 整段替换为：

~~~kotlin
    /** 接线守卫:详情页是 R.id.root 的兄弟(挂在 android.R.id.content),必须自己调 padRoot。 */
    @Test
    fun messageDetailViewWiresPaddingOnItsRoot() {
        val host = Robolectric.buildActivity(LogsActivity::class.java).setup().get()
        val overlay = MessageDetailView(host)
        host.addContentView(
            overlay,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        ViewCompatDispatch.dispatchTopBottom(overlay, top = 126, bottom = 130)
        assertEquals("MessageDetailView.init 必须调用 WindowInsetPadding.padRoot", 126, overlay.paddingTop)
        // 提示:该文件原本没有 `ViewGroup` 的 import,替换时补 import android.view.ViewGroup
        assertEquals(130, overlay.paddingBottom)
    }
~~~

`messageDetailRootGetsInsets`（102-109 行,直接 inflate 布局根）**保持不动** —— 它守的是布局本身,与呈现方式无关。

- [ ] **Step 6: 确认唯一失败点**

Run: `cd client/android && ./gradlew testDebugUnitTest`
Expected: BUILD FAILED —— `unresolved reference: MessageDetailFragment`（旧用例已改,生产代码仍在引用它）

- [ ] **Step 7: 接线 MainActivity 并删除 Fragment**

`MainActivity.kt:463-474` 改为：

~~~kotlin
    /** 消息详情覆盖层:懒创建一次,切消息时复用(与设置页/会话详情同构)。 */
    private var messageOverlay: MessageDetailView? = null

    private fun openMessage(id: String) {
        viewModel.openMessage(id)
        val overlay = messageOverlay ?: MessageDetailView(this).also { v ->
            v.bind(viewModel, onBack = { showList() })
            // ⚠ 必须挂到 **android.R.id.content**(即 Activity.addContentView),与旧 Fragment 的挂载点一致。
            // 不要挂到 R.id.root:root 已在 MainActivity:172 被 padRoot,
            // 而 MessageDetailView.init 里又自己 padRoot 了一次 ⇒ 真机上 inset 会**叠加两遍**
            // (Android 15+/16 返回条下移 2×topInset、回复栏上移 2×bottomInset)。
            // 同仓约定可作反证:ConversationDetailView 作为 R.id.root 子级**不**调 padRoot(client/AGENTS.md §11)。
            addContentView(
                v,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            overlayStack.register(v)      // 最后注册 ⇒ z 最高
            messageOverlay = v
        }
        overlay.show(id)
        overlay.visibility = View.VISIBLE
        overlay.bringToFront()            // 兜底:确保在设置页/会话详情之上
    }

    /** U5-P2:关掉栈顶覆盖层(消息详情 → 露出会话详情或列表)。名字沿用历史调用点。 */
    fun showList() {
        overlayStack.handleBack()
    }
~~~

同时给 `MainActivity` 补 `import com.notice.android.ui.MessageDetailView`(同包?**不是** —— MainActivity 在 `com.notice.android`,本 View 在 `com.notice.android.ui`),并删掉原来 `import com.notice.android.ui.MessageDetailFragment`。然后删除 `MessageDetailFragment.kt`，并清理只为它存在的 fragment 事务 import（若 `FragmentActivity` 仍被使用则保留）。同时把 `res/layout/fragment_message_detail.xml` 头注释里的「由 MessageDetailFragment 经 android.R.id.content 叠加展示」改为「由 MessageDetailView(覆盖层 View)承载」。

- [ ] **Step 8: 全量单测 + 真机验证两条返回路径**

Run: `cd client/android && ./gradlew testDebugUnitTest`
Expected: BUILD SUCCESSFUL（315 + 2 = 317 例）

真机/模拟器（**本任务的核心验收**）：
1. **会话式路径**：主界面(会话列表) → 点会话 → 会话详情 → 点消息 → 消息详情 → 按返回**一次** ⇒ 必须回到**会话详情**（不是"看起来没反应"）→ 再按返回 ⇒ 回到列表。
2. **单列表路径**：切单列表 → 点消息 → 消息详情 → 返回一次 ⇒ 回到列表。
3. 设置页 → 返回 ⇒ 回到列表；再按返回 ⇒ 退出 App（不得出现返回键永久失效）。

- [ ] **Step 9: 提交**

~~~bash
cd /home/lan/workspace/rust/simple-notice
git add client/android/app/src/main/java/com/notice/android/ui/MessageDetailView.kt \
        client/android/app/src/main/java/com/notice/android/MainActivity.kt \
        client/android/app/src/main/res/layout/fragment_message_detail.xml \
        client/android/app/src/test/java/com/notice/android/ui/MessageDetailViewTest.kt \
        client/android/app/src/test/java/com/notice/android/ui/ViewCompatDispatch.kt \
        client/android/app/src/test/java/com/notice/android/ui/WindowInsetPaddingTest.kt
git rm client/android/app/src/main/java/com/notice/android/ui/MessageDetailFragment.kt
git commit -m "refactor(android): 消息详情由 Fragment 改为覆盖层 View,返回键统一走覆盖层栈(U5-P2 第二步)"
~~~

---

### Task 5: 工具图标统一为矢量（spec U6）

**Files:**
- Create: `client/android/tools/gen-material-icons.sh`
- Create（脚本生成）: `client/android/app/src/main/res/drawable/ic_ms_*.xml`（17 个）
- Modify: `MainActivity.kt`（`iconBox` 签名、`connectionRow`、17 处点位）、`ui/SettingsRows.kt`、`ui/settings/ConnectionField.kt`、`ui/SettingsAdapter.kt`（icon 字段改 `\@DrawableRes Int` 并渲染 ImageView）
- Modify: `res/layout/activity_logs.xml:67,117,131,145`、`ui/LogsActivity.kt:84`
- Test: `client/android/app/src/test/java/com/notice/android/ui/IconWiringTest.kt`

**Interfaces:**
- Produces: `res/drawable/ic_ms_<name>.xml`（24dp、viewport 960×960、单灰填充、由调用方 tint）
- Produces: `SettingsRow.Segment/Action` 与 `ConnectionField` 的 `icon` 字段类型改为 `\@DrawableRes Int`
- Consumes: Task 1/2 建好的行模型

**图标映射（17 处点位 → 17 个图标；名字已实测全部 200 可取）**

| 点位 | 现 | 新资源 |
|---|---|---|
| 顶栏设置入口 `activity_main.xml:110-115` | ⚙ | `ic_ms_settings`（tint `colorPrimary`） |
| Broker `MainActivity.kt:564` | 🖥 | `ic_ms_dns` |
| HTTP `:566` | 🔌 | `ic_ms_public` |
| Token `:568` | 🔑 | `ic_ms_key` |
| 订阅主题 `:570` | 📡 | `ic_ms_podcasts` |
| 消息组织方式 `:645` | 🧩 | `ic_ms_view_list` |
| 主题 `:652` | 🎨 | `ic_ms_palette` |
| 自启引导 `:663` | ⚡ | `ic_ms_bolt` |
| 忽略电池优化 `:669` | 🔋 | `ic_ms_battery_full` |
| 清空全部消息 `:676` | 🗑 | `ic_ms_delete` |
| 运行日志 `:682` | 📄 | `ic_ms_description` |
| 消息通知 `:885` | 🔔 | `ic_ms_notifications` |
| 开机自动连接 `:920` | 🚀 | `ic_ms_rocket_launch` |
| 日志页·日期 `activity_logs.xml:67` + `LogsActivity.kt:84` | 📅 | `ic_ms_calendar_month` |
| 日志页·复制 `activity_logs.xml:117` | 📋 | `ic_ms_content_copy` |
| 日志页·分享 `activity_logs.xml:131` | 📤 | `ic_ms_share` |
| 日志页·清空 `activity_logs.xml:145` | 🗑 | `ic_ms_delete`（复用） |

（U7 的悬浮圆钮用 `ic_ms_chat_bubble`，在 Task 6 引入。）

- [ ] **Step 1: 写生成脚本并执行**

`client/android/tools/gen-material-icons.sh`：

~~~bash
#!/usr/bin/env bash
# 从 Material Symbols(Outlined) 生成 Android VectorDrawable(U6)。
# 用法: bash client/android/tools/gen-material-icons.sh
#
# 上游 SVG 的 viewBox 是 "0 -960 960 960"(y 全为负),故用 <group android:translateY="960">
# 平移到 VectorDrawable 的正坐标系;填充色固定为不透明黑,真实颜色由调用方 tint 决定
# —— 这也是必须用单色矢量的原因(emoji 无法 tint、且字形随 ROM 变)。
set -euo pipefail

BASE="https://raw.githubusercontent.com/google/material-design-icons/master/symbols/web"
OUT="$(cd "$(dirname "$0")/.." && pwd)/app/src/main/res/drawable"
ICONS=(settings dns public key podcasts view_list palette bolt battery_full delete description
       notifications rocket_launch calendar_month content_copy share chat_bubble)

# 固定到具体 commit,避免 master 漂移(上游改结构时静默产出错图标)。
# ⚠ 不要凭记忆写死哈希:实现时用下面这条命令取当前 master 的 sha,并把它填进 BASE。
#   git ls-remote https://github.com/google/material-design-icons master | cut -f1
BASE="https://raw.githubusercontent.com/google/material-design-icons/<实现时解析出的 sha>/symbols/web"
for name in "${ICONS[@]}"; do
  url="$BASE/$name/materialsymbolsoutlined/${name}_24px.svg"
  svg="$(curl -fsSL "$url")" || { echo "下载失败: $url" >&2; exit 1; }
  # 断言恰好 1 个 <path>:多 path 时 greedy sed 会静默只取最后一个
  cnt="$(printf '%s' "$svg" | grep -o '<path' | wc -l | tr -d ' ')"
  [ "$cnt" = "1" ] || { echo "$name 的 <path> 数量为 $cnt,非 1 ⇒ 脚本需适配" >&2; exit 1; }
  d="$(printf '%s' "$svg" | grep -o 'd="[^"]*"' | head -1 | sed 's/^d="//; s/"$//')"
  [ -n "$d" ] || { echo "pathData 解析失败: $name" >&2; exit 1; }
  cat > "$OUT/ic_ms_$name.xml" <<EOF
<?xml version="1.0" encoding="utf-8"?>
<!-- Material Symbols Outlined: $name (Apache-2.0, 署名见「关于」页)。由 tools/gen-material-icons.sh 生成, 勿手改。 -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="24dp"
    android:height="24dp"
    android:viewportWidth="960"
    android:viewportHeight="960">
  <group android:translateY="960">
    <path android:fillColor="#FF000000" android:pathData="$d"/>
  </group>
</vector>
EOF
  echo "生成 ic_ms_$name.xml"
done
~~~

Run: `bash client/android/tools/gen-material-icons.sh`
Expected: 逐行输出 `生成 ic_ms_xxx.xml` 共 17 行；任一 `curl` 404 或解析失败会非零退出

- [ ] **Step 2: 校验产物（AAPT2 能编译 + 数量准确）**

Run: `ls client/android/app/src/main/res/drawable/ic_ms_*.xml | wc -l`
Expected: `17`

Run: `cd client/android && ./gradlew processDebugResources`
Expected: BUILD SUCCESSFUL（AAPT2 通过 ⇒ 17 个矢量语法合法）

- [ ] **Step 3: 写守卫测试**

`app/src/test/java/com/notice/android/ui/IconWiringTest.kt`：

~~~kotlin
package com.notice.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * U6 守卫:
 *  1) 工具图标一律矢量 —— 相关源码/布局里不得再有 emoji;
 *  2) 被引用的图标资源必须真实存在且是矢量。
 * 会话头像(TopicEmoji)与附件托盘按 spec §1 非目标,不在扫描范围内。
 */
class IconWiringTest {

    /**
     * emoji 判定。**必须用 codePoints()**:`String.any{}` 迭代的是 UTF-16 码元,
     * 而 🧩(U+1F9E9)/🎨(U+1F3A8)/🔔(U+1F514) 等经代理对编码,码元是 0xD83E/0xD83C/0xD83D,
     * 永远落在 0x1F300+ 之外 ⇒ 用 any{} 会**漏掉它最该抓的那批**(实测确认为假阴性)。
     */
    private fun hasEmoji(text: String): Boolean =
        text.codePoints().anyMatch { v ->
            (v in 0x1F300..0x1FAFF) || (v in 0x2600..0x27BF) || (v in 0x2B00..0x2BFF)
        }

    private fun textOf(rel: String): String = locate(rel).readText()

    @Test
    fun noEmojiLeftInToolIconSources() {
        val files = listOf(
            "src/main/java/com/notice/android/MainActivity.kt",
            "src/main/java/com/notice/android/ui/SettingsRows.kt",
            "src/main/java/com/notice/android/ui/settings/ConnectionField.kt",
            "src/main/java/com/notice/android/ui/LogsActivity.kt",
            "src/main/res/layout/activity_main.xml",
            "src/main/res/layout/activity_logs.xml",
            "src/main/res/layout/view_conversation_detail.xml",
        )
        val offenders = files.filter { hasEmoji(textOf(it)) }
        assertEquals("这些文件仍含 emoji 工具图标: " + offenders, emptyList<String>(), offenders)
    }

    /**
     * 显式排除(按 spec §1 非目标裁定,不是漏扫):
     *  - `ui/TopicEmoji.kt`:会话头像,是**内容身份标识**不是工具图标;
     *  - `ui/AttachTrayView.kt` 与 `strings.xml` 的 `md_audio_label`/`md_file_label`(🎙/📄):附件托盘与消息内容标签;
     *  - `ui/SendToPicker.kt:80` 的 `✕`(U+2715):关闭按钮的字形符号(不是 emoji),且不在本测试扫描清单内。
     * 若将来要把它们也矢量化,先改 spec §1/§3 U6 的范围,再往 files 里加。
     */
    @Test
    fun excludedSourcesAreDocumented() {
        listOf("src/main/java/com/notice/android/ui/TopicEmoji.kt").forEach {
            assertTrue("非目标文件应存在(防止清单过期): " + it, locate(it).isFile)
        }
    }

    /** R9/spec §4:monochrome 层"接线"此前无正向断言 —— 删掉 <monochrome> 不会红。 */
    @Test
    fun bothMipmapsWireMonochromeLayer() {
        listOf("ic_launcher.xml", "ic_launcher_round.xml").forEach { n ->
            val t = textOf("src/main/res/mipmap-anydpi-v26/" + n)
            assertTrue(n + " 未挂 <monochrome> 层", t.contains("<monochrome"))
            assertTrue(n + " monochrome 未指向 ic_launcher_monochrome", t.contains("@drawable/ic_launcher_monochrome"))
        }
    }

    @Test
    fun everyMaterialIconIsAVector() {
        val names = listOf(
            "settings", "dns", "public", "key", "podcasts", "view_list", "palette", "bolt",
            "battery_full", "delete", "description", "notifications", "rocket_launch",
            "calendar_month", "content_copy", "share", "chat_bubble",
        )
        names.forEach { n ->
            val f = locate("src/main/res/drawable/ic_ms_" + n + ".xml")
            val t = f.readText()
            assertTrue("ic_ms_" + n + " 不是矢量", t.contains("<vector"))
            assertTrue("ic_ms_" + n + " 缺 viewport", t.contains("android:viewportWidth"))
            assertTrue("ic_ms_" + n + " 必须单色填充(否则无法 tint)", t.contains("fillColor=\"#FF000000\""))
        }
    }

    /** 单测 JVM 工作目录是模块目录(client/android/app)。 */
    private fun locate(rel: String): File {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            val f = File(dir, rel)
            if (f.isFile) return f
            dir = dir.parentFile
        }
        error("向上找不到 " + rel)
    }
}
~~~

- [ ] **Step 4: 跑测试确认失败（现在还是 emoji 与 String 型 icon）**

Run: `cd client/android && ./gradlew testDebugUnitTest --tests 'com.notice.android.ui.IconWiringTest'`
Expected: FAIL —— `noEmojiLeftInToolIconSources` 报出含 emoji 的文件列表

- [ ] **Step 5: 改 iconBox 与行模型为 @DrawableRes**

`MainActivity.iconBox` 由「emoji 文本盒」改为「矢量图标盒」：

~~~kotlin
    /** 30dp 圆角图标盒 + 18dp 单色矢量(U6)。图标色由 tint 决定,故素材必须是单色矢量。 */
    private fun iconBox(@DrawableRes icon: Int, tintRes: Int = R.color.textSecondary): View = LinearLayout(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(12) }
        gravity = android.view.Gravity.CENTER
        background = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            // 沿用现有 iconBox 的底色 token(仓库里**没有** surfaceVariant 这个色)
            setColor(ContextCompat.getColor(this@MainActivity, R.color.colorSoftbg))
        }
        addView(ImageView(this@MainActivity).apply {
            setImageResource(icon)
            imageTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(this@MainActivity, tintRes),
            )
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
        })
    }
~~~

`SettingsRow.Segment.icon` / `SettingsRow.Action.icon` 改为 `@DrawableRes val icon: Int = 0`；`SettingsAdapter` 里渲染图标的位置改为 `ImageView + setImageResource + imageTintList(textSecondary)`（仅有 `icon != 0` 时添加）。`ConnectionField.icon` 同样改为 `Int`，四行取值换成 `R.drawable.ic_ms_*`。`SettingsRows` 的两行 icon 换成 `R.drawable.ic_ms_view_list` / `ic_ms_palette`，设备组五条换成对应资源，Info 行不加图标。

**顶栏设置入口是 XML（不是 `iconBox`）**：`activity_main.xml:105-116` 现在是 `TextView` + `android:text="⚙"`，改为 ImageView。⚠ **同时必须改字段类型**：`MainActivity.kt:115` 现在是 `private lateinit var settingsBtn: TextView`，XML 换成 `<ImageView>` 后 `findViewById<TextView>` 会在 `bindViews()` 抛 `ClassCastException`（App 启动即崩）⇒ 改成 `private lateinit var settingsBtn: ImageView` 并补 `import android.widget.ImageView`。注意 `activity_main.xml` 根（FrameLayout，:11）**只声明了 `xmlns:android`**，用 `app:tint` 前必须先补 `xmlns:app="http://schemas.android.com/apk/res-auto"`；原来给这个 chip 的圆角底色（注释里写「34dp 圆角 10dp colorSoftbg 底」）**原样保留**（若有 `android:background` 就留着，若在代码里设就继续在代码里设）：

~~~xml
        <!-- 设置入口: 34dp 圆角 chip + 18dp 单色矢量(U6, tint colorPrimary) -->
        <ImageView
            android:id="@+id/settingsBtn"
            android:layout_width="34dp"
            android:layout_height="34dp"
            android:layout_marginStart="@dimen/spacing_s"
            android:contentDescription="@string/settings_entry"
            android:padding="8dp"
            android:src="@drawable/ic_ms_settings"
            app:tint="@color/colorPrimary" />
~~~

（`@string/settings_entry` 是**本计划新增**的无障碍文案(spec §3 U6 只规定图标形态、没规定 contentDescription),因此要在 `res/values/strings.xml` 里补一行 `<string name="settings_entry">设置</string>`,并把 `res/values/strings.xml` 加进 Step 9 的 `git add`(否则 AAPT 报 `resource string/settings_entry not found`)。）

然后按上表替换其余 16 处点位（`MainActivity.kt` 的 `iconBox("…")` / `connectionRow(...)` 实参、`addView(iconBox(...))`）。`SettingsRows.kt` / `ConnectionField.kt` 改用 `R.drawable.*` 后记得补 `import com.notice.android.R`；`MainActivity` 补 `import android.widget.ImageView` 与 `import androidx.annotation.DrawableRes`；`SettingsAdapter` 补 `import android.widget.ImageView`（它现在只 import 了 LinearLayout/TextView）。

- [ ] **Step 5.5: 清掉源码/布局注释里的 emoji（否则守卫用例仍会红）**

`IconWiringTest` 读的是**整份文件**（含注释），下面这些注释里的 emoji 一样会被判失败，逐个改掉：

| 位置 | 现状 | 改为 |
|---|---|---|
| `MainActivity.kt:111` | `// ---- V1 顶栏视觉:…设置入口 ⚙️ ----` | `…设置入口(矢量 ic_ms_settings) ----` |
| `MainActivity.kt:300` | `…、⚙(34dp 圆角 10dp)、` | `…、(内部为 ic_ms_settings 的 ImageView 34dp 圆角 10dp)、` |
| `MainActivity.kt:398` | `// V1 布局内置设置入口 ⚙️(顶栏, …)` | `…设置入口 ic_ms_settings(顶栏, …)` |
| `MainActivity.kt:877` | `* G6 通知开关行: [🔔] + …` | `* G6 通知开关行: [ic_ms_notifications] + …` |
| `activity_main.xml:22` | 头注释里的 `设置 ⚙️` | `设置(ic_ms_settings)` |
| `activity_logs.xml:3`/`:5` | 头注释里的 `📅`/`📋`/`📤`/`🗑` | 写成资源名(`ic_ms_calendar_month` 等) |

- [ ] **Step 6: 日志页四个 emoji 换矢量**

`activity_logs.xml:117/131/145` 三个按钮：去掉文案里的 emoji，改为 `android:drawableStart="@drawable/ic_ms_content_copy"` 等，**加 `android:drawablePadding="6dp"`**（否则图标贴字），并加 `android:drawableTint="@color/textSecondary"`（该属性 API 23+ 即可用，minSdk=29 ⇒ 无需回落写法）。

`activity_logs.xml:67` 的日期 chip 与 `LogsActivity.kt:84` 的拼接：

~~~kotlin
        // 注意:LogsActivity 里**没有** dp() helper、也没有 ContextCompat 的 import,
        // 这里就地换算并写全限定名(或给该文件补 private fun dp + import)。
        daysChip.text = range.label + " ▾"
        daysChip.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_ms_calendar_month, 0, 0, 0)
        daysChip.compoundDrawablePadding = (6 * resources.displayMetrics.density).toInt()
        daysChip.compoundDrawableTintList =
            android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(this, R.color.textSecondary),
            )
~~~

- [ ] **Step 7: 跑测试确认通过**

Run: `cd client/android && ./gradlew testDebugUnitTest --tests 'com.notice.android.ui.IconWiringTest'`
Expected: PASS（2 例）

- [ ] **Step 8: 全量单测 + 真机目视**

Run: `cd client/android && ./gradlew testDebugUnitTest`
Expected: BUILD SUCCESSFUL（317 + 2 = 319 例）

真机：设置页四组、顶栏设置入口、日志页四个入口（日期/复制/分享/清空）以及设置页的两条（消息通知 🔔 `:885`、开机自动连接 🚀 `:920`）—— 全部为 18dp 单色矢量、跟随主题色；**深色模式**下对比度可读。（主界面顶栏没有通知图标，别去找。）

- [ ] **Step 9: 提交**

~~~bash
cd /home/lan/workspace/rust/simple-notice
git add client/android/tools/gen-material-icons.sh client/android/app/src/main/res/drawable/ic_ms_*.xml
git add client/android/app/src/main/java/com/notice/android client/android/app/src/main/res/layout
git add client/android/app/src/test/java/com/notice/android/ui/IconWiringTest.kt
git commit -m "feat(android): 工具图标统一为单色矢量(Material Symbols Outlined, U6)"
~~~

---

### Task 6: 发送栏展开/收起（spec U7）

**Files:**
- Create: `ui/ComposerController.kt`、`ui/ComposerControllerTest.kt`
- Modify: `res/layout/activity_main.xml`（发送区加抓手条 + 悬浮圆钮）、`res/layout/view_conversation_detail.xml`（同）、`res/layout/fragment_message_detail.xml`（**不加**圆钮：消息详情常驻）
- Modify: `MainActivity.kt`（`:324` 现有 `mainSendBar.visibility` 逻辑改为走状态机、FAB/抓手接线、列表空白收起、`overlayStack.dismissTransient`、`openConversation` 里补 CONV 初态）、`ui/ConversationDetailView.kt:79-95`（`onSend` 带回执）、`ui/MessageDetailView.kt`（成功才清空）
- Modify: `androidTest/java/com/notice/android/UiInteractionTest.kt:76,78,85-88`

**Interfaces:**
- Produces: `class ComposerController(initialExpanded: Boolean = false)`，含 `val expanded: Boolean`、`var draft: String`、`var target: String`、`fun expand()`、`fun collapseByGrabber(): Boolean`、`fun collapseByEmptyTap(): Boolean`、`fun collapseByBack(): Boolean`、`fun onSendResult(success: Boolean): Boolean`
- Produces: `ConversationDetailView.load(topic, onBack, onSend: (content: String, target: String, onResult: (Boolean) -> Unit) -> Unit, onOpenMessage)`（**签名变更**）
- Consumes: `OverlayStack.dismissTransient`（Task 3 预留的 transient 钩子）

**硬约束（spec §3 U7）**：点圆钮只展开、**不弹键盘**；收起路径 = 抓手条 / 返回键 / 点列表空白 / 发送成功；**发送失败保持展开**；**草稿与「发送到」目标绝不因收起而清空**；滚动**不**触发收起；消息详情**常驻不参与**收起。

- [ ] **Step 1: 写失败测试（纯 JVM）**

`app/src/test/java/com/notice/android/ui/ComposerControllerTest.kt`：

~~~kotlin
package com.notice.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerControllerTest {

    @Test
    fun expandKeepsDraftAndTarget() {
        val c = ComposerController()
        c.draft = "半句话"
        c.target = "notice/reply"
        c.expand()
        assertTrue(c.expanded)
        assertEquals("展开不得清草稿", "半句话", c.draft)
        assertEquals("notice/reply", c.target)
    }

    @Test
    fun everyCollapsePathWorksAndKeepsDraft() {
        listOf<(ComposerController) -> Boolean>(
            { it.collapseByGrabber() },
            { it.collapseByEmptyTap() },
            { it.collapseByBack() },
        ).forEachIndexed { i, collapse ->
            val c = ComposerController()
            c.draft = "草稿$i"
            c.target = "notice/foo"
            c.expand()
            assertTrue("第 $i 条收起路径应生效", collapse(c))
            assertFalse(c.expanded)
            assertEquals("收起不得清草稿(第 $i 条路径)", "草稿$i", c.draft)
            assertEquals("notice/foo", c.target)
        }
    }

    @Test
    fun collapseWhenAlreadyCollapsed_doesNotConsumeBack() {
        val c = ComposerController()
        assertFalse("未展开时返回键不得被消费", c.collapseByBack())
    }

    @Test
    fun sendFailureKeepsExpandedAndDraft() {
        val c = ComposerController()
        c.draft = "会失败的"
        c.expand()
        assertFalse(c.onSendResult(success = false))
        assertTrue("失败必须保持展开", c.expanded)
        assertEquals("失败必须保留草稿", "会失败的", c.draft)
    }

    @Test
    fun sendSuccessCollapsesAndClearsDraft() {
        val c = ComposerController()
        c.draft = "会成功的"
        c.expand()
        assertTrue(c.onSendResult(success = true))
        assertFalse(c.expanded)
        assertEquals("", c.draft)
    }

    @Test
    fun transientHookConsumesBackOnlyWhenExpanded() {
        val c = ComposerController()
        assertFalse(c.collapseByBack())
        c.expand()
        assertTrue(c.collapseByBack())
    }
}
~~~

- [ ] **Step 2: 跑测试确认失败**

Run: `cd client/android && ./gradlew testDebugUnitTest --tests 'com.notice.android.ui.ComposerControllerTest'`
Expected: 编译失败 —— `unresolved reference: ComposerController`

- [ ] **Step 3: 实现状态机**

`ui/ComposerController.kt`：

~~~kotlin
package com.notice.android.ui

/**
 * 发送栏展开/收起状态机(U7)。
 *
 * 只放**可测的语义**;键盘是否弹出、动画、视图层级一律不在这里(由视图层决定)。
 * 三条不变量(全部有守卫用例):
 *  1) 收起**绝不**清空 [draft] 与 [target];
 *  2) 发送**成功**才收起并清空;失败保持原样;
 *  3) 未展开时各收起路径返回 false(返回键不被消费,继续走覆盖层栈/默认行为)。
 */
class ComposerController(initialExpanded: Boolean = false) {

    var expanded: Boolean = initialExpanded
        private set
    var draft: String = ""
    var target: String = "notice"

    /** 点悬浮圆钮:只展开。**不弹键盘**(视图层不得在此调用 requestFocus/showSoftInput)。 */
    fun expand() {
        expanded = true
    }

    fun collapseByGrabber(): Boolean = collapse()
    fun collapseByEmptyTap(): Boolean = collapse()

    /** 返回键路径;未展开时返回 false,好让 [OverlayStack] 继续处理。 */
    fun collapseByBack(): Boolean = collapse()

    /**
     * 发送结果回调。
     * @return true 表示已收起(成功)
     */
    fun onSendResult(success: Boolean): Boolean {
        if (!success) return false
        draft = ""
        expanded = false
        return true
    }

    private fun collapse(): Boolean {
        if (!expanded) return false
        expanded = false
        return true
    }
}
~~~

- [ ] **Step 4: 跑测试确认通过**

Run: `cd client/android && ./gradlew testDebugUnitTest --tests 'com.notice.android.ui.ComposerControllerTest'`
Expected: PASS（6 例）

- [ ] **Step 5: 布局加抓手条 + 悬浮圆钮**

先在 `res/values/dimens.xml` 加 `composer_fab = 50dp`、`composer_fab_icon = 22dp`、`composer_grabber_h = 4dp`，在 `res/values/strings.xml` 加 `composer_expand = 展开发送栏`（Global Constraints 要求尺寸/文案走资源）。

**主界面** `activity_main.xml`：发送区（`mainSendBar`）顶部加抓手条 + 根 FrameLayout 右下角加圆钮：

~~~xml
    <!-- U7:收起态入口。50dp 圆钮,灰底 + 蓝色气泡矢量;点它只展开、不弹键盘。 -->
    <ImageView
        android:id="@+id/composerFab"
        android:layout_width="50dp"
        android:layout_height="50dp"
        android:layout_gravity="bottom|end"
        android:layout_marginEnd="@dimen/spacing_m"
        android:layout_marginBottom="@dimen/spacing_m"
        android:background="@drawable/bg_composer_fab"
        android:contentDescription="@string/composer_expand"
        android:padding="14dp"
        android:src="@drawable/ic_ms_chat_bubble"
        app:tint="@color/colorPrimary" />
~~~

~~~xml
    <!-- 主界面抓手条(收起入口之一) -->
    <View
        android:id="@+id/composerGrabber"
        android:layout_width="36dp"
        android:layout_height="@dimen/composer_grabber_h"
        android:layout_gravity="top|center_horizontal"
        android:layout_marginTop="6dp"
        android:background="@drawable/bg_composer_grabber" />
~~~

**会话详情** `view_conversation_detail.xml`：它的根是**纵向 LinearLayout**（:1-4），`layout_gravity="bottom|end"` 在里面**不生效**（圆钮会变成最后一行、占 50dp 且不覆盖列表，「省 ≈98dp」缩水到 ≈48dp）⇒ 必须把整份内容包进一个 `FrameLayout`，圆钮作为该 FrameLayout 的最后一个子 View。发送区容器加 `android:id="@+id/convSendBar"`，抓手条 id 用 `@+id/convComposerGrabber`、圆钮 id 用 `@+id/convComposerFab`（XML 与主界面同款，只换 id 与根父容器）。**该布局根要补 `xmlns:app`**（整个 `res/layout/` 目前都没声明，而这里要用 `app:tint`）。

`bg_composer_fab`（oval，填充 **`@color/colorSoftbg`** —— 仓库里没有 `surfaceVariant`，用现有 `iconBox` 同款底色，`elevation` 8dp）与 `bg_composer_grabber`（圆角 2dp，`@color/textSecondary` 半透明）两个 drawable 新建。**消息详情布局不加圆钮**。

- [ ] **Step 6: 接线视图层**

`MainActivity.kt`：加 `private val composer = ComposerController()`（主界面）与 `private val convComposer = ComposerController()`（会话详情；两个界面各自独立，切换时草稿不互相污染）。要点：

~~~kotlin
        // 1) 点圆钮:只展开,不弹键盘
        findViewById<View>(R.id.composerFab).setOnClickListener {
            composer.expand()
            applyComposerState(expandedTarget = MAIN)
        }
        // 2) 抓手条:收起
        findViewById<View>(R.id.composerGrabber).setOnClickListener {
            composer.collapseByGrabber()
            applyComposerState(expandedTarget = MAIN)
        }
        // 3) 返回键:transient 层优先(Task 3 预留的钩子)。
        //    两个界面各持一个 controller,**必须按屏幕分别收起并各自刷新视图**:
        //    若统一按 MAIN 刷新,会话详情按返回后 convComposer 已收起但 convSendBar 仍可见(屏幕没反应)。
        //    也不可用 `or`:Kotlin 的 or 不短路,且会让不可见屏幕的 controller 吃掉返回键。
        overlayStack.dismissTransient = {
            when {
                composer.expanded -> { composer.collapseByBack(); applyComposerState(MAIN); true }
                convComposer.expanded -> { convComposer.collapseByBack(); applyComposerState(CONV); true }
                else -> false
            }
        }
        // 4) 点列表空白收起。不能挂根容器的 OnClickListener:RecyclerView 有 LayoutManager 时会消费
        //    列表区域内的 ACTION_DOWN(为了滚动),根容器收不到。改挂在 RecyclerView 上,并判定「没命中任何 item」。
        listView.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                if (e.action == MotionEvent.ACTION_UP && composer.expanded &&
                    rv.findChildViewUnder(e.x, e.y) == null
                ) {
                    composer.collapseByEmptyTap()
                    applyComposerState(MAIN)
                }
                return false
            }
        })
        // 5) 滚动不收起 —— 明确不放 OnScrollListener 里的收起逻辑
~~~

`applyComposerState()` 的**完整实现**（注意 `MAIN` / `CONV` 两个界面各自的视图与 controller；发送输入框沿用发送栏子树里既有的那个 EditText）：

~~~kotlin
    private enum class ComposerScreen { MAIN, CONV }

    /** U7:把状态机落到视图。**严禁**在这里调用 requestFocus()/showSoftInput() —— 那会让「点圆钮」弹出键盘。 */
    private fun applyComposerState(expandedTarget: ComposerScreen) {
        when (expandedTarget) {
            ComposerScreen.MAIN -> {
                mainSendBar.visibility = if (composer.expanded) View.VISIBLE else View.GONE
                findViewById<View>(R.id.composerFab).visibility = if (composer.expanded) View.GONE else View.VISIBLE
                val input = mainSendBar.findViewById<EditText>(R.id.contentInput)
                if (composer.expanded) input.setText(composer.draft) else composer.draft = input.text.toString()
            }
            ComposerScreen.CONV -> {
                val bar = detailView.findViewById<View>(R.id.convSendBar)
                bar.visibility = if (convComposer.expanded) View.VISIBLE else View.GONE
                detailView.findViewById<View>(R.id.convComposerFab).visibility =
                    if (convComposer.expanded) View.GONE else View.VISIBLE
                // 与 MAIN 同款地读写草稿(输入框是会话详情发送栏里既有的那个)
                val input = detailView.findViewById<EditText>(R.id.detailInput)
                if (convComposer.expanded) input.setText(convComposer.draft)
                else convComposer.draft = input.text.toString()
            }
        }
    }
~~~

发送栏输入框就是既有的 `R.id.contentInput`（`activity_main.xml:290`，全布局唯一的 EditText）—— 用 `mainSendBar.findViewById<EditText>(R.id.contentInput)` 取，**不新增字段**。`convSendBar` / `convComposerFab` 是 Task 6 Step 5 在 `view_conversation_detail.xml` 里新加的 id。

`onSendResult` 接线（**两块屏幕都要接**，否则会话详情「发送成功才收起」不会发生）：

~~~kotlin
            onSend = { content, target, onResult ->
                viewModel.sendToWithFeedback(target, content) { r ->
                    if (r.isSuccess) {
                        convComposer.onSendResult(true)      // 成功 → 收起 + 清草稿
                        applyComposerState(CONV)
                    }
                    onResult(r.isSuccess)                    // 视图层据此决定是否清输入框
                }
            }
~~~

主界面同理：成功 → `composer.onSendResult(true)` 后 `applyComposerState(MAIN)`；**失败 → 只提示，不动状态、不清输入**。

- [ ] **Step 6.2: 补会话详情圆钮/抓手的点击接线**

上面 #1/#2 只接了主界面；会话详情必须同样接，否则它的发送栏永远打不开：

~~~kotlin
        detailView.findViewById<View>(R.id.convComposerFab).setOnClickListener {
            convComposer.expand()
            applyComposerState(CONV)          // 只展开,不 requestFocus/showSoftInput
        }
        detailView.findViewById<View>(R.id.convComposerGrabber).setOnClickListener {
            convComposer.collapseByGrabber()
            applyComposerState(CONV)
        }
~~~

另外：`openConversation()` 与隐藏会话详情时把**另一屏**的 controller reset 掉（`composer = ComposerController()` 或加 `fun reset()`），避免不可见屏幕的展开态跨屏吃掉返回键。

- [ ] **Step 6.5: 让「默认收起」真的成立**

现状 `MainActivity.kt:324` 是 `mainSendBar.visibility = if (org == Organize.FLAT) View.VISIBLE else View.GONE`（单列表自动展开），而 `activity_main.xml:214-219` 的 `mainSendBar` 没有 `android:visibility="gone"`。必须改：

1. `activity_main.xml` 的 `mainSendBar` 加 `android:visibility="gone"`；
2. `:324` 那行删掉可见性逻辑，改为在组织方式 collect 之后调 `applyComposerState(MAIN)`；
3. `onCreate` 末尾（`bindViews()` 之后）调一次 `applyComposerState(MAIN)` 与 `applyComposerState(CONV)`，让圆钮成为初态；
4. 会话详情在 `openConversation()` 里也调一次 `applyComposerState(CONV)`（每次进入都是收起态）。

- [ ] **Step 7: ConversationDetailView 的 onSend 带发送回执**

`ui/ConversationDetailView.kt:79-95` 的 `load` 签名改为：

~~~kotlin
    fun load(
        topic: String,
        onBack: () -> Unit,
        onSend: (content: String, target: String, onResult: (Boolean) -> Unit) -> Unit,
        onOpenMessage: (String) -> Unit,
    ) {
~~~

点击发送（现 87 行）改为「先提交、按结果再清空」：

~~~kotlin
            input.text.toString().trim().takeIf { it.isNotEmpty() }?.let { content ->
                onSend(content, currentTarget) { ok -> if (ok) input.setText("") }
            }
~~~

`MainActivity.kt:454` 的调用点改为把 `viewModel.sendToWithFeedback` 的成功结果透传：

~~~kotlin
            onSend = { content, target, onResult ->
                // sendToWithFeedback 的回调形参是 (Result<Unit>) -> Unit,
                // 而这里的 onResult 是 (Boolean) -> Unit ⇒ 必须取 isSuccess(照抄 ok 会编译失败)。
                viewModel.sendToWithFeedback(target, content) { r -> onResult(r.isSuccess) }
            },
~~~

（`sendToWithFeedback` 的实际签名以仓库现状为准；若其回调语义不是「成功」而是「已入队」，则按 spec 口径以「入队成功」作为收起条件，并在提交信息里写明。）

- [ ] **Step 8: 消息详情改为「成功才清空」**

`ui/MessageDetailView.kt` 的发送点击现在是无条件清空（Task 4 从 Fragment 原样搬来）。该 View **没有回执通道**（`onReply: ((String,String)->Unit)?` 只传内容），所以要么改成下面这样直接用 VM 的带反馈接口，要么把 `onReply` 扩成带回执并在 `openMessage` 的 `bind` 同步：

~~~kotlin
        findViewById<View>(R.id.detailMimeSend).setOnClickListener {
            val input = findViewById<EditText>(R.id.detailMimeInput)
            val c = input.text.toString().trim()
            if (c.isNotEmpty() && m != null) {
                vm.sendToWithFeedback(target, c) { r -> if (r.isSuccess) input.setText("") }
            }
        }
~~~

消息详情的发送栏**保持常驻**，不参与收起。

- [ ] **Step 9: 更新设备用例（androidTest）**

`androidTest/UiInteractionTest.kt:76,78,85-88`：先点 `composerFab` 展开，再断言发送栏可见与输入；补一条「点圆钮后键盘未弹出」的断言（Espresso 不会自动同步 IME，要显式等待）：

~~~kotlin
        // 展开后断言 IME 未可见(给系统一点时间弹出,真弹了就会失败)
        SystemClock.sleep(400)
        val insets = ViewCompat.getRootWindowInsets(activity.window.decorView)!!
        assertFalse("点圆钮不得弹出键盘", insets.isVisible(WindowInsetsCompat.Type.ime()))
~~~

- [ ] **Step 10: 全量单测 + 真机逐条验收**

Run: `cd client/android && ./gradlew testDebugUnitTest`
Expected: BUILD SUCCESSFUL（319 + 6 = 325 例）

真机逐条（spec §8 验收 6）：
1. 主界面/会话详情默认收起，只剩右下圆钮；点圆钮展开且**不弹键盘**；
2. 抓手条 / 返回键 / 点列表空白 / 发送成功 四条路径都能收起；
3. **发送失败仍展开且草稿还在**（断网发送）；
4. 展开→输入→收起→再展开：草稿与「发送到」目标都**没丢**；
5. 滚动列表**不会**收起；
6. 消息详情发送栏**常驻**。

- [ ] **Step 11: 提交**

~~~bash
cd /home/lan/workspace/rust/simple-notice
git add client/android/app/src/main/java/com/notice/android client/android/app/src/main/res
git add client/android/app/src/test/java/com/notice/android/ui/ComposerControllerTest.kt
git commit -m "feat(android): 发送栏收起为右下圆钮,草稿与目标不丢(U7)"
~~~

---

### Task 7: 「关于」页与构建期依赖清单（spec U4）

**Files:**
- Create: `ui/about/AboutNotices.kt`（纯函数）、`ui/AboutActivity.kt`、`res/layout/activity_about.xml`、`res/raw/notice_license.txt`、`res/raw/about_manual_notices.txt`
- Modify: `app/build.gradle.kts`（`generateThirdPartyNotices` 任务 + assets 接线）、`AndroidManifest.xml`（注册 Activity）、`MainActivity.kt` / `ui/SettingsRows.kt`（设备组下方加「关于」组）
- Test: `app/src/test/java/com/notice/android/ui/about/AboutNoticesTest.kt`

**Interfaces:**
- Produces: `data class ThirdPartyNotice(val name: String, val version: String, val license: String)`；`object AboutNotices { fun parse(text: String): List<ThirdPartyNotice>; fun render(list: List<ThirdPartyNotice>): String; val MANUAL_ATTRIBUTIONS: List<String> }`
- Consumes: `BuildConfig.VERSION_NAME` / `VERSION_CODE`（`buildConfig = true` 已在 `app/build.gradle.kts:95` 开启）

- [ ] **Step 1: 写失败测试**

`app/src/test/java/com/notice/android/ui/about/AboutNoticesTest.kt`：

~~~kotlin
package com.notice.android.ui.about

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AboutNoticesTest {

    @Test
    fun parsesGroupedNotices() {
        val text = """
            androidx.fragment:fragment:1.5.4
              license: The Apache Software License, Version 2.0
            com.squareup.okio:okio:3.6.0
              license: 见项目主页
        """.trimIndent()
        val list = AboutNotices.parse(text)
        assertEquals(2, list.size)
        assertEquals("androidx.fragment:fragment", list[0].name)
        assertEquals("1.5.4", list[0].version)
        assertEquals("The Apache Software License, Version 2.0", list[0].license)
        assertEquals("见项目主页", list[1].license)
    }

    @Test
    fun renderIsStableAndSorted() {
        val list = listOf(
            ThirdPartyNotice("b:b", "2", "MIT"),
            ThirdPartyNotice("a:a", "1", "Apache-2.0"),
        )
        val out = AboutNotices.render(list)
        assertTrue(out.indexOf("a:a") < out.indexOf("b:b"))
    }

    @Test
    fun manualAttributionsCoverBundledAssets() {
        // spec U6 要求:Material Symbols 需在「关于」页署名;U1 的图标为自绘矢量,不额外署名。
        assertTrue(
            AboutNotices.MANUAL_ATTRIBUTIONS.any {
                it.contains("Material Symbols") && it.contains("Apache License 2.0")
            },
        )
    }
}
~~~

- [ ] **Step 2: 跑测试确认失败**

Run: `cd client/android && ./gradlew testDebugUnitTest --tests 'com.notice.android.ui.about.AboutNoticesTest'`
Expected: 编译失败 —— `unresolved reference: AboutNotices`

- [ ] **Step 3: 实现纯函数层**

`ui/about/AboutNotices.kt`：

~~~kotlin
package com.notice.android.ui.about

/** 第三方依赖条目(构建期生成,见 app/build.gradle.kts 的 generateThirdPartyNotices)。 */
data class ThirdPartyNotice(val name: String, val version: String, val license: String)

/**
 * 「关于」页里的依赖/许可文本处理(U4)。
 *
 * 生成格式(每两条一行,便于人读与测试):
 *   group:artifact:version
 *     license: <SPDX 名或原名, 取不到时回落 "见项目主页">
 */
object AboutNotices {

    /** 随包素材的手工署名(生成式清单覆盖不到的部分)。 */
    val MANUAL_ATTRIBUTIONS: List<String> = listOf(
        "Material Symbols Outlined (Google) — Apache License 2.0；本应用将其图标转为 VectorDrawable 使用。",
        "Markwon / Coil / AndroidX 等第三方库 — 许可见下方自动生成清单。",
    )

    fun parse(text: String): List<ThirdPartyNotice> {
        val out = mutableListOf<ThirdPartyNotice>()
        var current: Pair<String, String>? = null
        text.lineSequence().forEach { line ->
            val t = line.trim()
            when {
                t.isEmpty() -> Unit
                t.startsWith("license:") -> current?.let { (name, ver) ->
                    out += ThirdPartyNotice(name, ver, t.removePrefix("license:").trim())
                }
                else -> {
                    val parts = t.split(":")
                    if (parts.size >= 3) {
                        current = (parts[0] + ":" + parts[1]) to parts[2]
                    } else {
                        current = t to ""
                    }
                }
            }
        }
        return out
    }

    fun render(list: List<ThirdPartyNotice>): String =
        list.sortedBy { it.name }.joinToString("\n") { it.name + ":" + it.version + "\n  license: " + it.license }
}
~~~

- [ ] **Step 4: 跑测试确认通过**

Run: `cd client/android && ./gradlew testDebugUnitTest --tests 'com.notice.android.ui.about.AboutNoticesTest'`
Expected: PASS（3 例）

- [ ] **Step 5: 加构建期生成任务**

> ⚠ **Task 7 实测修正(2026-09-24,见 spec §3 U4 与 Ruling T)**:下方代码块里的 **`ArtifactResolutionQuery` + `MavenPomArtifact` 在本工程(Gradle 8.9 + AGP 8.7.3)不可用** —— `query.resolvedComponents` 恒为 0(83/83 全回落);不带 POM 的 `withArtifacts(JvmLibrary)` 能返回 1 ⇒ 是 `MavenPomArtifact` 这个 artifact type 未注册(试 `maven-publish` 插件仍为 0)。**实际实现**改为 artifact-only 记法 `group:module:version@pom` 的 detached configuration(公开 API、`transitive=false`、lenient artifactView、跟随仓库镜像,**不读 `~/.gradle/caches`**),实测 81/83 取到真实 license。另:**产物落点不是 `build/generated/notices/`**,而是 `build/generated/assets/generateThirdPartyNotices/third_party_notices.txt`(AGP 的 `addGeneratedSourceDirectory` 覆盖 `outputDir`),APK 内为 `assets/third_party_notices.txt`。下方代码块**保留为历史草稿**,以实际实现(`app/build.gradle.kts` 的 `GenerateThirdPartyNotices`)为准。

`app/build.gradle.kts`（Kotlin DSL，插到 `android { }` 之后）：

~~~kotlin
// U4:构建期生成第三方依赖清单。
// 注意:Gradle 解析 API **不暴露 license**;Gradle Module Metadata(.module)里也没有该字段
// (实测 fragment-1.5.4.module 命中 0,同版本 .pom 命中 3)⇒ 必须走 POM:
// ArtifactResolutionQuery + MavenPomArtifact。直接读 ~/.gradle/caches 不是稳定 API,勿用。
// (草稿版已删除 —— 它与下面的抽象任务类同名,同时存在会 Conflicting declarations)
// 唯一实现见下方 abstract class GenerateThirdPartyNotices + tasks.register。

// 接线必须让任务把输出目录**声明为属性**,否则 addGeneratedSourceDirectory 拿不到值。
// 用抽象任务类暴露 @OutputDirectory(而不是在 doLast 里捕一个局部变量)。
abstract class GenerateThirdPartyNotices : DefaultTask() {
    @get:OutputDirectory abstract val outputDir: DirectoryProperty
    @get:Classpath abstract val runtimeClasspath: ConfigurableFileCollection
    @get:Inject abstract val objectFactory: ObjectFactory

    @TaskAction
    fun generate() {
        val ids = runtimeClasspath.incoming.resolutionResult.allComponents
            .map { it.id }
            .filterIsInstance<ModuleComponentIdentifier>()
            .distinct()
            .sortedBy { it.group + ":" + it.module }

        val query = project.dependencies.createArtifactResolutionQuery()
            .forComponents(ids)                                    // Gradle 8.9:形参是 Iterable
            .withArtifacts(JvmLibrary::class.java, MavenPomArtifact::class.java)
            .execute()

        val sb = StringBuilder()
        ids.forEach { id ->
            val artifacts = query.resolvedComponents.firstOrNull { it.id == id }
            val pom = artifacts?.getArtifacts(MavenPomArtifact::class.java)
                ?.filterIsInstance<ResolvedArtifactResult>()?.firstOrNull()
            val license = pom?.let { readLicenseFromPom(it.file) } ?: "见项目主页"
            sb.append(id.group).append(':').append(id.module).append(':').append(id.version).append('\n')
            sb.append("  license: ").append(license).append('\n')
        }

        val out = outputDir.get().file("third_party_notices.txt").asFile
        out.parentFile.mkdirs()
        out.writeText(sb.toString())
    }

    /** 从 POM 的 <licenses><license><name> 取名;取不到返回 null(由调用方回落)。 */
    private fun readLicenseFromPom(pom: File): String? = runCatching {
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance()
            .apply { isNamespaceAware = false }
            .newDocumentBuilder().parse(pom)
        val nodes = doc.getElementsByTagName("license")
        (0 until nodes.length).firstNotNullOfOrNull { i ->
            val children = nodes.item(i).childNodes
            (0 until children.length).firstOrNull { children.item(it).nodeName == "name" }
                ?.let { children.item(it).textContent }
        }
    }.getOrNull()
}

val generateThirdPartyNotices = tasks.register<GenerateThirdPartyNotices>("generateThirdPartyNotices") {
    outputDir.set(layout.buildDirectory.dir("generated/notices"))
    runtimeClasspath.from(configurations.named("releaseRuntimeClasspath"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(generateThirdPartyNotices) { it.outputDir }
    }
}
~~~

需要在文件顶部补 import（**已实测 gradle-8.9 发行包**：`JvmLibrary` 在 `gradle-platform-jvm-8.9.jar`、`MavenPomArtifact` 在 `gradle-maven-8.9.jar`，分属两个包）：

~~~kotlin
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedArtifactResult
import org.gradle.jvm.JvmLibrary
import org.gradle.maven.MavenPomArtifact
~~~

（`com.android.build.api.artifact.SingleArtifact` **不需要**——本任务用的是 `androidComponents` 的 assets 接线。）

- [ ] **Step 6: 跑生成任务并验收产物**

Run: `cd client/android && ./gradlew generateThirdPartyNotices -q && head -20 app/build/generated/assets/generateThirdPartyNotices/third_party_notices.txt`
Expected: 每行 `group:module:version`，下一行 `license: …`；**license 不得整片都是「见项目主页」**（若如此说明 POM 查询没生效，停下来修）

- [ ] **Step 7: 「关于」页 UI + 设置入口 + manifest**

`res/raw/notice_license.txt`：把根 `LICENSE` 原文复制进来（MIT）。
`res/raw/about_manual_notices.txt`：写 `AboutNotices.MANUAL_ATTRIBUTIONS` 的两行（供页面直接展示）。
`res/layout/activity_about.xml`：根 LinearLayout，自上而下 —— 应用名（`@string/app_name`，蝉形 logo ImageView `ic_logo_cicada`）、版本（`BuildConfig.VERSION_NAME` + `(VERSION_CODE)`）、许可（MIT 全文，可滚动）、第三方清单（assets 文本）、手动署名。
`ui/AboutActivity.kt`：`onCreate` 里 `WindowInsetPadding.padRoot(findViewById(R.id.aboutRoot))`（新增整屏页面**必须**接线，见 AGENTS.md §11），读 assets 与 res/raw 渲染，标题栏返回按钮 `finish()`。
`AndroidManifest.xml` 在现有两个 `<activity>`（:23/:34）之后注册新的 `.ui.AboutActivity`（`exported=false`）。
设置页设备组下方新增「关于」组，**按 spec §3 U4 落成 3 行**（不是单个入口）：

~~~kotlin
    fun aboutRows(
        version: String,
        onLicense: () -> Unit,
        onThirdParty: () -> Unit,
    ): List<SettingsRow> = listOf(
        SettingsRow.Header("关于"),
        SettingsRow.Info("知了 " + version + "(versionCode " + BuildConfig.VERSION_CODE + ")"),
        SettingsRow.Action("开源许可", "MIT License 全文", onLicense, icon = R.drawable.ic_ms_description),
        SettingsRow.Action("第三方组件", "构建期生成的依赖与许可清单", onThirdParty, icon = R.drawable.ic_ms_view_list),
    )
~~~

- [ ] **Step 8: 全量单测 + 真机验收**

Run: `cd client/android && ./gradlew testDebugUnitTest`
Expected: BUILD SUCCESSFUL（325 + 3 = 328 例）

真机：设置页底部出现「关于」组 → 进入关于页 → 版本号与 `versionName` 一致；MIT 全文可滚动；第三方清单**条目数与依赖数相当**（不是空、不是只有一行）；返回键回设置页；状态栏/导航栏不压内容。

- [ ] **Step 9: 提交**

~~~bash
cd /home/lan/workspace/rust/simple-notice
git add client/android/app/build.gradle.kts client/android/app/src/main client/android/app/src/test
git commit -m "feat(android): 新增关于页,第三方依赖清单构建期生成(U4)"
~~~

---

### Task 8: 回归、设备用例与文档同步（收尾）

**Files:**
- Modify: `androidTest/java/com/notice/android/InjectedResourceUiTest.kt`（U5-P2 后复核）、`androidTest/java/com/notice/android/UiInteractionTest.kt`（Task 6 已改，本任务补跑）
- Modify: `client/AGENTS.md`（U2–U7 的落地结论）、`docs/superpowers/specs/2026-09-24-android-ui-experience-design.md`（§9 证据索引 + 各条状态）
- Test: 全量 JVM + 设备 androidTest

- [ ] **Step 1: 全量 JVM 单测**

Run: `cd client/android && ./gradlew testDebugUnitTest`
Expected: BUILD SUCCESSFUL，累计应为 **328 例**（每个任务的 Step 都记录了新增例数：基线 302 + U2 3 + U3 4 + U5 6 + U5 2 + U6 2 + U7 6 + U4 3）
  > **实际(Task 8 收尾,2026-09-24)**:累计 **332 例**(0 失败)= 基线 302 + U2 3 + U3 4 + U5-P2 建栈 6 + U5-P2 消息详情 2 + U6 **4** + U7 6 + U7 评审 I1 **2** + U4 3;即计划此处的 328 少了 U6 的 2 例(计划记 U6=2,实际 U6=4,**增量全部来自 `IconWiringTest` 的 4 例**,`AppIconTest` 未被改动;其中 monochrome 接线为 `IconWiringTest.bothMipmapsWireMonochromeLayer`)与 U7 评审 I1 的 `ComposerGrabberTouchTest` 2 例。**以 332 为准。**

- [ ] **Step 2: AAPT2/资源回归**

Run: `cd client/android && ./gradlew assembleDebug`
Expected: BUILD SUCCESSFUL

- [ ] **Step 3: 设备端 androidTest（**U5-P2 的影响面必须复核**）**

Run（需连接设备/模拟器）: `cd client/android && ./gradlew connectedDebugAndroidTest`
Expected: 全部通过。

> ⚠ **实际(2026-09-24)**:`connectedDebugAndroidTest` **未执行** —— 设备上装的是与仓库 `release.keystore` 同证书的 release 包,Espresso 要装 debug 变体(不同证书),`install -r` 签名冲突,解冲突须 `adb uninstall`(清设备数据,未获授权)。**实际只做 `./gradlew compileDebugAndroidTestKotlin`(BUILD SUCCESSFUL)**;各任务行为改用 `assembleRelease` + `adb install -r`(Ruling L)+ adb/`uiautomator` 手工逐条验证。文档须如实写「androidTest 仅编译通过,未在设备执行」。

> ⚠ 下方 4 条注意事项中,Step 3 的具体执行口径随上条修正。**特别关注 `InjectedResourceUiTest`（它点击消息卡片后断言 `R.id.detailMimeBody` 可见 —— 直接依赖消息详情的呈现路径，U5-P2 把 Fragment 换成覆盖层 View 后必须仍然成立）；若因其原先依赖 Fragment 事务而失败，改为断言覆盖层 View 内的同一 id。

- [ ] **Step 4: 真机端到端清单（client/AGENTS.md §11 的既有清单 + 本轮新增项）**

1. 安装 → 启动 → 连接（前台服务通知标题应显示「知了」）→ 收消息 → 发送 → 列表/详情 Markdown 渲染 → 设置页；
2. **U2**：设置页两个 Segment 行不再有「标题 ↔ 选项」重复的副标题；把标题文案改一个字后分段功能仍正常（守卫已自动化，这里只做目视确认）；
3. **U3**：连接四行各有右侧灰字说明（12sp、单行不换行），输入框 hint 是示例值，Token 行说明含「留空回落 notice123」；
4. **图标**：桌面图标为蝉形（圆/圆角蒙版下 6 条声波弧齐全，无被裁）；
5. **返回键**：会话式路径与单列表路径各一次返回即到预期层；设置页返回；无栈时退出；
6. **发送栏**：四条收起路径 + 失败不收起 + 草稿不丢 + 展开不弹键盘 + 滚动不收起；消息详情常驻；
7. **图标体系**：17 处 + 圆钮全为矢量，深色模式可读；
8. **关于页**：版本号正确、MIT 全文、第三方清单非空。

- [ ] **Step 5: 同步文档**

在 `docs/superpowers/specs/2026-09-24-android-ui-experience-design.md` 里：① §9 证据索引逐条补上真实命令与原始输出摘要（单测例数、设备用例结果、真机截图路径）；② 把全文的「300 例」统一改成实跑值（当前基线 **302** = 298 个 `@Test` + `DesignMarkdownThemeNightTest` 继承的 4 例））；在 `client/AGENTS.md` §11 追加本轮落地结论（U2–U7 各一行，含关键不变量的位置）。**只写实际跑出来的结果**，未验证的写「未验证」。

> **实际(Task 8,2026-09-24)**:实跑值为 **332 例**(= `src/test` 328 个 `@Test` + 继承 4 例),spec 已按 332 更新;真机截图已入库到 `docs/superpowers/design/2026-09-24-android-ui-experience-evidence/`(44 张),spec §9.3 逐条引用其相对路径;找不到的(如 Task 1/2/3 当时无截图)注明「证据在实现者报告中(未入库)」;

- [ ] **Step 6: 收尾提交**

~~~bash
cd /home/lan/workspace/rust/simple-notice
git add client/AGENTS.md docs/superpowers/specs/2026-09-24-android-ui-experience-design.md \
        client/android/app/src/androidTest
git commit -m "docs(android): 同步 U2-U7 落地结论与验收证据"
~~~

**不要 push**（除非单独获得授权）。

---

## 依赖关系与执行顺序

~~~text
Task 1 (U2)  ──┐
Task 2 (U3)  ──┼─→ Task 5 (U6, 改这两个任务新建的 icon 字段)
               │
Task 3 (栈) ───┴─→ Task 4 (消息详情入栈) ──→ Task 6 (U7, 用 dismissTransient)
                                                        │
Task 7 (U4) ────────────────────────────────────────────┴─→ Task 8 (回归)
~~~

- Task 1/2/3 之间无依赖，可并行（但都要改 `MainActivity.kt` ⇒ **实际执行时必须串行**，或各自独占一个文件范围）；
- Task 4 依赖 Task 3；**Task 6 依赖 Task 3（transient 钩子）、Task 4（消息详情 View）与 Task 5（圆钮用的 `ic_ms_chat_bubble` 由 Task 5 生成）**；
- Task 7 独立，可与 4/6 并行；
- Task 8 必须最后。

## Self-Review（写完后自查，非子代理）

**1) spec 覆盖**

| spec 条目 | 落到哪个 Task |
|---|---|
| U1 应用名/图标 | 已实现（本轮前完成），几何已由 `IconSafeZoneTest` 守护 |
| U2 设置页文案去重 + 拆字符串分派 | Task 1 |
| U3 连接项说明 + hint 示例值（含 Token 回落值字样） | Task 2 |
| U4 关于页 + 构建期依赖清单（POM 而非 .module） | Task 7 |
| U5 返回键（P2 覆盖层栈） | Task 3（建栈）+ Task 4（消息详情入栈） |
| U6 图标体系（17 处 + 圆钮） | Task 5（+ Task 6 的圆钮） |
| U7 发送栏展开收起 | Task 6 |
| U9 图标几何守卫 | 已完成 |
| §4 测试影响（UiInteractionTest / WindowInsetPaddingTest / InjectedResourceUiTest） | Task 4、Task 6、Task 8 Step 3 |
| §8 验收 **1–6、8**（第 7 条是 U8，不属本计划） | 分摊到各 Task 的「真机验收」与 Task 8 |
| §4 的 `ui.AppIconTest`(2 例,旧图标签,**未改动**)与 monochrome 接线建议 / §5 **R9** | Task 5 在 `ui/IconWiringTest` 落地的 `bothMipmapsWireMonochromeLayer`(**第 4 例**) |
| U8 与上游脱钩 | **不在本计划**（见「计划拆分说明」，另立一份） |

**2) 占位符扫描**：计划内无 TBD/TODO/「稍后补」；所有交付型代码块（含 Task 7 的 `@TaskAction generate()`）都已给出可编译的完整实现，不再是骨架。少数「按仓库现状对齐」的说明（`SettingsAdapter` 的构造参数名、`ConversationDetailView` 的既有 id）明确要求**以现有代码为准并保持签名**，属于有意的适配点。

> 注：本计划经两阶段审核（我自审 9 处 + 3 个独立 subagent 共 42 处）后逐条修订；审核期间发现并修掉的问题包括:insets 双重叠加、`settingsView` 未初始化即注册、分段测试 View 层级错位、`hasEmoji` 用 `String.any` 漏检全部增补平面 emoji 等。

**3) 类型/命名一致性**：`SegmentAction`（Task 1）→ Task 1 内部使用；`ConnectionField.icon` 由 `String` 改 `Int` 在 Task 5 明说；`SettingsRow.Segment/Action.icon` 同步改 `Int` 在 Task 5 明说；`OverlayStack.register/handleBack/topMostVisible/dismissTransient` 在 Task 3 定义，Task 4/6 使用一致；`MessageDetailView.bind/show` 在 Task 4 定义，Task 6 复用；`ComposerController` 的 **5 个**公开方法(`expand` / `collapseByGrabber` / `collapseByEmptyTap` / `collapseByBack` / `onSendResult`)在 Task 6 定义与使用一致；测试例数累计 302→328 全链条自洽。

**4) 已知风险（执行时留意）**
- Task 4 删 Fragment 会牵动 `MainActivity` 的 import 与任何遗漏的 `supportFragmentManager` 用法 —— 编译错误会直接暴露，按报错清理即可；
- Task 5 的生成脚本依赖公网（raw.githubusercontent.com）。若网络不通，改为从任意镜像取同名 SVG，**保持 viewport 960 与 translateY 960 的换算**；
- Task 6 的「点圆钮不弹键盘」依赖**不调用** `requestFocus()/`showSoftInput`；一旦有人在 `applyComposerState` 里加了焦点调用，行为即回退 —— 设备用例 Step 9 专门守这条；
- Task 7 的 Gradle 任务首次写完后若 `license` 全是「见项目主页」，说明 POM 查询没生效，**不要**退化成读缓存目录。
