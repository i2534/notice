# 知了 Android —— md 主题取色（R11）+ 折叠提示统一（R1）Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 两件事：①修掉「**App 内主题 ≠ 系统主题时，md 里的行内 `code`（及代码块/链接/引用/列表符号/分隔线）取到另一套色板，文字看不见**」（R11，真机双向实测 1.16:1 / 1.05:1）；②把**列表的折叠提示收敛到同一口径**：会话气泡与单列表卡片统一为 **38dp 渐变遮罩、末端色 = 承载容器底色**（气泡现在**完全没有**提示），形态由用户 2026-09-26 裁定为 **A（统一 38dp 遮罩）**、范围为 **两个列表都要**。

**Architecture:**

1. **R11 是"取色上下文"错位，不是配色错**：App 内主题经 `AppCompatDelegate.setDefaultNightMode` 施加在 **Activity 的资源覆盖**上（`appcompat 1.7.0`：`AppCompatDelegateImpl.attachBaseContext2` 对 `ContextThemeWrapper`（Activity 即此类）走 `applyOverrideConfiguration`；`updateResourcesConfiguration` 是另一条分支），而 `ui/Markdown.kt` 用 **`ctx.applicationContext`** 构建 Markwon 并解析 `@color`（Markwon 4.6.2 在 build 时把颜色烤成 int），缓存键也取自 application context 的 `uiMode`。于是 Markwon 侧 = 系统色板，正文 `TextView` 侧 = App 设置色板（`MessageBodyView.kt:277` 用 Activity 上下文取 `onSurface`）⇒ 行内 code 的底色与字色来自相反色板。
   **修法 = 按"调用方 Context 的生效配置"取色 + 缓存键改成生效 `uiMode`**；用 `ctx.applicationContext.createConfigurationContext(生效配置)` 造一个"Application 级 Resources + 覆盖配置"的 Context：既拿到正确色板，又**不持有 Activity**（与原先用 applicationContext 一样不泄漏）。已核实：Markwon core 全程不读 `Theme`/`?attr/`（只 `ctx.getColor` + `resources`）⇒ 换配置 Context 不会丢任何取色。
2. **R1 是"提示三处各写各的"**：折叠**判据**已共用（`NoticeViewModel.shouldCollapse()` + `COLLAPSE_LINES = 5`），提示却分别是"气泡没有 / 卡片 XML `bg_fade` / 会话行 ellipsize"。修法 = **抽一份契约 `CollapseFade`（38dp 高、覆盖 36dp、末端色 = 容器底色），两处列表都走它**。
   ⚠ **两种载体不是随意的**（**2026-09-26 实测订正**）：卡片根是 `match_parent`，遮罩可以是独立 View；气泡 `bubble` 是 **`wrap_content`** ⇒ **不在气泡里新增整宽子 View**。**实测机制（不是"加了整宽子就一定撑宽"）**：vertical `LinearLayout` **仅当全部直接子 View 都是 `match_parent`** 时才把 `wrap_content` 容器撑到可用整宽；气泡里始终有 `wrap_content` 兄弟（标题行/正文/meta），此时单个 `match_parent` 子只会被**反向拉伸到内容宽、气泡宽度不变**（实测证据 `/tmp/task2-fix1-evidence/02-mutation-probe.txt`、`/tmp/task2-fix1-evidence/03-synthetic.txt`）。`foreground` 载体仍保留，理由改为**零测量参与 + 不在 `wrap_content` 容器里加 View + 该失效形态（直接子全为 `MATCH_PARENT`）真实存在**（同族先例：`MessageBodyView.onMeasure` KDoc 记录了"子文本段全为 MATCH_PARENT 时会量得比容器宽"，该文件为此自实现 `setMaxWidth`）。故气泡的载体 = **正文自己的 `foreground`**（不参与测量，且 `View.draw` 在 `dispatchDraw` 之后画它 ⇒ 盖在正文上、宽度 = 正文宽）。两种载体共用同一个 `CollapseFadeSpec` 与同一套守卫。
3. 两件事都不动协议/FFI/Room schema；R11 只改一个**生产**文件（`Markdown.kt` + 其守卫测试），R1 改 2 个 Kotlin + 1 个布局 + `dimens.xml`（+ 删 1 个已无用的 drawable）。

**Tech Stack:** Kotlin / 原生 View（无 Compose）/ Markwon 4.6.2 / androidx.appcompat 1.7.0 / Robolectric 4.10.3 + JUnit4 / Gradle(AGP 8.7.3, Gradle 8.9)。

**Spec:** 本计划无独立 spec —— 依据是问题台账 `docs/superpowers/notes/2026-09-25-android-render-and-background-notify-open-issues.md` 的 **§1.11 R11**（主题混用，含双向像素级实测与 AppCompat 字节码证据）、**§1.2 / §1.2.1 R1**（三种列表提示口径对照 + 2026-09-26 用户裁定"两个列表都要、形态 A"）、以及渲染 spec `docs/superpowers/specs/2026-09-19-android-markdown-resource-rendering-design.md` **§15.3**（折叠语义与"气泡无提示"的已知偏差）。用户 2026-09-26 口径：**①提示形态 = 统一 38dp 渐变遮罩 ②R11 与 R1 放同一个 plan**。

---

## Global Constraints

以下约束**每个任务都隐含适用**：

- **命令一律在 `client/android` 下执行**；快路径 `bash client/android/rebuild-ui.sh <gradle 任务…>`（宿主直跑 Gradle，增量秒级）；改 `core/` 时才必须回 `bash client/android/build-all.sh`。本计划**不改 `core/`**。
- **回归基线**：全量 JVM 单测 **358 例 0 失败**（`client/AGENTS.md` §11 末尾）。本计划 Task 1 **净 +2**（删 1 条假信心守卫 + 加 3 条）、Task 2 **+7** ⇒ 预计 **367**。**以实际运行为准**，跑完把真实数字回写 `client/AGENTS.md` §11（不得沿用预估）。
- **不得用"删用例/放宽断言"换绿灯**：任何既有用例若因本计划变红，**只允许改它的前提或换成等价更严的断言**，并在报告里逐条给出 before/after；**禁止**删除用例、放宽阈值、或把断言改成恒真。要放宽必须先停下来报告。
- **不动**：`core/`、FFI 导出面、MQTT 报文、Room schema（本计划无迁移）、包名 `com.notice.android`、主题名 `Theme.NoticeSpike`、logcat tag `Notice`。
- **颜色/尺寸**：新增属性只用 `@color/*` 与 `@dimen/*`。
  - 遮罩高度引用既有 **`@dimen/msg_card_fade_h`**（38dp；`DesignTokenTest.layoutsActuallyUseTheTokens` 断言 `item_message.xml` 仍引用它，**不得**让该引用消失）。
  - **新增** `@dimen/msg_card_fade_overlap` = **36dp**（遮罩压在正文上的覆盖量）；`item_message.xml` 里那个既有的 `-36dp` 字面量**保持不动**，由守卫断言它与新 dimen 相等。
    （订正一个曾写错的理由：`<dimen name="x">-36dp</dimen>` 本身是合法的，真正的原因是"本轮不动既有卡片布局的写法，改由 dimen + 守卫把两侧钉在一起"。）
  - 已知副作用（**既有、本轮不变**）：卡片遮罩 38dp 高 + `-36dp` 上边距 ⇒ 净高 **+2dp**，时间戳因此比"无遮罩时"低 2dp。这不是本计划引入的，别在报告里写成"零位移"。
- **不改设计稿** `docs/superpowers/design/notice-android-ui-mockup-b.html`（它没有定义气泡折叠提示；用户已在台账 §3 第 2 项裁定形态）。
- **已知近似（如实登记，不在本轮修）**：折叠判据 `shouldCollapse` 是**近似**（`\n ≥ 5 || length > 200`）⇒ 加了遮罩后，"200+ 字符但不足 5 行"的消息会**显示遮罩却没有真正截断**。计划不修改判据，但 Task 3 必须把这条写进台账 §4。
- **提交**：每任务末尾一次 commit，**不 push**；message 用中文、格式 `<type>(<scope>): <描述>`；**不要 `git add -A`**（列具体文件）。
- **台账同步（每任务完成即回写，不留"已完成而无证据"）**：
  - Task 1 → 台账 §1.11 状态、§3 第 18 项、§4 的 R11 行。
  - Task 2 → 台账 §1.2.1、§3 第 2 项、§4 的 R1 行。
  - Task 3 → `client/AGENTS.md` §11 追加结论段 + 渲染 spec §15.3 把"气泡折叠无提示"的已知偏差改写为"已统一 38dp 遮罩"（**多段（含资源 URL）路径的截断本身仍未修**，这句必须保留）。
- **真机**：COL-AL10 / API 29 / 1080×2280 / density 3.0 / fontScale 1.15；已装 release 签名包（`versionName 1.1.0` / `versionCode 3`），**只能用 release 构建覆盖安装**（debug 变体签名不同，`install -r` 必失败）。**系统深色被 ROM 锁**：`dumpsys uimode` 显示 `mNightModeLocked=true`，`adb shell cmd uimode night no` **无效**，只能走「设置→显示和亮度→深色模式→全天开启」开关。
- **不需要注入任何消息**：用库里既有的 m3「notice/test markdown 结构」（含行内 `code`、引用、列表、粗体）与 notice/llama 长消息。**若确需注入，必须先取得用户单独授权**（台账 §1.9 的规矩）。
- **`adb install` 需用户授权**：Task 3 的安装步骤执行前必须问一次。
- **设备状态必须可还原**：Task 3 开始前记录原状（系统 `uimode` / App 主题选中项 / 顶栏采样），**任何退出路径（成功、失败、中止）都先还原**，并按 Step 5 的方式复核。

## Review Focus

以下是台账隐含、但**任务自己的测试未必覆盖**的五类输入/失败模式（最可能咬人的排前面）：

1. **气泡宽度回归（最高危，但口径已订正）**：气泡是 `wrap_content`，**不得在气泡里新增整宽子 View** —— 本约束由 **结构断言**守（`CollapseFadeTest`：`bubble` 的直接子不得为 `MATCH_PARENT`）。⚠ **订正（2026-09-26 实测）**：`MATCH_PARENT` 子**并不必然**把气泡量成整行宽 —— vertical `LinearLayout` 仅当**全部直接子**都是 `match_parent` 时才撑满可用整宽；存在 `wrap_content` 兄弟时它只会被反向拉伸到内容宽、气泡宽度不变（见 Architecture §2 与 `/tmp/task2-fix1-evidence/` 的变异/合成长气泡证据）。→ Task 2 的 `collapsedBubbleDoesNotWidenToTheWholeRow`（独立于遮罩功能，专守测量）。
2. **其它 Context 入口**：`Markdown.render(ctx)` 在生产里已无调用方（只有 `MessageBodyView.textBlock` → `applyNormalized(tv, …)` → `tv.context`），但 `render(ctx, …)` 是 public API。若有调用方传 `applicationContext`，必须**仍然跟随系统配置**（不能为修 R11 把颜色硬编码成"永远夜间"）。→ Task 1 的 `applicationContextCallersStillFollowTheApplicationConfiguration`。
3. **切主题后缓存必须重建**：App 内切浅/深色**只重建 Activity、不杀进程**，缓存键必须是**生效** `uiMode`，否则切完仍用旧色（线上现象的成因之一：进程内单例的键取自 application context，永远不随 App 内设置变化）。→ Task 1 的 `markwonRebuildsWhenTheEffectiveUiModeChanges`。
4. **遮罩末端色必须等于承载它的容器底色，且必须按侧取**：卡片 = `surface`；气泡 = **该侧** `bubbleMe` / `bubbleThem`（蓝泡上套灰带会露馅；气泡底色是 `ConversationAdapter` 代码设的 GradientDrawable，XML 里没有可引用的底色）。→ Task 2 的 `fadeSpecCarriesTheSharedGeometryAndTheContainerColor` + `bubbleEndColorIsTheSameSideBubbleColor` + **两处接线守卫**（读回 `specOf(...).endColor` 断言"该侧色"，不只断言 `visibility` —— 只断言 visibility 的话，把两侧写反或写死一侧颜色仍会全绿）。
5. **多段（含资源 URL）路径的折叠截断本身仍未修**（台账 §1.3 R2 / 渲染 spec §15.3）：提示加上后，多段路径的遮罩会遮住"被夹高度"的硬裁边，**看起来像渐隐、实际仍是硬裁**。任何文档/注释/验收都**不得**写成"R2 已全修"或"折叠已完备"；验收时必须先声明用例属"单段"还是"多段"。→ Task 2 的注释 + Task 3 Step 7/8 的措辞核对。

---

## File Structure

| 文件 | 责任 | 本计划动作 |
|---|---|---|
| `client/android/app/src/main/java/com/notice/android/ui/Markdown.kt` | Markwon 单例：按生效主题构建/缓存 | Modify（`markwon()` + 类 KDoc） |
| `client/android/app/src/main/java/com/notice/android/ui/CollapseFade.kt` | **折叠提示唯一契约**：规格（末端色 + 几何）+ 两种载体（View / 正文 foreground） | Create |
| `client/android/app/src/main/res/values/dimens.xml` | 尺寸令牌 | Modify（新增 `msg_card_fade_overlap` = 36dp） |
| `client/android/app/src/main/res/layout/item_message.xml` | 单列表卡片布局 | Modify（遮罩 View 去掉 `@drawable/bg_fade`；View 与 `@dimen/msg_card_fade_h`、`-36dp` 全保留） |
| `client/android/app/src/main/res/layout/item_bubble.xml` | 会话气泡布局 | **不加任何 View**；只在 `bubbleBody` 注释里补一句"折叠提示由 `CollapseFade` 画在正文 `foreground`，不要在此加整宽遮罩 View" |
| `client/android/app/src/main/java/com/notice/android/ui/ConversationAdapter.kt` | 气泡 bind | Modify（折叠块：`CollapseFade.applyToBody`） |
| `client/android/app/src/main/java/com/notice/android/ui/list/MessageItemView.kt` | 卡片 bind | Modify（`CollapseFade.applyToFadeView`） |
| `client/android/app/src/main/res/drawable/bg_fade.xml` | 卡片遮罩的 XML 渐变 | **Delete**（改由 `CollapseFade` 代码绘制；全仓唯一运行时引用在 `item_message.xml:52`） |
| `client/android/app/src/test/java/com/notice/android/ui/MarkdownWiringTest.kt` | Markwon 接线守卫 | Modify（删 1 条假信心守卫、加 3 条） |
| `client/android/app/src/test/java/com/notice/android/ui/CollapseFadeTest.kt` | 折叠提示守卫（契约 + 两种载体接线 + 几何 + 气泡测量） | Create |

---

### Task 1: R11 —— Markwon 按「生效主题」取色与缓存

**Files:**
- Modify: `client/android/app/src/main/java/com/notice/android/ui/Markdown.kt:18-27`（类 KDoc）、`:42-57`（`markwon()`）
- Test: `client/android/app/src/test/java/com/notice/android/ui/MarkdownWiringTest.kt`

**Interfaces:**
- Consumes: 无（第一个任务）
- Produces: `Markdown.render(ctx: Context, content: String): Spanned` 与 `Markdown.applyNormalized(tv: TextView, normalized: String)` **签名与覆盖范围不变**，但语义收紧为：**颜色一律按 `ctx` 的生效 `resources.configuration`（含 AppCompat 的 in-app 夜间覆盖）解析**；`Markdown.resetForTest()` 不变。Task 2/3 依赖这条语义（`MessageBodyView` 传的是 `TextView.context`，即 Activity/覆盖层上下文）。

- [ ] **Step 1: 写失败测试（3 条新守卫 + 删 1 条假信心守卫）**

把 `client/android/app/src/test/java/com/notice/android/ui/MarkdownWiringTest.kt` 改成下面这样。**两条既有用例的断言与覆盖范围不变**，只是新 helper 把"取 Application 的字段"由 `ctx` 更名 `app`，用例体内的标识符与 cast 写法随之微调（**不是**"原样不动"）；**删除** `markwonIsRebuiltAfterUiModeChange` —— 它用 `RuntimeEnvironment.setQualifiers("+night")` 改 **application** 配置，只覆盖**系统主题驱动**那条路径（该路径在旧实现下本来就会重建 ⇒ 它恒绿），**看不见**真正的缺陷：AppCompat 的 in-app 夜间覆盖只改 **Activity** 资源、不改 application 配置；随之删掉只被它用到的 `org.robolectric.RuntimeEnvironment` import：

```kotlin
package com.notice.android.ui

import android.content.Context
import android.content.res.Configuration
import android.text.Spanned
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.notice.android.R
import com.notice.android.ui.markdown.NoticeConfigAccess
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Task 8 接线回归(JVM / Robolectric);A2-5 起只保留与**文本段**渲染相关的能力。
 *
 * A2-5 删除项(图片改块级 View 后已无对应实现):
 *  - `Markdown.apply` 与内联 AsyncDrawable 的 schedule/unschedule —— 连同针对 `isAttached()`、
 *    unschedule 的用例一并删除(A3 图片路径已从代码里移除);
 *  - A3 内联 loader 的 URL 补全(同一 loader 只读一次配置)—— 覆盖已由
 *    [com.notice.android.ui.markdown.ResourceUrlResolverTest] 的 readsConfigOncePerInstance 接管。
 *
 * 本文件继续钉住三类容易"看着对、其实没接上"的行为:
 *  1. `render` 仍产出样式 span(粗体/链接);
 *  2. 链接交给系统 ACTION_VIEW(自定义 LinkResolver 生效);
 *  3. **主题取色按调用方的生效配置**(R11,2026-09-26 订正):原第 3 条"Markwon 单例按 uiMode 失效"
 *     用 `RuntimeEnvironment.setQualifiers("+night")` 改 **application** 配置,只覆盖**系统主题驱动**
 *     那条路径 —— 该路径在旧实现下本来就会重建,所以旧用例恒绿;真正的缺陷(AppCompat 的 in-app 夜间
 *     覆盖只改 **Activity** 资源、不改 application 配置)它**看不见**。旧用例已删除,由本文件末尾三条
 *     取代 —— 新守卫按**调用方生效配置**取色/作缓存键,覆盖了该条件。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MarkdownWiringTest {
    private val app: Context get() = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        NoticeConfigAccess.installForTest(null)
        Markdown.resetForTest()
    }

    // —— 既有两条:断言与覆盖范围不变(ctx→app 更名带来的标识符微调) ——

    @Test
    fun renderStillProducesSpansForMarkdown() {
        Markdown.resetForTest()
        val sp = Markdown.render(app, "**粗体** 与 [链接](https://example.com/a)")
        val names = sp.getSpans(0, sp.length, Any::class.java).map { it.javaClass.simpleName }
        assertTrue(names.toString(), names.contains("StrongEmphasisSpan"))
        assertTrue(names.toString(), names.contains("LinkSpan"))
    }

    @Test
    fun linkResolverStartsViewIntent() {
        val resolver = com.notice.android.ui.markdown.MessageLinkResolver(app)
        resolver.resolve(TextView(app), "https://example.com/a")
        val started = org.robolectric.Shadows.shadowOf(app as android.app.Application).nextStartedActivity
        assertEquals(android.content.Intent.ACTION_VIEW, started.action)
        assertEquals("https://example.com/a", started.data.toString())
    }

    // —— R11 新守卫 ——

    /**
     * 造一个"生效配置与 application 不同"的 Context —— 这正是真机错配态:
     * App 内主题经 AppCompatDelegate 覆盖 **Activity** 的资源,application 资源只跟随系统。
     */
    private fun ctxWithNight(night: Boolean): Context {
        val cfg = Configuration(app.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        }
        return app.createConfigurationContext(cfg)
    }

    private fun linkColor(sp: Spanned): Int {
        val link = sp.getSpans(0, sp.length, Any::class.java)
            .first { it.javaClass.simpleName == "LinkSpan" } as android.text.style.CharacterStyle
        val paint = android.text.TextPaint()
        link.updateDrawState(paint)
        return paint.color
    }

    /** 行内 code 的底色 —— 用户实际"看不见"的那个像素(Markwon 的 CodeSpan.updateDrawState 会写 paint.bgColor)。 */
    private fun codeBackground(ctx: Context): Int {
        val sp = Markdown.render(ctx, "`inline`")
        val code = sp.getSpans(0, sp.length, Any::class.java)
            .first { it.javaClass.simpleName == "CodeSpan" } as android.text.style.CharacterStyle
        val paint = android.text.TextPaint()
        code.updateDrawState(paint)
        return paint.bgColor
    }

    @Test
    fun markdownColorsFollowTheCallersEffectiveThemeNotTheApplicationContext() {
        Markdown.resetForTest()
        val night = ctxWithNight(true)
        // 前提守卫(R11 的整个用例意义就在这个错配上;不成立则本用例恒真,必须停下来查 harness)
        assertEquals(
            "前提失效:application 配置应是日间",
            Configuration.UI_MODE_NIGHT_NO,
            app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK,
        )
        assertNotEquals(
            "前提失效:传入 Context 的 night 覆盖没改变取色,R11 守卫会恒真",
            app.getColor(R.color.colorCodebg),
            night.getColor(R.color.colorCodebg),
        )
        assertEquals(
            "行内 code 底色必须取调用方(夜间)的 colorCodebg",
            night.getColor(R.color.colorCodebg),
            codeBackground(night),
        )
        assertEquals(
            "链接色必须取调用方(夜间)的 colorPrimary",
            night.getColor(R.color.colorPrimary),
            linkColor(Markdown.render(night, "[文案](https://example.com/a)")),
        )
    }

    @Test
    fun markwonRebuildsWhenTheEffectiveUiModeChanges() {
        Markdown.resetForTest()
        val day = ctxWithNight(false)
        val night = ctxWithNight(true)
        assertNotEquals(day.getColor(R.color.colorCodebg), night.getColor(R.color.colorCodebg))
        assertEquals(day.getColor(R.color.colorCodebg), codeBackground(day))
        assertEquals(night.getColor(R.color.colorCodebg), codeBackground(night))
        assertEquals(
            "切回日间必须再次命中日间色:缓存键只能是**生效** uiMode(进程内单例,切主题不杀进程)",
            day.getColor(R.color.colorCodebg),
            codeBackground(day),
        )
    }

    @Test
    fun applicationContextCallersStillFollowTheApplicationConfiguration() {
        Markdown.resetForTest()
        assertEquals(
            "传 applicationContext 的调用方必须仍跟随系统配置(不得为修 R11 而硬编码夜间)",
            app.getColor(R.color.colorCodebg),
            codeBackground(app),
        )
    }
}
```

- [ ] **Step 2: 跑测试，确认变红**

```bash
bash client/android/rebuild-ui.sh :app:testDebugUnitTest --tests '*MarkdownWiringTest*'
```
Expected：**运行期 RED**（本任务不新增任何类型，能编译）——
`markdownColorsFollowTheCallersEffectiveThemeNotTheApplicationContext` **FAIL**（取到的是 application 的日间色）；`markwonRebuildsWhenTheEffectiveUiModeChanges` **FAIL**（两个 Context 都拿到日间色）。`applicationContextCallersStillFollowTheApplicationConfiguration` 此时**通过**（它守的是"别改坏"，修前修后都应绿）。

> ⚠ **若 `assertNotEquals("前提失效:…night 覆盖没改变取色…")` 先红**（Robolectric 4.10.3 下 `createConfigurationContext` 没让资源取色变化）：**没有独立兜底可试** —— `ContextThemeWrapper.applyOverrideConfiguration` 内部就是走 `createConfigurationContext`（同一原语），AppCompat 在 Robolectric 下甚至显式关闭了"可返回不同 Context"的分支，所以"改用 ContextThemeWrapper 再试一次"不构成第二条路。此时：
> 1. **不要**削弱或删掉守卫、**不要**留一条恒真用例充数；
> 2. 停下来报告：把该守卫降级为"device-only 验收 + Task 3 的双向像素测量"；
> 3. 在台账 §4 的 R11 行**明写**"JVM 侧无法守（Robolectric 4.10.3 的 `createConfigurationContext` 不改资源取色）"，并把这条写进最终报告。

- [ ] **Step 3: 改实现（`markwon()`）**

`client/android/app/src/main/java/com/notice/android/ui/Markdown.kt` 的 `markwon()` 换成：

```kotlin
    private fun markwon(ctx: Context): Markwon {
        // R11:颜色必须按**调用方 Context 的生效配置**解析,不能用 applicationContext ——
        // App 内主题经 AppCompatDelegate.setDefaultNightMode 施加在 **Activity** 的资源覆盖上
        // (appcompat 1.7.0:attachBaseContext2 对 ContextThemeWrapper 走 applyOverrideConfiguration),
        // application context 的 uiMode 只跟随系统。真机实测:两者不一致时 Markwon 侧取一套色板、
        // 正文 TextView 侧(用 Activity 上下文取 onSurface)取另一套 ⇒ 行内 code 变成
        // 夜间底 #262B34 + 日间字 #1C1F26(对比度 1.16:1)或反过来(1.05:1),文字看不见。
        val effective = ctx.resources.configuration
        val uiMode = effective.uiMode and Configuration.UI_MODE_NIGHT_MASK
        cached?.let { if (cachedUiMode == uiMode) return it }
        return synchronized(this) {
            cached?.let { if (cachedUiMode == uiMode) return it }
            // 用 createConfigurationContext(生效配置) 而不是直接持有 ctx:产出的是
            // "Application 级 Resources + 覆盖配置"的 Context,不持有 Activity ⇒ 进程内单例长期缓存
            // 不会泄漏 Activity(与原先用 applicationContext 同样的安全性),同时色板跟随 App 内设置。
            // Markwon core 全程不读 Theme/?attr/(只用 getColor + resources)⇒ 丢 AppCompat 主题不影响取色。
            val themed = ctx.applicationContext.createConfigurationContext(effective)
            val built = Markwon.builder(themed)
                .usePlugin(DesignMarkdownTheme(themed))
                .usePlugin(LinkResolverPlugin(themed))
                .usePlugin(BlockQuotePlugin(themed))
                .build()
            cached = built
            cachedUiMode = uiMode
            built
        }
    }
```

同时把类 KDoc 的第 2 条（`Markdown.kt:22-24` 那段"按 uiMode 缓存/重建"）改成：

```kotlin
 * - **按「生效主题」缓存/重建**(R11,2026-09-26 订正旧注释):Markwon 构建时就把 @color 解析成 int,
 *   而 App 内切主题走 AppCompatDelegate.setDefaultNightMode(只重建 Activity、不杀进程)⇒ 缓存必须按
 *   调用方 Context 的生效 uiMode 失效。**旧实现取的是 applicationContext 的 uiMode** —— 它只跟随系统,
 *   于是"App 内主题 ≠ 系统主题"时,Markwon 与正文各用一套色板(真机双向实测,见台账 §1.11 R11)。
```

- [ ] **Step 4: 跑测试，确认全绿**

```bash
bash client/android/rebuild-ui.sh :app:testDebugUnitTest --tests '*MarkdownWiringTest*'
```
Expected：该文件 **5 条**全绿（`renderStillProducesSpansForMarkdown` / `linkResolverStartsViewIntent` / 3 条新守卫）。

- [ ] **Step 5: 跑全量单测，确认没有连带回归**

```bash
bash client/android/rebuild-ui.sh :app:testDebugUnitTest
```
Expected：**360 例 0 失败**（358 − 1 + 3）。

若报红，**候选文件只有这三个**（已预先核对：它们都不断言 Markwon 的取色，大概率不会红）：`MarkdownRenderTest` / `DesignMarkdownThemeTest` / `MessageBodyViewTest`。处理规则见 Global Constraints：**只允许改断言前提或换成等价的更严断言，禁止删用例/放宽阈值/改成恒真**；每处改动在报告里贴 before/after。

- [ ] **Step 6: 提交**

```bash
cd /home/lan/workspace/rust/simple-notice
git add client/android/app/src/main/java/com/notice/android/ui/Markdown.kt \
        client/android/app/src/test/java/com/notice/android/ui/MarkdownWiringTest.kt
git commit -m "fix(android): Markwon 按生效主题取色并重建缓存,修 App 主题与系统不一致时 md 配色混用(R11)"
```

---

### Task 2: R1 —— 折叠提示统一为 38dp 渐变遮罩（气泡 + 卡片）

**Files:**
- Create: `client/android/app/src/main/java/com/notice/android/ui/CollapseFade.kt`
- Modify: `client/android/app/src/main/res/values/dimens.xml`（新增 `msg_card_fade_overlap` = 36dp）
- Modify: `client/android/app/src/main/res/layout/item_message.xml:48-52`（遮罩 View 去掉 `android:background="@drawable/bg_fade"`；其余不动）
- Modify: `client/android/app/src/main/res/layout/item_bubble.xml`（**不加 View**，只在 `bubbleBody` 的注释里补一句约束说明）
- Modify: `client/android/app/src/main/java/com/notice/android/ui/ConversationAdapter.kt:95-98`
- Modify: `client/android/app/src/main/java/com/notice/android/ui/list/MessageItemView.kt:85-87`
- Delete: `client/android/app/src/main/res/drawable/bg_fade.xml`
- Test: `client/android/app/src/test/java/com/notice/android/ui/CollapseFadeTest.kt`

**Interfaces:**
- Consumes: Task 1 的 `Markdown` 语义（正文渲染不再受主题错配影响）。
- Produces（Task 3 的验收与文档回写依赖这些名字）：
  - `data class CollapseFadeSpec(endColor: Int, heightPx: Int, overlapPx: Int)`，含 `val colors: IntArray`
  - `object CollapseFade`：`spec(ctx, endColorRes)` / `applyToFadeView(fade, collapsed, spec)` / `applyToBody(body, collapsed, spec)` / `specOf(carrier)`
  - 文件级 `internal fun bubbleFadeEndColorRes(isOutgoing: Boolean): Int`
  - 资源：`R.dimen.msg_card_fade_overlap`（新）、`R.id.itemMessageFade`（既有）

- [ ] **Step 1: 写失败测试（7 条）**

新建 `client/android/app/src/test/java/com/notice/android/ui/CollapseFadeTest.kt`：

```kotlin
package com.notice.android.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import com.notice.android.R
import com.notice.android.data.NoticeMessageEntity
import com.notice.android.ui.list.MessageItemView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * R1 守卫(2026-09-26,用户裁定形态 A):折叠提示 = 38dp 渐变遮罩,会话气泡与单列表卡片**同一份契约**。
 * 背景(台账 §1.2 / §1.2.1):气泡原先**完全没有**提示(截断处停在一整行完整文字上,看起来像消息结束),
 * 卡片有 38dp 遮罩但走 XML `bg_fade`,会话行又有「…」⇒ 三种口径。
 *
 * 本类钉四件事:①契约(几何 + 末端色 = 容器底色) ②两处**接线**(气泡画在正文 foreground、卡片画在遮罩 View,
 * 且末端色**按侧**取 —— 只断言 visibility 的话,两侧写反或写死一侧颜色仍会全绿)
 * ③两处几何同源 ④**气泡内不得新增整宽子 View**(bubble 是 wrap_content;本约束由**结构断言**守 ——
 * 机制见 §Architecture 2,不是"加了整宽子就必然撑宽")。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CollapseFadeTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun entity(content: String, isOutgoing: Boolean = false) = NoticeMessageEntity(
        id = "id-1", topic = "notice/test", title = "t", content = content,
        timestamp = 1_700_000_000_000L, isOutgoing = isOutgoing,
    )

    private fun dp(v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    @Test
    fun fadeSpecCarriesTheSharedGeometryAndTheContainerColor() {
        val spec = CollapseFade.spec(ctx, R.color.surface)
        assertEquals(ctx.getColor(R.color.surface), spec.endColor)
        assertEquals(
            "遮罩高度必须取设计令牌 msg_card_fade_h(38dp)",
            ctx.resources.getDimensionPixelSize(R.dimen.msg_card_fade_h),
            spec.heightPx,
        )
        assertEquals(
            "覆盖量必须取 msg_card_fade_overlap(36dp)",
            ctx.resources.getDimensionPixelSize(R.dimen.msg_card_fade_overlap),
            spec.overlapPx,
        )
        assertTrue(
            "渐变必须是 [透明, 容器底色](末端色写错会变成一条色带而不是淡出)",
            spec.colors.contentEquals(intArrayOf(Color.TRANSPARENT, spec.endColor)),
        )
    }

    @Test
    fun collapsedShowsFadeOnTheViewCarrier() {
        val fade = View(ctx)
        val spec = CollapseFade.spec(ctx, R.color.surface)
        CollapseFade.applyToFadeView(fade, collapsed = true, spec = spec)
        assertEquals(View.VISIBLE, fade.visibility)
        assertEquals(GradientDrawable.Orientation.TOP_BOTTOM, (fade.background as GradientDrawable).orientation)
        assertEquals("守卫要能读回末端色", spec.endColor, CollapseFade.specOf(fade)?.endColor)

        CollapseFade.applyToFadeView(fade, collapsed = false, spec = spec)
        assertEquals(View.GONE, fade.visibility)
        assertNull("解除折叠必须同时清掉可读回标记,否则 specOf 无法区分'有没有遮罩'", CollapseFade.specOf(fade))
    }

    @Test
    fun bubbleEndColorIsTheSameSideBubbleColor() {
        assertEquals("本机气泡(蓝泡)的遮罩必须收在 bubbleMe 上", R.color.bubbleMe, bubbleFadeEndColorRes(true))
        assertEquals("收到气泡(灰泡)的遮罩必须收在 bubbleThem 上", R.color.bubbleThem, bubbleFadeEndColorRes(false))
    }

    @Test
    fun conversationBubblePutsTheFadeOnTheBodyWithoutAddingAChild() {
        val adapter = ConversationAdapter {}
        // 父容器用 FrameLayout(ctx) —— 与既有先例逐字一致(`MessageRenderPointsTest:165,191,217`)。
        val vh = adapter.onCreateViewHolder(FrameLayout(ctx), 0)
        val bubble = vh.itemView.findViewById<LinearLayout>(R.id.bubble)
        val body = vh.itemView.findViewById<View>(R.id.bubbleBody)
        val childrenBefore = bubble.childCount

        adapter.submit(listOf(entity("短消息,不应触发折叠。")))
        adapter.onBindViewHolder(vh, 0)
        assertNull("短消息不得装遮罩", body.foreground)
        assertNull(CollapseFade.specOf(body))

        adapter.submit(listOf(entity("长".repeat(201), isOutgoing = true)))
        adapter.onBindViewHolder(vh, 0)
        val spec = CollapseFade.specOf(body)
        assertTrue("折叠时必须给正文装上遮罩 drawable", body.foreground is CollapseFade.BottomFadeDrawable)
        assertEquals(
            "末端色必须是**本侧**泡泡色(本机=蓝泡 bubbleMe)",
            ctx.getColor(R.color.bubbleMe),
            spec?.endColor,
        )
        assertEquals(
            "遮罩不得靠新增子 View 实现(气泡内不得新增整宽子 View;本约束由结构断言守,机制见 §Architecture 2)",
            childrenBefore,
            bubble.childCount,
        )

        adapter.submit(listOf(entity("长".repeat(201), isOutgoing = false)))
        adapter.onBindViewHolder(vh, 0)
        assertEquals(
            "换成本机/收到必须跟着换末端色(写死一侧会在这里红)",
            ctx.getColor(R.color.bubbleThem),
            CollapseFade.specOf(body)?.endColor,
        )
    }

    @Test
    fun cardItemViewUsesTheSameContractOnItsFadeView() {
        // `MessageItemView(ctx, null)` + `bind(m, showFade)` 是既有先例(`MessageRenderPointsTest:232-237`)。
        val item = MessageItemView(ctx, null)
        item.bind(entity("短消息,不应触发折叠。"), showFade = false)
        assertEquals(View.GONE, item.findViewById<View>(R.id.itemMessageFade).visibility)

        item.bind(entity("长".repeat(201)), showFade = true)
        val fade = item.findViewById<View>(R.id.itemMessageFade)
        assertEquals(View.VISIBLE, fade.visibility)
        assertTrue("卡片遮罩也必须走 CollapseFade 的渐变背景", fade.background is GradientDrawable)
        assertEquals(
            "卡片遮罩末端色 = 卡片底色 surface",
            ctx.getColor(R.color.surface),
            CollapseFade.specOf(fade)?.endColor,
        )
    }

    @Test
    fun cardAndBubbleUseTheSameFadeGeometry() {
        val cardRoot = LayoutInflater.from(ctx).inflate(R.layout.item_message, FrameLayout(ctx), false)
        val cardFade = cardRoot.findViewById<View>(R.id.itemMessageFade)
        val heightPx = ctx.resources.getDimensionPixelSize(R.dimen.msg_card_fade_h)
        val overlapPx = ctx.resources.getDimensionPixelSize(R.dimen.msg_card_fade_overlap)

        assertEquals("卡片遮罩高度必须用设计令牌", heightPx, cardFade.layoutParams.height)
        assertEquals(
            "卡片遮罩的 -36dp 覆盖量必须与 msg_card_fade_overlap 相等(两处几何同源)",
            -overlapPx,
            (cardFade.layoutParams as LinearLayout.LayoutParams).topMargin,
        )
        assertNull(
            "卡片遮罩不得再走 XML bg_fade(已统一到 CollapseFade 代码绘制)",
            cardFade.background,
        )

        val bubbleView = View(ctx)
        CollapseFade.applyToBody(bubbleView, collapsed = true, spec = CollapseFade.spec(ctx, R.color.bubbleThem))
        val bubbleSpec = CollapseFade.specOf(bubbleView)
        assertEquals("气泡遮罩必须与卡片同高", heightPx, bubbleSpec?.heightPx)
        assertEquals("气泡遮罩必须与卡片同覆盖量", overlapPx, bubbleSpec?.overlapPx)
    }

    @Test
    fun collapsedBubbleDoesNotWidenToTheWholeRow() {
        val row = dp(360)
        val adapter = ConversationAdapter {}
        val vh = adapter.onCreateViewHolder(FrameLayout(ctx), 0)
        val bubble = vh.itemView.findViewById<LinearLayout>(R.id.bubble)

        // 短消息:气泡必须窄于整行。旧口径"往气泡里加 match_parent 兄弟必然撑宽"已被实测证伪
        // (机制见 §Architecture 2);整宽子 View 的禁令改由结构断言守,本条只守测量这条独立出口。
        adapter.submit(listOf(entity("短")))
        adapter.onBindViewHolder(vh, 0)
        measureRow(vh.itemView, row)
        assertTrue(
            "短消息气泡必须窄于整行(实测 " + bubble.measuredWidth + " vs " + row + ")",
            bubble.measuredWidth < row,
        )

        // 折叠态(长消息):气泡仍受 88% 屏宽上限约束(与 ConversationAdapter 的 maxBody 同源)。
        adapter.submit(listOf(entity("长".repeat(201))))
        adapter.onBindViewHolder(vh, 0)
        measureRow(vh.itemView, row)
        val maxBubble = (ctx.resources.displayMetrics.widthPixels * 0.88f).toInt()
        assertTrue(
            "折叠态气泡宽度必须 <= 88% 屏宽(实测 " + bubble.measuredWidth + " vs " + maxBubble + ")",
            bubble.measuredWidth <= maxBubble + dp(1),   // 0.88f 取整的 1px 容差
        )
    }

    private fun measureRow(root: View, rowWidth: Int) {
        root.measure(
            View.MeasureSpec.makeMeasureSpec(rowWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(dp(2000), View.MeasureSpec.AT_MOST),
        )
    }
}
```

> 📌 Robolectric 默认 density 是 **mdpi（160dpi，density=1.0）** ⇒ `38dp == 38px`、`-36dp == -36px`，与 `dp()` helper 无舍入分歧。**若**将来给本类加非整数 density 的 `@Config(qualifiers=…)`，`getDimensionPixelSize`（round-half-away）与 `.toInt()`（截断）会在 .5 处分歧 —— 届时改成统一用 `getDimensionPixelSize` 取期望值。

- [ ] **Step 2: 跑测试，确认变红**

```bash
bash client/android/rebuild-ui.sh :app:testDebugUnitTest --tests '*CollapseFadeTest*'
```
Expected：**编译期 RED**（`CollapseFade` / `CollapseFade.BottomFadeDrawable` / `bubbleFadeEndColorRes` / `R.dimen.msg_card_fade_overlap` 都还不存在）⇒ Kotlin 测试源集整体编译失败，`:app:testDebugUnitTest` 的全部 suite 都会报错。报告里要写明这是**编译期 RED，不是运行期 RED**，别与"全量回归"混淆。

- [ ] **Step 3: 建契约文件**

新建 `client/android/app/src/main/java/com/notice/android/ui/CollapseFade.kt`：

```kotlin
package com.notice.android.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import com.notice.android.R

/** 折叠提示的几何 + 取色规格(纯数据;两类载体都把它记在 `tag` 上 ⇒ 守卫能读回"该侧色/该几何")。 */
data class CollapseFadeSpec(
    val endColor: Int,
    val heightPx: Int,
    val overlapPx: Int,
) {
    /** 渐变停靠色:上透明 → 下 = 容器底色。 */
    val colors: IntArray get() = intArrayOf(Color.TRANSPARENT, endColor)
}

/**
 * 折叠提示的**唯一契约**(R1,2026-09-26 用户裁定形态 A:统一 38dp 渐变遮罩)。
 *
 * 两条不变量:
 *  1. **几何** = 高 [R.dimen.msg_card_fade_h](38dp) + 覆盖量 [R.dimen.msg_card_fade_overlap](36dp);
 *  2. **末端色必须等于承载它的容器底色** —— 卡片 = `surface`;气泡 = **该侧** `bubbleMe`/`bubbleThem`。
 *     末端色写错时遮罩不会"淡出",而会变成一条横跨容器的色带。
 *
 * **两类载体不是随意选的**:
 *  - [applyToFadeView]:独立遮罩 View —— **卡片**用(卡片根是 `match_parent`,放 View 不影响测量);
 *  - [applyToBody]:正文自己的 `foreground` —— **气泡**用。气泡 `bubble` 是 `wrap_content`,
 *    且折叠这一件事不必再往容器里加 View;`foreground` 载体在测量上**零参与**,`View.draw` 又在
 *    `dispatchDraw` **之后**画它 ⇒ 盖在正文上、宽度 = 正文宽。**不得**在气泡里新增整宽子 View ——
 *    该失效形态(直接子全为 `MATCH_PARENT`)真实存在,机制与证据见 §Architecture 2 / §Review Focus 1
 *    (同族先例:[com.notice.android.ui.markdown.MessageBodyView.onMeasure] 的 KDoc —— 它的直接子
 *    全为 `MATCH_PARENT`,该文件为此自实现了 `setMaxWidth`)。
 *
 * ⚠ 提示 ≠ 截断:多段(含资源 URL)正文的折叠本身仍走"夹高度"近似(台账 §1.3 R2、渲染 spec §15.3),
 * 遮罩只是盖在硬裁边上的渐隐。**不得**因此声称"折叠已完备"。
 */
object CollapseFade {

    fun spec(ctx: Context, endColorRes: Int): CollapseFadeSpec = CollapseFadeSpec(
        endColor = ctx.getColor(endColorRes),
        heightPx = ctx.resources.getDimensionPixelSize(R.dimen.msg_card_fade_h),
        overlapPx = ctx.resources.getDimensionPixelSize(R.dimen.msg_card_fade_overlap),
    )

    /** 载体一:独立遮罩 View(卡片)。折叠时给背景,不折叠时 GONE **并清掉标记**。 */
    fun applyToFadeView(fade: View, collapsed: Boolean, spec: CollapseFadeSpec) {
        if (!collapsed) {
            fade.tag = null
            fade.visibility = View.GONE
            return
        }
        fade.tag = spec
        fade.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, spec.colors)
        fade.visibility = View.VISIBLE
    }

    /** 载体二:正文 `foreground`(气泡)。不折叠时清空 drawable **并清掉标记**。 */
    fun applyToBody(body: View, collapsed: Boolean, spec: CollapseFadeSpec) {
        if (!collapsed) {
            body.tag = null
            body.foreground = null
            return
        }
        body.tag = spec
        body.foreground = BottomFadeDrawable(spec)
    }

    /** 守卫用读回:折叠态才有值(`null` == 当前没有遮罩);两类载体都把 spec 记在 `tag`,不参与渲染。 */
    fun specOf(carrier: View): CollapseFadeSpec? = carrier.tag as? CollapseFadeSpec

    /**
     * 只画正文底部那一段渐变:渐变覆盖 `[bottom-overlap, bottom-overlap+height]`
     * (= 与卡片遮罩 View 的 `-overlap` / `+height` 同几何),画布裁在视图内
     * ⇒ 可见部分与卡片**逐像素同款**(在正文底边处 alpha = overlap/height = 36/38)。
     */
    internal class BottomFadeDrawable(private val spec: CollapseFadeSpec) : Drawable() {
        private val paint = Paint()

        override fun draw(canvas: Canvas) {
            val b = bounds
            val top = b.bottom - spec.overlapPx
            val bottom = top + spec.heightPx
            paint.shader = LinearGradient(
                0f, top.toFloat(), 0f, bottom.toFloat(),
                Color.TRANSPARENT, spec.endColor, Shader.TileMode.CLAMP,
            )
            canvas.drawRect(b.left.toFloat(), top.toFloat(), b.right.toFloat(), bottom.toFloat(), paint)
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}

/**
 * 气泡侧 → 遮罩末端色。必须与 `ConversationAdapter` 给气泡设的底色同源
 * (气泡底色是 adapter 用 GradientDrawable 代码设的,分 `bubbleMe`/`bubbleThem` 两色,
 *  XML 里的静态单色遮罩在蓝泡上必然错)。
 */
internal fun bubbleFadeEndColorRes(isOutgoing: Boolean): Int =
    if (isOutgoing) R.color.bubbleMe else R.color.bubbleThem
```

- [ ] **Step 4: 加新尺寸令牌**

`client/android/app/src/main/res/values/dimens.xml`（紧跟 `msg_card_fade_h` 之后）新增：

```xml
    <!-- R1 折叠遮罩的"覆盖量":遮罩压在正文最后 36dp 上(item_message.xml 里那个 -36dp 字面量同值,
         由 CollapseFadeTest#cardAndBubbleUseTheSameFadeGeometry 机器校验两者相等)。 -->
    <dimen name="msg_card_fade_overlap">36dp</dimen>
```

- [ ] **Step 5: 卡片遮罩改走同一契约**

`client/android/app/src/main/res/layout/item_message.xml:48-52` 的遮罩 View 去掉背景（**View 本身、`@dimen/msg_card_fade_h`、`-36dp` 全保留**）：

```xml
  <!-- R1:遮罩背景改由 CollapseFade 在 bind 时按容器底色(surface)现算(原 @drawable/bg_fade 已删),
       几何(高度 @dimen/msg_card_fade_h + 覆盖 -36dp)与气泡侧同源。 -->
  <View
      android:id="@+id/itemMessageFade"
      android:layout_width="match_parent" android:layout_height="@dimen/msg_card_fade_h"
      android:layout_marginTop="-36dp"/>
```

- [ ] **Step 6: 气泡侧改走同一契约（不加 View）**

`client/android/app/src/main/res/layout/item_bubble.xml` **不改结构**：在 `bubbleBody` 上方的注释末尾补一句：

```xml
         ⚠ R1(2026-09-26):折叠提示**不在这里加 View** —— 气泡容器是 wrap_content,且折叠这一件事不必
         再往容器里加 View;遮罩由 CollapseFade.applyToBody 画在正文自己的 foreground 上(测量零参与、
         绘制在子 View 之后),末端色按 isOutgoing 取 bubbleMe/bubbleThem。气泡的直接子 View 一律不得用
         match_parent(该结构约束由 CollapseFadeTest 的结构断言守;机制见 §Architecture 2)。
```

`ConversationAdapter.kt` 的折叠块（约 95-98 行）换成：

```kotlin
        // 折叠:R2(2026-09-25)起由容器按正文形态分两路 —— 单一文本段走该 TextView 的 maxLines
        // (行盒边界截断);多段退回夹高度(**未修**)。与 MessageItemView 行为一致(见
        // MessageBodyView.applyCollapse)。不折叠分支用 0;点气泡进详情页看全文。
        val collapsed = shouldCollapse(m.content)
        body.setCollapseToLines(if (collapsed) COLLAPSE_LINES else 0)
        // R1(2026-09-26):折叠提示走 CollapseFade 的**同一份契约**;载体是正文自己的 foreground ——
        // 气泡里**不得新增整宽子 View**(本约束由 CollapseFadeTest 的结构断言守;机制见 §Architecture 2)。
        // 末端色取**本气泡自己的底色**(蓝泡/灰泡两色,写死一侧会在蓝泡上变成灰带)。
        CollapseFade.applyToBody(body, collapsed, bubbleFadeSpec(h.itemView.context, m.isOutgoing))
```

并在该 adapter 里（挨着既有的 `bubbleMeBg` / `bubbleThemBg` 缓存）加：

```kotlin
    private var meFadeSpec: CollapseFadeSpec? = null
    private var themFadeSpec: CollapseFadeSpec? = null

    /** 折叠遮罩规格:按侧缓存(与 bubbleMeBg/bubbleThemBg 同款),避免每次 bind 重查资源。 */
    private fun bubbleFadeSpec(ctx: Context, isOutgoing: Boolean): CollapseFadeSpec {
        val cachedSpec = if (isOutgoing) meFadeSpec else themFadeSpec
        if (cachedSpec != null) return cachedSpec
        val built = CollapseFade.spec(ctx, bubbleFadeEndColorRes(isOutgoing))
        if (isOutgoing) meFadeSpec = built else themFadeSpec = built
        return built
    }
```

`MessageItemView.kt:85-87` 的 `fade.visibility = …` 那行换成：

```kotlin
        // R1(2026-09-26):遮罩与气泡共用同一份契约;卡片侧的载体是布局里既有的遮罩 View,
        // 末端色 = 卡片底色(surface,与 bg_msg_card 的 solid 同源)。
        CollapseFade.applyToFadeView(fade, collapsed = showFade, spec = fadeSpec)
```

并在该类的字段区加一个懒规格（避免每次 bind 重查资源）：

```kotlin
    /** R1:折叠遮罩规格(末端色 = 卡片底色 surface);懒建复用。 */
    private val fadeSpec: CollapseFadeSpec by lazy { CollapseFade.spec(context, R.color.surface) }
```

（`MessageItemView.kt` 需新增 `import com.notice.android.ui.CollapseFade` 与 `import com.notice.android.ui.CollapseFadeSpec`；`ConversationAdapter.kt` 同。）

> 说明（可接受的分配量）：`applyToFadeView` / `applyToBody` 在**折叠态**每次调用会新建一个绘制对象（`GradientDrawable` / `BottomFadeDrawable`），非折叠态不新建。三种颜色、单 item 一次分配，量级可忽略；规格本身已按侧缓存。本轮**不做**绘制对象缓存（要缓就得引入"每侧一个 drawable 复用"的额外状态，不值得）。

- [ ] **Step 7: 删掉已无用的 drawable**

```bash
cd /home/lan/workspace/rust/simple-notice
grep -rn "bg_fade" client/android/app/src   # 期望:只剩 0 处(item_message.xml 的引用已在 Step 5 删除)
git rm client/android/app/src/main/res/drawable/bg_fade.xml
```

- [ ] **Step 8: 跑测试，确认全绿**

```bash
bash client/android/rebuild-ui.sh :app:testDebugUnitTest --tests '*CollapseFadeTest*'
```
Expected：7 条全绿。

- [ ] **Step 9: 跑全量单测（含设计令牌守卫）+ 编译两种变体**

```bash
bash client/android/rebuild-ui.sh :app:testDebugUnitTest
bash client/android/rebuild-ui.sh :app:assembleDebug :app:compileDebugAndroidTestKotlin
```
Expected：**367 例 0 失败**（360 + 7）；`DesignTokenTest.layoutsActuallyUseTheTokens` 仍绿（`item_message.xml` 仍引用 `@dimen/msg_card_fade_h`）；`noHardcodedMessageCardSpacing` 仍绿（只禁 3 个具体字符串，`-36dp` 不在其中）。

- [ ] **Step 10: 提交**

```bash
cd /home/lan/workspace/rust/simple-notice
git add client/android/app/src/main/java/com/notice/android/ui/CollapseFade.kt \
        client/android/app/src/main/res/values/dimens.xml \
        client/android/app/src/main/res/layout/item_message.xml \
        client/android/app/src/main/res/layout/item_bubble.xml \
        client/android/app/src/main/java/com/notice/android/ui/ConversationAdapter.kt \
        client/android/app/src/main/java/com/notice/android/ui/list/MessageItemView.kt \
        client/android/app/src/test/java/com/notice/android/ui/CollapseFadeTest.kt
git commit -m "fix(android): 折叠提示统一为 38dp 渐变遮罩,气泡补上缺失的提示(R1)"
```
（`bg_fade.xml` 的删除已由 Step 7 的 `git rm` 暂存，一并落在这一个 commit 里。）

---

### Task 3: 真机双向验收 + 台账/文档回写

**Files:**
- Modify: `docs/superpowers/notes/2026-09-25-android-render-and-background-notify-open-issues.md`（§1.11、§1.2.1、§3 第 2/18 项、§4 两行 + 新增已知近似一行）
- Modify: `client/AGENTS.md`（§11 末尾追加结论段 + 回归基线数字 + 登记的"已删假信心守卫"）
- Modify: `docs/superpowers/specs/2026-09-19-android-markdown-resource-rendering-design.md`（§15.3 的"气泡折叠无提示"已知偏差）
- 证据（截图/差分图）**不入库**，只在报告里给出路径与像素值（与 R11 那轮一致）

**Interfaces:**
- Consumes: Task 1 的 `Markdown` 生效主题语义、Task 2 的 `CollapseFade` 与 `R.id.itemMessageFade`。
- Produces: 验收结论（供最终报告引用）；无下游代码依赖。

- [ ] **Step 0: 记录设备原状 + 落一个独立的台账提交**

先记录原状（**Step 5 要按它还原**），并**在动设备之前**把台账追补单独提交，避免与修后回写混进同一个 commit：

```bash
adb devices -l                                     # 期望 COL-AL10 在线(serial 随重连变化,不要写死)
adb shell cmd uimode night                         # 记录:期望 Night mode: yes
adb shell settings get secure ui_night_mode        # 记录:期望 2
adb shell dumpsys package com.notice.android | grep -E "versionName|versionCode|lastUpdateTime"
# App 主题选中项:打开 App → 设置页 → 截图(记录"浅色/深色/跟随系统"哪一项被选中,不要只靠顶栏颜色判断)
adb exec-out screencap -p > /tmp/verify-original-main.png

cd /home/lan/workspace/rust/simple-notice
git status --porcelain                              # 期望只有台账与计划文件
git add docs/superpowers/notes/2026-09-25-android-render-and-background-notify-open-issues.md \
        docs/superpowers/plans/2026-09-26-android-markdown-theme-and-collapse-hint.md
git commit -m "docs(android): 记录 R11 主题混用与 R1 折叠提示的问题台账与实施计划"
```
Expected：设备三项读数与上表一致；commit 成功、**不 push**（未授权）。报告里贴出原状三项读数。

- [ ] **Step 1: 拍"修前"对照图（设备当前装的仍是 1.1.0）**

同一次会话拍齐三张，后面要与修后图做**同位置差分**：

```bash
# ① 气泡折叠处:会话列表 → notice/llama(长消息,折叠态)
adb exec-out screencap -p > /tmp/r1-before-bubble.png
# ② 卡片折叠处:单列表 → 同一条消息的卡片
adb exec-out screencap -p > /tmp/r1-before-card.png
# ③ R11 A 态:App 浅色(若原状就是浅色)+ 系统深色 → notice/test → m3 详情
adb exec-out screencap -p > /tmp/r11-before-A.png
```
Expected：三张图里都能看到目标元素（气泡截断处 = 一整行完整文字后直接跟时间戳；卡片末行渐隐；m3 的行内 code 芯片）。
⚠ 记录**用例属单段还是多段**：m3 / notice/llama 都不含资源 URL（attachment）⇒ 单段路径；若换用含图消息，必须单独标注为多段（其截断本身未修）。

- [ ] **Step 2: 构建 release 签名 APK**（纯 Kotlin/资源改动，走宿主快路径）

```bash
cd /home/lan/workspace/rust/simple-notice
bash client/android/rebuild-ui.sh :app:assembleRelease
ls -l client/android/app/build/outputs/apk/release/
sha256sum client/android/app/build/outputs/apk/release/app-release.apk
```
Expected：产出 release APK 并记下 **sha256**。**若因签名/口令失败**（`client/android/release.keystore` / `client/android/key` 缺失或口令不符），回退完整链路 `BUILD_TYPE=release bash client/android/build-all.sh`，并在报告里写明原因。**不要**去改签名配置。

- [ ] **Step 3: 问一次用户是否允许 `adb install -r`，得到授权后安装并核对装的是"本次新构建"**

```bash
adb install -r client/android/app/build/outputs/apk/release/app-release.apk
adb shell dumpsys package com.notice.android | grep -E "versionName|versionCode|lastUpdateTime"
adb shell pm path com.notice.android            # 用 pm path + pull + sha256sum 核对设备上的包 == 本次构建
adb shell dumpsys package com.notice.android | grep -E "lastUpdateTime"   # 必须比 Step 0 记录的值更新
```
Expected：安装成功（同证书 ⇒ **数据不丢**）、`versionName=1.1.1` / `versionCode=4`、**`lastUpdateTime` 比 Step 0 新**、设备侧 sha256 == Step 2 记下的值。
> ⚠ 只写"versionName=1.1.1 / versionCode=4"**不足以证明装的是本次构建** —— master 上这两个值早就是 1.1.1/4（v1.1.1 已发布过），所以必须比对 `lastUpdateTime` + sha256。

- [ ] **Step 4: R11 A 态验收（App 浅色 + 系统深色）**

```bash
adb shell cmd uimode night                     # 期望 Night mode: yes
# App 设置页选「浅色」→ notice/test → 上滑到 m3 → 点进详情
adb exec-out screencap -p > /tmp/r11-after-A.png
```
用 PIL 对行内 `code` 芯片区域取直方图（同 Step 1 的位置），Expected：

| 像素 | 修前（设备实测） | 修后（期望） | 修后对比度（**由 token 计算**，非设备实测） |
|---|---|---|---|
| 芯片底 | `#262B34`（夜间，与浅色界面撞车） | **`#ECEEF1`**（日间 `colorCodebg`） | 14.19:1 |
| 芯片字 | `#1C1F26` | `#1C1F26` | — |
| 引用竖线 / 列表圆点 | `#9AA4AF`（夜间） | **`#6B7280`**（日间 `textSecondary`） | 4.83:1（线 vs 白底） |
| 修前实测对比度 | 1.16:1 | — | — |

- [ ] **Step 5: R11 B 态验收（App 深色 + 系统浅色）**

切系统主题：**`cmd uimode night no` 在本机无效**（`dumpsys uimode` → `mNightModeLocked=true`），必须走
「设置 → 显示和亮度 → 深色模式 → **全天开启**」开关关掉；然后 App 设置页选「深色」，重开 App，同样路径截图：

```bash
adb exec-out screencap -p > /tmp/r11-after-B.png
```
Expected：

| 像素 | 修前（设备实测） | 修后（期望） | 修后对比度（**由 token 计算**） |
|---|---|---|---|
| 芯片底 | `#ECEEF1`（日间，与深色界面撞车） | **`#262B34`**（夜间 `colorCodebg`） | 11.69:1 |
| 芯片字 | `#E6E9EF` | `#E6E9EF` | — |
| 链接 | `#1565C0`（日间，2.59:1，发闷） | **`#5AA7F0`**（夜间 `colorPrimary`，5.83:1） | 5.83:1 |
| 修前实测对比度 | 1.05:1 | — | — |

> 数值口径（避免与台账混淆）：`12.25:1` 是台账"对照态：正文 `#E6E9EF` on 夜间气泡 `#232733`"，**不是** code 芯片那一对；本表的 14.19 / 11.69 是"修后 code 芯片字 on 芯片底"的**计算值**（WCAG 相对亮度），须在台账里标明"由 token 计算"。

- [ ] **Step 6: 还原设备（成功/失败/中止都要走）**

```bash
# 系统:设置 → 显示和亮度 → 深色模式 → 全天开启 打开
adb shell cmd uimode night                     # 期望 Night mode: yes
adb shell settings get secure ui_night_mode    # 期望 2
# App:打开设置页 → 把主题改回 Step 0 记录的选中项(不要假设是"浅色"),截图留证
adb exec-out screencap -p > /tmp/verify-restored.png
```
Expected：三项读数与 Step 0 记录逐项一致（`uimode`=yes / `secure`=2 / 设置页主题选中项 == Step 0 的值）。

- [ ] **Step 7: R1 验收（气泡 + 卡片，用差分而不是"看感觉"）**

- **气泡**：`会话列表` → 打开 notice/llama → 截图 `/tmp/r1-after-bubble.png`。
  **判据（可证伪，靠差分）**：与 `/tmp/r1-before-bubble.png` 做同位置逐像素差分 ——
  1. 变化必须**只**出现在正文底部 `36dp`（`=msg_card_fade_overlap`，108px）带内；带外像素差异 ≤ 2/255（抗锯齿噪声）；
  2. 带内像素必须**朝向容器底色移动**：`|pixel_after − bubbleColor| < |pixel_before − bubbleColor|`，且越靠近底边该距离越小（渐变方向正确）；
  3. **无遮罩时该差分全 0 ⇒ 判据必红**（这正是原判据"下边缘众数 == 容器底色"恒真的地方，已废弃）。
- **卡片**：`单列表` → 同一屏截图 `/tmp/r1-after-card.png`；与 before 差分必须**全 0（容差 ≤2/255）** —— 本次只把遮罩从 XML 静态渐变换成同款代码渐变、末端色仍是 `surface`，**预期逐像素一致**；不一致就要给出原因（例如背景色取错），不得含糊放过。
- **硬切检查（分两路声明）**：
  - 本用例（notice/llama、m3 均无资源 URL）属**单段**路径 ⇒ 折叠必须停在**行盒边界**（末行字形完整；可沿用台账 §1.3 的 `362 = 74 + 4×72` 口径量正文高度）；
  - **多段（含资源 URL）路径仍是夹高度硬裁、未修** —— 若另找含图消息验收，只能记录"仍见硬裁，属 R2 未修"，**不得**据此判 R1 失败或写成"已修"。

- [ ] **Step 8: 回写台账（逐条给锚点，不留空泛指令）**

- **§1.11 R11**：在 "**结论：深色本身没问题**" 段之后追加一段 `- ✅ **已修（<sha>）**：…`，写明修法与真机 A/B 复测结论（贴 Step 4/5 的期望 vs 实测表）；**保留**该节原有的"未验证"清单不动，其中 ③ 改为："**已覆盖 code/引用/列表/链接；未单独实测：代码块、分隔线**"（**不得**静默删除这两个出口）。
- **§1.2.1 R1**：把"气泡完全没有提示"的现状描述改为"**已修（<sha>）**：气泡与卡片统一 38dp 遮罩（`CollapseFade`，气泡载体 = 正文 `foreground`，卡片 = 既有遮罩 View）"，并附差分结论；同时把该节"未验证 ① 1.1.1 上的实际观感未实测"更新为"**已在 1.1.1 构建上实测**（证据 <路径>）"。
- **§3 第 2 项**：`⏳ …形态仍未选` 之后追加 `✅ 2026-09-26 已落地（形态 A）`；**§3 第 18 项**：标 `✅ 已修复（<sha>）` 并写明"假信心守卫 `markwonIsRebuiltAfterUiModeChange` 已被 `markdownColorsFollowTheCallersEffectiveThemeNotTheApplicationContext` 取代"。
- **§4 两行 + 新增一行**：R11 / R1 按实测更新；**新增**"折叠判据是近似（`length > 200` 但不足 5 行会显示遮罩却不截断）—— 本轮未修（<本次实测是否命中>）"。

校验（贴命令输出）：
```bash
grep -c "已修（" docs/superpowers/notes/2026-09-25-android-render-and-background-notify-open-issues.md   # ≥2(§1.11 + §1.2.1)
grep -n "代码块、分隔线" docs/superpowers/notes/2026-09-25-android-render-and-background-notify-open-issues.md   # 必须命中
grep -n "多段.*未修" docs/superpowers/notes/2026-09-25-android-render-and-background-notify-open-issues.md   # 必须命中
```

- [ ] **Step 9: 回写 `client/AGENTS.md` §11 与渲染 spec §15.3**

- `client/AGENTS.md` §11 末尾追加一段「**md 主题取色 + 折叠提示 落地结论（2026-09-26，分支 …，提交 …）**」，内容必须含：
  R11 根因（AppCompat 只覆盖 Activity 资源 vs application context 只跟随系统）与修法（`createConfigurationContext(生效配置)` + 生效 uiMode 缓存键，且**已审计无第二处 md 取色错位**）；
  R1 的统一契约（`CollapseFade`；**两种载体的原因**：气泡用正文 `foreground` = 零测量参与 + 不在 `wrap_content` 容器里加 View + 该失效形态（直接子全为 `MATCH_PARENT`）真实存在，并由结构断言守）；
  **新回归基线数字**（实际值）；
  **登记"删除了哪条假信心守卫"**（`MarkdownWiringTest#markwonIsRebuiltAfterUiModeChange`，理由 = 它用 `setQualifiers` 改的是**系统驱动**的 application 配置 —— 那条路径在旧实现下**本来就会重建**，所以它恒绿；它**看不见**真正的缺陷路径：AppCompat 的 in-app 夜间覆盖只改 **Activity** 资源、不改 application 配置）；
  **保留**"多段（含资源 URL）路径的折叠截断仍未修"这句。
- 渲染 spec §15.3：把「已知偏差（气泡折叠无提示…）」改写为「**已统一 38dp 遮罩（2026-09-26）**；但**多段（含资源 URL）路径的截断本身仍是夹高度近似，未修**」，并保留原修法记录。

校验（贴命令输出）：
```bash
grep -n "多段.*未修" client/AGENTS.md docs/superpowers/specs/2026-09-19-android-markdown-resource-rendering-design.md   # 两个文件都必须命中
grep -c "markwonIsRebuiltAfterUiModeChange" client/AGENTS.md    # ≥1(登记了删掉的守卫)
grep -c "38dp 遮罩" docs/superpowers/specs/2026-09-19-android-markdown-resource-rendering-design.md   # ≥1
```

- [ ] **Step 10: 提交**

```bash
cd /home/lan/workspace/rust/simple-notice
git add docs/superpowers/notes/2026-09-25-android-render-and-background-notify-open-issues.md \
        client/AGENTS.md \
        docs/superpowers/specs/2026-09-19-android-markdown-resource-rendering-design.md
git commit -m "docs(android): 回写 R11 主题取色与 R1 折叠提示的落地结论与真机证据"
```

---

## 依赖关系与执行顺序

- **Task 1 → Task 2 → Task 3**，严格串行：Task 3 的修前/修后差分必须在两个修复都落地后拍，否则 R11 的色板错位会污染对遮罩的观察。Task 1 与 Task 2 **无代码耦合**（不同文件、不同测试类），可以分别 revert；但两任务共用**同一次真机会话** ⇒ **若 Task 1 事后回退，Task 2 的验收截图必须重拍**（因为 R11 未修时 m3 的 code 芯片像素不可比）。
- **回滚粒度**：Task 1、Task 2 各自一个 commit，可独立 revert。R11 revert 后 `Markdown` 回到"按 application 配置"，App 内主题与系统不一致时行内 code 重新不可见；R1 revert 后气泡提示重新消失（卡片视觉不变）。

## 后续批次任务卡（本计划**不**为其编造步骤）

台账里其余已登记、**用户口径未定**的项，本计划不展开（写 plan 的 skill 要求 No Placeholders —— 口径未定就不编造步骤）：

| 项 | 状态 | 缺什么 |
|---|---|---|
| §1.3 R2 多段（含资源 URL）路径的折叠截断 | 单段已修、**多段未修** | 需要"多段路径也按真实行盒截断"的方案（渲染 spec §15.3 已列代价） |
| §1.6 R7 收到消息与背景区分度低 | 已实测，未裁定 | 四档调色口径需用户选 |
| §1.7 R8 消息超出卡片边框（K90 已坐实） | 触发条件未知 | 需要触发动作或取证手段（先加日志而非直接改） |
| §1.8 R9 H1 下多出一条 `#56595F` 横线 | 已实测，未裁定 | 需 javap 反查 Markwon `headingBreak*` 默认值后定修法 |
| §1.11 新增：折叠判据近似（`length > 200` 但不足 5 行会误显示遮罩） | 本轮登记，未修 | 需把判据从"字符数"换成"真实行数"（要真机排版） |
| §2.1–2.8 B1–B8 后台通知 | 已登记 | B1/B2 需 API 35/36 实证；B4–B6 需用户取舍 |

## Self-Review

**1. Spec coverage**：§1.11 R11 → Task 1（取色 + 缓存键 + 守卫）与 Task 3（双向真机验收）；§1.2/§1.2.1 R1 → Task 2（统一遮罩 + 两种载体 + 守卫）与 Task 3（差分验收、文档回写）；§3 第 2/18 项 → Task 3 Step 8；渲染 spec §15.3 → Task 3 Step 9。**无缺口**。

**2. Placeholder scan**：无 TBD/TODO；所有代码/命令/期望都可直接粘贴执行；唯一的条件分支是 Task 1 Step 2 的 harness 兜底，已按审核结论改为"**没有独立兜底** ⇒ 停下报告 + 台账标注 JVM 无法守"。

**3. Type consistency**：`CollapseFadeSpec(endColor, heightPx, overlapPx)` 与 `CollapseFade.spec/applyToFadeView/applyToBody/specOf` 在 Task 2 的定义、两处调用与 7 条测试中**逐字一致**；`bubbleFadeEndColorRes(Boolean): Int` 同名同签名；`Markdown.render/applyNormalized/resetForTest` 签名未变；资源名 `R.dimen.msg_card_fade_h` / `R.dimen.msg_card_fade_overlap` / `R.id.itemMessageFade` 全计划一致。

**4. Review Focus**：5 条各自绑定了测试或文档步骤 —— ①Task 2 的 `collapsedBubbleDoesNotWidenToTheWholeRow`；②Task 1 第 3 条守卫；③Task 1 第 2 条守卫；④Task 2 的 `fadeSpecCarriesTheSharedGeometryAndTheContainerColor` + `bubbleEndColorIsTheSameSideBubbleColor` + 两处读数回断言；⑤Task 2 注释 + Task 3 Step 7/8/9 的措辞与 grep 校验。

**5. 已知风险（如实登记，不隐藏）**：
- Robolectric 4.10.3 下 `createConfigurationContext` 是否改变资源取色**本仓无先例、未经验证**（Robolectric 自身对它的测试只断言非 null）；若前提守卫变红，**没有独立替代路径**（`ContextThemeWrapper.applyOverrideConfiguration` 内部就是同一原语，且 AppCompat 在 Robolectric 下显式关闭了可返回不同 Context 的分支）⇒ 按 Task 1 Step 2 降级为设备级验收 + 台账标注。
- 气泡遮罩改走 `foreground` 依赖 `View.setForeground`（API 23+，minSdk 29 满足）与"`View.draw` 在 `dispatchDraw` 之后画 foreground"（已 javap 核对 `View` 有 `onDrawForeground`、`ViewGroup` 未覆写 `setForeground`）；真机观感仍需 Task 3 Step 7 的差分确认。
- 卡片遮罩的 `-36dp` 净 +2dp 位移是**既有**行为，本计划不动它；不得在报告里写成"零位移"。
