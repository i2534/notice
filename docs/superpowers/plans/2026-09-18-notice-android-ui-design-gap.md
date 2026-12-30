# Notice Android UI 设计稿差异修复计划（G0–G12）

- 日期：2026-09-18（v3，已过两阶段独立审核）
- 状态：**待执行**（用户已确认范围＝全部修复；G6 通知开关语义已定为「应用内偏好」）
- 基准设计稿：`docs/superpowers/design/notice-android-ui-mockup-b.html`（视觉唯一权威，CSS 在第 8–148 行）
- 关联规格：`docs/superpowers/specs/2026-09-07-notice-android-ui-design.md`、`client/AGENTS.md`
- 前序计划：`docs/superpowers/plans/2026-09-07-notice-android-ui-visual.md`（V1–V7，已完成）
- 真机：COL-AL10 / API 29 / EMUI，1080×2280 @ density 3.0 = **360dp 宽**；已装构建 `lastUpdateTime=2026-09-16 09:40`

## Goal

消除真机 UI 与设计稿之间尚存的差异（9 组结构性 + 约 20 项细节），使浅色/深色两套主题下 7 个界面逐屏贴合设计稿；功能逻辑零回归。

---

## ✅ 前置状态（原 P0-1 已解除）

### P0-1 debug 签名 —— **已解决**（用户指出 keystore 存在，回填即生效）

- 主 worktree 的 `client/android/` 下确实没有 keystore，但 **`.worktrees/feat/android-leftovers/client/android/` 下有**（`debug.keystore`、`release.keystore`、`key`）。首轮排查因 `find -maxdepth 4` 深度不足而漏判，**均已核实**。
- 指纹核对（apksigner / keytool 实测）：

  | 来源 | SHA-256 |
  |---|---|
  | worktree `debug.keystore` | `46:EA:50:6C:03:E6:ED:10:E5:F5:67:2F:F0:4C:8B:D6:50:DA:23:AB:D7:4E:14:7E:43:5E:53:53:C9:C9:9A:2A` |
  | worktree 已构建 `app-debug.apk` | `46ea506c03e6ed10e5f5672ff04c8bd650da23abd74e147e435e5353c9c99a2a` |
  | **真机已装包** | `46ea506c03e6ed10e5f5672ff04c8bd650da23abd74e147e435e5353c9c99a2a` |

- 处置：已把三个文件 `cp -p` 回 `client/android/`（`key`/`release.keystore` 保持 600；三者均被 `.gitignore` 排除，`git status` 仍干净）→ `app/build.gradle.kts:62-77` 的 `debugPinned` 生效 → **`adb install -r` 可覆盖安装，无需卸载、不丢任何数据**。
- 对照实验（反证）：不修复时新构建 APK 的签名是随机 debug key（`2e4c18f3…`），与已装包不一致，`install -r` 必失败。

### P0-2（已解决，记录备查）G3 动画资源不可引用 framework 私有资源

`@android:anim/slide_in_up` / `slide_out_down` 在 `android.jar` 中为 **private**，引用会 aapt2 链接失败（`error: resource android:anim/slide_in_up is private`）。已改为自建 `res/anim/` 资源，见 G3。

---

## Architecture

纯视觉/布局改造 + 两处行为联动（发送栏可见性、消息通知开关）。数据流契约不变：`NoticeRepository` / `NoticeViewModel` 的 StateFlow 与 action 不变；**不改协议、不改 FFI、不改 Room schema（无迁移）**。

## Global Constraints

1. **不改功能逻辑**：组织切换 / 未读过滤 / 发送与回环抑制（`sendReplyTo`）/ 详情路由 / 历史补洞 / 保活 行为不变。
2. **不使用 Material Components（M2/M3）控件**：App 主题是 `Theme.AppCompat.DayNight.NoActionBar`（`themes.xml:6`），全站现有控件均为 AppCompat/框架控件，引入 Material 控件会带来与 V1–V7 已完成外观不一致的风险。因此底部面板用**框架 `Dialog`**、开关用 **`androidx.appcompat.widget.SwitchCompat`**。（注：`SwitchMaterial` 在未启用 `enforceMaterialTheme` 时**不必然**抛异常，此处禁用是**一致性决策**，不是崩溃规避；`material:1.11.0` 仍在依赖树中，本计划不使用它。）
3. **不新增第三方依赖**：`appcompat:1.7.0`（含 `SwitchCompat`）、`androidx.core:1.12.0`（含 `WindowInsetsControllerCompat`）、`recyclerview`、`markwon` 已足够。
4. **颜色一律走语义色**：`surface|onSurface|textSecondary|colorPrimary|colorChip|colorSoftbg|colorTray|colorCodebg|colorLine|colorPanel|colorGreen|colorUnread|bubble*`；深浅由 `values` + `values-night` 自动覆盖。
5. **不新增 Activity / 不新增 Fragment**。
6. **尺寸刻度**：`dimens.xml` 继续作为唯一定义处；只新增刻度，不改既有刻度语义。
7. **必须保留的既有 id（`MainActivity.bindViews()` 依赖，缺一即 NPE）**：
   `convBtn`、`flatBtn`、`filterAllBtn`、`filterUnreadBtn`、`stateText`、`listHint`、`connDot`、`connLabel`、`unreadBadge`、`settingsBtn`、`listView`、`conversationDetail`、`contentInput`、`targetRow`、`sendBtn`、`addBtn`、`attachTray`、`connChip`、`organizeSeg`、`filterSeg`（共 20 个）。
8. **不碰** `server/` 与 `core/`。

## 换算基线（终审对照必须遵守）

真机 360dp 宽 vs 设计稿 390 CSS px → 设计稿的 px 值直接按 dp 落地时，本机相对宽度会**放大 ~8%**。V1–V7 已声明 ±5% 容差，本计划沿用：**只对结构性差异（有无/位置/形态/明显色差）判 FAIL；对 1–2dp 级别的差值不判 FAIL**，并在 G11 notes 中统一声明。

## 明确保留的既定偏差（**不**改，终审不得判为缺陷）

| 项 | 依据 |
|---|---|
| 顶栏「会话列表 / 单列表」速切（设计稿顶栏无此控件） | 视觉计划 Ruling P5 |
| 顶栏 `stateText`（「未读 N」小字） | 视觉计划 Step 3「保留 stateText 供 updateStateText 驱动」 |
| 附件 `＋` 入口隐藏、托盘恒收起（**主界面/会话详情/消息详情三处一致**） | `client/AGENTS.md` §11（原文只写「主界面」，实际三处一致，保持现状） |
| 会话未读角标固定显示「1」（布尔标志的呈现形态，设计稿为数字胶囊） | UI spec §3 + §8「会话角标用是否有未读标志，非精确数字」+ 用户确认记录 #2 |
| 设置页「连接」组保留 4 个**可编辑**输入行（设计稿为 2 行只读信息行） | 功能必要（host/port/token/topic 需可改） |
| 设置页「通知」组保留「打开系统通知设置」次按钮 | 功能必要（跳系统权限页） |
| 设置页设备组文案增强（`本地存储:当前 N 条 / 上限 500 条`、`自启/后台运行引导`） | 既有产品增强 |
| 设置页新增「运行日志」「忽略电池优化」行 | 既有产品增强 |
| 消息详情发送按钮文案「回复」（设计稿同屏 placeholder 为「回复这条消息…」，按钮却是「发送」，设计稿自身不自洽） | 保留现状，不按设计稿改 |

## 任务依赖与写作用域

> 只有 G9a / G3 / G10 / G12 的文件集互不相交，可并行；其余都要动 `MainActivity.kt` 或 `SettingsAdapter.kt`，**必须串行**。

```
G0(颜色, 前置) ─┬─ G9a(尺寸, 独占)
                ├─ G3 (面板, 独占)
                ├─ G10(消息详情, 独占)
                └─ G12(时间/气泡badge, 独占)
                        ↓
        G1 → G2 → G4+G5(合并) → G7 → G6 → G8
                        ↓
                     G11(终审)
```

---

### G0 语义色补齐 + 全量替换（前置）

**差异**：设计稿有 `--softbg` / `--tray` / `--codebg` 三个语义色，工程只有 `colorChip` 并被全部误用；`.note/.newest` 实测 `#EEF1F4`（softbg）、`.sendto` 用 `--tray #F7F8FA`、`.mt .b` 用 `--codebg`。深色下差异更明显（`#20242D`/`#232733`/`#262B34` vs `colorChip #242833`）。

**Files**
- Modify `res/values/colors.xml`：新增 `colorSoftbg=#EEF1F4`、`colorTray=#F7F8FA`、`colorCodebg=#ECEEF1`
- Modify `res/values-night/colors.xml`：新增 `colorSoftbg=#20242D`、`colorTray=#232733`、`colorCodebg=#262B34`
- Modify `res/drawable/bg_send_input.xml`、`bg_send_add.xml`（`colorChip` → `colorSoftbg`）
- Modify `res/layout/activity_main.xml`、`view_conversation_detail.xml`、`fragment_message_detail.xml`（`attachTray` 容器 `colorPanel` → `colorTray`；`targetRow` 系列背景 `colorChip` → `colorTray`）
- Modify `MainActivity.kt`（`bindViews()` 里 `organizeSeg`/`filterSeg`/`settingsBtn` 容器的 `roundedBg(R.color.colorChip, …)` → `colorSoftbg`）

**Steps**：加色 → 替换上述调用点 → 构建 + 浅/深截图（像素取色核验 `.sendto` = `#F7F8FA`/`#232733`，`.note` = `#EEF1F4`/`#20242D`）。

**验收**：三个语义色在浅/深两套均生效；`.composer` 输入框/＋按钮底色与设计稿一致。

---

### G9a 尺寸 / 字号 / 间距对齐（扩展版）

**差异与目标值**（全部对照设计稿 CSS 行号）

| 对象 | 设计稿 | 现状 | 目标 |
|---|---|---|---|
| `.flist` 卡片纵向间距 | `gap:10px`(L44) | 8dp | 条目 `marginTop/Bottom = 5dp`，合计 10dp |
| `.msgf` 卡内边距 | `10px 12px`(L45) | 12/12dp | **上下 10dp**、左右 12dp |
| `.msgf .md` 上间距 | `margin-top:6px`(L52) | 8dp | 6dp |
| `.msgf .badge` | `10px`，padding `1px 6px`(L50) | 11sp / 4dp | 10sp / 水平 6dp |
| `.md .fade` 高度 | `38px`(L60) | 36dp | 38dp |
| `.flist` 容器内边距 | `12px 12px 10px`(L44) | 无 | 上 7dp / 下 5dp（**补偿条目 5dp 外边距后净 12/10**） |
| `.clist` 容器内边距 | `6px 0`(L62) | 无 | 上下各 6dp |
| `.dlist` 条间距 | `gap:10px`(L77) | 8dp | 条目上下 5dp |
| `.dlist` 容器内边距 | `12px 12px 10px`(L77) | 无 | 上 7dp / 下 5dp |
| `.msg` 气泡内边距 | `10px 12px`(L78) | 12/12dp | 上下 10dp、左右 12dp |
| `.msg .mt` 下间距 | `3px`(L80) | 4dp | 3dp |
| `.msg .mmeta` | `10px`(L89) | 11sp | 10sp |
| `.conv .cname` | `15px`(L67) | 16sp | 15sp |
| `.conv .csum` | `12.5px`(L68) | 12sp | 12.5sp |
| `.dhead .dt`（会话详情） | `15px`(L75) | 16sp | 15sp |
| `.dhead .dt`（**消息详情**，同选择器） | `15px`(L75) | 16sp | 15sp |

**Files**
- Modify `res/values/dimens.xml`：新增 `msg_card_vgap=5dp`、`msg_card_vpad=10dp`、`msg_card_body_gap=6dp`、`msg_badge_text=10sp`、`bubble_vgap=5dp`、`bubble_meta_text=10sp`、`text_conv_topic=15sp`、`text_conv_summary=12.5sp`
  - **注意**：`item_message.xml` 的 `marginTop` 与 `marginBottom` 引用**同一个** `msg_card_vgap(5dp)`，相邻卡片净间距 = 10dp；不要写成 10dp（会变 20dp）。
- Modify `res/layout/item_message.xml`、`item_bubble.xml`、`item_session.xml`、`view_conversation_detail.xml`、`fragment_message_detail.xml`（后者仅改 `detailMimeTitle` 字号）
- Modify `res/layout/activity_main.xml`（`listView` 的 `paddingTop/paddingBottom` / 左右，随 organize 不同——见 G1/G2 结构，实际由 G1 一并落地）
- Modify `item_session.xml` 顶部注释（原文写「topic 15sp / 摘要 12.5sp」但实现是 `text_l`/`text_s`，改后注释与实现一致）
- Modify `res/layout/view_conversation_detail.xml`（`detailList` 容器 padding）

**Steps**：加刻度 → 替换 → 构建 + 截图（单列表 / 会话列表 / 会话详情 / 消息详情）。`.clist` 与 `.flist` 的容器 padding 需与 G1 合并行后的布局一起验证。

**验收**：dump 量取相邻卡片间距 ≈10dp、卡片上下 padding ≈10dp；气泡内边距上下 10dp；字号逐项与上表一致。

---

### G3 发送目标选择改为底部面板

**差异**：现状是居中 `AlertDialog` 列表 + 二级输入对话框；设计稿是底部弹出面板（顶部圆角 20dp、标题+✕、常用目标 chips、自定义输入+确定）。

**Files**
- Rewrite `ui/SendToPicker.kt`（**签名不变**：`show(context, current, candidates, onPick)`，三个调用点无需改）
- Create `res/drawable/bg_sheet_panel.xml`（仅 topLeft/topRight 圆角 20dp、`surface` 底）
- Create `res/drawable/bg_chip.xml`（圆角 16dp、`colorSoftbg` 底 + 1dp `colorLine` 描边）
- Create `res/drawable/bg_chip_active.xml`（圆角 16dp、`colorPrimary` 底）
- Create `res/drawable/bg_sheet_input.xml`（圆角 **10dp** + 1dp `colorLine` 描边 + `colorSoftbg` 底）
- Create `res/drawable/bg_sheet_ok.xml`（圆角 **10dp**、`colorPrimary` 底）
- Create `res/anim/notice_sheet_in.xml` / `notice_sheet_out.xml`（`translate` 0→100% + `alpha`）
- Create `res/values/styles.xml`：`NoticeBottomSheetAnim`（`android:windowEnterAnimation=@anim/notice_sheet_in`、`...ExitAnimation=@anim/notice_sheet_out`）

**目标值（CSS）**：面板 `border-radius:20px 20px 0 0`、`padding:14px 16px 18px`(L108)；标题 `15px bold`(L110)；小节标题 `11px --mut`(L112)；chip `padding:6px 12px;border-radius:16px;background:--softbg;font-size:13px;border:1px solid --line`(L114)，选中 `background:--brand;color:#fff;border-color:--brand`(L115)；自定义输入 `border-radius:10px;padding:8px 11px;font-size:13px`(L117)；确定 `border-radius:10px;padding:8px 14px;font-size:13px`(L118)；chips 间距 `8px`(L113)；`--brand` = `colorPrimary`。

**Steps**
1. `show()` 用框架 `Dialog`（`import android.app.Dialog` + `android.view.Gravity` + `android.view.WindowManager.LayoutParams` + `android.graphics.drawable.ColorDrawable`）：
   ```kotlin
   val dialog = Dialog(context)
   dialog.setContentView(panel)
   dialog.window?.apply {
       setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
       setGravity(Gravity.BOTTOM)
       setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
       setDimAmount(0.4f)
       setWindowAnimations(R.style.NoticeBottomSheetAnim)
   }
   ```
2. 面板内容按上表目标值程序化构建；候选 chips 用横向 `LinearLayout` + `HorizontalScrollView`（候选 ≤4，视觉等价于设计稿的 `flex-wrap`，记为该处的**有意偏差**）。
3. **校验策略（与设计稿/spec §13 一致）**：面板只判**非空**后回调 `onPick(topic)` + `dismiss()`；合法性校验保持在既有链路（`viewModel.sendToWithFeedback` → 失败 Toast），**不在 UI 层引入 native 依赖**。
4. 三个调用点冒烟（主界面 / 会话详情 / 消息详情），并经 broker 日志确认发布到所选 topic。
5. 构建 + 浅/深截图对照设计稿 `.sheet`。

**验收**：从屏幕底部弹出、顶部两角圆角、dim 0.4；chips 高亮与选中生效；自定义输入合法 topic 后「发送到」立即更新且真实发布。

**备注**：滑入/滑出动画为**非设计稿增强**（设计稿未定义过渡），保留但在此声明。

---

### G10 消息详情页补齐设计稿元素

**差异**：设计稿头部右侧有 meta「详情」、卡片顶部有「主题 ⟨topic⟩」badge 行。

**Files**
- Modify `res/layout/fragment_message_detail.xml`
  - 头部新增 `detailMimeHeaderMeta`（**新 id**，文案「详情」，`text_xs` + `textSecondary`）
  - 卡片顶部新增 `detailMimeTopicRow`：`主题`（`onSurface`、12sp、bold，见 CSS `.msg .mt` L80）+ `detailMimeTopic` badge
  - **保留**既有底部 `detailMimeMeta`（L74）
- Create `res/drawable/bg_topic_badge.xml`（圆角 6dp、`colorCodebg` 底）
- Modify `ui/MessageDetailFragment.kt`
  - 「主题」TextView 用 `onSurface` 12sp bold；badge 文案 = `m.topic`，字色 `textSecondary`、10sp、padding 1/5dp（CSS `.mt .b` L81）
  - `detailMimeMeta` 去掉重复 topic 前缀 → `来源 ${client} · $ts`
  - **不动**按钮文案「回复」（见保留偏差表）

**⚠ 禁止**：把头部 meta 复用 id `detailMimeMeta` —— 该 id 在 `fragment_message_detail.xml:74` 已被底部 meta 占用，同布局重复 id 会让 `findViewById` 只返回首个，导致头/底文案互相覆盖（静默功能回归）。

**Steps**：布局 → Fragment 绑定 → 构建 + 截图对照 `mock-messageDetail.png`。

**验收**：头部右侧显示「详情」；卡片顶部显示「主题 ⟨topic⟩」badge（灰底灰字圆角 6dp）；底部 meta = 「来源 client · 时间」。

---

### G12 时间文案统一为相对时间 + 气泡 badge 配色

**差异**
- 设计稿列表卡片/气泡/详情 meta 均为**相对时间**（`刚刚 / N 分钟前 / N 小时前 / 昨天 20:31`，HTML L188/193/201/228-230/272）；现状 `MessageItemView.formatTime`、`ConversationAdapter.formatTime`、`MessageDetailFragment` 都用绝对 `MM-dd HH:mm`，只有 `SessionListAdapter` 用相对时间。
- 本机气泡的「已发送」badge 现状是**绿底白字**（复用 `bg_badge_self`）；CSS `.msg.me .mt .b{background:var(--bub1border);color:var(--brand)}`(L82) 是**浅蓝底 + 主题蓝字**，圆角 6px。收到气泡 badge 用 `--codebg`(L81)。

**Files**
- Modify `ui/list/MessageItemView.kt`（`formatTime` → 复用相对时间）
- Modify `ui/ConversationAdapter.kt`（同上；本机 badge 改 `GradientDrawable(圆角6dp, bubbleMeBorder 底)` + 字 `colorPrimary`；收到 badge 底 `colorChip` → `colorCodebg`）
- Modify `ui/MessageDetailFragment.kt`（meta 时间改相对时间）
- Modify `ui/SessionListAdapter.kt`（把 `formatTime` 提为共享纯函数，三处复用；保持「刚刚 / N 分钟前 / N 小时前 / 昨天」阈值，>2 天回落 `MM-dd HH:mm`）

**Steps**：抽公共 `ui/RelativeTime.kt`（纯函数，便于单测）→ 四处替换 → 新增 JVM 单测（阈值边界：59s/60s/1h/24h/48h）。

**验收**：列表卡片、气泡 meta、消息详情 meta 均显示相对时间；本机气泡 badge 为浅蓝底蓝字；单测通过。

---

### G1 列表顶部「提示 + 全部/未读」合并为一行

**差异**：现状两行（整条 `colorChip` 分段条 + 居中 `listHint`）；设计稿一行，提示左、分段右，同一 `--softbg` 底。

**目标值**：会话式 `.note{background:--softbg;border-bottom:1px solid --line}`(L41) 且行内 `padding:10px 16px`；单列表 `.newest{background:--softbg}`(L42) **无** border-bottom，`padding:6px 14px`；文案 `11px --mut`。

**Files**：Modify `res/layout/activity_main.xml`（**不改 MainActivity.kt**）

**Steps**
1. 删除独立 filter 条，把 `filterSeg` 移入 `listHint` 同一水平行右侧。
2. 行容器底 `@color/colorSoftbg`；**底边 1dp `colorLine` 只在会话式显示**（单列表无）→ 用一个 `View id=topRowDivider` 由 `MainActivity.observeViewModel()` 的 `organize.collect` 联动可见性（这 1 行是 G1 唯一的 Kotlin 改动）。
3. `listHint` 改 `layout_width=0dp` + `weight=1` + `gravity=start|center_vertical` + `maxLines=1` + `ellipsize=end`。
4. 文案沿用现有切换逻辑：会话式 `会话 · 点条目进入对话`、单列表 `▼ 最新在下 · 单列表`。
5. 保留 `filterSeg`/`filterAllBtn`/`filterUnreadBtn`/`listHint` 四个 id。
6. 构建 + 截图（两种组织）。

**验收**：两种组织下顶部只有一行；提示左对齐、分段右对齐；仅会话式有底边线；与 `mock-convs.png`/`mock-flat.png` 对应行一致。

---

### G2 会话式主界面隐藏发送栏

**差异**：spec §3 与设计稿——会话式的发送栏在**会话详情内**；现状会话列表底部仍有完整发送栏。

**Files**：Modify `res/layout/activity_main.xml`、`MainActivity.kt`

**关键定位（避免加错层）**
- `activity_main.xml:240-244` 是发送区**外容器**（当前无 id，内含 `attachTray`/`targetRow`/`composer`）→ **给这一层加 `android:id="@+id/mainSendBar"`**；
- `activity_main.xml:289` 的 composer 行**已有** `@+id/composer`，**不要**把它当容器。

**Steps**
1. 外容器加 id `mainSendBar`；`bindViews()` 绑定。
2. `observeViewModel()` 的 `viewModel.organize.collect` 内：`mainSendBar.visibility = if (org == Organize.FLAT) VISIBLE else GONE`（单处联动；`organize` 是 StateFlow，Activity 重建后会重发当前值）。
3. 构建 + 截图：会话式底部无发送栏；单列表有；会话详情/消息详情自带发送栏不受影响。

**验收**：会话式下 `targetRow` 与 `composer` 均不可见；无 NPE（`renderTargetRow` 只改 `targetRow.text`，GONE 时调用安全；`sendMainComposer` 仅在 `sendBtn` 点击时可达）。

---

### G4+G5 设置页行形态（合并为一个任务）

> 两者都重写 `SettingsAdapter.segmentView`，分开做会白跑一轮构建，故合并。

**差异**
- 分段控件用 `Button`（实测 95dp × 52dp），设计稿 `.seg .opt{padding:5px 10px;font-size:12px}`（≈60×24px）。
- 设置行无图标、无副标题；设计稿每行 `[30dp 圆角图标盒][标题+副标题][分段 | ›]`。
- 行标题 `15sp` → 设计稿 `.row .tt .t{font-size:14px;font-weight:600}`。
- 行箭头 `18sp` → 设计稿 `.row .chev{font-size:16px}`。
- 卡片外边距：设计稿 `.card{margin:0 12px 10px}`，现状 `groupCard()` 只设 `bottom 12dp`，靠 `content` 的 4dp padding 撑，卡片几乎贴边。
- 行内边距：设计稿 `.row{padding:12px 14px}`。

**根因（必须一起修）**：`SettingsAdapter.onCreateViewHolder` 用 `LinearLayout(p.context)` 构造根容器且**未设 LayoutParams**，RecyclerView 按 `WRAP_CONTENT` 测量（`LinearLayoutManager.generateDefaultLayoutParams()` = `(-2,-2)`）→ 行宽随内容变化（「消息组织方式」行只有 221dp）。修法：`onCreateViewHolder` 里设 `RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT)`。
**另一处**：`segmentView` 里的选项容器（自带底色）同样未设 LP → 底色块会拉满行宽；需显式 `LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)`（设计稿 `.seg{flex:none}`）。

**Files**
- Create `res/drawable/bg_setting_icon.xml`（圆角 8dp、`colorSoftbg` 底）
- Modify `ui/SettingsAdapter.kt`
  - `onCreateViewHolder` 补 `RecyclerView.LayoutParams(MATCH_PARENT, WRAP_CONTENT)`
  - `segmentView`：`Button` → `TextView`（`paddingH=10dp`、`paddingV=5dp`、`textSize=12sp`；未选 `textSecondary`、选中 `colorPrimary` + bold；容器 `colorSoftbg` 圆角 10dp + 2dp；选项容器 `WRAP_CONTENT`）
  - `SettingsRow.Segment` 增 `icon:String`、`subtitle:String?`；`SettingsRow.Action` 增 `icon:String`（**均带默认值**，不破坏既有构造点）
  - 行布局：`[icon 30dp/圆角8dp/emoji 15sp][title/subtitle weight=1][segment|›]`；标题 14sp + bold；副标题 12sp `textSecondary` + 上间距 2dp；箭头 16sp；行 padding 12dp/14dp
- Modify `ui/SettingsAdapter.headerView`（见 G7）
- Modify `MainActivity.kt`：`groupCard()` 外边距改 `0/12dp/0/10dp` 且**去掉卡片内部 4dp padding**（行自带 padding）；`refreshSettingsRows()` 填图标与副标题

**图标/文案表**：🧩 消息组织方式 /「会话式 / 单列表」；🎨 主题 /「浅色 / 深色 / 跟随系统」；🖥 服务器（G6 连接组）；🔑 订阅主题（G6）；⚡ 自启/后台运行引导；🔋 忽略电池优化；💾 本地存储；🗑 清空全部消息；📄 运行日志

**Steps**：drawable → 适配器 → 数据 → 构建 + 截图对照 `mock-settings.png`。

**验收**：所有设置行满宽；分段控件高度 ≈26–28dp 且宽度贴合文字；每行有图标；「消息组织方式」「主题」有副标题；卡片左右各留 12dp；无文字截断。**注**：`.seg .opt.on` 的 `box-shadow` 有意省略（Android 实现需 elevation，收益低），在此声明。

---

### G7 设置分组标题视觉

**目标值**：`.sect{font-size:12px;color:var(--mut)}`(L124)，`padding:14px 16px 6px`(L124)。
**折算**：现状 `sectionTitle` padding 为 `12/16/12/4` 且外层 `content` 另有 4dp 水平 padding → 净左 16dp ✓。只改：上内边距 16→14dp、下 4→6dp、**左右保持 12dp**（若照抄 16dp 会变成净 20dp）；字号 14→12sp、去掉 bold、字色 `colorPrimary`→`textSecondary`。

**Files**：Modify `MainActivity.kt`（`sectionTitle()`）、`ui/SettingsAdapter.kt`（`headerView()` 同步）

**验收**：四个分组标题为灰色 12sp 常规字重。

---

### G6 设置「连接」「通知」行

**差异**
- 「连接」：设计稿 2 行只读信息行；现状 4 个无标签 EditText。→ 保留可编辑（功能必要），但改为 `[图标][标签+当前值][EditText]` 行形态；图标**不统一**：服务器 🖥、端口 🔌、Token 🔑、订阅主题 📡（设计稿只给了 🖥/🔑 两个，其余按语义补，记为**保留增强**）。
- 「通知」：设计稿一行开关（🔔 消息通知 /「高优先级 · 响铃/震动」）；现状长说明段 + 大按钮。→ 改为 `SwitchCompat` 行（track 44×26dp 圆角 13dp、thumb 22dp，**on 态用 `colorGreen`**，不能走默认 `colorAccent` 蓝色）；删除长说明段（内容降为副标题）；保留「打开系统通知设置」次按钮。
- **开关语义（已与用户确认）**：**应用内偏好**（只抑制消息通知发射），不删除/重建系统 channel。

**Files**
- Modify `data/NoticeConfigStore.kt`（`loadNotifyEnabled()`/`saveNotifyEnabled(v)`，默认 `true`，写法照抄 `loadOrganize`/`saveOrganize`）
- Modify `service/NoticeService.kt`（`repository.newMessages.collect` 内**每条事件**读一次 `NoticeConfigStore(this).loadNotifyEnabled()`，为 `false` 时跳过 `NotificationHelper.messageNotification`）
  - **⚠ 不得在 onCreate/onStartCommand 缓存开关值**：`NoticeService.startListening()` 有 `if (messageJob != null) return` 幂等守卫，Service 常驻不会重建，缓存会导致设置页打开开关后不生效。
- Modify `MainActivity.kt`：连接组行形态；通知组改 `androidx.appcompat.widget.SwitchCompat` + 次按钮
- Modify `test/.../NoticeConfigStoreTest.kt`（新增布尔偏好默认值 + 读写往返用例，照抄现有 Robolectric + FakeConfigCipher 写法）

**验收**：通知开关可点且行为正确（关→无消息通知、**未读仍 +1**、前台服务通知不受影响；开→恢复）；连接组每行有图标与标签、token 可读可编辑、「保存并重连」经 broker 日志确认生效。

---

### G8 状态栏 / 导航栏跟随主题

**差异**：浅色状态栏 `#757575`（与白色顶栏割裂）；深色导航栏仍 `#FBFBFB`。

**Files**
- Modify `res/values/themes.xml`：抽 `Theme.NoticeSpike.Base`（parent=`Theme.AppCompat.DayNight.NoActionBar`，含现有 7 项 + `android:statusBarColor=@color/surface`、`android:navigationBarColor=@color/surface`）；`Theme.NoticeSpike` 继承 Base + `android:windowLightStatusBar=true` + `android:windowLightNavigationBar=true`
- Create `res/values-night/themes.xml`：`Theme.NoticeSpike` 继承 `Theme.NoticeSpike.Base` + `windowLightStatusBar=false` + `windowLightNavigationBar=false`
  - **⚠ 不能只覆盖两个 item**：Android 资源覆盖是「同 name + 更具体 qualifier 整体替换，不合并」，只写两项会让其余 7 项在夜间回落 AppCompat 默认值（按钮/AlertDialog 主题色外观回归）。
- Modify `MainActivity.kt`：应用主题后经 `WindowCompat.getInsetsController(window, window.decorView)` 按**当前实际明暗**设 `isAppearanceLightStatusBars` / `isAppearanceLightNavigationBars`，并设 `window.statusBarColor`/`navigationBarColor`。

**验收**：浅色 / 深色 / 跟随系统 三模式下状态栏与导航栏均与顶栏同底、图标对比度正确（像素取色：浅 `#FFFFFF`、深 `#1A1D24`）。

**备注**：`window.statusBarColor`/`navigationBarColor` 在 targetSdk 35 已 deprecated；API 35+ 设备上可能为 no-op（本机 API 29 不受影响），届时由 `windowLight*` 与实际主题兜底。

---

### G11 真机终审 + 单测 + E2E 回归（命令已按实测修正）

**前置**：无（P0-1 已解决，见上）。

**Steps**
0. **签名前置（已执行，gitignored 不入库）**：`.worktrees/feat/android-leftovers/client/android/` → `client/android/` 复制 `debug.keystore` / `release.keystore` / `key`（指纹 `46EA:506C:…:9A2A`，与真机已装包一致）。每次换新 worktree 都需重做这一步，否则 `install -r` 报签名不匹配。
1. **构建（快路径，UI 任务默认走这条）**：`bash client/android/rebuild-ui.sh`
   - 宿主直跑 Gradle，跳过 docker + apt-get + cargo-ndk，复用常驻 daemon 与增量编译。**实测：增量 ~1.4s**（无改动 0.98s / 改 1 个 Kotlin+1 个资源 ~3s），冷 daemon 首次 ~1m22s。
   - 前置：宿主 JDK17 + SDK + `client/android/local.properties` + `app/src/main/jniLibs/arm64-v8a/libnotice_ffi.so`。
     SDK 与 `local.properties` 可**一键准备**：`bash client/android/setup-host-sdk.sh`（=`make -C client/android ui-setup`）——
     幂等、无需联网，从 `notice-android-rust-builder` 镜像的 `/opt/android-sdk` 拷 `platforms/android-35` +
     `build-tools/35.0.0` + `licenses` + `platform-tools`（311MB）并写 `local.properties`。
   - **只有改动 `core/`（Rust FFI）时才回退完整链路** `BUILD_TYPE=debug bash client/android/docker/run-build.sh`（实测 ~3m10s；它会无条件 `rm -rf jniLibs` 再 `cargo ndk` 交叉编译，并需要镜像 + 容器内网络 + 宿主 `$HOME/.ssh`）。`rebuild-ui.sh` 会在 `core/` 有比 `.so` 更新的 `*.rs` 时 WARN。
   - **禁止**宿主 Gradle 与容器构建**并发**运行：两者写同一个 `client/android/app/build/` 会互相破坏（实测产生 `BUILD FAILED`）。
2. 安装：`adb install -r client/android/app/build/outputs/apk/debug/app-debug.apk`（首次按 P0-1 处置）。
3. 单测（走同一条快路径）：
   ```bash
   bash client/android/rebuild-ui.sh :app:testDebugUnitTest
   ```
   （用例数实测 **74 个 `@Test`**，非 32；再加 G12/G6 新增用例。**首次运行约 9m32s** —— Robolectric 需下载 android-all 运行时 jar，之后增量运行显著更快。）
4. E2E 冒烟（先确认 9090/9091/9092 空闲，否则脚本直接 FAIL；默认会重跑整条 `build-all.sh`，故复用已构建 APK）：
   ```bash
   SKIP_BUILD=1 SERIAL=9YE0218516009203 bash client/android/e2e/run-e2e.sh
   ```
5. 逐屏终审（浅/深 × 7 屏）：会话列表 / 单列表 / 会话详情 / 消息详情 / 设置（含滚动到底）/ 发送目标面板 / 未读过滤；与 `/tmp/notice-shots/mock-*.png` 并排对照，遵守「换算基线」容差。
6. 写终审记录 `docs/superpowers/notes/2026-09-18-notice-android-ui-gap-verify.md`：每屏结论（贴合 / 已知残余）+ 换算基线与容差声明 + 实际截图路径。

**验收**：单测全绿；E2E PASS；7 屏 × 2 主题逐项对照通过；`git status` 仅含预期改动；无 Room 迁移；无新增依赖。

---

## 两阶段审核记录

### Stage-1（自审，2026-09-18）

| # | 缺陷 | 影响 | 修正 |
|---|---|---|---|
| 1 | G3/G6 原计划使用 Material 组件 | `SwitchMaterial` 与 AppCompat 主题体系不一致 | 改框架 `Dialog` + `SwitchCompat`；写入 Global Constraints #2 |
| 2 | G3 声称 UI 层可用 `ntIsValidPublishTopic` 校验 | 与设计稿/spec §13 的校验位置冲突 | **撤掉 UI 层校验**，只判非空（见 G3 Step 3） |
| 3 | G4 把行宽异常归因为分段控件宽度 | 修不到根因 | 改为 `onCreateViewHolder` 缺 `LayoutParams`（G4+G5） |
| 4 | G9a 气泡 padding 措辞含糊 | 无判据 | 定死 上下 10dp / 左右 12dp |
| 5 | G1 未处理提示文字与分段抢宽度 | 分段可能被挤出屏幕 | 加 `weight=1` + `ellipsize=end` |
| 6 | 依赖图 G10 标注错误 | 误导并发安排 | 已修正；并合并 G4+G5 |
| 7 | G11 只有单一构建路径 | 容器异常时被阻断 | 保留回退，并在 Stage-2 进一步修正 |

### Stage-2（两个独立 subagent，新上下文，2026-09-18）

**审核 A（可行性与代码事实）→ 结论「需修订后执行」**，2 个阻断 + 8 个重要 + 11 个次要，已全部处置：

| 编号 | 结论 | 处置 |
|---|---|---|
| B1 | `@android:anim/slide_in_up` 是 framework **私有**资源，aapt2 链接失败（实测 `error: resource android:anim/slide_in_up is private`） | 改为自建 `res/anim/notice_sheet_in|out.xml`（G3） |
| B2 | G10 复用已存在的 id `detailMimeMeta` → 重复 id + 头/底文案互相覆盖 | 头部改用新 id `detailMimeHeaderMeta`；G10 加禁止项 |
| I1 | 无 fixed debug keystore → `install -r` 必失败 | **已解决**：worktree 中存在与已装包同指纹的 `debug.keystore`（`46EA:506C…`），回填 `client/android/` 即生效（审核 A 的排查也受 `maxdepth` 限制而漏判，已更正） |
| I2 | `run-build.sh` 不跳过 cargo，且会 `rm -rf jniLibs` | G11 Step 1 已改为准确描述 |
| I3 | `values-night/themes.xml` 只写 2 项会整体替换 style → 深色丢 7 项 | G8 改为抽 `Theme.NoticeSpike.Base` |
| I4 | `NoticeService` 常驻不重建，缓存开关会失效 | G6 改为**每条事件**读偏好 |
| I5 | 「主发送区」指向不明，加错层会留下 targetRow | G2 明确外容器位置与「composer 已有 id」警告 |
| I6 | 只改行根 LP 不够，选项容器仍满宽 | G4+G5 增加选项容器 `WRAP_CONTENT` |
| I7 | Global Constraints #2 与 #8 自相矛盾、G6 仍写 Material | 合并重写为第 2 条，G6 改 `SwitchCompat` |
| I8 | E2E 缺 `SKIP_BUILD=1` 与端口前置 | G11 Step 4 已补 |
| N1–N11 | 单测须进容器、用例数 74、`msg_card_vgap` 易误用、注释同步、伪代码 import、20 个 id 清单、`.seg` 满宽表述、G4+G5 合并、G6 依赖 G5 的 drawable 等 | 已逐条落入对应任务 |
| N2 | `SwitchMaterial` **不必然**抛异常（`enforceMaterialTheme` 默认 false） | 更正禁用 Material 的**理由**为一致性决策（Global Constraints #2） |

**审核 B（设计稿覆盖度）→ 结论「有明显遗漏」**，20 项漏项 + 10 项目标值偏差 + 5 项过度改动，已全部处置：

| 编号 | 结论 | 处置 |
|---|---|---|
| L1 | 设置卡片缺 `.card{margin:0 12px 10px}` | 并入 G4+G5 |
| L2 | 本机气泡 badge 配色错误（应浅蓝底蓝字） | 并入 G12 |
| L3 | 设置行标题应 14px/600 | 并入 G4+G5 |
| L4 | 消息详情标题应 15px | 并入 G9a |
| L5 | `.dlist gap:10px` 未覆盖 | 并入 G9a |
| L6 | `.msgf .md margin-top:6px` 未覆盖 | 并入 G9a |
| L7 | 设置头部返回盒/标题字号 | 并入 G4+G5 |
| L8 | `.sect` padding 需按现结构折算 | 并入 G7（给了折算值） |
| L9 | 时间应为相对时间 | 新开 **G12** |
| L10–L13, L19, L20 | badge 10sp/6dp、气泡 meta 10sp、`.mt` 3dp、fade 38dp、列表容器 padding、chev 16sp、chips gap 8dp | 分别并入 G9a / G4+G5 / G3 |
| L14 | 通知卡片文案 | 并入 G6（长说明段删除） |
| L15 | 设置行图标/文案细节 | 并入 G5/G6 |
| L16 | 消息详情按钮文案 | **列入保留偏差**（设计稿自身不自洽） |
| L17 | `--softbg`/`--tray`/`--codebg` 三色缺失 | 新开 **G0**（前置） |
| L18 | `.seg .opt.on` 阴影 | G4+G5 声明「有意省略」 |
| V1–V10 | 目标值偏差（图标 emoji 15sp、合并行底色、单列表无底边线、chip/input/ok 细节、开关 44×26/on 用 colorGreen、topic badge 色值、`.sect` padding、`.seg` 底色） | 已逐条改入 G0/G1/G3/G6/G7/G10 |
| O1 | UI 层 `ntIsValidPublishTopic` 校验属过度改动 | 撤掉（G3 Step 3） |
| O2 | 面板滑入动画非设计稿要求 | G3 声明为增强 |
| O3 | 单列表行加底边线属过度改动 | G1 改为**仅会话式**有底边线 |
| O4 | 连接组不可称「对齐设计稿」 | G6 改称「保留增强 + 行形态对齐」 |
| O5 | G10 备选 `bg_tray_icon` 自相矛盾 | 删除备选，定死 `bg_topic_badge.xml` |
| 既定偏差补充 | `stateText`、连接组可编辑、通知组次按钮、设备组文案增强、消息详情按钮文案 | 已补入保留偏差表 |

**审核明确认定「正确、勿改」的关键项**（双方一致）：`Theme.AppCompat` 下禁用 Material 的方向、`SwitchCompat`/`WindowInsetsControllerCompat` 可用性、`ntIsValidPublishTopic` 的顶层可见性、`bindViews` 20 个 id、G2 不会 NPE、G4 根因、G9a 与 CSS 的取值、`SendToPicker.show` 签名与三个调用点、G6 门控不影响未读/前台服务、G1 文案逐字命中、`MessageItemView` 已实现的绿/蓝左缘竖条与 `.head` 全套尺寸（**勿动**）。

---

## Self-Review

**1. 差异覆盖**：诊断的 9 组结构性差异 → G1/G2/G3/G4+G5/G6/G7/G8/G10；细节项 → G0/G9a/G12。无遗漏。

**2. 文件写作用域**
- `MainActivity.kt`：G0 → G1 → G2 → G4+G5 → G7 → G6 → G8（**必须串行**）
- `SettingsAdapter.kt`：G4+G5 → G7（串行）
- `activity_main.xml`：G0 → G9a → G1 → G2（串行）
- 独占可并行：G3（SendToPicker + 新 drawable/anim/styles）、G10（fragment + Fragment）、G12（RelativeTime + 三处 formatTime + ConversationAdapter）
- 前置：G0 的 `colors.xml`/`values-night/colors.xml` 被 G1/G3/G4+G5/G10/G12 消费 → **G0 必须先完成**

**3. 占位扫描**：无 TBD、无未决项。P0-1（debug 签名）已通过回填 worktree 中的同指纹 keystore 解决。

**4. 功能不回归约束**：保留全部 20 个既有 id；`SendToPicker.show` 签名不变；`viewModel` 契约不变；Room schema 不变；`NoticeService` 只在 `newMessages.collect` 内加一次只读判断。
