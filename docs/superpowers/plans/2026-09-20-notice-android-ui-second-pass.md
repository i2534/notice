# Notice Android UI 二次调整 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 按用户 2026-09-20 的四条裁定落地三件事 —— 主界面顶栏压成一行（组织切换「会话列表/单列表」与过滤「全部/未读」同行）、运行日志页重做成有日期维度且五个入口都接好效果的设计页、App 图标换成自适应图标。

**Architecture:** 三条互不相干的改动，按「先布局后逻辑再资源」排序，每条都能独立验证：
1. **顶栏合并** = 纯布局重排 + 删除随行失效的 3 个视图字段（stateText / listHint / topRowDivider），MainActivity 只做减法；
2. **日志页** = 分层：**纯函数层**（ui/logs/：行解析 / 日期范围过滤 / 日期分组 / 导出文本，可 JVM 单测）+ **视图层**（3 个 layout + LogListAdapter + LogsActivity 重写，Robolectric 钉接线）；
3. **图标** = 资源替换（新增 adaptive icon 三件套）+ manifest 指向，删除旧单张 vector。

**Tech Stack:** Kotlin 1.9.24 · AGP 8.7.3 · Gradle 8.9 · JDK 17 · minSdk 29 / compileSdk 35 · 原生 View 体系（LinearLayout / FrameLayout / RecyclerView / AppCompat DayNight）· Robolectric 4.10.3 + JUnit 4 · Emoji 图标（与设置页 ⚙ 🎨 🔔 ⚡ 🔋 🗑 风格一致）· 设计刻度一律取 res/values/dimens.xml

**Spec:** 本计划没有独立 spec 文档，权威来源是**用户 2026-09-20 的逐条裁定**（见 §0），参照实现取自 /home/lan/workspace/go/notice（i2534/notice，MIT，Copyright lan —— 本工作区为它的硬分叉）；既有护栏见 client/AGENTS.md §1/§11，既有设计源见 docs/superpowers/design/notice-android-ui-mockup-b.html。

---

## 0. 权威来源与用户裁定（逐字，2026-09-20）

用户原话：「会话列表/单列表 和 全部/未读 似乎可以合并到一行, 日志详情中, 返回, 分享, 清空按钮没有加上效果, 没有日期选择区分, app 图标不对, 应该拿 github notice 的图标过来使用」

随后逐条拍板：

| # | 问题 | 用户裁定 | 本计划的落法 |
|---|---|---|---|
| 1 | 两行分段合并 | **A** | 顶栏第二行 = 左「会话列表/单列表」+ 右「全部/未读」；**删掉**原列表顶部提示行（listHint + topRowDivider）与 stateText（未读数已由顶栏未读角标承载，重复） |
| 2 | 日志页「没有日期选择区分」 | **A** | 日期范围选择（今天 / 最近 3 天 / 最近 7 天 / 全部，对齐 upstream 的 1/3/7 天菜单）+ 列表按日期插**日期头**分组 |
| 3 | 日志页按钮 | **加复制** | 五个入口：‹ 返回 / 📅 日期 / 📋 复制 / 📤 分享 / 🗑 清空 |
| 4 | App 图标 | **可以**，并可微调以贴合本 App 风格 | 取 upstream 自适应图标构图（深色/彩色底 + 白色消息气泡 + 铃铛 + 通知红点），配色换成本 App 品牌蓝；manifest 改 @mipmap/ic_launcher(_round) |

用户对「按钮没有加上效果」的澄清（本计划据此定案，Task 4 不重写功能、只重做视觉与接线守卫）：

```
tap 分享 → mCurrentFocus=HwChooserActivity        （系统分享选择器弹出，功能在）
tap 清空 → 弹「清空运行日志 / 将删除本地日志文件,确定?」→ 取消 → 回原页（功能在）
tap 返回 → mCurrentFocus=com.notice.android/.MainActivity（功能在）
```
⇒ 三个按钮**点击本来就生效**，缺的是**视觉/信息结构**（当时整页是程序化拼的默认灰色 Material Button + 一个 monospace 大 TextView）。所以 Task 4 的验收口径是：视觉重做 + **行为级**守卫（五个入口逐个断言其可观察结果：复制写剪贴板、分享发 chooser、清空弹二次确认且确认后真的删掉文件、日期范围真的重算行数与元信息；hasOnClickListeners() 只作为最廉价的补充，因为它分不清"接对线"与"挂了个空 lambda"）。

---

## 1. 事实基线（2026-09-20 真机 + 源码实测，不得再凭印象）

真机 HUAWEI COL-AL10，Android 10 / API 29，serial 9YE0218516009203，density 3.0，1080x2280 ⇒ **px = dp x 3.0**。

**主界面（uiautomator dump 实测坐标）—— 问题 1 的证据：**
```
organizeSeg   [会话列表|单列表]  y = 240..332px      ← 顶栏第二行
listHint      "会话 · 点条目进入对话" y = 391..443
filterSeg     [全部|未读]        y = 371..463px      ← 另一行（与 listHint 同行容器）
topRowDivider                    y = 475..478px
listView                         y = 478..2060px
```
⇒ 两个分段不在同一行，中间还夹 listHint/stateText，纵向白占约 46dp。

**日志页（LogsActivity，源码 80 行，程序化拼装）：** 只有 ‹ 返回 / 分享 / 清空 三个默认样式 Button + 一个 monospace 大 TextView，无日期维度。

**日志落盘格式**（NoticeLog.log() 第 57 行）：MM-dd HH:mm:ss.SSS <L> [TAG] msg，L = LogLevel.name.first()（D/I/W/E）；**正文本身可含换行**（真机日志里就有 [MQTT] connect + 下一行 127.0.0.1:9091 topic=notice/#）。

**存储上限**（LogFileSink）：filesDir/logs/app.log 环形，512KB x 3 个文件；readAll(maxChars) 只返回**尾部** maxChars 字符（默认 100_000，该默认值是给分享走的 Binder 1MB 事务留的余量）。

**upstream 参照（/home/lan/workspace/go/notice/client/android，MIT）：**
- res/menu/menu_logs.xml：ic_calendar(选择天数) / ic_copy / ic_share / ic_delete(never)；
- res/layout/activity_logs.xml：Toolbar(返回图标 + 标题「日志（最近 N 天）」) + RecyclerView + 空态 + 下拉刷新；
- res/layout/item_log.xml：时间(11sp mono 次要色) | 级别单字母着色(DEBUG 灰/INFO 绿/WARN 橙/ERROR 红) | "tag: message"；
- LogsActivity.kt：currentDays 取 1/3/7，showDaysDialog() 单选弹窗，标题带天数。
- 图标：drawable/ic_launcher_foreground.xml（白气泡 + #00D4AA 铃铛 + #FF4757 红点）、ic_launcher_background.xml（#0A0A0F 底 + 两处光晕）、mipmap-anydpi-v26/ic_launcher(.round).xml。
  **本机桌面实测**：Notice（upstream）= 深底圆角 + 白气泡 + 青铃铛 + 红点；Notice Spike（本项目）= 蓝色方块 + 白铃铛、**非**自适应 ⇒ 系统只能整块缩放/裁切，即用户说的"图标不对"。

**星期事实（已用 date 命令校验，测试里写死）：** 2026-09-20=星期日、09-19=星期六、09-18=星期五、2025-12-31=星期三。

---

## 2. Global Constraints

- **语言**：回复、代码注释、文档、commit message 一律中文。
- **独立实现（client/AGENTS.md §1）**：不复制开源 App 的**代码/封装**。upstream 只作**行为与设计参照**（Task 2/3/4 全部自研）。唯一例外是**图标资产**：经用户明确授权（2026-09-20「可以」）沿用其构图，并按本 App 品牌色微调 —— 该资产来自 MIT 项目、版权人即本项目作者。
- **附件入口护栏（client/AGENTS.md §11，不得破坏）**：addBtn / detailMimeAddBtn / detailAddBtn 恒 gone、托盘恒收起；本计划不碰 AttachEntryHiddenTest 覆盖的 3 处布局的该部分。
- **不改协议、不改 Room schema、不新增第三方依赖。**
- **设计刻度**：布局内字号/间距/圆角一律引用 @dimen/*（既有 token），不内联碎值（沿用 V7 约定）。
- **XML 注释不得出现连续两个 ASCII 连字符**，否则 aapt 直接报错。
- **构建入口**：make -C client/android ui GRADLE_ARGS="<task>"（快路径，增量 1-3 秒）。**禁止同时跑两个 gradle 进程**（会互相踩 client/android/app/build/）。
- **真机**：make -C client/android ui-test 内建 -Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true（保留 App 数据）；**禁止**裸跑 connectedDebugAndroidTest（跑完会卸载 App 并清掉真机数据）。不需要 Espresso 时只用 installDebug。
- **提交**：每个 Task 结束提交一次，中文 message，**只提交不 push**（push 需另行授权）。

---

## 3. File Structure

### 修改
| 文件 | 职责 / 本次改动 |
|---|---|
| client/android/app/src/main/res/layout/activity_main.xml | 顶栏第二行承载两个分段；删除「列表顶部单行」整块 |
| client/android/app/src/main/java/com/notice/android/MainActivity.kt | ①删除 stateText/listHint/topRowDivider 字段、绑定与驱动（Task 1）②设置页「运行日志」行描述同步新能力（Task 4） |
| client/android/app/src/main/res/values/colors.xml | 新增 4 个日志级别色 |
| client/android/app/src/main/res/values-night/colors.xml | 同名级别色的夜间覆盖 |
| client/android/app/src/main/AndroidManifest.xml | android:icon / android:roundIcon 指向 @mipmap/ic_launcher(_round) |
| client/android/app/src/main/java/com/notice/android/ui/LogsActivity.kt | **整体重写**（80 行 → 视图层接线 + 五个入口） |
| client/android/app/src/main/java/com/notice/android/util/NoticeLog.kt | 不改（新增只读用法走既有 readAll(maxChars) 参数） |
| client/AGENTS.md | §11「运行日志」一条补上筛选/复制能力 |
| docs/superpowers/notes/2026-09-18-notice-android-ui-gap-verify.md | 追加「UI 二次调整」与真机证据、遗留未验证项 |

### 新增（main）
| 文件 | 职责 |
|---|---|
| ui/logs/LogEntry.kt | 一条日志的纯数据（day/time/level/tag/message） |
| ui/logs/LogParser.kt | 文本尾部 → List<LogEntry>（多行续行、截断半行、不可识别兜底） |
| ui/logs/LogDayRange.kt | 日期范围枚举（label + 天数，ALL = 不过滤） |
| ui/logs/LogDayFilter.kt | 范围 → MM-dd 集合；MM-dd → 日期头文案（今天/昨天/星期） |
| ui/logs/LogListItem.kt | 列表项 sealed（DayHeader / Row） |
| ui/logs/LogListBuilder.kt | 过滤 + 按天分组插日期头 |
| ui/logs/LogExporter.kt | 复制/分享用的纯文本还原（与屏幕同范围，超长保尾部） |
| ui/logs/LogListAdapter.kt | 两种 viewType 的适配器（日期头 / 条目 + 级别配色） |
| res/layout/activity_logs.xml | 日志页骨架（顶栏 + 操作条 + 列表 + 空态） |
| res/layout/item_log_day.xml | 日期头条目 |
| res/layout/item_log.xml | 日志条目（时间 / 级别 / tag: 正文） |
| res/drawable/ic_launcher_background.xml | 自适应图标背景层（品牌蓝渐变 + 光晕） |
| res/drawable/ic_launcher_foreground.xml | 自适应图标前景层（白气泡 + 蓝铃铛 + 红点） |
| res/mipmap-anydpi-v26/ic_launcher.xml、ic_launcher_round.xml | adaptive-icon 声明 |

### 新增（test）
test/java/com/notice/android/ui/MainTopBarLayoutTest.kt、ui/logs/LogParserTest.kt、ui/logs/LogDayFilterTest.kt、ui/logs/LogListBuilderTest.kt、ui/logs/LogExporterTest.kt、ui/LogsActivityTest.kt、ui/AppIconTest.kt

### 删除
res/drawable/ic_launcher_notice.xml（旧单张 vector；全仓库仅 manifest 两行引用，替换后成死资源）

---

## Task 1: 顶栏合并（组织切换 + 全部/未读 同一行）

**Files:**
- Modify: client/android/app/src/main/res/layout/activity_main.xml
- Modify: client/android/app/src/main/java/com/notice/android/MainActivity.kt
- Test: client/android/app/src/test/java/com/notice/android/ui/MainTopBarLayoutTest.kt（新建）

**Interfaces:**
- Consumes: 既有 id organizeSeg / convBtn / flatBtn / filterSeg / filterAllBtn / filterUnreadBtn / listView（**id 名全部不变**，MainActivity.wireControls() / updateOrganizeButtons() / updateFilterButtons() 零改动）
- Produces: 删除 3 个 id（stateText / listHint / topRowDivider）；后续 Task 不依赖它们

- [ ] **Step 0: 先把计划文档本身提交(保持工作区干净)**

```bash
git add docs/superpowers/plans/2026-09-20-notice-android-ui-second-pass.md
git commit -m "docs: 新增 UI 二次调整实施计划(顶栏合并/日志页重做/自适应图标)"
```

- [ ] **Step 1: 写失败测试**

新建 client/android/app/src/test/java/com/notice/android/ui/MainTopBarLayoutTest.kt：

```kotlin
package com.notice.android.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import com.notice.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 顶栏合并守卫(2026-09-20 用户拍板 A 方案):
 * 组织切换(会话列表/单列表)与 全部/未读 过滤必须在**顶栏第二行的同一行**;
 * 原「列表顶部单行」(listHint + topRowDivider)与 stateText 必须已整块删除。
 *
 * 位置断言用父子/兄弟关系而不是坐标:Robolectric 下 inflate 不测量,坐标恒为 0;
 * 而"两者是同一个**水平** LinearLayout 的直接子 View"恰好就是"同一行"的定义。
 *
 * "已删除"断言刻意**不写 R.id.xxx**:这三个 id 一旦从布局里删掉, R 符号表里就不再有它们,
 * 引用会直接编译失败(首版测试就死在这里) ⇒ 改用 Resources.getIdentifier 断言"资源已不存在"。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MainTopBarLayoutTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun inflate(): View = LayoutInflater.from(ctx).inflate(R.layout.activity_main, null, false)

    @Test
    fun organizeAndFilterSegmentsShareOneRow() {
        val root = inflate()
        val organize = root.findViewById<View>(R.id.organizeSeg)
        val filter = root.findViewById<View>(R.id.filterSeg)
        assertSame("组织切换与过滤分段必须同一行(同一父容器)", organize.parent, filter.parent)
        val row = organize.parent as LinearLayout
        assertEquals("承载两个分段的必须是水平 LinearLayout", LinearLayout.HORIZONTAL, row.orientation)
    }

    /** 钉住裁定 A 的"第二行"语义:塞进顶栏第一行(logo/标题/连接徽标那行)也不能算过。 */
    @Test
    fun mergedRowIsTheTopBarSecondRow() {
        val root = inflate()
        val mergedRow = root.findViewById<View>(R.id.organizeSeg).parent as View
        val topBar = mergedRow.parent as LinearLayout
        assertEquals("合并行必须是顶栏第 2 个子 View(第 1 行是 logo/标题/连接徽标)", 1, topBar.indexOfChild(mergedRow))
    }

    /** 原「G1 列表顶部单行」必须消失:列表上方紧挨的兄弟节点应当就是顶栏本身。 */
    @Test
    fun listStartsRightBelowTheTopBar() {
        val root = inflate()
        val list = root.findViewById<View>(R.id.listView)
        val column = list.parent as ViewGroup
        val above = column.getChildAt(column.indexOfChild(list) - 1)
        assertTrue(
            "列表上方紧挨的必须是顶栏(含两个分段), 不能再有列表顶部提示行",
            above.findViewById<View>(R.id.organizeSeg) != null && above.findViewById<View>(R.id.filterSeg) != null,
        )
    }

    /** 三个 id 必须随布局删除而不复存在(资源级断言, 不依赖 R 符号)。 */
    @Test
    fun removedViewsAreGoneFromLayout() {
        for (name in listOf("listHint", "topRowDivider", "stateText")) {
            val id = ctx.resources.getIdentifier(name, "id", ctx.packageName)
            assertEquals(name + " 应随顶栏合并从布局删除(id 资源必须已不存在)", 0, id)
        }
    }
}
```

- [ ] **Step 2: 跑测试确认失败**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests 'com.notice.android.ui.MainTopBarLayoutTest'"
```
Expected: **3 条红 / 1 条本就绿** —— `organizeAndFilterSegmentsShareOneRow` 红(两分段的父容器不同)、`listStartsRightBelowTheTopBar` 红(列表上一兄弟是「列表顶部提示行」, 里面没有两个分段)、`removedViewsAreGoneFromLayout` 红(三个 id 仍声明在布局里)；`mergedRowIsTheTopBarSecondRow` 改动前后都绿 —— 它是"别把分段塞进顶栏第一行"的守卫, 不是本次改动的红点。

- [ ] **Step 3: 布局改两处**

**(a) 顶栏第二行**（activity_main.xml，原「组织切换分段 + stateText」整块替换为）：

```xml
      <!-- 顶栏第二行(2026-09-20 用户拍板 A 方案, 见 notes「UI 二次调整」): 组织切换(会话列表/单列表) 与
           全部/未读 过滤**合并到同一行** —— 原先两者分处顶栏第二行与列表顶部行, 中间还夹
           listHint 与 stateText, 纵向白占约 46dp。
           已删除 stateText:未读数由第一行未读角标承载, 属重复信息。
           两侧控件均为软底圆角 chip(容器底色在 MainActivity.bindViews 程序化设置, 同 mockup .seg)。 -->
      <LinearLayout
          android:layout_width="match_parent"
          android:layout_height="wrap_content"
          android:layout_marginTop="@dimen/spacing_xs"
          android:orientation="horizontal"
          android:gravity="center_vertical">

        <LinearLayout
            android:id="@+id/organizeSeg"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content"
            android:orientation="horizontal"
            android:padding="2dp">
          <TextView android:id="@+id/convBtn"
              android:layout_width="wrap_content"
              android:layout_height="wrap_content"
              android:paddingStart="@dimen/spacing_s"
              android:paddingEnd="@dimen/spacing_s"
              android:paddingTop="@dimen/spacing_2xs"
              android:paddingBottom="@dimen/spacing_2xs"
              android:text="会话列表"
              android:textSize="@dimen/text_s"/>
          <TextView android:id="@+id/flatBtn"
              android:layout_width="wrap_content"
              android:layout_height="wrap_content"
              android:paddingStart="@dimen/spacing_s"
              android:paddingEnd="@dimen/spacing_s"
              android:paddingTop="@dimen/spacing_2xs"
              android:paddingBottom="@dimen/spacing_2xs"
              android:text="单列表"
              android:textSize="@dimen/text_s"/>
        </LinearLayout>

        <View
            android:layout_width="0dp"
            android:layout_height="1dp"
            android:layout_weight="1"/>

        <LinearLayout
            android:id="@+id/filterSeg"
            android:layout_width="wrap_content"
            android:layout_height="wrap_content"
            android:orientation="horizontal"
            android:padding="2dp">
          <TextView android:id="@+id/filterAllBtn"
              android:layout_width="wrap_content"
              android:layout_height="wrap_content"
              android:paddingStart="@dimen/spacing_s"
              android:paddingEnd="@dimen/spacing_s"
              android:paddingTop="@dimen/spacing_2xs"
              android:paddingBottom="@dimen/spacing_2xs"
              android:text="全部"
              android:textSize="@dimen/text_s"/>
          <TextView android:id="@+id/filterUnreadBtn"
              android:layout_width="wrap_content"
              android:layout_height="wrap_content"
              android:paddingStart="@dimen/spacing_s"
              android:paddingEnd="@dimen/spacing_s"
              android:paddingTop="@dimen/spacing_2xs"
              android:paddingBottom="@dimen/spacing_2xs"
              android:text="未读"
              android:textSize="@dimen/text_s"/>
        </LinearLayout>
      </LinearLayout>
```

**(b) 删除整个「G1 列表顶部单行」块**（含 listHint、旧 filterSeg、topRowDivider），在原位置留说明注释：

```xml
    <!-- (2026-09-20 用户拍板, 见 notes「UI 二次调整」) 原 G1「列表顶部单行」已删除:
         该行含 listHint 提示文案 + 全部/未读分段 + topRowDivider, 与顶栏第二行合并后可省下一整行。
         过滤分段已上移到顶栏第二行;提示文案与 stateText 一并去除(未读数由顶栏角标承载)。 -->
```

顺带把文件头注释里的 「+ stateText 小字(updateStateText 驱动)」删掉，避免注释与实现不一致。

- [ ] **Step 4: MainActivity 做减法（4 处）**

**(a) 字段**（原 101-104 行整块替换）：

```kotlin
    // (2026-09-20 顶栏合并) 原 stateText / listHint / topRowDivider 已删除:
    // 未读数由未读角标承载;组织切换与过滤分段同处顶栏第二行, 不再有「列表顶部提示行」。
```

**(b) bindViews()**：删掉这三行

```kotlin
        stateText = findViewById(R.id.stateText)
        listHint = findViewById(R.id.listHint)
        topRowDivider = findViewById(R.id.topRowDivider)
```

**(c) observeViewModel() 的 organize.collect**：删掉 updateOrganizeButtons(org) 之后的 6 行（listHint.text 的 when 与 topRowDivider.visibility），只留：

```kotlin
                updateOrganizeButtons(org)
```

**(d) updateStateText(...)**：删掉最后一行 stateText.text = ...，并把 KDoc 收尾改成：

```kotlin
    /** 顶栏状态(整支评审 I-C + V1 视觉):驱动连接徽标(绿点 + 状态文字, 已连接=colorGreen/其它=textSecondary)
     *  与未读角标(蓝胶囊, >0 显示数字, 0 隐藏)。
     *  (2026-09-20) 原 stateText「未读 N」小字已删除 —— 与未读角标重复, 且顶栏第二行让位给过滤分段。 */
```
isConnected 仍被 statusColor 使用，不要一起删。

- [ ] **Step 5: 跑测试 + 编译**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests 'com.notice.android.ui.*' --tests 'com.notice.android.design.*'"
```
Expected: PASS（含 AttachEntryHiddenTest —— 它 inflate 同一个布局，必须仍然绿）。

- [ ] **Step 6: 提交**

```bash
git add client/android/app/src/main/res/layout/activity_main.xml \
        client/android/app/src/main/java/com/notice/android/MainActivity.kt \
        client/android/app/src/test/java/com/notice/android/ui/MainTopBarLayoutTest.kt
git commit -m "feat(android): 顶栏组织切换与全部/未读合并到一行, 删列表顶部提示行与 stateText"
```

---

## Task 2: 日志纯函数层 —— 行解析

**Files:**
- Create: client/android/app/src/main/java/com/notice/android/ui/logs/LogEntry.kt
- Create: client/android/app/src/main/java/com/notice/android/ui/logs/LogParser.kt
- Test: client/android/app/src/test/java/com/notice/android/ui/logs/LogParserTest.kt

**Interfaces:**
- Consumes: NoticeLog.readAll(maxChars): String（既有，返回**尾部**纯文本）
- Produces:
  - data class LogEntry(day: String, time: String, level: Char?, tag: String?, message: String)
  - object LogParser { fun parse(text: String): List<LogEntry> }

- [ ] **Step 1: 写失败测试**

新建 client/android/app/src/test/java/com/notice/android/ui/logs/LogParserTest.kt：

```kotlin
package com.notice.android.ui.logs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 日志行解析口径(纯 JVM, 不依赖 Android):多行续行 / 尾部截断半行 / 通篇不可识别 / 有无 tag。
 * 字段口径对齐 NoticeLog 落盘格式 MM-dd HH:mm:ss.SSS <L> [TAG] msg。
 */
class LogParserTest {

    @Test
    fun parsesSingleLineIntoFields() {
        val e = LogParser.parse("09-18 23:20:14.661 I [SVC] onStartCommand").single()
        assertEquals("09-18", e.day)
        assertEquals("23:20:14.661", e.time)
        assertEquals('I', e.level)
        assertEquals("SVC", e.tag)
        assertEquals("onStartCommand", e.message)
    }

    @Test
    fun continuationLinesStayInSameEntry() {
        val text = "09-18 23:20:15.137 I [MQTT] connect\n" +
            "127.0.0.1:9091 topic=notice/#\n" +
            "09-18 23:20:15.192 I [KEEPALIVE] state=DISCONNECTED"
        val entries = LogParser.parse(text)
        assertEquals(2, entries.size)
        assertEquals("connect\n127.0.0.1:9091 topic=notice/#", entries[0].message)
        assertEquals("state=DISCONNECTED", entries[1].message)
    }

    @Test
    fun dropsLeadingPartialLineProducedByTailRead() {
        // readAll 取尾部 ⇒ 首行是半行("topic=notice/#" 本是上一条的续行), 必须整段丢弃
        val entries = LogParser.parse("topic=notice/#\n09-18 23:20:15.192 I [KEEPALIVE] state=DISCONNECTED")
        assertEquals(1, entries.size)
        assertEquals("state=DISCONNECTED", entries[0].message)
    }

    @Test
    fun unparseableTextBecomesOneFallbackEntryInsteadOfBeingDropped() {
        val entries = LogParser.parse("no timestamp here\nsecond line")
        assertEquals(1, entries.size)
        assertEquals("", entries[0].day)
        assertNull(entries[0].level)
        assertNull(entries[0].tag)
        assertEquals("no timestamp here\nsecond line", entries[0].message)
    }

    @Test
    fun blankTextYieldsEmptyList() {
        assertEquals(emptyList<LogEntry>(), LogParser.parse(""))
        assertEquals(emptyList<LogEntry>(), LogParser.parse("   \n"))
    }

    @Test
    fun lineWithoutTagKeepsMessageAsIs() {
        val e = LogParser.parse("09-18 23:20:15.234 I history sync done").single()
        assertNull(e.tag)
        assertEquals("history sync done", e.message)
    }

    @Test
    fun crlfIsTolerated() {
        val e = LogParser.parse("09-18 23:20:15.234 I [SYNC] done\r\n").single()
        assertEquals("SYNC", e.tag)
        assertEquals("done", e.message)
    }
}
```

- [ ] **Step 2: 跑测试确认失败**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests 'com.notice.android.ui.logs.LogParserTest'"
```
Expected: **编译失败** Unresolved reference: LogParser（包 ui.logs 还不存在）。

- [ ] **Step 3: 写实现**

LogEntry.kt：

```kotlin
package com.notice.android.ui.logs

/**
 * 一条日志(纯数据, 无 Android 依赖 → 可 JVM 单测)。
 *
 * 口径与 NoticeLog 落盘格式一致(MM-dd HH:mm:ss.SSS <L> [TAG] msg):
 *  - [day]  MM-dd(落盘不带年份);
 *  - [time] HH:mm:ss.SSS;
 *  - [level] 级别首字母 D/I/W/E;无法识别时为 null;
 *  - [tag]  [TAG] 里的 tag;没有方括号前缀时为 null;
 *  - [message] 正文;**多行日志的续行**用换行拼在同一条 message 内, 不拆成多条。
 */
data class LogEntry(
    val day: String,
    val time: String,
    val level: Char?,
    val tag: String?,
    val message: String,
)
```

LogParser.kt：

```kotlin
package com.notice.android.ui.logs

/**
 * 把 NoticeLog.readAll() 的**纯文本尾部**解析成 [LogEntry] 列表(纯函数, 可 JVM 单测)。
 *
 * 为什么需要它:落盘是「一行一条、行首时间戳」的文本, 日志页要按日期分组、按级别着色就必须先结构化;
 * 但**不能**改落盘格式(它既是既有数据又是脱敏出口), 只能解析。
 *
 * 三条容错口径(由 LogParserTest 钉住):
 *  1. readAll 只取尾部 ⇒ 首行几乎总是**半行**, 首个匹配时间戳的行之前的内容整段丢弃;
 *  2. 匹配不上时间戳的行是**上一条的续行**(日志正文本来就可能含换行), 追加到上一条 message;
 *  3. 通篇都不像日志(无任何时间戳行)时整体作为**一条** day/time/level/tag 为空的条目返回, 不丢内容。
 */
object LogParser {

    /** MM-dd HH:mm:ss.SSS <L> <正文>;L 只可能是 NoticeLog.LogLevel 的首字母。 */
    private val HEAD = Regex("""^(\d{2}-\d{2}) (\d{2}:\d{2}:\d{2}\.\d{3}) ([DIWE]) (.*)$""")

    /** 正文开头的 [TAG] (NoticeLog 拼接时固定一个空格);没有则整个正文原样保留。 */
    private val TAG = Regex("""^\[([^\]]+)\] (.*)$""", RegexOption.DOT_MATCHES_ALL)

    fun parse(text: String): List<LogEntry> {
        if (text.isBlank()) return emptyList()
        val lines = text.removeSuffix("\n").split('\n').map { it.removeSuffix("\r") }
        val first = lines.indexOfFirst { HEAD.matches(it) }
        if (first < 0) {
            // 通篇不可识别:整体作为一条兜底条目(宁可显示得难看,也不能静默丢日志)
            return listOf(LogEntry(day = "", time = "", level = null, tag = null, message = text.trimEnd()))
        }
        val out = ArrayList<LogEntry>(lines.size)
        var day = ""
        var time = ""
        var level: Char? = null
        var body = StringBuilder()
        fun flush() {
            if (day.isNotEmpty()) out += build(day, time, level, body.toString())
        }
        for (line in lines.drop(first)) {
            val m = HEAD.matchEntire(line)
            if (m != null) {
                flush()
                day = m.groupValues[1]
                time = m.groupValues[2]
                level = m.groupValues[3][0]
                body = StringBuilder(m.groupValues[4])
            } else {
                body.append('\n').append(line)
            }
        }
        flush()
        return out
    }

    private fun build(day: String, time: String, level: Char?, message: String): LogEntry {
        val m = TAG.matchEntire(message)
            ?: return LogEntry(day, time, level, null, message)
        return LogEntry(day, time, level, m.groupValues[1], m.groupValues[2])
    }
}
```

- [ ] **Step 4: 跑测试确认通过**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests 'com.notice.android.ui.logs.LogParserTest'"
```
Expected: PASS（7 个用例）。

- [ ] **Step 5: 提交**

```bash
git add client/android/app/src/main/java/com/notice/android/ui/logs/LogEntry.kt \
        client/android/app/src/main/java/com/notice/android/ui/logs/LogParser.kt \
        client/android/app/src/test/java/com/notice/android/ui/logs/LogParserTest.kt
git commit -m "feat(android): 日志页纯函数层 - 日志行解析(多行续行/尾部截断/不可识别兜底)"
```

---

## Task 3: 日志纯函数层 —— 日期范围、日期分组、导出文本

**Files:**
- Create: client/android/app/src/main/java/com/notice/android/ui/logs/LogDayRange.kt
- Create: client/android/app/src/main/java/com/notice/android/ui/logs/LogDayFilter.kt
- Create: client/android/app/src/main/java/com/notice/android/ui/logs/LogListItem.kt
- Create: client/android/app/src/main/java/com/notice/android/ui/logs/LogListBuilder.kt
- Create: client/android/app/src/main/java/com/notice/android/ui/logs/LogExporter.kt
- Test: client/android/app/src/test/java/com/notice/android/ui/logs/LogDayFilterTest.kt、LogListBuilderTest.kt、LogExporterTest.kt

**Interfaces:**
- Consumes: LogEntry（Task 2）
- Produces:
  - enum class LogDayRange(val label: String, val days: Int?)，常量顺序 TODAY, LAST_3, LAST_7, ALL
  - object LogDayFilter { fun allowedDays(range: LogDayRange, today: LocalDate): Set<String>?; fun toDate(day: String, today: LocalDate): LocalDate?; fun label(day: String, today: LocalDate): String }
  - sealed interface LogListItem { data class DayHeader(val label: String) : LogListItem; data class Row(val entry: LogEntry) : LogListItem }
  - object LogListBuilder { const val UNKNOWN_DAY_LABEL: String; fun build(entries: List<LogEntry>, range: LogDayRange, today: LocalDate): List<LogListItem> }
  - object LogExporter { fun export(entries: List<LogEntry>, range: LogDayRange, today: LocalDate, maxChars: Int): String; internal fun format(e: LogEntry): String }

- [ ] **Step 1: 写失败测试**

LogDayFilterTest.kt：

```kotlin
package com.notice.android.ui.logs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

/** 日期范围过滤 + 日期头文案(纯 JVM;today 注入保证确定性)。2026-09-20 是星期日(date 命令已校验)。 */
class LogDayFilterTest {

    private val today = LocalDate.of(2026, 9, 20)

    @Test
    fun allMeansNoFilter() {
        assertNull(LogDayFilter.allowedDays(LogDayRange.ALL, today))
    }

    @Test
    fun rangesMapToMmDdSets() {
        assertEquals(setOf("09-20"), LogDayFilter.allowedDays(LogDayRange.TODAY, today))
        assertEquals(setOf("09-20", "09-19", "09-18"), LogDayFilter.allowedDays(LogDayRange.LAST_3, today))
        assertEquals(
            setOf("09-20", "09-19", "09-18", "09-17", "09-16", "09-15", "09-14"),
            LogDayFilter.allowedDays(LogDayRange.LAST_7, today),
        )
    }

    @Test
    fun labelsUseTodayYesterdayThenWeekday() {
        assertEquals("今天 · 09-20 星期日", LogDayFilter.label("09-20", today))
        assertEquals("昨天 · 09-19 星期六", LogDayFilter.label("09-19", today))
        assertEquals("09-18 星期五", LogDayFilter.label("09-18", today))
    }

    @Test
    fun yearRolloverPicksPreviousYear() {
        val jan2 = LocalDate.of(2026, 1, 2)
        assertEquals(LocalDate.of(2025, 12, 31), LogDayFilter.toDate("12-31", jan2))
        assertEquals(setOf("01-02", "01-01", "12-31"), LogDayFilter.allowedDays(LogDayRange.LAST_3, jan2))
        // LAST_7 跨年时必须同时含 12 月与 1 月的 MM-dd(证明集合按字符串去重, 不会因年份不同而丢日期)
        assertEquals(
            setOf("01-02", "01-01", "12-31", "12-30", "12-29", "12-28", "12-27"),
            LogDayFilter.allowedDays(LogDayRange.LAST_7, jan2),
        )
    }

    @Test
    fun malformedDayIsNotFatal() {
        assertNull(LogDayFilter.toDate("13-40", today))
        assertNull(LogDayFilter.toDate("bad", today))
        assertEquals("bad", LogDayFilter.label("bad", today))
    }
}
```

LogListBuilderTest.kt：

```kotlin
package com.notice.android.ui.logs

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate

/** 日期分组 + 范围过滤 → 列表项(纯 JVM)。 */
class LogListBuilderTest {

    private val today = LocalDate.of(2026, 9, 20)

    private fun entry(day: String, time: String, msg: String) = LogEntry(day, time, 'I', "T", msg)

    @Test
    fun insertsDayHeaderOnlyWhenDayChanges() {
        val items = LogListBuilder.build(
            listOf(
                entry("09-20", "08:00:00.000", "a"),
                entry("09-20", "09:00:00.000", "b"),
                entry("09-19", "10:00:00.000", "c"),
            ),
            LogDayRange.ALL,
            today,
        )
        assertEquals(5, items.size)
        assertEquals(LogListItem.DayHeader("今天 · 09-20 星期日"), items[0])
        assertEquals(LogListItem.Row(entry("09-20", "08:00:00.000", "a")), items[1])
        assertEquals(LogListItem.Row(entry("09-20", "09:00:00.000", "b")), items[2])
        assertEquals(LogListItem.DayHeader("昨天 · 09-19 星期六"), items[3])
        assertEquals(LogListItem.Row(entry("09-19", "10:00:00.000", "c")), items[4])
    }

    @Test
    fun filtersOutDaysOutsideRange() {
        val items = LogListBuilder.build(
            listOf(entry("09-10", "08:00:00.000", "old"), entry("09-19", "09:00:00.000", "recent")),
            LogDayRange.TODAY,
            today,
        )
        assertEquals(emptyList<LogListItem>(), items)
    }

    /** 裁定 2 的核心交互:范围内/范围外混排时, 只丢范围外, 且日期头仍按相邻变化插入。 */
    @Test
    fun keepsOnlyInRangeRowsAndStillInsertsDayHeaders() {
        val items = LogListBuilder.build(
            listOf(
                entry("09-10", "08:00:00.000", "old"),
                entry("09-19", "09:00:00.000", "recent"),
                entry("09-20", "10:00:00.000", "today"),
            ),
            LogDayRange.LAST_3,
            today,
        )
        assertEquals(4, items.size)
        assertEquals(LogListItem.DayHeader("昨天 · 09-19 星期六"), items[0])
        assertEquals(LogListItem.Row(entry("09-19", "09:00:00.000", "recent")), items[1])
        assertEquals(LogListItem.DayHeader("今天 · 09-20 星期日"), items[2])
        assertEquals(LogListItem.Row(entry("09-20", "10:00:00.000", "today")), items[3])
    }

    @Test
    fun unknownDayFallbackEntryIsAlwaysKept() {
        val items = LogListBuilder.build(
            listOf(LogEntry("", "", null, null, "raw blob")),
            LogDayRange.TODAY,
            today,
        )
        assertEquals(2, items.size)
        assertEquals(LogListItem.DayHeader(LogListBuilder.UNKNOWN_DAY_LABEL), items[0])
        assertEquals(LogListItem.Row(LogEntry("", "", null, null, "raw blob")), items[1])
    }
}
```

LogExporterTest.kt：

```kotlin
package com.notice.android.ui.logs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** 复制/分享用的导出文本:还原 NoticeLog 行格式, 与屏幕同范围, 超长保留尾部(最新)。 */
class LogExporterTest {

    private val today = LocalDate.of(2026, 9, 20)

    @Test
    fun restoresNoticeLogLineFormat() {
        val e = LogEntry("09-18", "23:20:14.661", 'I', "SVC", "onStartCommand")
        assertEquals("09-18 23:20:14.661 I [SVC] onStartCommand", LogExporter.format(e))
    }

    @Test
    fun lineWithoutTagHasNoBrackets() {
        assertEquals(
            "09-18 23:20:15.234 I history sync done",
            LogExporter.format(LogEntry("09-18", "23:20:15.234", 'I', null, "history sync done")),
        )
    }

    @Test
    fun fallbackEntryExportsRawMessage() {
        assertEquals("raw blob", LogExporter.format(LogEntry("", "", null, null, "raw blob")))
    }

    @Test
    fun exportAppliesRangeFilter() {
        val entries = listOf(
            LogEntry("09-18", "08:00:00.000", 'I', "T", "old"),
            LogEntry("09-20", "09:00:00.000", 'I', "T", "new"),
        )
        assertEquals("09-20 09:00:00.000 I [T] new", LogExporter.export(entries, LogDayRange.TODAY, today, 10_000))
    }

    @Test
    fun exportKeepsTailWhenOverCap() {
        val entries = listOf(LogEntry("09-20", "09:00:00.000", 'E', "T", "boom"))
        val text = LogExporter.export(entries, LogDayRange.ALL, today, 12)
        assertEquals(12, text.length)
        assertTrue("超长必须保尾部(最新), 实际: " + text, text.endsWith("boom"))
    }
}
```

- [ ] **Step 2: 跑测试确认失败**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests 'com.notice.android.ui.logs.*'"
```
Expected: **编译失败** Unresolved reference: LogDayRange / LogDayFilter / LogListBuilder / LogExporter。

- [ ] **Step 3: 写实现（5 个文件）**

LogDayRange.kt：

```kotlin
package com.notice.android.ui.logs

/**
 * 日志页的日期范围(2026-09-20 用户拍板 A 方案:今天 / 最近 3 天 / 最近 7 天 / 全部)。
 * 声明顺序即弹窗选择顺序;[days] 为 null 表示不过滤。
 */
enum class LogDayRange(val label: String, val days: Int?) {
    TODAY("今天", 1),
    LAST_3("最近 3 天", 3),
    LAST_7("最近 7 天", 7),
    ALL("全部", null),
}
```

LogDayFilter.kt：

```kotlin
package com.notice.android.ui.logs

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

/**
 * 日期维度(纯函数, 注入 today ⇒ JVM 单测确定性):
 *  - [allowedDays]:范围 → 允许出现的 MM-dd 集合;ALL 返回 null(= 不过滤);
 *  - [label]:日期头文案 → 「今天 · 09-20 星期日」/「昨天 · 09-19 星期六」/「09-18 星期五」。
 *
 * 落盘只有 MM-dd 没有年份, 而星期需要真实年月日 ⇒ 取"最接近今天"的年份补齐
 * ([toDate]:先试 today 所在年, 若算出的日期晚于 today 再回退一年, 覆盖 12-31 / 01-01 跨年)。
 */
object LogDayFilter {

    private val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd", Locale.ROOT)

    fun allowedDays(range: LogDayRange, today: LocalDate): Set<String>? {
        val days = range.days ?: return null
        return (0 until days).map { DAY.format(today.minusDays(it.toLong())) }.toSet()
    }

    fun toDate(day: String, today: LocalDate): LocalDate? {
        val parts = day.split('-')
        if (parts.size != 2) return null
        val month = parts[0].toIntOrNull() ?: return null
        val dom = parts[1].toIntOrNull() ?: return null
        return runCatching {
            val sameYear = LocalDate.of(today.year, month, dom)
            if (sameYear.isAfter(today)) sameYear.minusYears(1) else sameYear
        }.getOrNull()
    }

    fun label(day: String, today: LocalDate): String {
        val date = toDate(day, today) ?: return day
        val prefix = when (date) {
            today -> "今天 · "
            today.minusDays(1) -> "昨天 · "
            else -> ""
        }
        return prefix + day + " " + date.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.CHINA)
    }
}
```

LogListItem.kt：

```kotlin
package com.notice.android.ui.logs

/** 日志列表的一行:日期头或日志条目(LogListAdapter 据此分两个 viewType)。 */
sealed interface LogListItem {
    data class DayHeader(val label: String) : LogListItem
    data class Row(val entry: LogEntry) : LogListItem
}
```

LogListBuilder.kt：

```kotlin
package com.notice.android.ui.logs

import java.time.LocalDate

/**
 * 组装日志页列表项(纯函数):范围过滤 → 按天插入日期头。
 *
 * 口径:
 *  - 顺序**保持文件原序**(旧 → 新), 不做时间排序 —— 落盘本身有序, 排序会打乱多行续行的归属;
 *  - 日期头只在**相邻条目日期发生变化**时插一次(同一日期不重复插);
 *  - 兜底条目([LogEntry.day] 为空, 通篇不可识别)无法参与日期过滤, 一律保留并归入
 *    [UNKNOWN_DAY_LABEL] 头 —— 宁可多显示, 不静默丢日志。
 */
object LogListBuilder {

    const val UNKNOWN_DAY_LABEL = "无法识别日期"

    fun build(entries: List<LogEntry>, range: LogDayRange, today: LocalDate): List<LogListItem> {
        val allowed = LogDayFilter.allowedDays(range, today)
        val out = ArrayList<LogListItem>(entries.size + 4)
        var lastDay: String? = null
        for (e in entries) {
            if (e.day.isNotEmpty() && allowed != null && e.day !in allowed) continue
            if (e.day != lastDay) {
                out += LogListItem.DayHeader(
                    if (e.day.isEmpty()) UNKNOWN_DAY_LABEL else LogDayFilter.label(e.day, today)
                )
                lastDay = e.day
            }
            out += LogListItem.Row(e)
        }
        return out
    }
}
```

LogExporter.kt：

```kotlin
package com.notice.android.ui.logs

import java.time.LocalDate

/**
 * 复制 / 分享用的导出文本(纯函数):把**范围过滤后**的条目还原成 NoticeLog 行格式,
 * 保证「屏幕上看到的」与「复制走的 / 分享出去的」范围一致。
 *
 * 上限语义:超过 maxChars 时保留**尾部**(最新), 丢弃最旧 —— 与 NoticeLog.readAll 的"保尾部"口径一致,
 * 且给分享留出 Binder 1MB 事务余量。
 */
object LogExporter {

    fun export(entries: List<LogEntry>, range: LogDayRange, today: LocalDate, maxChars: Int): String {
        val text = LogListBuilder.build(entries, range, today)
            .filterIsInstance<LogListItem.Row>()
            .joinToString("\n") { format(it.entry) }
        if (maxChars <= 0) return ""
        return if (text.length <= maxChars) text else text.takeLast(maxChars)
    }

    /** 单条还原:MM-dd HH:mm:ss.SSS <L> [TAG] msg;兜底条目(day 为空)原样返回 message。 */
    internal fun format(e: LogEntry): String {
        if (e.day.isEmpty()) return e.message
        val tag = if (e.tag == null) "" else "[" + e.tag + "] "
        return e.day + " " + e.time + " " + (e.level ?: 'I') + " " + tag + e.message
    }
}
```

- [ ] **Step 4: 跑测试确认通过**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests 'com.notice.android.ui.logs.*'"
```
Expected: PASS（Task 2 + Task 3 的 ui.logs 全部用例）。

- [ ] **Step 5: 提交**

```bash
git add client/android/app/src/main/java/com/notice/android/ui/logs/ \
        client/android/app/src/test/java/com/notice/android/ui/logs/
git commit -m "feat(android): 日志页纯函数层 - 日期范围过滤/日期分组/导出文本"
```

---

## Task 4: 运行日志页视图重做

**Files:**
- Create: client/android/app/src/main/res/layout/activity_logs.xml
- Create: client/android/app/src/main/res/layout/item_log_day.xml
- Create: client/android/app/src/main/res/layout/item_log.xml
- Create: client/android/app/src/main/java/com/notice/android/ui/logs/LogListAdapter.kt
- Modify: client/android/app/src/main/java/com/notice/android/ui/LogsActivity.kt（整体重写）
- Modify: client/android/app/src/main/java/com/notice/android/MainActivity.kt（设置页「运行日志」行描述同步为「查看/按日期筛选/复制/分享…」）
- Modify: client/android/app/src/main/res/values/colors.xml、client/android/app/src/main/res/values-night/colors.xml
- Test: client/android/app/src/test/java/com/notice/android/ui/LogsActivityTest.kt

**Interfaces:**
- Consumes: Task 2/3 的 LogParser.parse / LogListBuilder.build / LogExporter.export / LogDayRange
- Produces（id 契约，Task 6 真机验证按此 dump）：logsBack / logsTitle / logsDays / logsMeta / logsCopy / logsShare / logsClear / logsList / logsEmpty；LogsActivity.applyRange(LogDayRange)（internal，测试直接驱动）

- [ ] **Step 1: 写失败测试**

新建 client/android/app/src/test/java/com/notice/android/ui/LogsActivityTest.kt：

```kotlin
package com.notice.android.ui

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import com.notice.android.R
import com.notice.android.ui.logs.LogDayRange
import com.notice.android.util.NoticeLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * 运行日志页守卫(2026-09-20 重做)。
 *
 * 口径:**不只钉接线, 还要钉行为**。用户上一轮投诉的就是"按钮没有加上效果", 而只断言
 * hasOnClickListeners() 无法区分"接对了线"与"挂了个空 lambda"(把复制挂到 share() 也会绿)。
 * 所以每个入口都断言**可观察结果**:日期范围切换真的重算行数与元信息、复制真的写入剪贴板、
 * 分享真的发起 chooser、清空真的删掉日志文件。
 *
 * 造数:NoticeLog 落盘用的是 LocalDateTime.now(), 测试拿不到固定日期 ⇒ 直接往
 * filesDir/logs/app.log 写"日期可控"的文本(格式与 NoticeLog 完全相同), 再让页面去读它。
 * **不要**抽成全局 @Before 造数:那会打破 emptyLogShowsEmptyState(它要的就是"没有日志")。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LogsActivityTest {

    private val ctx: Application get() = ApplicationProvider.getApplicationContext()

    private val mmDd: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd", Locale.ROOT)

    /** 用运行时日期算 MM-dd, 避免把"今天"写死成某个具体日期(测试跨天仍然稳定)。 */
    private val today: String get() = mmDd.format(LocalDate.now())
    private val thirtyDaysAgo: String get() = mmDd.format(LocalDate.now().minusDays(30))

    private fun launch(): LogsActivity = Robolectric.buildActivity(LogsActivity::class.java).setup().get()

    /** 写一份日期可控的日志文件, 并让 NoticeLog 指向它。 */
    private fun seedLogs(vararg lines: String) {
        NoticeLog.resetForTest()
        NoticeLog.init(ctx, true)
        val dir = File(ctx.filesDir, "logs")
        assertTrue("日志目录创建失败: " + dir.absolutePath, dir.isDirectory || dir.mkdirs())
        File(dir, "app.log").writeText(lines.joinToString("") { it + "\n" })
    }

    /** 显式清空日志(sink=null ⇒ readAll() 返回空), 不依赖测试执行顺序。 */
    private fun noLogs() = NoticeLog.resetForTest()

    private fun LogsActivity.meta(): String = findViewById<TextView>(R.id.logsMeta).text as String
    private fun LogsActivity.chip(): String = findViewById<TextView>(R.id.logsDays).text as String

    @Test
    fun allFiveEntriesHaveClickListeners() {
        val activity = launch()
        for (id in listOf(R.id.logsBack, R.id.logsDays, R.id.logsCopy, R.id.logsShare, R.id.logsClear)) {
            assertTrue("日志页入口必须接监听: id=" + id, activity.findViewById<View>(id).hasOnClickListeners())
        }
    }

    @Test
    fun emptyLogShowsEmptyState() {
        noLogs()
        val activity = launch()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.logsEmpty).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.logsList).visibility)
        assertEquals("无日志时不应有元信息", "", activity.meta())
    }

    /** 日期范围必须真的生效:这是裁定 2 的核心, 只断 chip 文案是假绿。 */
    @Test
    fun applyRangeReallyRecomputesRowsAndMeta() {
        seedLogs(
            thirtyDaysAgo + " 08:00:00.000 I [T] old",
            today + " 09:00:00.000 I [T] fresh",
        )
        val activity = launch()
        assertTrue("默认「全部」应看到两天两条, 实际: " + activity.meta(), activity.meta() == "共 2 条 · 2 个日期")
        assertEquals(View.GONE, activity.findViewById<View>(R.id.logsEmpty).visibility)

        activity.applyRange(LogDayRange.TODAY)

        assertEquals("「今天」必须只留今天那条(范围真的生效)", "共 1 条 · 1 个日期", activity.meta())
        assertTrue("chip 文案必须跟随范围", activity.chip().contains(LogDayRange.TODAY.label))
    }

    @Test
    fun applyRangeToNothingShowsEmptyStateAndClearsMeta() {
        seedLogs(thirtyDaysAgo + " 08:00:00.000 I [T] old")
        val activity = launch()
        activity.applyRange(LogDayRange.TODAY)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.logsEmpty).visibility)
        assertEquals("过滤后为空时元信息必须清空", "", activity.meta())
    }

    @Test
    fun copyWithLogsWritesFilteredTextToClipboard() {
        seedLogs(today + " 09:00:00.000 I [T] fresh")
        val activity = launch()
        activity.findViewById<View>(R.id.logsCopy).performClick()
        assertEquals("已复制到剪贴板", ShadowToast.getTextOfLatestToast())
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals(
            "剪贴板内容必须等于导出文本(未过期的行格式), 证明复制走的是真分支而不是空 lambda",
            today + " 09:00:00.000 I [T] fresh",
            clipboard.primaryClip?.getItemAt(0)?.text?.toString(),
        )
    }

    @Test
    fun copyWithEmptyLogsShowsToast() {
        noLogs()
        launch().findViewById<View>(R.id.logsCopy).performClick()
        assertEquals("暂无日志", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun shareWithLogsStartsChooser() {
        seedLogs(today + " 09:00:00.000 I [T] fresh")
        val activity = launch()
        activity.findViewById<View>(R.id.logsShare).performClick()
        val started = shadowOf(activity).nextStartedActivity
        assertNotNull("分享必须真的发起 Intent", started)
        assertEquals(Intent.ACTION_CHOOSER, started.action)
    }

    /** 清空必须二次确认, 且确认后**真的删掉**日志(而不是只弹个框)。 */
    @Test
    fun clearAsksForConfirmationAndReallyClears() {
        seedLogs(today + " 09:00:00.000 I [T] fresh")
        val activity = launch()
        activity.findViewById<View>(R.id.logsClear).performClick()
        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull("清空必须先弹二次确认框", dialog)
        assertTrue(dialog.isShowing)
        (dialog as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        assertEquals("已清空运行日志", ShadowToast.getTextOfLatestToast())
        assertEquals("确认后日志文件必须真的被删", "", NoticeLog.readAll())
    }

    @Test
    fun backChipFinishesActivity() {
        val controller = Robolectric.buildActivity(LogsActivity::class.java).setup()
        controller.get().findViewById<View>(R.id.logsBack).performClick()
        assertTrue(controller.get().isFinishing)
    }
}
```

注:Robolectric.buildActivity(...).setup() 在本仓库**无先例**(现有 Robolectric 用例只 inflate 布局或直接建 View)。若本用例因"Robolectric 拉不起 AppCompat Activity"而整类报错, 按序退化并把原因写进 notes:
① 换 Robolectric.buildActivity(LogsActivity::class.java).create().start().resume();
② 退化为"inflate R.layout.activity_logs + 把 LogsActivity 的初始化逻辑抽成 internal 方法直接调";
③ 无论如何, 视图层接线最终由 allFiveEntriesHaveClickListeners 与 Task 6 真机逐控件验证兜底。

- [ ] **Step 2: 跑测试确认失败**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests 'com.notice.android.ui.LogsActivityTest'"
```
Expected: **编译失败** Unresolved reference: logsBack（布局还没建）。

- [ ] **Step 3: 配色 token（values + values-night）**

values/colors.xml 末尾追加：

```xml
    <!-- 日志页级别色(2026-09-20 日志页重做): DEBUG 次要灰 / INFO 绿 / WARN 橙 / ERROR 红,
         与 mockup-b 既有语义色同族;深色由 values-night/colors.xml 覆盖。 -->
    <color name="logDebug">#6B7280</color>
    <color name="logInfo">#16A34A</color>
    <color name="logWarn">#D97706</color>
    <color name="logError">#DC2626</color>
```

values-night/colors.xml 末尾追加：

```xml
    <!-- 日志页级别色(深色覆盖):提高明度保证深底可读性 -->
    <color name="logDebug">#9AA4AF</color>
    <color name="logInfo">#2EBD63</color>
    <color name="logWarn">#FBBF24</color>
    <color name="logError">#F87171</color>
```

- [ ] **Step 4: 布局 —— activity_logs.xml**

```xml
<?xml version="1.0" encoding="utf-8"?>
<!-- 运行日志页(2026-09-20 重做, 用户拍板 A 方案 + 加复制):
     顶栏   = 「‹ 返回」chip + 标题 + 「📅 范围 ▾」chip(点开日期选择);
     操作条 = 元信息(共 N 条 · M 个日期) + 「📋 复制」「📤 分享」「🗑 清空」;
     列表   = 日期头(今天/昨天/MM-dd 星期) + 条目(时间 | 级别着色 | tag: 正文)。
     所有 chip 复用 @drawable/bg_chip(softbg 底 + 1dp colorLine 描边, 16dp 圆角),
     与设置页 emoji 图标风格一致;字号/间距一律取 @dimen token。 -->
<LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
    android:layout_width="match_parent"
    android:layout_height="match_parent"
    android:orientation="vertical"
    android:background="@color/colorPanel">

  <!-- 顶栏:返回 / 标题 / 日期范围 -->
  <LinearLayout
      android:layout_width="match_parent"
      android:layout_height="wrap_content"
      android:orientation="horizontal"
      android:gravity="center_vertical"
      android:background="@color/surface"
      android:paddingStart="@dimen/spacing_m"
      android:paddingEnd="@dimen/spacing_m"
      android:paddingTop="@dimen/spacing_xs"
      android:paddingBottom="@dimen/spacing_xs">

    <TextView
        android:id="@+id/logsBack"
        android:layout_width="wrap_content"
        android:layout_height="wrap_content"
        android:background="@drawable/bg_chip"
        android:paddingStart="@dimen/spacing_s"
        android:paddingEnd="@dimen/spacing_s"
        android:paddingTop="@dimen/spacing_2xs"
        android:paddingBottom="@dimen/spacing_2xs"
        android:text="‹ 返回"
        android:textColor="@color/onSurface"
        android:textSize="@dimen/text_s"/>

    <TextView
        android:id="@+id/logsTitle"
        android:layout_width="0dp"
        android:layout_height="wrap_content"
        android:layout_weight="1"
        android:layout_marginStart="@dimen/spacing_xs"
        android:maxLines="1"
        android:ellipsize="end"
        android:text="运行日志"
        android:textColor="@color/onSurface"
        android:textSize="@dimen/text_conv_topic"
        android:textStyle="bold"/>

    <TextView
        android:id="@+id/logsDays"
        android:layout_width="wrap_content"
        android:layout_height="wrap_content"
        android:background="@drawable/bg_chip"
        android:paddingStart="@dimen/spacing_s"
        android:paddingEnd="@dimen/spacing_s"
        android:paddingTop="@dimen/spacing_2xs"
        android:paddingBottom="@dimen/spacing_2xs"
        android:text="📅 全部 ▾"
        android:textColor="@color/colorPrimary"
        android:textSize="@dimen/text_s"/>
  </LinearLayout>

  <View
      android:layout_width="match_parent"
      android:layout_height="1dp"
      android:background="@color/colorLine"/>

  <!-- 操作条:元信息 + 复制 / 分享 / 清空 -->
  <LinearLayout
      android:layout_width="match_parent"
      android:layout_height="wrap_content"
      android:orientation="horizontal"
      android:gravity="center_vertical"
      android:background="@color/surface"
      android:paddingStart="@dimen/spacing_m"
      android:paddingEnd="@dimen/spacing_xs"
      android:paddingTop="@dimen/spacing_2xs"
      android:paddingBottom="@dimen/spacing_2xs">

    <TextView
        android:id="@+id/logsMeta"
        android:layout_width="0dp"
        android:layout_height="wrap_content"
        android:layout_weight="1"
        android:layout_marginEnd="@dimen/spacing_xs"
        android:maxLines="1"
        android:ellipsize="end"
        android:text=""
        android:textColor="@color/textSecondary"
        android:textSize="@dimen/text_xs"/>

    <TextView
        android:id="@+id/logsCopy"
        android:layout_width="wrap_content"
        android:layout_height="wrap_content"
        android:background="@drawable/bg_chip"
        android:paddingStart="@dimen/spacing_s"
        android:paddingEnd="@dimen/spacing_s"
        android:paddingTop="@dimen/spacing_2xs"
        android:paddingBottom="@dimen/spacing_2xs"
        android:text="📋 复制"
        android:textColor="@color/onSurface"
        android:textSize="@dimen/text_s"/>

    <TextView
        android:id="@+id/logsShare"
        android:layout_width="wrap_content"
        android:layout_height="wrap_content"
        android:layout_marginStart="@dimen/spacing_2xs"
        android:background="@drawable/bg_chip"
        android:paddingStart="@dimen/spacing_s"
        android:paddingEnd="@dimen/spacing_s"
        android:paddingTop="@dimen/spacing_2xs"
        android:paddingBottom="@dimen/spacing_2xs"
        android:text="📤 分享"
        android:textColor="@color/onSurface"
        android:textSize="@dimen/text_s"/>

    <TextView
        android:id="@+id/logsClear"
        android:layout_width="wrap_content"
        android:layout_height="wrap_content"
        android:layout_marginStart="@dimen/spacing_2xs"
        android:background="@drawable/bg_chip"
        android:paddingStart="@dimen/spacing_s"
        android:paddingEnd="@dimen/spacing_s"
        android:paddingTop="@dimen/spacing_2xs"
        android:paddingBottom="@dimen/spacing_2xs"
        android:text="🗑 清空"
        android:textColor="@color/logError"
        android:textSize="@dimen/text_s"/>
  </LinearLayout>

  <View
      android:layout_width="match_parent"
      android:layout_height="1dp"
      android:background="@color/colorLine"/>

  <!-- 列表 + 空态 -->
  <FrameLayout
      android:layout_width="match_parent"
      android:layout_height="0dp"
      android:layout_weight="1">

    <androidx.recyclerview.widget.RecyclerView
        android:id="@+id/logsList"
        android:layout_width="match_parent"
        android:layout_height="match_parent"
        android:paddingStart="@dimen/spacing_s"
        android:paddingEnd="@dimen/spacing_s"
        android:paddingTop="@dimen/list_edge"
        android:paddingBottom="@dimen/list_edge"
        android:clipToPadding="false"/>

    <TextView
        android:id="@+id/logsEmpty"
        android:layout_width="wrap_content"
        android:layout_height="wrap_content"
        android:layout_gravity="center"
        android:text="(暂无日志:日志在首次写入后可见)"
        android:textColor="@color/textSecondary"
        android:textSize="@dimen/text_m"
        android:visibility="gone"/>
  </FrameLayout>
</LinearLayout>
```

- [ ] **Step 5: 布局 —— item_log_day.xml / item_log.xml**

item_log_day.xml：

```xml
<?xml version="1.0" encoding="utf-8"?>
<!-- 日志页日期头条目:整宽 softbg 条, 文案由 LogDayFilter.label 生成(今天/昨天/MM-dd 星期) -->
<TextView xmlns:android="http://schemas.android.com/apk/res/android"
    android:id="@+id/logDayHeader"
    android:layout_width="match_parent"
    android:layout_height="wrap_content"
    android:background="@color/colorSoftbg"
    android:paddingStart="@dimen/spacing_xs"
    android:paddingEnd="@dimen/spacing_xs"
    android:paddingTop="@dimen/spacing_2xs"
    android:paddingBottom="@dimen/spacing_2xs"
    android:text=""
    android:textColor="@color/textSecondary"
    android:textSize="@dimen/text_xs"
    android:textStyle="bold"/>
```

item_log.xml：

```xml
<?xml version="1.0" encoding="utf-8"?>
<!-- 日志条目:时间 | 级别单字母(按级别着色) | 「tag: 正文」;等宽字体对齐, 多行日志在同一卡片内换行 -->
<LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
    android:layout_width="match_parent"
    android:layout_height="wrap_content"
    android:orientation="horizontal"
    android:background="@drawable/bg_msg_card"
    android:layout_marginTop="@dimen/msg_card_vgap"
    android:layout_marginBottom="@dimen/msg_card_vgap"
    android:padding="@dimen/msg_card_vpad">

  <TextView
      android:id="@+id/logTime"
      android:layout_width="wrap_content"
      android:layout_height="wrap_content"
      android:fontFamily="monospace"
      android:text=""
      android:textColor="@color/textSecondary"
      android:textSize="@dimen/text_xs"/>

  <TextView
      android:id="@+id/logLevel"
      android:layout_width="wrap_content"
      android:layout_height="wrap_content"
      android:layout_marginStart="@dimen/spacing_xs"
      android:fontFamily="monospace"
      android:text=""
      android:textSize="@dimen/text_xs"
      android:textStyle="bold"/>

  <TextView
      android:id="@+id/logMessage"
      android:layout_width="0dp"
      android:layout_height="wrap_content"
      android:layout_weight="1"
      android:layout_marginStart="@dimen/spacing_xs"
      android:fontFamily="monospace"
      android:text=""
      android:textColor="@color/onSurface"
      android:textSize="@dimen/text_s"/>
</LinearLayout>
```

- [ ] **Step 6: 适配器 LogListAdapter.kt**

新建 client/android/app/src/main/java/com/notice/android/ui/logs/LogListAdapter.kt：

```kotlin
package com.notice.android.ui.logs

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.notice.android.R

/**
 * 日志列表适配器:两个 viewType —— 日期头([LogListItem.DayHeader]) 与日志条目([LogListItem.Row])。
 * 条目 = 时间 | 级别单字母(按级别着色) | 「tag: 正文」;多行正文由 TextView 自行换行。
 */
class LogListAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var items: List<LogListItem> = emptyList()

    fun submit(newItems: List<LogListItem>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun getItemViewType(position: Int): Int =
        if (items[position] is LogListItem.DayHeader) TYPE_HEADER else TYPE_ROW

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_HEADER) {
            HeaderHolder(inflater.inflate(R.layout.item_log_day, parent, false))
        } else {
            RowHolder(inflater.inflate(R.layout.item_log, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = items[position]) {
            is LogListItem.DayHeader -> (holder as HeaderHolder).bind(item)
            is LogListItem.Row -> (holder as RowHolder).bind(item.entry)
        }
    }

    class HeaderHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val label: TextView = view.findViewById(R.id.logDayHeader)
        fun bind(item: LogListItem.DayHeader) { label.text = item.label }
    }

    class RowHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val time: TextView = view.findViewById(R.id.logTime)
        private val level: TextView = view.findViewById(R.id.logLevel)
        private val message: TextView = view.findViewById(R.id.logMessage)

        fun bind(entry: LogEntry) {
            time.text = entry.time
            level.text = entry.level?.toString() ?: ""
            level.setTextColor(ContextCompat.getColor(itemView.context, levelColor(entry.level)))
            message.text = if (entry.tag == null) entry.message else entry.tag + ": " + entry.message
        }

        /** 级别配色(values/colors.xml + values-night 覆盖):D 次要灰 / W 橙 / E 红 / 其它(I 与无级别) 绿。 */
        private fun levelColor(level: Char?): Int = when (level) {
            'D' -> R.color.logDebug
            'W' -> R.color.logWarn
            'E' -> R.color.logError
            else -> R.color.logInfo
        }
    }

    private companion object {
        const val TYPE_HEADER = 0
        const val TYPE_ROW = 1
    }
}
```

- [ ] **Step 7: 重写 LogsActivity.kt（整文件替换）**

```kotlin
package com.notice.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.notice.android.R
import com.notice.android.ui.logs.LogDayRange
import com.notice.android.ui.logs.LogExporter
import com.notice.android.ui.logs.LogListAdapter
import com.notice.android.ui.logs.LogListBuilder
import com.notice.android.ui.logs.LogListItem
import com.notice.android.ui.logs.LogParser
import com.notice.android.util.NoticeLog
import java.time.LocalDate

/**
 * 运行日志页:按日期分组查看 / 按日期范围筛选 / 复制 / 分享 / 清空 / 返回。
 *
 * (2026-09-20 重做)原实现是程序化拼的默认按钮 + 一个 monospace 大 TextView, 用户报「按钮没有加上效果」
 * —— 实测三个按钮点击**本来就生效**(返回/分享/清空), 缺的是视觉与信息结构。本版改为布局化的设计页:
 * 顶栏(返回 / 标题 / 日期范围)+ 操作条(元信息 / 复制 / 分享 / 清空)+ 日期头分组的列表(级别着色)。
 *
 * 只读展示 + 清空;页面自身不落日志以免自激。
 * 读取沿用 NoticeLog.readAll() 的**默认上限 100_000 字符**(约 200KB): 这是既有护栏(主线程同步读可接受),
 * 本次**刻意不抬高** —— 环形的三个文件合计可达 1.5MB, 但把窗口开到 400k 会带来未经测量的主线程解析开销,
 * 属独立改动(要同时改成 IO 线程读取 + 加载态)。复制/分享走 [SHARE_MAX_CHARS], 同样沿用 100k。
 */
class LogsActivity : AppCompatActivity() {

    private lateinit var list: RecyclerView
    private lateinit var empty: TextView
    private lateinit var daysChip: TextView
    private lateinit var meta: TextView
    private val adapter = LogListAdapter()

    /** 当前日期范围;默认「全部」—— 环形日志可能只剩更早的日期, 默认按天过滤会让页面**假空**。 */
    private var range: LogDayRange = LogDayRange.ALL

    /** 本次展示的原始文本(解析输入);复制/分享复用它, 避免二次读盘。 */
    private var raw: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_logs)
        list = findViewById(R.id.logsList)
        empty = findViewById(R.id.logsEmpty)
        daysChip = findViewById(R.id.logsDays)
        meta = findViewById(R.id.logsMeta)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        findViewById<TextView>(R.id.logsBack).setOnClickListener { finish() }
        daysChip.setOnClickListener { showRangePicker() }
        findViewById<TextView>(R.id.logsCopy).setOnClickListener { copyToClipboard() }
        findViewById<TextView>(R.id.logsShare).setOnClickListener { share() }
        findViewById<TextView>(R.id.logsClear).setOnClickListener { confirmClear() }
        reload()
    }

    /** 切换日期范围(测试直接驱动同一路径, 避免在 Robolectric 里点弹窗列表项的不稳定)。 */
    @VisibleForTesting
    internal fun applyRange(newRange: LogDayRange) {
        range = newRange
        reload()
    }

    private fun reload() {
        raw = NoticeLog.readAll()
        val items = LogListBuilder.build(LogParser.parse(raw), range, LocalDate.now())
        adapter.submit(items)
        val rows = items.count { it is LogListItem.Row }
        val days = items.count { it is LogListItem.DayHeader }
        daysChip.text = "📅 " + range.label + " ▾"
        meta.text = if (rows == 0) "" else "共 " + rows + " 条 · " + days + " 个日期"
        empty.visibility = if (rows == 0) View.VISIBLE else View.GONE
        list.visibility = if (rows == 0) View.GONE else View.VISIBLE
    }

    private fun showRangePicker() {
        val values = LogDayRange.values()
        AlertDialog.Builder(this)
            .setTitle("选择日期范围")
            .setSingleChoiceItems(values.map { it.label }.toTypedArray(), values.indexOf(range)) { dialog, which ->
                applyRange(values[which])
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun exportText(): String =
        LogExporter.export(LogParser.parse(raw), range, LocalDate.now(), SHARE_MAX_CHARS)

    private fun copyToClipboard() {
        val text = exportText()
        if (text.isEmpty()) { toast("暂无日志"); return }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Notice Logs", text))
        toast("已复制到剪贴板")
    }

    private fun share() {
        val text = exportText()
        if (text.isEmpty()) { toast("暂无日志"); return }
        startActivity(
            Intent.createChooser(
                Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text),
                "分享运行日志",
            )
        )
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setTitle("清空运行日志")
            .setMessage("将删除本地日志文件,确定?")
            .setPositiveButton("清空") { _, _ ->
                NoticeLog.clear()
                reload()
                toast("已清空运行日志")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private companion object {
        /** 复制/分享上限:沿用 NoticeLog.readAll() 的 100k 字符, 给 Binder 1MB 事务留余量。 */
        const val SHARE_MAX_CHARS = 100_000
    }
}
```

**(b) 顺手同步 App 内文案（同一能力变更的一部分）**：设置页「运行日志」行的描述仍是旧能力
（client/android/app/src/main/java/com/notice/android/MainActivity.kt:672-675）：

```kotlin
                    "查看/分享最近日志(已脱敏,不含 token 明文)",
```

改为（该文案无任何测试依赖，已 grep 确认）：

```kotlin
                    "查看/按日期筛选/复制/分享最近日志(已脱敏,不含 token 明文)",
```

- [ ] **Step 8: 跑测试确认通过**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests 'com.notice.android.ui.LogsActivityTest' --tests 'com.notice.android.ui.logs.*'"
```
Expected: PASS（LogsActivityTest **10 个用例**：五入口接线 + 日期范围入口点开弹窗 + 空态 + 日期范围重算 + 范围过滤到空 + 复制(有日志/空日志) + 分享发 chooser + 清空二次确认并真删 + 返回结束页面；以及 ui.logs 全部用例）。

- [ ] **Step 9: 提交**

```bash
git add client/android/app/src/main/res/layout/activity_logs.xml \
        client/android/app/src/main/res/layout/item_log_day.xml \
        client/android/app/src/main/res/layout/item_log.xml \
        client/android/app/src/main/res/values/colors.xml \
        client/android/app/src/main/res/values-night/colors.xml \
        client/android/app/src/main/java/com/notice/android/ui/logs/LogListAdapter.kt \
        client/android/app/src/main/java/com/notice/android/ui/LogsActivity.kt \
        client/android/app/src/main/java/com/notice/android/MainActivity.kt \
        client/android/app/src/test/java/com/notice/android/ui/LogsActivityTest.kt
git commit -m "feat(android): 运行日志页重做 - 日期选择/日期分组/级别配色 + 复制分享清空返回五入口"
```

---

## Task 5: App 图标换成自适应图标

**Files:**
- Create: client/android/app/src/main/res/drawable/ic_launcher_background.xml
- Create: client/android/app/src/main/res/drawable/ic_launcher_foreground.xml
- Create: client/android/app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml
- Create: client/android/app/src/main/res/mipmap-anydpi-v26/ic_launcher_round.xml
- Modify: client/android/app/src/main/AndroidManifest.xml
- Delete: client/android/app/src/main/res/drawable/ic_launcher_notice.xml
- Test: client/android/app/src/test/java/com/notice/android/ui/AppIconTest.kt

**Interfaces:**
- Consumes: 用户授权沿用的 upstream 构图（/home/lan/workspace/go/notice/client/android/app/src/main/res/drawable/ic_launcher_foreground.xml、ic_launcher_background.xml，MIT）
- Produces: R.mipmap.ic_launcher / R.mipmap.ic_launcher_round；ic_stat_notice（通知小图标）**保持不变**

- [ ] **Step 1: 写失败测试**

新建 client/android/app/src/test/java/com/notice/android/ui/AppIconTest.kt：

```kotlin
package com.notice.android.ui

import android.content.Context
import android.content.res.XmlResourceParser
import androidx.test.core.app.ApplicationProvider
import com.notice.android.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser
import java.io.File

/**
 * 启动图标守卫(2026-09-20 用户拍板:拿 GitHub notice 的图标, 按本 App 风格微调)。
 *
 * 两条断言都**刻意不依赖** Robolectric 对 AndroidManifest → ApplicationInfo 的映射:
 * robolectric 4.10.3 的 LegacyManifestParser.createPackage() 只填 flags/targetSdkVersion/
 * packageName/processName/className/name/metaData/uid/theme/labelRes/nonLocalizedLabel,
 * **既不填 ApplicationInfo.icon 也不填 roundIcon**(javap 核对;13 个 robolectric jar 中
 * roundIcon 字符串零命中) ⇒ 若用 info.icon 断言, 会与本次改动无关地假红。
 *
 *  1. 两个 mipmap 资源都能取到, 根节点是 <adaptive-icon> 且同时含 background/foreground
 *     —— 钉住"图标确实是自适应图标", 而不是旧那种单层 vector;
 *  2. 源 AndroidManifest.xml 的 icon/roundIcon 指向这两个 mipmap, 且不再引用旧图
 *     —— 钉住"没人把 manifest 改回旧的可绘制资源"。
 *
 * 真机上的最终观感由 Task 6 Step 5 的桌面截图覆盖(本用例只管接线与资源结构)。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AppIconTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun launcherIconResourcesAreAdaptiveIcons() {
        for (id in listOf(R.mipmap.ic_launcher, R.mipmap.ic_launcher_round)) {
            val parser: XmlResourceParser = ctx.resources.getXml(id)
            val tags = ArrayList<String>()
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.START_TAG) tags += parser.name
            }
            assertEquals("根节点必须是 adaptive-icon, 实际: " + tags, "adaptive-icon", tags.firstOrNull())
            assertTrue(
                "必须同时含 background / foreground 两层, 实际: " + tags,
                tags.contains("background") && tags.contains("foreground"),
            )
        }
    }

    @Test
    fun manifestWiresTheNewLauncherIcons() {
        val text = locateManifest().readText()
        assertTrue("icon 必须指向 @mipmap/ic_launcher", text.contains("android:icon=\"@mipmap/ic_launcher\""))
        assertTrue(
            "roundIcon 必须指向 @mipmap/ic_launcher_round",
            text.contains("android:roundIcon=\"@mipmap/ic_launcher_round\""),
        )
        assertFalse("旧单层 vector 不应再被 manifest 引用", text.contains("ic_launcher_notice"))
    }

    /** 单测 JVM 工作目录是模块目录(client/android/app);兼顾从工程根跑的情况, 向上找三个候选路径。 */
    private fun locateManifest(): File =
        generateSequence(File("").absoluteFile) { it.parentFile }
            .mapNotNull { dir ->
                listOf(
                    "src/main/AndroidManifest.xml",
                    "app/src/main/AndroidManifest.xml",
                    "client/android/app/src/main/AndroidManifest.xml",
                ).map { File(dir, it) }.firstOrNull { it.isFile }
            }
            .firstOrNull()
            ?: error("向上找不到 src/main/AndroidManifest.xml(工作目录: " + File("").absolutePath + ")")
}
```

- [ ] **Step 2: 跑测试确认失败**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests 'com.notice.android.ui.AppIconTest'"
```
Expected: **编译失败** Unresolved reference: mipmap（mipmap-anydpi-v26 还不存在）。

- [ ] **Step 3: 背景层**

新建 res/drawable/ic_launcher_background.xml：

```xml
<?xml version="1.0" encoding="utf-8"?>
<!-- 启动图标背景层(2026-09-20 用户拍板:取 GitHub notice(i2534/notice, MIT)的图标构图, 按本 App 风格微调):
     上游底色是深黑(#0A0A0F) + 双色光晕, 这里换成品牌蓝渐变 #1565C0 -> #0D47A1
     (与顶栏 logo 的蓝渐变同族), 两处光晕同样换成本 App 蓝。
     108x108 是 adaptive icon 规范画布, 前景层内容需落在中心 72x72 安全区内。 -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:aapt="http://schemas.android.com/aapt"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">

    <path android:pathData="M0,0h108v108H0z">
        <aapt:attr name="android:fillColor">
            <gradient
                android:type="linear"
                android:startX="0"
                android:startY="0"
                android:endX="108"
                android:endY="108"
                android:startColor="#1565C0"
                android:endColor="#0D47A1"/>
        </aapt:attr>
    </path>

    <!-- 左上光晕(对齐上游构图, 换成品牌蓝 #1E88E5 18%) -->
    <path
        android:fillColor="#1E88E5"
        android:fillAlpha="0.18"
        android:pathData="M-20,-20 A60,60 0 0,1 40,40 A60,60 0 0,1 -20,-20z"/>

    <!-- 右下光晕(#42A5F5 12%) -->
    <path
        android:fillColor="#42A5F5"
        android:fillAlpha="0.12"
        android:pathData="M128,128 A60,60 0 0,1 68,68 A60,60 0 0,1 128,128z"/>
</vector>
```

- [ ] **Step 4: 前景层**

新建 res/drawable/ic_launcher_foreground.xml：

```xml
<?xml version="1.0" encoding="utf-8"?>
<!-- 启动图标前景层:构图取自上游 i2534/notice(MIT)——白色消息气泡 + 铃铛 + 通知红点;
     配色按本 App 风格微调:铃铛 = colorPrimary #1565C0(与顶栏「N」logo 的蓝白关系一致),
     红点 = 本 App 的告警红 #E53935(替代上游 #FF4757)。
     group 平移 24,24 后内容落在 6..54, 落在 108 画布中心的安全区内。 -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">

    <group
        android:translateX="24"
        android:translateY="24">

        <!-- 消息气泡(白) -->
        <path
            android:fillColor="#FFFFFF"
            android:pathData="M30,8C16.745,8 6,17.402 6,29C6,35.627 9.368,41.538 14.75,45.5L12,54L22.5,49.25C24.875,49.75 27.375,50 30,50C43.255,50 54,40.598 54,29C54,17.402 43.255,8 30,8Z"/>

        <!-- 铃铛主体(品牌蓝) -->
        <path
            android:fillColor="#1565C0"
            android:pathData="M30,18C30,17.172 30.672,16.5 31.5,16.5C32.328,16.5 33,17.172 33,18V18.85C36.51,19.59 39,22.58 39,26.25V32.25L41.25,34.5V35.625H21.75V34.5L24,32.25V26.25C24,22.58 26.49,19.59 30,18.85V18Z"/>

        <!-- 铃铛底(品牌蓝) -->
        <path
            android:fillColor="#1565C0"
            android:pathData="M28.5,37.5H34.5C34.5,39.157 33.157,40.5 31.5,40.5C29.843,40.5 28.5,39.157 28.5,37.5Z"/>

        <!-- 通知红点 -->
        <path
            android:fillColor="#E53935"
            android:pathData="M40,15 A5,5 0 1,1 40,25 A5,5 0 1,1 40,15z"/>
    </group>
</vector>
```

- [ ] **Step 5: adaptive-icon 声明 + manifest + 删旧图**

res/mipmap-anydpi-v26/ic_launcher.xml 与 res/mipmap-anydpi-v26/ic_launcher_round.xml（两个文件内容相同）：

```xml
<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@drawable/ic_launcher_background"/>
    <foreground android:drawable="@drawable/ic_launcher_foreground"/>
</adaptive-icon>
```

AndroidManifest.xml 的 application 两行改为：

```xml
        android:icon="@mipmap/ic_launcher"
        android:roundIcon="@mipmap/ic_launcher_round"
```

删除旧图（全仓库仅 manifest 引用过它）：

```bash
git rm client/android/app/src/main/res/drawable/ic_launcher_notice.xml
```

- [ ] **Step 6: 跑测试 + 构建资源**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest --tests 'com.notice.android.ui.AppIconTest'"
make -C client/android ui GRADLE_ARGS=":app:assembleDebug"
```
Expected: 测试 PASS；assembleDebug **BUILD SUCCESSFUL**（这条同时验证 adaptive-icon 与 vector gradient 语法可编译）。

- [ ] **Step 7: 提交**

```bash
git add client/android/app/src/main/res/drawable/ic_launcher_background.xml \
        client/android/app/src/main/res/drawable/ic_launcher_foreground.xml \
        client/android/app/src/main/res/mipmap-anydpi-v26/ \
        client/android/app/src/main/AndroidManifest.xml \
        client/android/app/src/test/java/com/notice/android/ui/AppIconTest.kt
git commit -m "feat(android): 启动图标改为自适应图标(沿用 GitHub notice 构图, 配色按本 App 品牌蓝微调)"
```

---

## Task 6: 全量回归 + 真机验证 + 文档沉淀

**Files:**
- Modify: docs/superpowers/notes/2026-09-18-notice-android-ui-gap-verify.md
- Modify: client/AGENTS.md（§11「运行日志」一条）

**Interfaces:**
- Consumes: Task 1-5 的全部产物
- Produces: 真机证据（截图 + uiautomator 坐标）、notes 的「UI 二次调整」章节、遗留未验证项清单

- [ ] **Step 1: 全量单测回归**

```bash
make -C client/android ui GRADLE_ARGS=":app:testDebugUnitTest"
```
Expected: **0 failures / 0 errors**（本次前基线：26 suites / 225 tests；本次新增 MainTopBarLayoutTest、LogParserTest、LogDayFilterTest、LogListBuilderTest、LogExporterTest、LogsActivityTest、AppIconTest 共 7 个测试类）。

- [ ] **Step 2: 装机**

```bash
make -C client/android ui GRADLE_ARGS=":app:installDebug"
adb -s 9YE0218516009203 shell am start -n com.notice.android/.MainActivity
```
注意：**不要**同时跑第二个 gradle 进程；installDebug 用固定 debug keystore，会保留真机数据。

- [ ] **Step 3: 证据 1 —— 顶栏合并（真机）**

```bash
adb -s 9YE0218516009203 shell uiautomator dump /sdcard/ui.xml
adb -s 9YE0218516009203 shell cat /sdcard/ui.xml | tr '>' '\n' | grep -E "organizeSeg|filterSeg|listHint|stateText|topRowDivider|listView"
adb -s 9YE0218516009203 exec-out screencap -p > /tmp/verify-main.png
```
Expected：organizeSeg 与 filterSeg 的 bounds **y 区间相同**；listHint / stateText / topRowDivider **完全不再出现**；listView 的 top 紧贴顶栏分隔线。截图人工确认无重叠、文案不截断。

- [ ] **Step 4: 证据 2 —— 日志页（真机）**

路径：主界面 ⚙ → 设置面板下滑 → 「运行日志」。依次抓：
1. 默认页（顶栏 3 个 chip + 操作条 3 个 chip + 日期头 + 级别着色条目）；
2. 点「📅 全部 ▾」→ 日期选择弹窗（4 项）；
3. 选「最近 7 天」→ 页面显示「📅 最近 7 天 ▾」+ 元信息「共 N 条 · M 个日期」；
4. 点「📋 复制」→ 真机剪贴板里应是**同样范围**的文本（命令行读不到剪贴板时，用任意输入框长按粘贴人工确认，并在 notes 记录验证方式）；
5. 点「📤 分享」→ dumpsys window 的 mCurrentFocus 应为 HwChooserActivity；
6. 点「🗑 清空」→ 二次确认弹窗 → **点取消**（除非确认要清掉真机日志）。

```bash
# 九个 id 必须全部真实存在(Task 4 Interfaces 的 id 契约靠这一步兑现)
adb -s 9YE0218516009203 shell uiautomator dump /sdcard/logs.xml
adb -s 9YE0218516009203 shell cat /sdcard/logs.xml | tr '>' '\n' | grep -E "logsBack|logsTitle|logsDays|logsMeta|logsCopy|logsShare|logsClear"
# 分享时的窗口焦点(应为 HwChooserActivity)
adb -s 9YE0218516009203 shell dumpsys window | grep -m1 mCurrentFocus
adb -s 9YE0218516009203 exec-out screencap -p > /tmp/verify-logs.png
```
Expected：九个 id 全部命中；每个控件点击都有可观察结果（窗口切换 / 弹窗 / 列表变化），页面**不再**是默认灰色按钮。

- [ ] **Step 5: 证据 3 —— 桌面图标（真机）**

```bash
adb -s 9YE0218516009203 shell input keyevent KEYCODE_HOME
adb -s 9YE0218516009203 exec-out screencap -p > /tmp/verify-icon.png
```
Expected：Notice Spike 的图标是**自适应**（品牌蓝底 + 白色气泡 + 蓝铃铛 + 红点），与相邻 upstream Notice 视觉同族；不再是整块蓝色方块。若华为桌面缓存了旧图标，先 force-stop 桌面进程或重插拔后再确认，并把结论写进 notes。

- [ ] **Step 6: 文档沉淀**

在 docs/superpowers/notes/2026-09-18-notice-android-ui-gap-verify.md 末尾追加一节。**提交前必须把模板里每一处「填 <...>」替换成实测值**，并跑 `grep -n "填 <" docs/superpowers/notes/2026-09-18-notice-android-ui-gap-verify.md` 确认零命中 —— 否则沉淀进库的就是一句没有证据的悬空话：

```markdown
## UI 二次调整(2026-09-20, 用户逐条拍板)

**裁定**: ①顶栏组织切换与全部/未读合并到一行(删列表顶部提示行 + stateText) ②日志页加日期选择
(今天/最近3天/最近7天/全部)+ 日期分组 ③日志页加「复制」入口 ④图标取 GitHub notice 的自适应图标,
配色按本 App 品牌蓝微调。

**与设计稿的偏离**: mockup-b 的 .note/.newest「列表顶部单行」不再存在; 日志页此前无设计稿,
本次按 upstream 日志页的信息结构 + 本 App 设计 token 自研(见 plan 2026-09-20-notice-android-ui-second-pass.md)。

**真机证据**(COL-AL10 / API29 / density 3.0 / serial 9YE0218516009203, 执行日期: 填 <YYYY-MM-DD>):
- 顶栏: uiautomator dump 实测 organizeSeg bounds=填 <[x1,y1][x2,y2]>, filterSeg bounds=填 <...>(两者 y 区间必须相同);
  grep 全页无 listHint / stateText / topRowDivider(填 grep 命令与退出码/输出)。
- 日志页: dump 命中 logsBack / logsTitle / logsDays / logsMeta / logsCopy / logsShare / logsClear(填 grep 输出);
  日期弹窗 4 项(填截图结论); 「最近 7 天」下元信息=填 <共 N 条 · M 个日期>;
  分享 mCurrentFocus=填 <窗口名>; 清空二次确认=填 <弹窗标题, 点取消后的结果>。
- 图标: 桌面观察: Notice Spike 图标=自适应(填观察结论); 若华为桌面缓存旧图, 填处置方式与复验结果。
- 截图不入库(二进制约 1-3MB): 证据以**上面的数字 + 命令 + 原始输出**为准;若用户要求留档, 由用户决定是否另存 docs/superpowers/notes/2026-09-20-ui-second-pass/ 并 git add。

**遗留未验证**: 深色主题下日志页级别配色的对比度; 华为桌面图标缓存行为(旧图标是否会被替换);
Android 13+ themed icon(monochrome 层)未做。
**已知边界(非缺陷)**: 日志页读取沿用 NoticeLog.readAll() 的 100k 上限(既有护栏), 因此"最近 7 天"
只覆盖环形文件最后 100k 字符对应的时段; 想放开历史窗口须先改成 IO 线程读取 + 加载态(未做, 见本计划 §「已知取舍」)。
```

同时把 client/AGENTS.md 第 11 节的「运行日志」一条改为下面这一版。**原文（已核对：client/AGENTS.md 第 116-117 行）**是：

```markdown
- **运行日志（2026-09-15）**：NoticeLog 统一门面（logcat + filesDir/logs 环形文件 512KB×3,两个出口均脱敏），
  设置页「运行日志」可查看/分享/清空；纯 JVM 测试依赖 unitTests.isReturnDefaultValues = true（勿删）。
```

改为：

```markdown
- **运行日志（2026-09-15；2026-09-20 日志页重做）**：NoticeLog 统一门面（logcat + filesDir/logs 环形文件 512KB×3,两个出口均脱敏），
  设置页「运行日志」可查看/按日期范围筛选(今天/最近3天/最近7天/全部)/复制/分享/清空；
  页面层 = ui/logs 纯函数层(解析/过滤/分组/导出, 全部 JVM 单测覆盖) + LogsActivity 视图层;
  纯 JVM 测试依赖 unitTests.isReturnDefaultValues = true（勿删）。
```

- [ ] **Step 7: 最终提交(只提交, 不 push)**

```bash
git add docs/superpowers/notes/2026-09-18-notice-android-ui-gap-verify.md client/AGENTS.md
git commit -m "docs: 记录 UI 二次调整(顶栏合并/日志页重做/自适应图标)与真机验证证据"
git log --oneline -6
```
Expected: 计划文档 1 个 + Task 1-6 的 6 个 = **7 个提交**依次在 master 上；工作树干净。

---

## Self-Review（写完自查，逐条核对）

**1. 裁定覆盖**

- 裁定 1（A：合并一行）→ Task 1：布局 + Activity 减法 + MainTopBarLayoutTest 三条断言钉死「同一行」与「提示行已删」。
- 裁定 2（A：日期选择 + 日期区分）→ Task 3（LogDayRange、LogDayFilter、LogListBuilder 与单测）、Task 4（📅 chip 弹窗 + 日期头）、Task 6 Step 4（真机弹窗与切换截图）。
- 裁定 3（加复制）→ Task 4 Step 7 的 copyToClipboard、Task 4 Step 1 的**行为级**守卫（`copyWithLogsWritesFilteredTextToClipboard` 断言剪贴板内容、`copyWithEmptyLogsShowsToast` 断言空态分支）、Task 6 Step 4 第 4 点。
- 裁定 4（图标，可微调）→ Task 5（两图层 + adaptive-icon + manifest + AppIconTest）、Task 6 Step 5（桌面截图）。
- 用户原话里的「按钮没有加上效果」→ Task 4 重做视觉 + Task 4 Step 1 接线守卫 + Task 6 Step 4 真机逐控件验证。

**2. 占位符扫描**

无 TODO / TBD；每个 Task 的代码块都是可直接落盘的完整实现；每个跑测试步骤都给了命令与期望结果。Task 6 Step 6 的 notes 模板含「填 <...>」形式的**实测数据槽位**，由执行者按 Step 3-5 的结果填入，且 Step 6 明确要求提交前 `grep -n "填 <"` 必须零命中 —— 这是验证记录表格，不是实现占位符。

**3. 类型与命名一致性**

LogEntry(day,time,level,tag,message)、LogParser.parse、LogDayRange.TODAY/LAST_3/LAST_7/ALL、LogDayFilter.allowedDays/toDate/label、LogListBuilder.build/UNKNOWN_DAY_LABEL、LogExporter.export/format、LogListItem.DayHeader/Row、控件 id 契约（logsBack、logsTitle、logsDays、logsMeta、logsCopy、logsShare、logsClear、logsList、logsEmpty）在各 Task 间一致；Task 4 消费的名字与 Task 2、3 产出的名字已逐一核对。

**4. 已知取舍（写清楚，便于评审挑战）**

- 日志页默认范围取「全部」而非 upstream 的「1 天」：环形文件上限只有 1.5MB 且真机上日志常来自更早日期，默认按天过滤会让页面**假空**；用户可在 📅 里自行选「今天」。
- 分享沿用既有 EXTRA_TEXT 纯文本（不加 FileProvider）：只改视觉与范围，不扩大权限面；与 upstream 分享 .txt 文件的差异记入 notes。
- 不重写 NoticeLog / LogFileSink：本次只新增只读用法（NoticeLog.readAll() 的**默认 100k 上限**），落盘格式与脱敏逻辑零改动。**刻意不把窗口开到 400k**：那会让 onCreate 主线程多读+多解析 4 倍数据（未经测量），且与现有 KDoc「若日后抬高上限，请改到 IO 线程」的护栏冲突；放开历史窗口属独立改动（IO 线程 + 加载态）。
- **两个尚无仓内先例的 Robolectric 用法（Task 4/5 的残留风险，均有退化路径）**：① Robolectric.buildActivity(...).setup() 拉 AppCompat Activity——现有用例只 inflate 布局或直接建 View；若整类报错，按 Task 4 Step 1 后的退化说明处理。② ctx.resources.getXml(R.mipmap.ic_launcher) 读 adaptive-icon——若 Robolectric 读不到，退化为"用 AppIconTest 里现成的向上搜索 helper 读两个源 XML 文件并断言根节点/图层"，两条断言同样成立（只是从"编译后的资源"退到"源文件"）。
- 不做 minSdk 以下的兼容分支：minSdk 29 ⇒ adaptive icon 与 java.time 都可直接用，无需 desugaring。
---

## 两阶段评审记录（2026-09-20，/two-stage-review）

**阶段 1：Lead 自审（已修）**

| 发现 | 证据 | 处置 |
|---|---|---|
| **AppIconTest 会假红**：原用 `info.icon` / `info.roundIcon` 断言 | `javap -p -c` Robolectric 4.10.3 的 `LegacyManifestParser.createPackage` 只填 flags/targetSdkVersion/packageName/processName/className/name/metaData/uid/theme/labelRes/nonLocalizedLabel；13 个 robolectric jar 解包后 `roundIcon` 命中 0（注意：`grep -a` 直接查 jar 无效，zip 条目是压缩的） | 改为两条与框架映射无关的断言：`getXml(R.mipmap.ic_launcher(_round))` 根节点必须是 `adaptive-icon` 且含 background/foreground；源 manifest 必须指向两个 mipmap 且不再引用旧图 |
| 计划缺「先提交计划文档」一步 | — | Task 1 增 Step 0 |
| gradle 任务名与仓库既有写法不一致 | `rebuild-ui.sh:24` 用 `:app:testDebugUnitTest` | 全部命令补 `:app:` |
| AGENTS 替换步骤没给「原文」 | `client/AGENTS.md:116-117` | 补齐原文 |

**阶段 2：两个干净 subagent 独立审核（新上下文，按模块拆面；均已修复）**

- **A（Task 1-3）**
  - **阻断**：`MainTopBarLayoutTest` 用 `R.id.listHint/topRowDivider/stateText` 断言「视图不存在」，但同一 Task 又把这三个 id 从布局删掉 ⇒ R 符号消失 ⇒ Kotlin `Unresolved reference` ⇒ Step 5 永远达不到 PASS。→ 改用 `Resources.getIdentifier(name, "id", pkg) == 0`（Robolectric 的 `ShadowLegacyAssetManager` / `ShadowArscAssetManager` 都实现了 `getResourceIdentifier`），顺带让测试在改动前就能编译、红是真断言红。
  - 次要：只查「上一兄弟含两个分段」钉不住「第二行」 → 新增 `mergedRowIsTheTopBarSecondRow`。
  - 次要：范围过滤与分组的交互、LAST_7 跨年未覆盖 → 补 `keepsOnlyInRangeRowsAndStillInsertsDayHeaders` 与 LAST_7 断言（`date` 复核 `2026-01-02 - 6d = 2025-12-27`）。
- **B（Task 4-6）**
  - **重要**：`DISPLAY_MAX_CHARS = 400_000` 让主线程读取变成旧实现的 4 倍，且与它自己引用的既有 KDoc 护栏（100k 可接受；抬高须改 IO 线程）矛盾 → **改回 `NoticeLog.readAll()` 默认 100k**，KDoc 写清真话，并在 notes 记下「放开历史窗口」的边界。
  - **重要**：日期范围测试是**假绿**（只断 chip 文案）、五入口测试只能证明「挂了监听」（复制挂到 share() 也绿）→ 重写为**行为级**：种子日志文件后断言「共 N 条 · M 个日期」随范围变化、复制写入剪贴板、分享发起 chooser、清空弹二次确认且确认后文件真被删。
  - 次要：Task 4 Interfaces 承诺的 9 个 id 在 Task 6 没有 dump → Step 4 补 uiautomator dump；Step 3 的 grep 漏了 `topRowDivider`；notes 模板的证据行是自指悬空引用 → 改成「必须填实测数字 + 命令 + 原始输出」，并加「提交前 `grep -n "填 <"` 零命中」的收尾规则；App 内设置页「运行日志」行描述未同步 → MainActivity 一并改（Files/Step 9/§3 表同步）。

**两位审核都确认无发现的面**：可编译性（Kotlin/XML/dimen 引用/注释无双连字符）、Task 间命名与 id 契约、§0 四条裁定落法、AGENTS §1/§11 护栏、TDD 红绿路径、Makefile 命令形式、计划自述的关键事实（26 suites/225 tests 基线、旧图仅 manifest 引用、上游 pathData 逐字一致）。

**审核明确标注的残留风险（无仓内先例，已写入「已知取舍」并给退化路径）**：`Robolectric.buildActivity(...).setup()` 拉 AppCompat Activity；`Resources.getXml()` 读 anydpi-v26 的 adaptive-icon。

