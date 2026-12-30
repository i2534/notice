# 知了 Android —— 渲染细节 & 后台通知 问题台账（待裁定）

- 日期：2026-09-25
- 状态：**仅记录问题；未出方案、未改任何生产/测试代码。** 用户要求：先记录，确认后再写 plan。
- 上游背景：UI 体验轮 U1–U7 已随 `v1.1.0` 收口（`client/AGENTS.md` §11 末尾）；本轮转入「渲染细节」+「后台通知」两条线。
- 关联文档：
  - 渲染规格 `docs/superpowers/specs/2026-09-19-android-markdown-resource-rendering-design.md`（下称 **渲染 spec**）
  - 宿主层约束 `client/AGENTS.md` §11（下称 **AGENTS §11**）
- 证据目录：`docs/superpowers/design/2026-09-25-android-render-notify-evidence/`
- **追补（2026-09-26）**：新增 **§1.11 R11** —— 用户反馈「android 深色模式下 md 渲染结果部分内容视觉上看不到，浅色可以」，已真机双向像素级定位为「App 内主题 ≠ 系统主题 ⇒ Markwon 与正文取到两套 token」；**§1.2.1 R1 追补** —— 用户再报「截断标记不明显」并裁定**两个列表都要**。本轮**只读记录**，未注入消息、未动代码、设备主题改动已还原。

## 0. 取证环境与命令

| 项 | 值 | 取证命令 / 来源 |
|---|---|---|
| 设备 | HUAWEI COL-AL10 / Android 10 (API 29) / EMUI | `adb devices -l` → `9YE0218516009203 device product:COL-AL10 model:COL_AL10` |
| 分辨率 | 1080×2280，physical density 480 ⇒ **density 3.0，dp = px / 3.0** | 渲染 spec §15.8 同款换算 |
| 已装包 | `versionName=1.1.0` / `versionCode=3` / `minSdk=29` / `targetSdk=35` | `adb shell dumpsys package com.notice.android` |
| 安装时间 | `lastUpdateTime=2026-09-25 08:03:45` | 同上 |
| 通知现场 | 13 条 NotificationRecord（11 条消息 + 1 条前台服务 + 1 条系统 ranker_group） | `adb shell dumpsys notification --noredact` |
| 截图 | `adb exec-out screencap -p` | 见证据目录 |
| 放大核对 | PIL 裁切 + 2x LANCZOS（`.venv/bin/python`，PIL 12.3.0） | 本轮自查用；产物已入库 |

> 本轮为**只读取证**：除新建本文件与证据目录外，仓库其余文件未改动（`git status` 只应出现这两处新增）。

---

## 1. 渲染细节

### 1.1 【订正】「气泡折叠把末行裁掉一半」——**先前误判为证伪，现已被注入用例复现（见 §1.3）**

- 初判（2026-09-25 上午）：`conv-bubble-collapse-no-affordance.png` 第一张气泡末行「最近 48h 合并 PR（15 个）：」看起来下半截缺失。
- 第一次复核：原图 2x 放大后末行**字形完整**（含「合/并」下伸部），其后时间戳也完整 ⇒ 当时判定"误判，放弃指控"。
- **第二次复核（同日，注入自建用例后）**：用**硬换行**（两个空格 + `\n`）构造的 10 行消息，折叠后第 5 行被**从字形中间横向切断**（`colal10-bubble-collapse-cut-zoom2x.png`）。
- ⇒ **订正结论：不是误判，而是「取决于内容」的缺陷** —— 当内容的前 5 个行盒高度之和**恰好**落在裁剪预算内时（如既有 llama 消息：段落间是空行，第 5 行未越界）看不出问题；换成连续硬换行（无空行）就必然越界被切。**这正是 §1.3 R2 的机制。**
- 教训两条：① 亚像素观感判断必须在原分辨率/放大图上下结论；② **样本只有一两个时不能下"证伪"结论**——必须用能覆盖边界的构造用例（本次靠注入才补齐）。

### 1.2 R1｜会话气泡折叠**无任何提示**（实测确认；渲染 spec 已记录，属未决裁定）

- **现象**：会话详情（`ConversationAdapter`）里长消息被折叠到 5 行后，正文**直接结束**，既无「…」也无渐变遮罩，紧接着就是右下角时间戳。用户无法判断"还有更多内容 / 点进去能看全文"。
- **对照**：同一份内容的单列表卡片（`MessageItemView`）**有** 38dp 遮罩（`item_message.xml:47-51` 的 `itemMessageFade` + `bg_fade`，由 `ui/list/MessageItemView.kt:86-87` 在折叠时 `VISIBLE`）；会话气泡 `item_bubble.xml` **没有**任何对应 View。
- **证据**：`conv-bubble-collapse-no-affordance.png`（两张气泡均无提示）+ `conv-bubble-last-line-complete-zoom2x.png`（末行完整，证明是"戛然而止"而非"被裁"）。
- **代码位置**：
  - `client/android/app/src/main/res/layout/item_bubble.xml`（无 fade 子 View）
  - `client/android/app/src/main/java/com/notice/android/ui/ConversationAdapter.kt:97` → `body.setCollapseToLines(if (shouldCollapse(m.content)) COLLAPSE_LINES else 0)`
  - `client/android/app/src/main/java/com/notice/android/ui/NoticeViewModel.kt:20,55`（`COLLAPSE_LINES = 5` / `shouldCollapse`）
- **历史状态**：渲染 spec §15.3 已把它写成「**已知偏差（气泡折叠无提示；控制方 2026-09-19 裁定本轮不实现）**」，并给出可选修法「给气泡加同款 `bg_fade` 遮罩（属 UI 变更，mockup 未定义气泡折叠提示），**需用户裁定**」。
- **严重度**：中（观感 / 可发现性，无功能损失：点气泡仍可进详情看全文）。
- **待裁定**：气泡折叠提示的形态 —— ①加 38dp 渐变遮罩（与列表卡一致）/ ②加「…」省略号 / ③加「展开全文」按钮 / ④维持现状。
  （②在 `LinearLayout` 容器上无法直接实现 `ellipsize`，渲染 spec §15.3 已注明此约束。）

#### 1.2.1 追补（2026-09-26 用户再次报障：「列表中消息有截断时，标记不明显」，并裁定**两个列表都要**）

- **用户口径**：①"标记不明显"指的不止气泡 —— 追问后用户选 **「两者都要」**（会话气泡 + 单列表卡片都要有足够的截断提示）⇒ **R1 从"气泡单独缺提示"升级为"三处折叠提示口径不一致、都要拉齐"**。
- **本轮实测（COL-AL10 / 已装 `1.1.0` / App 浅色 / **未注入任何消息**）**：

  | 列表 | 截断提示现状（实测） | 结构性原因 |
  |---|---|---|
  | **会话气泡** | ~~**完全没有**~~ ⇒ **已修（`8ccb27d`）**：气泡与卡片统一 **38dp 渐变遮罩**（`CollapseFade`，气泡载体 = 正文 `foreground`、卡片 = 既有遮罩 View）。**修前**（`1.1.0` 实测）：截断处停在**一整行完整文字**（"最近 48h 合并 PR（15 个）："），紧接着就是「23 小时前」⇒ 看起来像消息正常结束 | `item_bubble.xml` 原来只有 `bubbleTitleRow / bubbleBody / bubbleMeta`，**无** `itemMessageFade` 对应物；`MessageBodyView.textBlock` 未设 `ellipsize`（`maxLines` 只裁剪，不产生「…」） |
  | **单列表卡片** | **有** 38dp 渐变遮罩，末行**文字渐隐**；但很弱（白底白渐变，只能靠"字在变淡"察觉） | **卡片**：仍用布局里既有的 `itemMessageFade` View（高度 `@dimen/msg_card_fade_h` 38dp + `layout_marginTop="-36dp"`），但背景**改由 `CollapseFade.applyToFadeView` 代码现算**（`bg_fade.xml` 已删）；**气泡**：正文 `foreground`（新契约见 `ui/CollapseFade.kt`）。卡片底（`bg_msg_card`）是 `@color/surface` ⇒ 末端色对得上，遮罩本身工作正常 |
  | **主界面会话行预览** | **有**「…」（截图可见 `llama.cpp 更新日志 (2026-0…`） | `sessionSummary` 的 `maxLines + ellipsize=END` |

- **新发现（口径不一致的根因）**：折叠**判据**三处共用（`NoticeViewModel.shouldCollapse()` / `COLLAPSE_LINES = 5`，`MessageItemView.kt:86`、`ConversationAdapter.kt:98`），但**提示**三处各写各的 —— 气泡没有、卡片有遮罩、会话行有省略号。**修 R1 时若要"拉齐"，落点应是把这三种提示收敛到同一份契约，而不是只给气泡补一个 View。**
- **空白的观感**：气泡被夹到 `5 × lineHeightPx()`（实测 `bubbleBody` 高 **380px = 5 × 76**）后，由于末行是完整行，末行与时间戳之间还留出一段空白 ⇒ 更像"内容结束了"（3x 放大图 `bubble-cut-no-affordance-zoom3x.png`，仅本地 `%TMP%`，**未入库**）。
- **未验证**：① ~~`1.1.1` 上的实际观感**未实测**~~ ⇒ **已在 `1.1.1` 构建上实测**（证据 `/tmp/r1-before-bubble.png`（`1.1.0`）与 `/tmp/r1-after-bubble.png`（`1.1.1`，sha256 `87cad306…`）；差分结论见上方 ✅ 块）；② ~~提示形态仍未裁定（见 §3 第 2 项）~~ ⇒ **已裁定为形态 A（统一 38dp 遮罩）并落地**，见上方 ✅ 块与 §3 第 2 项；③ 「多段（含资源 URL）路径」的折叠本身仍未修（§1.3、渲染 spec §15.3），提示与截断要一起考虑。
- ✅ **形态已裁定（2026-09-26，用户选 `A. 统一 38dp 渐变遮罩`）**：两个列表都用**同款 38dp 渐变遮罩、末端色 = 承载容器底色**（卡片 = `surface`；气泡 = 该侧 `bubbleMe`/`bubbleThem`）。落地计划见 `docs/superpowers/plans/2026-09-26-android-markdown-theme-and-collapse-hint.md` Task 2。
  ⚠ **两条实现约束（已自证，勿踩）**：① **不得在气泡里新增整宽子 View**（`bubble` 是 `wrap_content`；遮罩改走正文 `foreground`）—— **机制以正本为准，本文件不再重抄**：见计划 `docs/superpowers/plans/2026-09-26-android-markdown-theme-and-collapse-hint.md` 的 §Architecture 2 / §Review Focus 1，与 `client/AGENTS.md` §11 第 2 条一致。**实测机制**（2026-09-26 订正，旧口径"整宽子必然撑宽"已被证伪）：vertical `LinearLayout` **仅当全部直接子 View 都是 `match_parent`** 时才把 `wrap_content` 容器撑到可用整宽；气泡里始终有 `wrap_content` 兄弟（标题行/正文/meta）时，单个 `match_parent` 子会被**反向拉伸到内容宽、气泡宽度不变**（实测证据 `/tmp/task2-fix1-evidence/02-mutation-probe.txt`、`03-synthetic.txt`）。② 遮罩末端色必须**按侧**取（蓝泡/灰泡两色，XML 静态单色在蓝泡上必错）。
- ✅ **已修（`8ccb27d` 实现 + `46ce5e5` 守卫强化 + `e5230fc` 文案订正）**：气泡与卡片统一 **38dp 渐变遮罩**（新契约 `ui/CollapseFade.kt`：`CollapseFadeSpec(endColor, heightPx, overlapPx)` / `spec` / `applyToFadeView`（卡片，既有遮罩 View）/ `applyToBody`（气泡，正文 `foreground`）；新增 `@dimen/msg_card_fade_overlap`(36dp)，删 `bg_fade.xml`）。**气泡载体 = 正文 `foreground`**（零测量参与、不在 `wrap_content` 容器里加 View），**卡片载体 = 既有遮罩 View**。
- ✅ **真机差分验收（2026-09-26，COL-AL10；包 sha256 `87cad306…`）**：`notice/llama`（单段路径，无资源 URL）会话气泡**同位置逐像素差分**（`/tmp/r1-before-bubble.png` → `/tmp/r1-after-bubble.png`）—— 折叠带 `[底边−36dp, 底边)` = 108px 内字形像素**逐行朝向容器底色 `#F7F8FA` 收敛**（平均距离 335.6→193.1 / 337.9→170.1 / 311.8→135.3 / 306.4→89.9 / 223.5→49.8，越靠底越小 ⇒ 渐变方向正确）。
  ⚠ **判据 1（带外 ≤2/255）对"预装 `1.1.0` 基线"不成立，但已证明与本次改动无关**：与预装包比时带外有差异（状态栏时钟；粗体标题字宽 ±1~2px 漂移；气泡 #1 背景绘制比自身 layout bounds 短 20px；气泡 #2 底部圆角描边 AA（`y[1385..1424]`，最大通道差 21，未查明））。隔离实验：把 `applyToBody` 一行临时改成不生效后重编（变体 APK sha256 `a59f4cd2…`，**未入库、已还原**），与正式包在**同一启动序列**下比 —— **带外逐像素完全一致（最大通道差 = 0）**，带内 14914 px 变化 ⇒ 遮罩本身只影响这 108px 带。故"预装包 vs 新包"的像素级判据在本 ROM 上**不可靠**（证据：同一 build 的两份进程截图 `/tmp/task3-evidence/head-freshprocess-bubble.png` 与 `head-freshprocess2-bubble.png` 的标题边缘列表相差 ±1~2px，而其中一份与预装 `1.1.0` 的边缘列表逐值吻合）。
  **卡片**：`单列表` 同屏差分 `/tmp/r1-before-card.png`（预装 `1.1.0`）→ `/tmp/r1-after-card.png`（最终包）⇒ **卡片 2 整块（含 38dp 遮罩带 `y[1121,1488)`）n = 0、最大通道差 = 0（逐像素一致）**；全屏 >2/255 共 2221 px，全部落在 `y[25..64]`（系统状态栏时钟，1478px）与两处 **meta 文字行**（`y[461..490)` / `y[1668..1697)`，356/387px，单像素最大差 148），后者是同一 ROM 上**同一 build 的不同进程也会复现**的字形 ±1px 漂移（不是卡片侧改动）。与"旧 XML `bg_fade`（`transparent → surface`、`angle=270`）换成同色同向的代码 `GradientDrawable`"在构造上等价一致。
- **新增未验证项（2026-09-26）**：④ 折叠判据本身是**近似**（`shouldCollapse` = `\n ≥ 5 || length > 200`）⇒ 加了遮罩后，"200+ 字符但不足 5 行"的消息会**显示遮罩却没有真正截断**（用户会以为下面还有内容）。本轮不修判据，但须在计划与验收里如实登记。
- **副作用**：本轮只读 —— 未注入消息、未改代码、未改动设备配置（仅切换过列表模式与打开过会话/详情）。

### 1.3 R2｜折叠裁剪**把末行从字形中间切断** —— **已复现（真机，注入用例）**

> **状态：部分修复（提交 `6c7711c` 行盒截断 + `f7ea92e` 行距校正；Task 4 于最终 release build 复验）**
> ⚠ **范围口径（引用时不得笼统写"已修复"，也不得写"已按真实行盒落地"）**：
> - ✅ **单一文本段**（含纯文本 / 普通多段落 / **硬换行 10 行长文本 = 本条复现样本**）：折叠已交给该 TextView 的 `maxLines`，Android 由 `StaticLayout` 在**行盒边界**截断，第 5 行字形完整。
>   最终 build 复验（COL-AL10 / 2026-09-25 15:23，证据 `r6r2-verify-final-bubble.{png,xml}` + `r6r2-verify-final-zoom2x.png`）：
>   **结构证据** = 气泡正文 TextView 高 **362 = 74 + 4×72** ⇒ 是 `maxLines` **行盒截断**，不是容器夹高；
>   5 条行带高度一致（各 43px，无半截带）；2x 放大图里第 5 行「第 05 行:行距测量用文本 ABCDEFG」字形完整。
> - ❌ **含资源 URL 的多段消息「未修」**：仍走旧的 `maxHeightPx = lines × lineHeightPx()` 夹高度路径 ⇒ 该路径的「行中间下刀」缺陷**未修、未验证**（渲染 spec §15.3 已补记这条新偏差）。

- **复现用例**（注入，topic `notice/test`）：标题「notice/test 行距测量」，正文 10 行，行间用**硬换行**（两个空格 + `\n`，Markwon 才认）：
  `第 01 行:行距测量用文本 ABCDEFG  \n第 02 行:…  \n…第 10 行:…`
- **实测现象**：会话气泡里 5 行全部显示，**第 5 行被一条水平切口从字形中间截断**（下半截整体消失），切口下方时间戳「2 分钟前」完整、气泡底边还在更下面 ⇒ 切的是**正文容器**，不是气泡背景。
- **证据**：`colal10-bubble-collapse-cut-zoom2x.png`（4x 放大，切口清晰）；整屏 `colal10-notice-test-injected.png`。行带实测：5 行 Δtop = **95px/行**，第 5 行 y[1996..2046]，时间戳 y[2049..2080]（切口后 3px 即接时间戳）。
- **机制**：`MessageBodyView.onMeasure`（`MessageBodyView.kt:122-137`）把测量高度夹到 `maxHeightPx = lines × lineHeightPx()`，子 View 仍按**全高**排版，超出部分由容器裁切；
  而 `lineHeightPx()`（`:101-106`）算的是 `(descent − ascent) × LINE_SPACING_MULTIPLIER`，**与 Android 实际排版用的行距口径不一致**（不含 leading / `includeFontPadding` 的首末行 pad、也不含标题 break、列表项间距、图片块高度）。
  两者不等 ⇒ 裁剪线必然落在**行中间**而非行盒边界。
- **为什么既有消息没暴露**：既有 llama 消息的段落之间是**空行**，前 5 个行盒之和恰好没越过预算 ⇒ 看不出（见 §1.1 的订正记录）。**这是内容相关的缺陷，不是偶发。**
- **严重度**：中高（观感明显像"渲染坏了"；无功能损失：点进详情看全文）。
- **与 R1 的关系**：R1 是"折叠无提示"，R2 是"折叠的切法本身不对"。**R2 是硬缺陷，R1 是可发现性**；两者可合并成一个任务（见 §3）。
- **修法方向（仅登记）**：不要用"行数 × 估算行高"夹高度，改为**按真实行盒取整**——遍历子 TextView 的 `Layout.getLineBottom(n)` 求前 N 行的实际底边，再夹到该值（避免 R6 改行距后又要重新调参）。
  ✅ **已落地（部分）**：**单段**改走 `TextView.maxLines`（由 `StaticLayout` 在行盒边界截断，无需手工 `getLineBottom`）；**多段**仍退回夹高度（**未修**，见本节顶部状态块）。

### 1.4 已裁定项（现状记录，供将来重开时引用）

| 编号 | 项 | 现状 | 裁定出处 |
|---|---|---|---|
| R3 | GFM 表格 / 删除线 / 任务列表**未启用**，按字面量输出（表格会显示成一堆竖线） | 刻意排除，设计稿未要求 | 渲染 spec §2 非目标 3 / §1.4 |
| R4 | 代码块无语法高亮；行内 `code` chip 无圆角 / 内边距 | 刻意的"本期不实现偏差" | 渲染 spec §14 B-I2 |
| R5 | 图片块只有上边距 `md_img_gap`=6dp、下边距 0；渐变"角到角"而非 CSS 固定 45° | 均已裁定接受 | 渲染 spec §15.8 D2 / D3 |
| — | 音频 / 文件占位行可点但**无行为**（仅 `NoticeLog.i`） | 待定 UX 后实现 | 渲染 spec §15.3；`ConversationAdapter.kt:87-90`、`MessageItemView` 同款 |

### 1.5 R6｜正文行距比设计稿大 ~~**51%**~~ → **31%**（**真机像素级实测**；2026-09-25 用户反馈「md 渲染的行间距有点大」）

> ⚠ **标题里的「51%」是漏 `font_scale` 的旧值**，已就地订正为 **+31%**（判据 = `1.5 × 字号`，本机字号 = 14sp × 3.0 × 1.15 = 48.3px ⇒ 设计值 = `1.5 × 48.3` = **72.45px**）。本节下方表格与 K90 附录里的旧数同此 —— **引用一律用 +31% / 72.45px**，订正块见本节末。

> **状态：已修复（提交 `6c7711c` 行距回到 `1.5 × 字号` + `f7ea92e` 按实际排版自然行距校正；⚠ 但 `lines == 2` 当轮「漏修」、实测 77px，已由 R6-fix3 补上 —— 见下方「⚠ R6-fix3」块）**
> **真机实测（COL-AL10 / density 3.0 / `font_scale` 1.15 / `text_m` = 14sp，最终 release build 复验 2026-09-25 15:23，证据 `r6r2-verify-final-bubble.png`）：**
> - ~~单行行距 **95px → 72px**（5 条行带 Δtop = `72/72/72/72`，均值 **72.0px**）。~~ —— 该读数**只覆盖 `lineCount ≥ 3`**；`lines == 2` 当轮是 **77px**（见下方 R6-fix3 块）。订正后口径：**≥2 行（含最常见气泡形态）95px → 72px**，10 行仍 72px。
> - **判据 = `1.5 × 字号`**；本机字号 = 14sp × density 3.0 × **fontScale 1.15** = **48.3px** ⇒ 目标 **72.45px**；实测 72.0px，偏差 **−0.4px**（判据 ±2px 内 ⇒ PASS）。
> - ⚠ 本节下方的「63px / 偏大 51%」是**漏了 `font_scale` 的旧值**，已由本块后的「⚠ 订正（2026-09-25，Task 5 真机实测）」就地订正为 **72.45px / +31%**；回写与引用一律用订正后的数。
> - 一并记录：官方 `TextView.setLineHeight(int)`（API 28+）在本设备实测**同为 78px**（AOSP 实现 ≈ `setLineSpacing(T − paint.getFontMetricsInt(null), 1)`）⇒ 它**未采用**；最终按**实际排版的自然行距 L = 63px**（含 CJK fallback 混排）反推 `add = T − L = 9`，而 paint 的 `N = descent − ascent = 57`。
>   **回写口径**：`N = descent − ascent = 57`、`L = 63`、目标 `T = 72`（**不要把 `N=57` 与 `fmTop/fmBottom` 的差 66 并列成矛盾** —— 它们是 `top/bottom` 与 `descent/ascent` 两组不同的量对）。

> **⚠ R6-fix3（2026-09-25，final review 修复轮）：上面「已修复 / 95→72」只对 `lineCount ≥ 3` 成立，`lines == 2` 当轮是 77px。**
> - **修前实测**：`lines == 2`（**最常见的气泡形态**：两行硬换行/折行）气泡与详情均为 **77px**（证据 `r6r2-fix2-2line-bubble-77px.png` / `r6r2-fix2-2line-detail-77px.png`），超判据 `72.45 ± 2` 达 **+4.55px**。
> - **根因**：两行分支用 `lineTop(1) − lineTop(0)` 减 paint 的 `ascent − top`（**主字体 Roboto 的 7px**）反推自然行距 `L`，但首行 `includeFontPadding` 实际只垫 **2px**（`65 − 63`）⇒ `L` 被少算 5 ⇒ `add` 收敛到 14 而非 9 ⇒ `63 + 14 = 77`。与 R6 原根因同类：**用 paint 度量代替实际排版几何**。
> - **修法**：行距一律取**基线差** `getLineBaseline(lines−1) − getLineBaseline(0)`（`= L + ceil(add)`，与 `includeFontPadding` 无关：首行 `top` 垫高只进 `lineTop(1)`、末行 `bottom` 垫高只进 `getLineDescent(last)`，在基线差里逐项抵消）⇒ **两行与多行同一公式**（不再分支、不再读 `paint.fontMetricsInt`）。
>   **不得**改用「第二行自己的行盒」`getLineBottom(1) − getLineTop(1)`：AOSP `StaticLayout.out()` 只在 `!lastLine` 时加 `lineSpacingExtra`（`mAddLastLineLineSpacing` 默认 false），两行时第二行**就是末行** ⇒ 行盒 = `L + δ` **不含** `add`，而 `natural = pitch − add` 会逐轮多减一个 `add` ⇒ **发散**（模型 3 轮后真行距 **87px**，比不改更糟）。
> - **修后真机实测**（COL-AL10，APK sha256 `c566471e…`，2026-09-25 16:20，证据 `r6r2-fix3-2line-bubble.png` / `r6r2-fix3-2line-detail.png` / `r6r2-fix3-10line-detail.png`）：
>   `lines == 2` 气泡 **72px**、详情 **72px**（修前 77）；10 行详情 **72×9**（无回归）⇒ **≥2 行：95px → 72px**（目标 72.45px，判据 ±2px ⇒ PASS）。

**实测数据**（真机 COL-AL10 / density 3.0 / `text_m` = 14sp ⇒ 1em = 42px；用相邻无空行的两行定标，避免"空行"污染读数）：

| 口径 | 实测 | 换算 | 设计稿目标 |
|---|---|---|---|
| **单行行距**（详情页列表项**折行**的两行，无空行） | Δtop = **95px**、Δbot = 90/94/95/96px | **31.67dp = 2.262em** | `line-height:1.5` ⇒ 1.5em = **21dp = 63px** |
| 段间（源码 1 个空行） | **181px** | 60.33dp = **1.90 倍行距**（空行按整行计） | — |
| 气泡内同口径复核 | 181px（与详情页逐字一致） | 同上 | — |

⇒ ~~**实际 / 设计 = 95 / 63 = 1.508，即行距偏大约 51%。**~~ —— **此结论漏了 `font_scale`，已作废**：本机 `font_scale = 1.15`、`text_m = 14sp` ⇒ 实际字号 = 14 × 3.0 × 1.15 = **48.3px**，设计值 = `1.5 × 48.3` = **72.45px** ⇒ `95 / 72.45 = 1.311` ⇒ **行距偏大约 31%**（不是 51%；完整订正块见本节末）。上表 `95 / 63` 一行保留作**漏 `font_scale` 的原始读数**，不再作为结论引用。

**测量命令（可复现）**：对 `msg-detail.png` / `conv-bubble-collapse-no-affordance.png` 做逐行亮度带检测（阈值 `L>110`、`x∈[90,1000)`），统计相邻文本带的 Δtop/Δbot：

```
--- msg-detail.png ---
y[405..454] h=50  (基准行)
y[586..630] h=45  Δtop=181px(60.33dp)  Δbot=176px(58.67dp)
y[947..997] h=50  Δtop=181px(60.33dp)  Δbot=187px(62.33dp)
y[1043..1087] h=45 Δtop=95px(31.67dp)  Δbot=90px(30.00dp)   <-- 折行:单行行距
y[1138..1182] h=45 Δtop=95px(31.67dp)  Δbot=95px(31.67dp)   <-- 折行:单行行距
y[1595..1643] h=49 Δtop=95px(31.67dp)  Δbot=94px(31.33dp)   <-- 折行:单行行距
y[1690..1739] h=50 Δtop=95px(31.67dp)  Δbot=96px(32.00dp)   <-- 折行:单行行距
```

**根因**：`MessageBodyView.textBlock()`（`ui/markdown/MessageBodyView.kt:158`）的
`setLineSpacing(0f, LINE_SPACING_MULTIPLIER)`，其中 `LINE_SPACING_MULTIPLIER = 1.5f`（同文件 `:417`，注释写的是"设计稿 line-height:1.5"）。

官方语义（一手，[TextView#setLineSpacing](https://developer.android.com/reference/android/widget/TextView#setLineSpacing(float,%20float))）：
> *"Each line other than the last line will have its **height** multiplied by `mult` and have `add` added to it."*
> `getLineSpacingMultiplier()` → *"the value by which each line's **height** is multiplied to get its actual height."*

⇒ **`mult` 乘的是「行高」（由字体度量推出的自然行高），不是字号。** 而 CSS 的 `line-height:1.5` 是「1.5 × 字号」。

反推本机自然行高：`95px ÷ 1.5 = 63.3px = 1.508em`。本项目正文是中文，Android 走 CJK 回退字体（Noto Sans CJK 家族，其 hhea ascent+descent ≈ 1.48em，与 63.3px 吻合）⇒
**自然行高本就已经 ≈ 设计稿要的 1.5em，再乘 1.5 倍就成了 ≈2.26em。** 这是"CSS 语义直接照搬到 Android API"的经典坑。

**设计稿原文**（视觉唯一权威）：`docs/superpowers/design/notice-android-ui-mockup-b.html`
- `:52` 列表卡 `.msgf .md{font-size:14px;line-height:1.5;…}`（+ `:53-59` 折叠 5 行 / fade 38px）
- `:83` 会话气泡 `.msg .mm{font-size:14px;line-height:1.5;…}`

**影响面**：三处渲染点共用同一实现（`MessageItemView` 列表卡 / `ConversationAdapter` 气泡 / `MessageDetailView` 详情），改一处三处生效（渲染 spec F14）。

**⚠ 耦合约束（必须同时改，否则折叠行为漂移）**：
- `MessageBodyView.lineHeightPx()`（`:101-106`）用**同一个** `(descent − ascent) × LINE_SPACING_MULTIPLIER` 算 **折叠预算** `maxHeightPx`（`setCollapseToLines`，`:73-76`）。改行距公式而不改它，"5 行"就不再是 5 行。
- 现有守卫也各自重算该预算，需同步：`MessageBodyViewTest.kt:169-171`、`:594-602`；`MessageRenderPointsTest.kt:57`、`:148`。

**待裁定（修法口径，本轮不选）**：
1. **直接去掉 multiplier**（用字体自然行高）：本机 ≈1.5em 正好命中设计，但**换字体/换机型会漂**（拉丁为主的字体自然行高约 1.17em）。
2. **按 CSS 语义精确钉死**：`line-height = 1.5 × textSize`，用 `setLineSpacing(extra, 1f)`，`extra = 1.5×textSize − 自然行高`（可正可负）。跨机型稳定，但负值在宽字体上会让行略挤。
3. **只把 multiplier 调小**（如 1.1–1.2）到观感合适：改动最小，但仍与字体度量绑定、不是设计值。
4. 维持现状。

（另：段间空行目前按**整行**计（181px = 1.9 倍行距），段间距本身就偏松；若走方案 1/2，单行行距降下来后段间距会同步收窄，可能不需要单独处理。**若裁定后仍觉段落过松，再单独立项。**）

---

**⚠ 订正（2026-09-25，Task 5 真机实测）：本节此前把"设计值 63px"当成设备无关常量 —— 漏了 `font_scale`。**
COL-AL10 实测 `settings get system font_scale` = **1.15**，而 `text_m` 是 **sp** ⇒ 实际字号 = 14 × 3.0 × 1.15 = **48.3px**，设计值 = 1.5 × 48.3 = **72.45px**（不是 63px）。
⇒ 修前 **95px vs 72.45px = 偏大 31%**（不是本节此前写的 51%）。判据此后一律写成 `1.5 × 字号`（即 `1.5 × 14 × density × fontScale`）。
**机制**（三处独立实测）：AOSP `pitch = L + ceil(add + L×(mult−1))`，其中 `L` = **实际排版**的自然行距（含 CJK fallback 混排）= 63px，而 paint 的 `descent − ascent` = `N` = 57px（主字体 Roboto ≈1.18em）⇒ 用 `add = T − N` 会系统性多垫 `L − N` = 6px（实测 78px，偏大 7.7%）。正确做法是按 **L** 反推 add（或先试 `TextView.setLineHeight`）。

**追加证据（2026-09-25 13:03，用户第二台真机 Redmi K90 / 浅色 / 详情页，证据 `k90-detail-line-spacing-and-heading-rule.jpg`）**：用户复述「行间空白还是有点多」。
量法：深色像素带检测（浅色主题文字为深色，阈值 `L<140`）。K90 截图 1156×2510，**未接 adb ⇒ 拿不到它的 density，故只报 px 与结构比（与密度无关）**：

| 量点 | 实测 |
|---|---|
| **单行行距**（相邻折行「段落一…字形中」→「间。」，无空行） | **121px** |
| 相邻**列表项**（`● 列表项 A` → `● 列表项 B`，无空行） | **62px**（列表项自带更紧的行高） |
| **块与块之间**（段落↔列表↔引用↔行内 code↔结尾段，源码各带 1 个空行） | **165–170px** ≈ **1.4 × 单行行距** |
| H1「一级标题」与后一段之间 | **212px**（含 §1.8 那条 heading break 线） |

⇒ 用户的"行间空白多"是**两个叠加因子**：(1) **行距本身偏大**（COL-AL10 实测单行 95px；按含 `font_scale` 的实际字号 48.3px 计 = **1.967em**，vs 设计 `1.5em` ⇒ 偏大 **31%**；旧稿的「2.262em / 51%」漏了 `font_scale`，已作废 —— 见本节末订正块）；(2) **块间还叠了约 +45–50px 的段间距**。
**两者都随字号/行高缩放** ⇒ 收口 R6 一项即可同时压窄这两处，不需要单独处理段间距。
（未验证：K90 的 px→em 换算缺 density，故"K90 也偏大 **31%**"这句**不能断言**（旧稿此处写 51%，系漏 `font_scale` 的旧值）；结构性偏大在 COL-AL10 上是实测的，订正后为 **+31%**。）

### 1.6 R7｜收到消息与背景、以及消息彼此之间的**区分度低**（**真机像素级实测**；2026-09-25 用户反馈）

**用户原话**：「收到的消息之间，和背景色之间区分度不高」。

**实测**（真机 COL-AL10 / 深色主题；用截图逐像素采样 + token 理论值双向核对）：

- 沿 `conv-bubble-collapse-no-affordance.png` 的 `y=470` 水平扫描：气泡填充实测 **`#232733`**（= `bubbleThem`），页面底实测 **`#14161C`**（= `colorPanel`），气泡右缘在 `x=982`。
- 沿 `flat-list-card-fade.png` 的 `x=1005` 竖扫：卡片内实测 **`#1A1D24`**（= `surface`），卡片之间缝隙实测 **`#14161C`**。

WCAG 相对亮度对比度（**非文本 UI 组件的无障碍下限 3:1**）：

| 对比项 | 深色主题 | 浅色主题 |
|---|---|---|
| **收到气泡 `bubbleThem` vs 页面底 `colorPanel`**（=「消息之间」的区分度：相邻气泡之间露出的就是页面底） | **1.214 : 1** | **1.037 : 1** |
| 收到气泡 `bubbleThem` vs 卡片底 `surface` | 1.132 : 1 | 1.063 : 1 |
| 收到气泡描边 `bubbleThemBorder` vs 气泡底 | 1.127 : 1 | 1.188 : 1 |
| 单列表卡片底 `surface` vs 页面底 `colorPanel` | 1.072 : 1 | 1.102 : 1 |
| 卡片描边 `colorLine` vs 页面底 | 1.330 : 1 | 1.105 : 1 |
| 本机气泡 `bubbleMe` vs 页面底 | 1.547 : 1 | 1.049 : 1 |

⇒ **全部远低于 3:1**，深色「收到气泡 vs 页面底」只有 **1.214:1**、浅色更是 **1.037:1**（几乎不可辨）。用户的主观反馈与数值一致。

**代码位置**：
- `client/android/app/src/main/res/values/colors.xml`（浅色）与 `values-night/colors.xml`（深色）的 `bubbleThem` / `bubbleThemBorder` / `surface` / `colorPanel` / `colorLine`。
- `client/android/app/src/main/res/drawable/bg_msg_card.xml`：`solid` = `@color/surface`，`stroke` = `@color/colorLine`。
- 会话气泡背景由 `ui/ConversationAdapter.kt:103-127` 以代码建 `GradientDrawable`（`bubbleThem` + `bubbleThemBorder`）；卡片左下竖条由 `ui/list/MessageItemView.kt:101-168` 手绘。

**证据图**：`bubble-vs-background-contrast.png`。

**待裁定**：调色口径（仅登记，不在本轮选）——
1. 只加深「收到气泡」底色 / 加粗描边（改动最小）；
2. 拉开页面底 `colorPanel` 与卡片底 `surface` 的层差（列表卡也变清楚）；
3. 引入第三层「卡片底」色，让 气泡 / 卡片 / 页面 三档分明；
4. 维持现状（当前是设计稿 `mockup-b` 的既定配色，改色=改设计稿，需同步）。
> ⚠ 四档都涉及**设计稿（视觉唯一权威）**：`docs/superpowers/design/notice-android-ui-mockup-b.html` 里 `.msg` / `.msgf` / `--panel` 的取值。改之前需要确认是"实现没照做"还是"设计稿本身对比度不足"。

---

### 1.7 R8｜消息**超出卡片/气泡边框**，刷新后恢复正常（2026-09-25 用户反馈；**K90 截图已坐实，COL-AL10 未复现**）

**用户原话**：「列表中的消息有可能超出它的边框，刷新后又正常了」。

**复现尝试（全部未命中，如实记录）**：

| 场景 | 操作 | 结果 |
|---|---|---|
| 单列表滚动 | 单列表 + 全部，连续 6 次上滑，每次截图 | 缝隙中无文字像素（无溢出） |
| 切过滤 | 单列表 + 未读 / 全部 | 仅 2 处命中，位于 y≈2000–2044 且 x≥900 —— 经核对是**右下角悬浮圆钮的图标**，非溢出 |
| 切组织方式 | 单列表 ↔ 会话列表 | 无命中 |
| **冷启动首帧** | `am force-stop` → `am start` → 连抓 8 帧 | 无命中 |
| 会话详情 | 进入 notice/llama 会话 | 无命中 |

检测口径：扫描「整行众数为页面底色 `#14161C`」的行，若该行存在亮度 >110 的文字像素即判定为"卡片外有内容"。代码与命令见本节末。

**✅ 用户提供的真机截图已把 R8 定性坐实**（2026-09-25 12:17，Redmi K90 / Android 16 / 1156×2510 / **浅色主题**，证据 `k90-bubble-overflow-before-refresh.jpg`）：

- 沿 `x=60` 竖扫（`k90-bubble-overflow-zoom2x.png` 为对应放大图）：
  | 量点 | y | 说明 |
  |---|---|---|
  | 气泡 2 填充顶部 | 753 | `#F4F5F9`（`bubbleThem` 浅色） |
  | 气泡 2 填充底部 | 1110 | 同上 |
  | **气泡 2 底边（描边）** | **≈1111** | `#E2E3E7`（`bubbleThemBorder`） |
  | 该气泡自己的 meta「1 小时前」 | **≈1270–1340** | 落在页面底 `#F2F3F7` 上 |
- ⇒ **该气泡的背景比它的内容矮了约 180px（≈2 行）**：meta 是气泡的**子 View**（`item_bubble.xml` 里 `bubbleMeta` 在 `bubble` 内），却整个画在气泡背景**之外** ⇒ 与用户描述「消息超出它的边框」逐字吻合。
- 这是**背景/容器尺寸与实际内容不同步**型缺陷（不是 §1.3 那种"正文容器自己裁"）；「刷新后又正常」说明它只在某次布局/复用后出现，重新布局即恢复。

**COL-AL10 侧仍未复现**（注入 4 条后，含未读强调卡；见 §1.9 注入记录）：会话首帧连抓 4 帧 + 稳定态 + 顶部 m1 气泡，检测器均无命中。

**用户补充口径（2026-09-25 追问后）**：
- 「刷新具体指什么」→ **「我不确定了」**（无法复述触发动作）；
- 归因 → **「复用」**（用户认同与 RecyclerView 复用同源）。
- ⇒ R8 的**触发条件仍未知**，只有"复用"这一条方向性线索。**不建议在复现前直接改**——盲目改复用/背景可能引入新问题。

**为什么大概率没覆盖到**：当前库里**没有未读/本机消息**（进过一次前台后 unread 已清零），因此**所有卡片都走 `bg_msg_card`（系统 shape drawable）**；而本项目**手绘**的 `accentCardDrawable` 只在 **未读 / 本机**卡片上生效。

**代码级可疑点（**推断，未证实**）**：`ui/list/MessageItemView.kt:101-168` 的 `accentCardDrawable` 是手写 `Drawable`，在 `draw()` 里**直接读 `bounds`** 画圆角矩形 + 竖条。该文件已有两处注释承认同类首帧问题：
- `:147-148`「RecyclerView 首屏测量/重排可能用**陈旧 bounds** 触发 onBoundsChange，导致首帧渲染异常」
- `:157-158`「本机(API29/Huawei GPU)**首帧渲染**下 clipRect+共享 path 组合偶发失效(首卡竖条不贴角)」

若 `bounds` 为陈旧值（小于视图实际尺寸），圆角卡片底会被画小 ⇒ **内容看起来"超出卡片边框"**；下一次重排/layout 用正确 bounds 重绘即恢复 —— 与用户描述的「刷新后又正常」吻合。**但本轮无未读/本机卡片，无法验证。**

**下一步（需授权）**：注入一条未读消息（或本机发一条）造出 accent 卡片，再冷启动/滚动复现。**注入测试消息会改动用户设备的真实数据，需单独授权。**

**检测命令（可复现）**：
```python
for y in range(330, H-170):
    row = [p[x,y] for x in range(60,1020,3)]
    if Counter(row).most_common(1)[0][0] != (20,22,28): continue   # 页面底色 #14161C
    if sum(1 for c in row if sum(c)/3 > 110) > 3: print("命中行", y)
```

**追补（2026-09-26，COL-AL10 首次出现类似命中：小尺度）**

Task 3 真机验收（会话详情 `notice/llama`）在 COL-AL10 上**首次**观测到 R8 同类形态的**小尺度**命中：**会话详情气泡 #1** 的背景**实绘比自身 `layout bounds` 短 20px** —— `uiautomator` bounds `[36,288][986,854]`，实绘到 `y≈833`（描边 831-833、底色 834+）；**仅出现在会话详情、未见于卡片列表**。

- **与 R1 遮罩无关**：在一次"仅把 `applyToBody(body, collapsed, …)` 改成 `applyToBody(body, false, …)`"的**单变量变体**（变体 APK sha256 `a59f4cd2bcacce2d582bedda7fc7e541957b6dfeeb816279c6af078247133a5d`，**未入库、已还原**）里**同样复现**。
- **根因未查明**（`uiautomator` bounds 与实绘不一致）；**本轮顺带观测，未立项**；与 R8 既有记录（K90 ≈180px）**是否同一机制未知**。

### 1.8 R9｜H1 标题下多出一条**设计稿没有的分隔线**（新增，真机实测）

- **用例**：注入 m3「notice/test markdown 结构」，正文首行 `# 一级标题`，其后是空行 + 段落 + 列表 + 引用 + 行内 code，**全文没有 `---`（无 thematic break）**。
- **实测**：标题下方出现一条**整宽横线**（证据 `colal10-heading-break-line-zoom2x.png`）。**第二台真机 Redmi K90 / 浅色主题同样可见**（`k90-detail-line-spacing-and-heading-rule.jpg` 中 H1 与后段之间那条线）⇒ 与主题无关。取样 `y=1180`：整行众数 = **`#56595F`**（`x∈[200,1000)` 采样 200/200 一致，线厚约 2px），**不是任何设计 token**。
- **被证伪的既有假设**：`ui/markdown/DesignMarkdownTheme.kt:25` 注释写
  「刻意不设 headingBreakColor:默认透明;设成 `--line` 会在标题后凭空画一条设计稿没有的线」
  ⇒ **实测不设也会画**，该处置无效。
- **设计稿口径**：`docs/superpowers/design/notice-android-ui-mockup-b.html` 的 `.md` 规则里没有"标题下划线"这一条；渲染 spec §14 的「次要」清单里已出现过同一条（"headingBreak 会凭空画出标题下划线"），当时按"不设颜色即可避免"收尾。
- **待查（修法前置）**：该线出自 Markwon `headingBreakHeight/headingBreakColor` 的默认值，还是主题里其它项 —— 需 javap 反编译 `markwon-core 4.6.2` 的 `MarkwonTheme`/`MarkwonTheme$Builder` 默认值确认（本轮**未做**）。
- **严重度**：低-中（纯观感，无功能影响；但设计稿未定义 ⇒ 属"凭空多出来的元素"）。

### 1.9 本轮注入记录（2026-09-25，用户授权）

- **通道**：线上 webhook `POST https://9e6.myds.me:7777/webhook`（= 设备 `netstat` 实测对端 `120.245.54.247:7777`，域名解析一致）。响应 `{"success":true,"message":"消息推送成功","clients":1}`。
- **凭据来源**：本机设备的**设置页**（Broker / HTTP / Token 三字段明文回显，`MainActivity.kt:811`）。
  ⚠ **仓库里那个测试 token**（出现在 `server/config.yaml` / E2E 脚本 / `client/AGENTS.md` 的那个）**在线上被拒：HTTP 401 `{"success":false,"message":"认证失败"}`**（仅 1 次尝试；服务端限流为 5 次失败/5 分钟即封 IP 900s，未触发）。
  **线上 token 不写入本文件、不入库**（`/tmp/nt_token`，600）。
- **注入内容**（全部 `topic=notice/test`、`client=android-e2e`，均 HTTP 200）：

| # | 标题 | 用途 | 结果 |
|---|---|---|---|
| m1 | crons 主机每日健康检查 | 复刻用户 K90 那条结构（空行分段 + 长正文） | 气泡正常，**未复现 R8** |
| m2 | notice/test 短消息对照 | 不折叠对照 | 正常 |
| m3 | notice/test markdown 结构 | `# 标题` / 列表 / 引用 / 行内 code / 粗体 | **发现 R9** |
| m4 | notice/test 行距测量 | 硬换行 10 行 | **复现 R2**，并量得 R6 行距 95px |

- **副作用（如实记录）**：设备（COL-AL10）本地库新增 4 条 `notice/test` 消息；注入时 App 处于**前台** ⇒ 未弹通知、消息保持 `isRead=false`（正好用于造未读强调卡，证据 `colal10-flat-list-unread-accent.png`）。**未改动设备上任何连接配置。**

### 1.10 R10｜详情页「来源」**几乎看不到**（2026-09-25 用户反馈「现在详情中来源一直缺失」；**已定位为两个独立成因，均有实证**）

`来源` 的唯一实现点在 `ui/MessageDetailView.kt:87-89`：
`detailMimeMeta.text = "来源 " + (client?.ifEmpty { "-" } ?: "-") + " · " + 相对时间`

#### R10a（主要）｜来源行被**长正文推到折叠线以下**，默认整屏不可见

> **状态：已修复（提交 `1b69ac8` 布局上移 + `9c52efa` 补接线守卫；Task 4 于最终 release build 真机复验）**
> **真机实测（COL-AL10，2026-09-25 15:17，最终 release build；证据 `r10a-llama-detail-source-firstscreen.{png,xml}`）**：
> - **不做任何滚动**，dump 里直接有 `detailMimeMeta`，text = **`来源 crons · 4 小时前`**（`bounds=[72,404][1008,456]`），排在 `detailMimeBody`（`[72,480][1008,1848]`）**之前**；
> - 修前同一路径下该节点**完全不在可访问树里**，须 `swipe` 6 次滚到底才出现「`来源 crons · 2 小时前`」（本节下方原记录）。
> - **切换消息时来源必须刷新（Review Focus #4）**：`MainActivity.kt:692` 缓存**同一个** `messageOverlay` 实例（`messageOverlay ?: MessageDetailView(this)`）⇒ 关掉再打开第二条就是对同一实例二次调 `show(id)`：先 `notice/llama`（**`来源 crons · 4 小时前`**）后 `notice/test markdown 结构`（**`来源 android-e2e · 2 小时前`**）⇒ 来源**跟着消息变**，未停在上一条的值（证据 `r10a-source-switches-between-messages.{png,xml}`）。
> ⚠ **判据命令的一个坑（如实记录）**：brief 逐字的 `grep -o 'resource-id="com.notice.android:id/detailMimeMeta"[^>]*text="[^"]*"'` **零命中** —— 不是节点缺失，而是 `uiautomator dump` 的属性顺序是 `text` 在前、`resource-id` 在后。本任务实际判据用 `grep -o '<node[^>]*detailMimeMeta[^>]*>'`（原始节点见证据 XML）。

- **实测**（真机 COL-AL10，notice/llama 那条长消息）：打开详情页后，`detailMimeBody` 的 bounds = **`[72,392][1008,1848]`** —— 正文把整个 ScrollView 撑满，而 `detailMimeMeta` **根本不在 dump 里**（未进入可访问树）。
  **连续上滑 6 次滚到底后**，它才出现：**`来源 crons · 2 小时前`**。
- ⇒ 数据是**有**的（该条的 client 是 `crons`），但**布局把它放在正文之后**，正文一超一屏它就被推到屏幕外 ⇒ 用户感知为"缺失"，且对长消息是"一直缺失"。
- 对照：短消息（如注入的 `notice/test markdown 结构`）打开即可见 —— `来源 android-e2e · 17 分钟前`（无需滚动）。
- **代码位置**：`res/layout/fragment_message_detail.xml`（`detailMimeBody` 之后才是 `detailMimeMeta`，两者同在一个 `bg_msg_card` 卡片里）。
- **修法方向（仅登记）**：把「来源 · 时间」上移到**标题行/主题行**附近（详情页头部 meta 目前只有右侧「详情」二字），或至少保证它在首屏可见。

#### R10b（次要，数据链路）｜**补洞入库的消息 client 恒为 null** ⇒ 即使滚到底也只显示「来源 -」

> **状态：已修复（服务端 `8d301d8` + 客户端 `7b3a42f`；Task 4 用**本地同构链路**在最终 release build 上验收）**
> ⚠ **注意：服务端本轮「未发布」**（发布/部署属对外副作用，已排除在本轮执行之外）⇒ 线上仍是旧服务端，真机走公网补洞**仍会**是「来源 -」。下面的验收走**本地同构**（本地 `notice-server` 源码 = `8d301d8` + `adb reverse`），不是线上端到端。
> **同构验收（2026-09-25 15:19–15:20，COL-AL10）**：
> - 本地 `notice-server` 跑在 7777（`STORAGE_PATH` 指向 `/tmp`，**未污染仓库**），`adb reverse tcp:7777 tcp:7777`；
>   **设备的 Broker 仍指向线上**（token 不变 ⇒ 只把设置页 HTTP 一栏改成 `http://127.0.0.1:7777`；**验收后已改回 `https://9e6.myds.me:7777` 并确认**：15:21:51 的 `[SYNC] history sync done` 未再打到本地 server，证据 `r10b-device-config-restored.xml`，token 已脱敏）。
> - 注入一条**只存在于本地库**的消息（本地 webhook + `client=android-e2e`；响应**无 `clients` 字段** ⇒ 本地 broker 上无订阅者 ⇒ 该消息**只可能经 `/messages` 补洞路径**到达设备）；
> - `force-stop` → 启动 ⇒ 本地 server 审计日志出现 `messages_query`（15:19:52，`ip=127.0.0.1`，`channel=http`）；
> - 该条详情 **`来源 android-e2e · 刚刚`**（**修前为 `来源 - · …`**）；证据 `r10b-local-isomorphic-history-source.{png,xml}`。
> - **存量对照（同时坐实"不会被回填"）**：同库里更早补洞的那条 `notice/test 补洞来源验证` 仍是 **`来源 - · 2 小时前`** —— 去重按 `topic|content` 指纹跳过已存在行 ⇒ **存量补洞行不会被回填**（证据 `r10b-existing-row-not-backfilled-source-dash.{png,xml}`）。

- **实测**：App 被 `force-stop` 后注入一条带 `client=android-e2e` 的消息（topic `notice/test`），启动 App 让它走补洞入库 → 详情显示 **`来源 - · 3 分钟前`**（证据 `colal10-detail-source-missing-history-sync.png`）。
- **第二台真机复现（K90 / 浅色）**：同一条注入消息（`notice/test markdown 结构`，带 `client=android-e2e`）在 K90 详情页显示 **`来源 - · 38 分钟前`** ⇒ 该条在 K90 上也是**经补洞入库**的；补洞丢 `client` 与机型/主题无关。证据 `k90-detail-line-spacing-and-heading-rule.jpg`。
- **链路缺口（逐层核对）**：
  | 层 | 位置 | 状态 |
  |---|---|---|
  | Webhook 入参 | `server/handlers/webhook.go:25,153,223-225` | ✅ 有 `client`，为空时默认 `"webhook"` |
  | MQTT 载荷 | `server/broker/broker.go:38`（`Client string json:"client,omitempty"`）；`webhook.go:233` 已赋值 | ✅ |
  | **落库** | `server/broker/broker.go:611` 调 `h.manager.Save(h.token, pk.TopicName, msg.Title, msg.Content, msg.Extra)` —— **没传 `msg.Client`**；`server/store/store.go:527` 的 `Save(token, topic, title, content, extra)` **签名里就没有 client** | ❌ **丢在这里** |
  | 持久化结构 | `server/store/store.go:42-48` 的 `Message{ID,Topic,Title,Content,Extra,Timestamp}` | ❌ 无字段 |
  | `/messages` 响应 | 实测线上返回字段 = `['content','id','timestamp','title','topic']`（`curl -H "Authorization: Bearer <token>" .../messages?page_size=2`） | ❌ 不返回 |
  | 客户端解析 | `data/NoticeRepository.kt:523-529` 的 `HistoryMessage` 与 `:486-494` 的 `toEntity` | ❌ 无 `client` |
- ⇒ **live 路径正常**（m1–m4 实时收到，显示 `来源 android-e2e`，证明链路本身没坏），**只有补洞路径丢**。
- **注意（存量数据）**：补洞的停靠条件是「按 `topic|content` 指纹已存在即跳过」，所以**已经在库里的补洞行不会被回填** `client`，修完也要等新消息或清库重同步。
- **修法方向（仅登记）**：服务端 `Save` 增参 + `store.Message` 加字段 + `/messages` 输出；客户端 `HistoryMessage`/`toEntity` 补字段。**跨端改动，需先定兼容口径**。
  口径已定为：**老记录无该字段 ⇒ 客户端归一为 `null`（不是空串）**，展示侧统一落 `-`；实现取 `json:"client,omitempty"`（老记录/空值整个省略键）。**这是对台账初稿「⇒ 空串」口径的修正**，见计划 Task 3。

### 1.11 R11｜「App 内主题 ≠ 系统主题」时，md 里行内 `code`（及代码块）**文字看不见**（2026-09-26 用户反馈「android 深色模式下 md 渲染结果部分内容视觉上看不到，浅色可以」；**双向真机像素级实测**）

- **结论：深色本身没问题。** App 深色 + 系统深色时 md 完全正常（本轮复核 m3「notice/test markdown 结构」+ notice/llama + notice/quark 三条真实消息，白字/引用/列表/行内 code 全部可见）。真凶是 **App 内主题设置与系统主题不一致**：同一段 markdown 里 **Markwon/DesignSpans 取「系统」那套 token、正文 TextView 取「App 设置」那套 token**，两套混用 ⇒ 行内 `code` 的**底色与字色来自相反色板**，撞在一起就"看不见"。
- ✅ **已修（`ec9465d`）**：`ui/Markdown.kt` 改为**按调用方 Context 的生效配置取色** —— `ctx.applicationContext.createConfigurationContext(ctx.resources.configuration)` 造"Application 级 Resources + 覆盖配置"的 Context（**不持有 Activity**），缓存键由 application 配置的 `uiMode` 换成**生效 `uiMode`**；同时把假信心守卫 `MarkdownWiringTest#markwonIsRebuiltAfterUiModeChange` 换成 `markdownColorsFollowTheCallersEffectiveThemeNotTheApplicationContext`（详见 §3 第 18 项）。落地计划 `docs/superpowers/plans/2026-09-26-android-markdown-theme-and-collapse-hint.md` Task 1。
- ✅ **真机双向复测（2026-09-26，COL-AL10 / API 29；新包 `versionName 1.1.1` / `versionCode 4`，APK sha256 `87cad306f44469656890f7315a76de6818ad2d1c5298bbe78f4077513a0bfcc5`，设备侧 `pm path` + `sha256sum` 逐字节一致）**：`adb exec-out screencap -p` + PIL 直方图；位置与修前**同一条消息**（`notice/test markdown 结构` 的详情页）、**同一取样矩形** `x∈[72,410) y∈[1252,1326)`（修前修后 chip 几何 bbox 均为 `x[72,409] y[1252,1325]`，位置可比）：

  | 状态 | 像素 | 修前（设备实测） | 修后（设备实测） | 修后对比度（**由 token 计算**） |
  |---|---|---|---|---|
  | **A：App 浅色 + 系统深色** | 行内 code 芯片底 | `#262B34`（夜间，22654px） | **`#ECEEF1`（日间，22606px）** | 字 `#1C1F26` on 底 `#ECEEF1` = **14.19:1** |
  | A | 行内 code 芯片字 | `#1C1F26` | `#1C1F26`（未变） | — |
  | A | 引用竖线 / 列表圆点 | `#9AA4AF`（夜间，1777px，bbox `x[81,120] y[920,1184]`） | **`#6B7280`（日间，同位置 1777px）** | 4.83:1（线 vs 白底） |
  | A 修前对比度 | — | **1.16:1** | — | — |
  | **B：App 深色 + 系统浅色** | 行内 code 芯片底 | `#ECEEF1`（日间，22648px） | **`#262B34`（夜间，22606px）** | 字 `#E6E9EF` on 底 `#262B34` = **11.69:1** |
  | B | 行内 code 芯片字 | `#E6E9EF` | `#E6E9EF`（未变） | — |
  | B | 引用竖线 / 列表圆点 | `#6B7280`（日间，1777px） | **`#9AA4AF`（夜间，同位置 1777px）** | 4.83:1 → 6.67:1（vs 夜间卡片 `#1A1D24`） |
  | B 修前对比度 | — | **1.05:1** | — | — |

  修后两态各自都**只剩一套色板**（A 态夜间 token 计数 = 0；B 态日间 token 计数 = 0）⇒ "混用"消失。证据**不入库**（本地 `/tmp`）：A 态 `/tmp/r11-before-A.png` → `/tmp/r11-after-A.png`；B 态 `/tmp/r11-before-B.png` → `/tmp/r11-after-B.png`；App 主题选中项截图 `/tmp/task3-evidence/step0-settings-theme.png`（浅色选中）、`step5-settings-theme-dark-selected.png`（深色选中）。
  ⚠ **链接未在真机上单独取样**：m3 这条消息正文里**没有链接**（全文 = 一级标题 / 段落一 / 列表项 A / 列表项 B / 引用块一行 / `inline code` 与 粗体 / 结尾段落），故 B 态「链接 `#5AA7F0`」只有**由 token 计算**的值（`#5AA7F0` on `#232733` = 5.83:1；修前 `#1565C0` on `#232733` = 2.59:1），**未取到设备像素**。
- **取证环境（本轮，2026-09-26）**：同上 COL-AL10 / API 29 / density 3.0 / fontScale 1.15；修前取证时已装包仍为 **`1.1.0`**（1.1.1 APK 未安装）；`androidx.appcompat 1.7.0`；`io.noties.markwon:core:4.6.2`。**未注入任何消息**（用的都是库里既有消息）。
- **双向实测（`adb exec-out screencap -p` + PIL 直方图，非目视）**：

  | 状态 | 页面/气泡底 | 正文与引用文字 | 行内 code 底色 | 行内 code 字色 | 对比度 |
  |---|---|---|---|---|---|
  | **A：App 浅色 + 系统深色** | `#FFFFFF` | `#1C1F26`（**日间** `onSurface`） | **`#262B34`（夜间 `colorCodebg`）** | `#1C1F26`（日间） | **1.16:1 ⇒ 看不见** |
  | **B：App 深色 + 系统浅色** | `#1A1D24` / `#14161C`（夜间） | `#E6E9EF`（**夜间** `onSurface`） | **`#ECEEF1`（日间 `colorCodebg`）** | `#E6E9EF`（夜间） | **1.05:1 ⇒ 看不见** |
  | 对照：App 深色 + 系统深色 | 夜间 | `#E6E9EF` | `#262B34` | `#E6E9EF` | 12.25:1 ✅ 正常 |

  A 态同屏旁证（三处独立证据，全指向"Markwon 侧用了系统色板"）：引用块竖线 = `#9AA4AF`（**夜间** `textSecondary`）、列表圆点 = `#9AA4AF`（夜间）、行内 code 底 = `#262B34`（夜间）。
  B 态（**= 用户所报方向**）旁证：引用竖线/列表圆点 = `#6B7280`（**日间** `textSecondary`）；链接 `#1565C0`（日间 `colorPrimary`）在夜间气泡 `#232733` 上仅 **2.59:1**（发闷）。
  按 token 反查：`#262B34` = `values-night/colors.xml` 的 `colorCodebg`；`#ECEEF1` = `values/colors.xml` 的 `colorCodebg`；`#1C1F26` / `#E6E9EF` = 日间/夜间的 `onSurface`；`#9AA4AF` / `#6B7280` = 夜间/日间的 `textSecondary`。
- **用户现象与两态的关系**：用户 App 固定选「浅色」而手机在深色模式 ⇒ 命中 **A 态**；K90 那种「系统浅色 + App 浅色」（一致）当然正常 ⇒ 与"浅色可以"吻合。**A 与 B 都会让 code 文字消失**，所以这不是"深色做坏了"，而是"两边不一致就坏"。
- **根因（代码 + 字节码双重定位）**：
  1. `ui/Markdown.kt:43-44` —— `val app = ctx.applicationContext`，**缓存键也是 `app.resources.configuration.uiMode`**；而渲染入口 `applyNormalized(tv, …)` 明明拿到的是 Activity 上下文（`tv.context`），却被主动降级成 applicationContext。
  2. `ui/Markdown.kt:48 / :51 / :87` —— `DesignMarkdownTheme(app)`、`BlockQuotePlugin(app)` → `DesignSpans.install(builder, app)`：Markwon 在 **build 时把 `@color` 烤成 int**，此后不再跟随 App 内主题。
  3. `ui/markdown/MessageBodyView.kt:277` —— `setTextColor(context.getColor(R.color.onSurface))` 用的是 **Activity 上下文**（正确的那一半）。
  4. App 内主题走 `ui/theme/ThemeController.kt:14` 的 `AppCompatDelegate.setDefaultNightMode`。`javap` 反编译 `appcompat-1.7.0` 的 `AppCompatDelegateImpl`：夜间覆盖只施加在 **Activity** 资源上（`applyOverrideConfiguration`；`updateResourcesConfiguration` 里是 `mContext.getResources().updateConfiguration(...)`，`mContext` = Activity 的 `ContextThemeWrapper`）⇒ **`applicationContext` 的配置只跟随系统**。
  ⇒ 两个 Context 的有效 `uiMode` 不同 ⇒ 两套 token 混用。**单一根因**，凡 Markwon/DesignSpans 出口的颜色全部取错：行内 code、代码块、链接、引用块竖线与文字、列表符号、分隔线；**正文颜色本身正确**（它来自 Activity 上下文）。
- **为什么现有单测没拦住（假信心守卫）**：`app/src/test/java/com/notice/android/ui/MarkdownWiringTest.kt:66-84` 的 `markwonIsRebuiltAfterUiModeChange` 用 `RuntimeEnvironment.setQualifiers("+night")` 切夜间 —— 它只覆盖**系统主题驱动**的 application 配置路径，而该路径在旧实现下本来就会重建 ⇒ 它恒绿；它**看不见**真正的缺陷：AppCompat 的 in-app 夜间覆盖只改 **Activity** 资源、不改 application 配置。新守卫按**调用方生效配置**取色/作缓存键，覆盖了该条件。（与 U5 那条"假信心型守卫"同类，见 `client/AGENTS.md` §11。）
- **复现步骤（真机，可复述）**：
  ```bash
  # A 态：App 设置页选「浅色」，系统保持深色
  adb shell cmd uimode night            # → Night mode: yes
  adb exec-out screencap -p > A.png     # 行内 code = 深底 + 深字
  # B 态：App 设置页选「深色」，系统切浅色
  #   ⚠ 本机 `cmd uimode night no` 无效：`dumpsys uimode` 显示 mNightModeLocked=true（ROM 锁），
  #     须走「设置→显示和亮度→深色模式→全天开启」开关
  adb exec-out screencap -p > B.png     # 行内 code = 浅底 + 近白字
  ```
  判定（纯读）：对 code 芯片区域取颜色直方图，看底色是否等于**另一套** `colorCodebg`（`#262B34` ↔ `#ECEEF1`）。
- **与 §1.8 R9 的关系**：标题下那条 `#56595F` 横线出自 Markwon 的 `headingBreak*` 默认值（本轮**未**反查）；若它最终取决于 paint 颜色，则同样受本缺陷影响 —— **未验证**。
- **副作用（如实记录）**：本轮**未注入消息**、**未改连接配置、未动仓库代码**；仅临时切过 App 内主题与系统深色开关，**均已还原**（结束时：系统 `Night mode: yes` / `secure ui_night_mode=2`；App 主题=浅色，采样 `#FFFFFF`）。设备本地库与安装包未变。
- **修法与未验证项**：见 §3 第 18 项、§4。

### 1.12 R12｜K90（Android 16 / HyperOS）**后台进程被终止 → 断联数十分钟~8.5 小时**（**终止原因未判定**）；回前台才重连；离线积压消息**不弹通知**（2026-09-27 用户反馈「后台一段时间后切换到前台会自动重连…收不到消息，收到消息也没有弹出通知」）

- **取证样本**：用户从 App 内「设置 → 运行日志」导出（`ui/logs`，release 包唯一可用出口），窗口 `09-23 17:41:14 → 09-27 09:10:59`（约 3.7 天），K90；用户表述"经过长时间验证"、断联时长"不确定"。**原始导出文本未入库（只存在于会话记录里，不可从磁盘核对）**，下述 K90 数字均**取自该转述**，因此按"用户报告 + 转述数字"对待，不当作团队实测。
- **① 进程/服务确实被系统杀掉 —— 已确认**：窗口内 `[SVC] onCreate` **11 次**、`[SVC] onDestroy` **0 次**，且每次 `onCreate` 后紧跟一次 `[MQTT] connect wss://9e6.myds.me:7777 topic=notice/#`（共 **11 次**）⇒ 服务**从未走正常销毁路径**（`NoticeService.kt:137` 的 `onDestroy` 日志一条都没有），每次都是被强杀/冻结后**重建进程并重新拨号**。
  - ⇒ 用户观察到的"切前台就自动重连"**就是进程被重建**：`MainActivity.kt:273-274` 每次 Activity `onCreate` 都 `startForegroundService`，而 `NoticeService.kt:88-109` 的 `startListening()` 有 `messageJob != null` 幂等守卫 ⇒ **服务存活时前台打开 App 根本不重连**；只有服务曾被销毁才会走到 `connect()`（`:127`）。**不是**"内核假死被前台碰巧救活"。
  - ⚠️ 被杀**原因尚未判定**（见本节末"未验证"）。
- **② 唯一的后台兜底（5min Alarm）被大幅推迟 —— 已实测**：`[KEEPALIVE]` 行只在触发源真的运行时才打（`KeepAliveScheduler.kt:155`；NetworkCallback / Doze 广播 / alarm），实测相邻间隔：

  | 时段 | 相邻 `KEEPALIVE` 间隔 |
  |---|---|
  | 白天活跃 | 7~30 min（常见 8~21 min） |
  | 09-25 14:48→16:37 / 17:27→19:57 | **1h49m / 2h30m** |
  | 09-25 23:23→09-26 00:47 | **1h25m** |
  | 09-26 09:14→11:38 / 11:38→14:48 | **2h24m / 3h10m** |
  | 09-26 14:48→23:18 | **8h30m** |
  | 09-26 23:34→09-27 07:49 | **8h05m** |

  设计预期是 5 min（`KeepAliveScheduler.kt:51`）+ 当时注释假设"Doze 下约 15min"（`KeepAliveScheduler.kt:40`，**该假设注释已在 `4345094` 订正**）⇒ **实测最坏 8.5 小时没有任何保活动作**：进程被杀后就是这样一直拖到用户自己打开 App。
  - 机制候选（**部分未验证**）：`KeepAliveScheduler.kt:184-200` 在 `canScheduleExactAlarms()==false` 时降级 `setAndAllowWhileIdle`；Doze / App Standby 桶会在此基础上继续推迟。
- **③ 连接假死只能靠这些被推迟的触发源发现 —— 已实测**：窗口内 **8 次**出现
  `[KEEPALIVE] state=CONNECTED alive=false force=true` →（0.5~1s 后）`state=CONNECTED alive=true force=false`（09-25 09:36:19 / 10:17:21 / 12:05:54 / 13:02:39 / 16:37:52 / 19:57:48、09-26 00:47:53 / 11:38:19）⇒ 唤醒那一刻 socket 早已死，全靠 `probe_alive()` 才发现；**后台期间没有任何东西在周期探活**（10s 心跳不写日志，且 Doze/冻结下不跑）。
  - 另：`[KEEPALIVE] state=RECONNECTING alive=false force=false` 是窗口内最高频的一行，而 `shouldForce(RECONNECTING)=false`（`KeepAliveScheduler.kt:73-77`）⇒ **宿主动不了这个态**。窗口内出现过"21 分钟仍采样到 RECONNECTING"（09-25 00:19:40 → 00:40:46，两次采样之间无任何触发），随后进程即重启。
- **④ 离线积压消息不弹通知 —— 代码确定，日志旁证**：门控 `shouldEmitNewMessage = !isForeground && action == NOTIFY`（`NoticeRepository.kt:97-98`，发射点 `:399`、`:478`），而 `NoticeService.kt:50-53` 在 ON_START 先 `setForeground(true)` + `clearMessage()`，补洞又是在"进入 CONNECTED"时触发（`NoticeRepository.kt:247`；`:246` 是注释）⇒ 时序恒为「**先进前台 → 再重连/补洞**」⇒ 回到 App 才补回来的消息**一条都不弹**。
  - 日志旁证：窗口内仅 **2 条 `[NOTIFY]`**（09-25 00:02:21 `id=1634`、09-25 09:47:46 `id=1661`，均在**后台**补洞时发出）而 `[SYNC] history sync done` 数十条 ⇒ ① 通知渠道/权限本身正常（**"通知被系统全局关掉"这一假设基本排除**）；② 绝大多数补洞发生在 App 处于前台时，因此静默。
- **用户裁定（2026-09-27）**：**"离线积压应给汇总提示"** —— 不接受"回前台就完全不提示"，要求对"离线期间积压 / 刚补回"的消息给出**汇总**口径（具体形态在 plan 中定）。
- **影响**：后台收不到消息（只能靠 broker 排队 + 24h 补洞挽回，且补洞静默）、通知在用户最需要时缺席 ⇒ **"后台常驻 + 消息通知"这一核心承诺在 K90 上失效**。
- **修法方向候选（尚未成 plan，等设备证据）**：回前台立即探活 + 按需重连；`shouldForce` 增加"RECONNECTING 超 N 分钟"兜底 + 每次触发无条件 probe；保活可靠性（精确闹钟授权检测/引导、`setAlarmClock` 或 JobScheduler/WorkManager 兜底、`onTimeout` 兜底 —— 与 §2.1 B1 同源）；通知口径分层（实时 vs 离线积压汇总）；打点补强（连接状态变化 / 心跳 / alarm 调度 / 被杀可观测性）。
- **未验证（需 K90 设备证据；用户已同意先补证据再写 plan）**：① 被杀**原因**（HyperOS 省电 / LMK / `dataSync` 6h 上限（§2.1 B1）/ 崩溃或 ANR）⇒ `dumpsys activity exit-info com.notice.android`；② 精确闹钟权限是否已授予 ⇒ `cmd appops get com.notice.android SCHEDULE_EXACT_ALARM`；③ App Standby 桶 ⇒ `am get-standby-bucket com.notice.android`；④ 是否进过 Doze / 是否在电池优化白名单 ⇒ `dumpsys deviceidle`；⑤ 导出的日志是否被 `LogExporter` 的 `maxChars` 截断（窗口起止看似连续，但未核对条目上限）。
- **复现实验（2026-09-27；真机 COL-AL10/Android 10 + `api36x` 模拟器/Android 16）**：

  | # | 平台 | 方法 | 结果（原始证据） |
  |---|---|---|---|
  | A 基线 | COL-AL10 | 亮屏 + 后台（采集窗口 13 min；日志内可见的触发记录自 `09:22:10` 起） | alarm **精确 300.0s**（`09:22:10.733 → 09:27:10`，`force=false`）；期间同屏抓到真实后台消息 + 通知：`[MSG] recv topic=notice/opencode id=9` → `[NOTIFY] notify id=1229802526` ⇒ **无限制时连接/通知链路完全正常**（原始：`/tmp/r12-A-baseline.log`） |
  | B 深 Doze | COL-AL10 | `dumpsys battery unplug` + `dumpsys deviceidle force-idle`（`mState=IDLE mLightState=OVERRIDE`）12 min | 窗口内仅 1 次触发：请求 `09:32:10` → **实际 `09:36:10`（晚 240s，直接观测）**；结束时请求 `09:41:10` 的 alarm 仍挂着、`expectedWhenElapsed=+52s`（≈`09:45:10`，**推算**）⇒ 即"深 Doze 下 5min 请求被压到 ≈9min"。⚠️ 第二个 9min 周期是**按挂起 alarm 的 expected 推算**，未观测到第二次实际触发（原始：`/tmp/r12-B-doze.log`、`/tmp/r12-B-meta.log`；`dumpsys alarm` 里可见 `tag=*walarm*:com.notice.android.action.KEEP_ALIVE`） |
  | E1c `dataSync` 超时 | 模拟器 API 36 | `device_config put activity_manager data_sync_fgs_timeout_duration 30000`（+ `device_config set_sync_disabled_for_tests persistent` 防被同步刷掉）+ 退到后台 | ① `09:31:09 FATAL EXCEPTION`：`RemoteServiceException$ForegroundServiceDidNotStopInTimeException: A foreground service of type dataSync did not stop within its timeout: ComponentInfo{com.notice.android/…NoticeService}`（`NoticeService` **无 `onTimeout`**、从不 `stopSelf`）② `09:31:10` 进程被重启后又崩（**重启来源未区分**：AM 重启崩溃服务 / `START_STICKY`；E1c 日志里**没有 alarm 触发行**，而下一次 5min alarm 应在 ≈`09:35:23`、重启发生在崩溃后 1.2s ⇒ 不能归因给 alarm）：`Unable to create service …: ForegroundServiceStartNotAllowedException: Time limit already exhausted for foreground service type dataSync`；`dumpsys activity exit-info` = `reason=4 (APP CRASH(EXCEPTION))` |
  | E3 BOOT_COMPLETED | 模拟器 API 36 | `autoConnect=true`（`run-as` 改 prefs）+ **真重启** | `Unable to create service …NoticeService: android.app.ForegroundServiceStartNotAllowedException: FGS type dataSync not allowed to start from BOOT_COMPLETED!` @ `NoticeService.kt:66`；系统 `Showing crash dialog for package com.notice.android`，AM 还 `Rescheduling restart of crashed service` 再崩一次 ⇒ **每次开机崩一次、后台服务根本不存在** |

  - **键名一手证实**：`grep -rao 'data_sync_fgs_timeout_duration' /system/framework/services.jar` 命中（此前 §4 记为"二手来源"）。
  - **⚠️ 订正（2026-09-27，评审发现）**：先前写的"E1c 顺带证明 **alarm** 能拉回被杀进程"是**错误归因** —— `09:31:09` 崩溃 → `09:31:10.281` 新进程，间隔仅 1.2s，而 5min alarm 注册于 `09:30:23`（下次 ≈`09:35:23`），物理上不可能是 alarm；那是 **AM 重启崩溃的 sticky 服务**（E3 日志里就有 `ActivityManager: Rescheduling restart of crashed service …`）。**"alarm 能唤醒被杀进程"在本轮实验中没有直接证据**。alarm 有效的直接证据是：A 实验的 300.0s 精确触发、B 实验的 `dumpsys alarm` 里 `tag=*walarm*:com.notice.android.action.KEEP_ALIVE` 与 `09:36:10` 实际触发。
  - **实验后设备/宿主均已还原**：COL-AL10 `mState=ACTIVE/mLightState=ACTIVE`、电池恢复真实态、`stay_on_while_plugged_in=7`（原值）、屏幕 Awake；模拟器已 kill；`abiFilters` 已还原为 `arm64-v8a`；x86_64 `.so` 已删；VirtualBox `win10` 已恢复运行。

- **② 的表述修正（重要）**：实验 B **实测单次推迟 +240s**；"深 Doze 本身把 5min 压到 ≈9min"是**按当次挂起 alarm 的 `expectedWhenElapsed` 推算**（未观测到第二次实际触发），**不是实测**。因此 K90 上 **20min~8.5h 的空档不能只由 Doze 解释** —— 仍需一个未验证机制（App Standby `restricted` 桶 / HyperOS 强杀后 **alarm 被一并清掉** / 进程冻结后连 alarm 唤醒也不发生）。**"8.5h 空档的真因"仍是未验证项**（需 K90 后台期间的 `dumpsys alarm` 与 `dumpsys activity exit-info`）。
- **① 新增一条硬机制（已实测）**：`dataSync` 6h/24h 预算用尽 ⇒ **崩溃循环 + 再也起不了 FGS，只有把 App 切到前台才恢复**（E1c）。§2.1 B1 与 §2.2 B2 由此从"预期/待实证"升级为**已实测复现/已实证**。
- **本轮未改动（代码）**：仅**只读排查 + 设备/模拟器实验**（读源码、`adb`、用户导出的日志、临时 `device_config`/`abiFilters`（已还原））—— **未改仓库代码、未注入消息**；`git status` 当时只有本节所在的台账文件被修改（其后新增的计划文档 `docs/superpowers/plans/2026-09-27-android-background-keepalive-recovery.md` 与本节点改动均**未提交**）。

#### 1.12.1 修法落地 + 新基线 + 仍未验证项（2026-09-27 实现轮，分支 `feat/android-background-keepalive-recovery`，BASE `8557dda`）

- **已落地（Task 1–3 已评审通过；Task 4 经评审后按 findings 修复）**：
  1. **FGS 类型更换（Task 1）**：`NoticeService` 的 manifest `foregroundServiceType` 与运行期类型位由 `dataSync` → **`remoteMessaging`**（`FgsTypes.forSdk(sdkInt)`；API<34 传 0），并补 `Service.onTimeout`（无参 `stopSelf()`）。
  2. **FGS 启动兜底（Task 1）**：`FgsStartGuard.start/startForegroundSafely`，4 个启动点（`NoticeService.onCreate`/`MainActivity`/`BootReceiver`/`KeepAliveScheduler.onAlarm`）全部改走它；被系统拒绝时记日志 + 降级退出，**不再崩溃**。
  3. **保活兜底（Task 2）**：`shouldForce(st, alive, reconnectingMs)` 三参 + `RECONNECTING_FORCE_MS=3min`；第二唤醒路径 `JobScheduler`（15min、`setPersisted(true)`，`KeepAliveJobService`）；job 起不了 FGS 时退化为 IO 线程 HTTP 补洞；精确闹钟授权检测 + 一次性提示。
  4. **回前台自愈 + 积压汇总（Task 3）**：ON_START → `handleKeepAlive`（回前台立即探活）；`BacklogSummary.kt` 汇总提示（`MainActivity` Toast）。
  5. **打点补强（Task 4，本任务）**：日志约定 `[MQTT] state=<state>`（每次连接状态变化一行）、`[KEEPALIVE] tick state=… alive=…`（10s 心跳里每 5min 一行，`lastTickLogAt` 限流；`alive=` 为最近一次 `handleKeepAlive` 探活读数，心跳本身不额外发 probe）、`[KEEPALIVE] alarm scheduled at=… exact=…`（`scheduleAlarm` 末尾，`exact` 复用已求值的 `canExact`）。`[FGS] …` 为 Task 1 既有。
- **新回归基线（2026-09-27 实际运行）**：全量 JVM 单测 **389 例 / 59 suite / 0 失败 / 0 错误 / 0 跳过**（`bash client/android/rebuild-ui.sh :app:testDebugUnitTest --rerun`，由 `app/build/test-results/testDebugUnitTest/*.xml` 聚合）；`assembleDebug` 与 `:app:compileDebugAndroidTestKotlin` BUILD SUCCESSFUL。计划文档里的 379/384 **已过期**。
- **仍未验证（必须如实引用，勿写成"已修复/已复验"）**：
  - **K90 的 8.5h 空档真因**：**仍未验证**。本节 ①②③ 的三段数字（`onCreate` 11 次 / `onDestroy` 0 次 / `KEEPALIVE` 间隔 7min~8h30m）**均来自用户导出日志的转述、未入库、不可从磁盘核对**；"被系统强杀"是**推断**（该签名不判别，崩溃路径同样满足）。
  - **换 `remoteMessaging` 后 K90（HyperOS / Android 16）上是否仍会被杀**：**未验证**。
  - **`remoteMessaging` 是否真能规避 6h 预算 / `BOOT_COMPLETED` 路径是否真的不再崩**：**已在 `api36x` 模拟器重跑并实测无崩溃** —— 缩短预算到 30s + 退后台无崩溃（`[FGS] startForeground ok type=512`、`isForeground=true … types=0x00000200`）、真重启后 `BOOT_COMPLETED` 起 FGS 无崩溃（`/tmp/r12-emu-sweep/A-shortbudget.log`、`C-boot.log`；对照修复前 E1c/E3）。**真机 6h 实跑仍未验证**；**K90/HyperOS 上是否仍会被杀仍未验证**。
  - **深 Doze 下 5min alarm**：**实测单次推迟 +240s**（直接观测）；"周期 ≈9min"是**按当时挂起 alarm 的 `expectedWhenElapsed` 推算**，不是第二次实测。当前源码的新一轮真机 Doze 复跑**未执行**。
  - **精确闹钟授权后的节奏**（授权后是否恢复 5min 精确、Doze 下实际推迟多少）：**未验证**。
  - **A9（已知限制 —— 代码延后，但披露必须做）**：**冷启动 / 进程被杀后重开**的补回**恒不计数** —— `awaySinceLastConsume` 是进程级 `@Volatile`，初值 `false`（`NoticeRepository.kt:255`），新进程里**没有任何 `setForeground(false)`**（`NoticeService`/`MainActivity` 的 ON_START 只调 `setForeground(true)`），而 `countsAsOfflineBacklog` 要求 `wasAway=true`（`BacklogSummary.kt:16`）⇒ 用户裁定的"离线积压要汇总提示"在**最严重场景**（K90 的 11 次冷启动）下**未落地**。修它要动计划固化的 **4 参接口** `countsAsOfflineBacklog(...)` 并**重走评审 + 复验** ⇒ **代码延后、此条披露必须做**。
  - **A5（从未观测到的分支）**：`BACKFILL_ONLY`（job 起不了 FGS 时退化为 IO 线程 HTTP 补洞，`jobActionFor(fgsStarted=false)`）**从未在设备上观测到** —— 真机（COL-AL10）与模拟器（`api36x`）上 FGS 都起来了（`[FGS] startForeground ok type=0` / `type=512`）⇒ 该降级分支**只有单测覆盖、无设备证据**。
- **双设备验收矩阵（2026-09-27 控制器双设备扫描，已执行）**：真机 **COL-AL10 / API 29** + 模拟器 **`api36x` / API 36**；被测 release APK sha256 `3e3664df1ff969ae6ed4ad1362a8a456f86626fa85dfbb463e09044d20d7b57e`（`/tmp/r12-sweep/00-install.log`，`versionName 1.1.2` / `versionCode 5` / minSdk 29 / targetSdk 35）。扫描时点 HEAD=`4345094`，该 commit 相对代码随 `8c53356` **只改了 `KeepAliveScheduler.kt` 的注释（9 行）与台账口径（4 行），无行为改动** ⇒ **与最终 HEAD（本波终审修复前）行为等价**。原始证据：真机 `/tmp/r12-sweep/{00-install,01-coldstart,02-cadence,03-storm,04-doze-foreground,05-restore}.log`、模拟器 `/tmp/r12-emu-sweep/{A-shortbudget,B-kill-wake,B2-alarm-isolation,C-boot,emu-console}.log`。
  ⚠️ **本波终审修复在扫描之后又改了 `MainActivity`（精确闹钟跳转补 `FLAG_ACTIVITY_NEW_TASK`，B14）与 `NoticeService`（冷启动被拒时补排 job，Ruling 23）两处行为** ⇒ 下表任何一行都**不代表**这两处新改动已在设备上验证（未重跑）。
  下表**只填日志里能逐字对照的行**；无法逐字对照的一律记"未验证"：

  | # | 项 | 命令 / 方法 | 通过判据 | 状态（逐字证据） |
  |---|---|---|---|---|
  | 1 | 6h 预算不再命中 | 模拟器（`api36x`/API 36）：`data_sync_fgs_timeout_duration=30000` + 退后台 | `logcat -b crash` 无异常；`isForeground=true` 持续 | **✅ 模拟器已实测（部分）**：`isForeground=true foregroundId=1001 types=0x00000200`、`--- crash --- ✅ 无崩溃`、pid=3973；Notice 日志跨度 `14:09:06.950→14:10:54.315`（`A-shortbudget.log`，对照修复前 E1c 的 30s 预算崩溃）。⚠️ 日志**未逐字出现** `data_sync_fgs_timeout_duration=30000` 与"130s"这两个值（控制器口径），仅"窗口内无崩溃 + FGS 持续"可逐字核对 |
  | 2 | 开机自启生效 | 模拟器：`autoConnect=true` + 真重启 | 重启后 `dumpsys activity services` 有 FGS；无崩溃框 | **✅ 模拟器已实测**：真重启后 `boot_completed=1`，`[FGS] startForeground ok type=512`、`isForeground=true foregroundId=1001 types=0x00000200`、`crash buffer 无 App 异常`（`C-boot.log`；对照修复前 E3 的 `FGS type dataSync not allowed to start from BOOT_COMPLETED` 崩溃） |
  | 3 | 唤醒链有效（alarm） | 真机：`dumpsys alarm` 里 `tag=*walarm*:com.notice.android.action.KEEP_ALIVE` 触发时刻与 `[SVC] onStartCommand`/`[KEEPALIVE]` 对齐（±1s）；连续 ≥2 个 5min 周期 | 不允许用"崩溃后 1.2s 出现的新进程"当证据（那是 AM 重启，F5/Ruling 21 已订正） | **✅ 真机已实测（alarm 触发链）**：`13:53:42.336 → 13:58:42.354` = **300.0s**，连续 2 个周期都出现 `[KEEPALIVE] alarm scheduled at=… exact=true` + `[SVC] onStartCommand` + `[KEEPALIVE] state=CONNECTED alive=true reconnectingMs=0 force=false`（`02-cadence.log`）。⚠️ **"进程真死且 AM 未重启、只剩 alarm 唤醒"仍未验证**：Ruling 21 的隔离实验 `B2`（`am stopservice` → `am kill` → 等一个周期）**未隔离成功** —— `am stopservice` 报 `Error stopping service` 且 `ServiceRecord 数(应 0)=1`，`am kill` 后 `pid(应空)=4088`（`B2-alarm-isolation.log`）⇒ 本轮**没有**给出 alarm 从"无进程"唤醒的直接证据 |
  | 4 | 前台自愈 | 真机：`force-idle` → 回前台 | 10s 内出现 `[KEEPALIVE]` | **✅ 真机已实测（探活行出现）**：`mState=IDLE mLightState=OVERRIDE` 下回前台，`14:00:38.783` 出现 `[KEEPALIVE] state=CONNECTED alive=true reconnectingMs=0 force=false`（`04-doze-foreground.log`）。⚠️ "10s 内"这一时限**无法从该摘录逐字核对**（只有单行打点，未记回前台时刻） |
  | 5 | 不连接风暴（RF3） | 真机：连续 5 次切前后台 | 每次最多 1 行 `[KEEPALIVE]`；**不出现**新的 `[MQTT] connect` | **✅ 真机已实测**：连续 5 次切前后台 = **恰好 5 行** `[KEEPALIVE] state=CONNECTED alive=true reconnectingMs=0 force=false`（`13:59:21.445 / 13:59:32.106 / 13:59:42.765 / 13:59:53.339 / 14:00:03.951`，间隔 ≈10.6s），**无新 `[MQTT] connect`**（`03-storm.log`） |
  | 6 | 通知不静默 | 真机：后台期间注入/收真实消息 | `[NOTIFY]` 出现 | **⛔ 未验证**：窗口内无真实消息到达（`03-storm.log` 无 `[MSG] recv`/`[NOTIFY]`）⇒ 不得写成"通知已不静默" |
  | 7 | 可诊断（RF5） | 真机/模拟器：看日志 | 出现 `[KEEPALIVE] alarm scheduled at=… exact=…` 与 `[MQTT] state=…`；无精确闹钟权限时出现降级 warning | **✅ 已实测**：真机 `[KEEPALIVE] alarm scheduled at=1790488422310 exact=true`、`[KEEPALIVE] tick state=…`、`[MQTT] state=CONNECTED`（`01-coldstart.log`）；模拟器 `[KEEPALIVE] 无精确闹钟权限,降级 setAndAllowWhileIdle(Doze 下会被推迟)` + `[KEEPALIVE] alarm scheduled at=1790490570408 exact=false`（`C-boot.log`、`B2-alarm-isolation.log`）。⚠️ MainActivity 的 `精确闹钟 canExact=… promptedOnce=…` 行**未出现在本轮抓取窗口**（该行需 App 前台 `onCreate`；扫描未含） |
  | 8 | 不误报 | 真机：连续前后台切换 | 无"离线期间收到 N 条" | **⛔ 未验证**：窗口内无真实消息到达，**离线积压 Toast 的设备侧显示未验证**；`03-storm.log` 也没有 backlog 相关打点可作反证 |
  | 9 | 回归 | `bash client/android/rebuild-ui.sh :app:testDebugUnitTest --rerun` | **389 例 / 59 suite / 0 失败** | 宿主侧**已通过**（见上"新回归基线"）；设备侧不适用 |

  - 补充逐字证据（真机 `01-coldstart.log`）：`[FGS] startForeground ok type=0`、`[KEEPALIVE] job 注册成功 id=19266`、`[KEEPALIVE] job tick id=19266`（`13:48:42.562`）→（`13:48:42.579`）`[FGS] startForegroundService ok: NoticeService`；`--- crash buffer --- ✅ 无崩溃`（`05-restore.log` 亦 `✅ 无崩溃`）。模拟器 `B-kill-wake.log`：`am crash` 后 `ExitInfo reason=4 (APP CRASH(EXCEPTION))`，`等 360s(≥1 个 5min alarm 周期)` 后新 pid=`4088` 且 `isForeground=true types=0x00000200` —— 该"秒级/分钟级重启"是 **AM 重启 sticky 服务**，不是 alarm（Ruling 22）。
  - **必须保持"未验证"的项（不得在后续文档里升级为"已验"）**：① K90 进程被终止的真因；② "通知不静默"（窗口内无真实消息到达，行 6）；③ 离线积压 Toast 的**设备侧显示**（行 8）；④ "进程真死且 AM 未重启、只剩 alarm 唤醒"（行 3 ⚠️）；⑤ **6h 预算的真机实跑**（行 1 只在模拟器用 30s 缩短预算复现，真机 6h 未跑）。

---

## 2. 后台通知

### 2.1 B1｜Android 15+ 的 `dataSync` 前台服务 6 小时超时：本项目无处理（**高，功能/崩溃级**）

- **官方事实**（一手）：
  - `dataSync` / `mediaProcessing` 型 FGS，targetSdk ≥ 35 时**每滚动 24h 合计只能跑 6 小时**；到点系统调用 `Service.onTimeout(int, int)`，服务只有几秒调 `Service.stopSelf()`，**不调则系统抛内部异常**：
    `RemoteServiceException: A foreground service of type dataSync did not stop within its timeout`。
  - 6h 用尽后，除非用户把 App 切到前台（重置计时），再启动 dataSync FGS 会抛
    `ForegroundServiceStartNotAllowedException: Time limit already exhausted for foreground service type dataSync`。
  - 出处：<https://developer.android.com/develop/background-work/services/fgs/timeout>、<https://developer.android.com/about/versions/15/behavior-changes-15>
- **本项目对照**：
  - `client/android/app/build.gradle.kts:30` → `targetSdk = 35`
  - `client/android/app/src/main/AndroidManifest.xml` → `<service android:name=".service.NoticeService" android:foregroundServiceType="dataSync" />`
  - `client/android/app/src/main/java/com/notice/android/service/NoticeService.kt:66-71` → `ServiceCompat.startForeground(..., FOREGROUND_SERVICE_TYPE_DATA_SYNC)`
  - **`onTimeout` 未实现**：`grep -rn "onTimeout" client/android/app/src/main` → **零命中**
  - `client/android/app/src/main/java/com/notice/android/service/KeepAliveScheduler.kt:169-177` → 每 5 分钟由 Alarm 广播 `ContextCompat.startForegroundService(app, NoticeService)`；6h 用尽后这条路径**会持续抛 `ForegroundServiceStartNotAllowedException`**
- **可复现性**：本机是 Android 10（API 29），**6h 限制不适用 ⇒ 本机测不到**；用户的 Redmi K90 为 Android 16 ⇒ **预期必然复现，但 K90 上是否真的累计用满 6h 仍未验证**（其导出日志**未见**该崩溃特征，见 §4）。
  ✅ **已实测复现（2026-09-27，`api36x` 模拟器 / Android 16 / API 36）**：把预算缩短到 **30s**（`device_config put activity_manager data_sync_fgs_timeout_duration 30000`，并先 `device_config set_sync_disabled_for_tests persistent` 防 DeviceConfig 同步把覆盖项刷掉 —— 未冻结同步时**实测覆盖值会消失**），App 退到后台后：
  - `09:31:09` **App 崩溃**：`RemoteServiceException$ForegroundServiceDidNotStopInTimeException: A foreground service of type dataSync did not stop within its timeout: ComponentInfo{com.notice.android/com.notice.android.service.NoticeService}`（`NoticeService` 没有 `onTimeout`、也从不 `stopSelf`）；
  - `09:31:10` 5min alarm 拉起新进程 → **再崩**：`Unable to create service …: ForegroundServiceStartNotAllowedException: Time limit already exhausted for foreground service type dataSync`；
  - `dumpsys activity exit-info com.notice.android` → `reason=4 (APP CRASH(EXCEPTION))`。
  ⇒ 结论升级：**不只是"6h 后服务被停"，而是"6h 后 App 进崩溃循环，且只有用户把 App 切到前台（重置计时）才能恢复"**。键名亦已一手证实（`/system/framework/services.jar`）。
  ⚠️ **不要把这条当成 K90 现象的解释**：K90 的"切前台才恢复"已由 §1.12 ① 定位为**进程被重建**（`MainActivity.kt:273-274` 起服务 + `startListening()` 幂等守卫），且 K90 导出日志**未见**该崩溃特征。这是**另一条独立硬机制**；它与 K90 现象是否叠加、K90 是否用满 6h，**均未验证**。
- **影响**：这直接击中 App 的核心用途（长期后台收通知）——6h 后要么服务被系统停掉、后台通知静默失效，要么在 `startForeground` 处崩溃。
- **官方给出的候选修法方向**（**本轮不写方案，仅登记**）：
  - 换成语义贴合且**无 6h 限制**的类型：`remoteMessaging`（官方 "Runtime prerequisites: **None**"，权限 `FOREGROUND_SERVICE_REMOTE_MESSAGING`，描述为"在设备间传递文本消息 / 协助消息任务连续性"）或 `specialUse`（需在 `<service>` 内加
    `<property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE" android:value="…"/>`；Play Console 审核仅对 Play 分发生效，本项目走内源 GitLab + GHCR，不适用）。
  - 出处：<https://developer.android.com/develop/background-work/services/fgs/service-types>
  - 同时实现 `Service.onTimeout(int, int)` 作为兜底。

### 2.2 B2｜Android 15+ **禁止**从 `BOOT_COMPLETED` 启动 `dataSync` 前台服务（**高**）

- **官方原文**（`dataSync` 小节）：*"Apps that target Android 15 or higher are **not allowed to launch a data sync foreground service from a `BOOT_COMPLETED` broadcast receiver`**."*
  出处：<https://developer.android.com/develop/background-work/services/fgs/service-types>
- **本项目对照**：`client/android/app/src/main/java/com/notice/android/receiver/BootReceiver.kt:20-25` —— 收到 `BOOT_COMPLETED` 且 `autoConnect=true` 时直接
  `ContextCompat.startForegroundService(context, Intent(context, NoticeService::class.java))`。该注释（第 15 行）写的是"Android 12+ 后台启动 FGS 限制对 BOOT_COMPLETED 属豁免场景"，**该结论在 Android 15 + targetSdk 35 + dataSync 下已不成立**。
- **影响**：Android 15+ 设备上"开机自启"静默失效（或抛异常），用户重启手机后再也收不到后台通知。
- **备注**：官方对 `dataSync` / `mediaPlayback` / `mediaProjection` / `phoneCall` 明确列了 BOOT_COMPLETED 限制；`remoteMessaging` / `specialUse` **未被列入**该限制（这也是 2.1 与 2.2 可能被同一条改动一起收口的原因）。
  ✅ **已实证（2026-09-27，`api36x` 模拟器 / Android 16 / API 36，**真·重启**（reboot）而非软重启；**非真机** —— COL-AL10 是 API 29，无法验证该路径）**：`autoConnect=true` 后重启模拟器，`BootReceiver` 起 FGS 时抛
  `java.lang.RuntimeException: Unable to create service com.notice.android.service.NoticeService: android.app.ForegroundServiceStartNotAllowedException: FGS type dataSync not allowed to start from BOOT_COMPLETED!`，
  崩溃点 `NoticeService.kt:66`（`ServiceCompat.startForeground`）；日志另有 `ActivityManager: Showing crash dialog for package com.notice.android` 与 `Rescheduling restart of crashed service …`（AM 重试后**再崩一次**）。
  ⇒ **"开机自启"在 Android 15+ 上不是"静默失效"，而是"每次开机崩两次 + 后台服务根本不存在"**（用户侧会看到崩溃框）。修法方向：换 `remoteMessaging`（未被列入限制）/ `specialUse`，并对所有 FGS 启动路径加"失败不崩"的兜底。

### 2.3 B3｜进程重启后，通知栏里上一进程的旧通知不会被清（**中，代码级推断，未实测**）

- **机制**：`NotificationHelper.activeMessageIds`（`notify/NotificationHelper.kt:36`）是**进程内** `Collections.synchronizedSet`，只在 `messageNotification()` 里累加；
  `clearMessage()`（同文件 `:112-119`）在集合为空时**提前 return**。进程被杀后重建（`START_STICKY` / Alarm 拉起），集合为空 ⇒ 旧进程弹的通知残留在通知栏，而 `unread` 是持久化的（`NoticeRepository` 的 `notice_unread`），进前台会被清零 ⇒ **通知栏残留 + 角标归零不一致**。
- **已实测的部分**：进程存活时 `clearMessage` 是有效的 —— 本轮 `am start` 回前台后通知数由 13 → 1（只剩 id=1001 前台服务通知），见 §0 命令输出。
- **未实测的部分**：进程被杀后重建的路径**本轮未构造**（需要新消息触发 + `am kill`，且会向用户真实设备推送测试消息，未授权）。
- **严重度**：中。修法方向（仅登记）：改用 `NotificationManager.activeNotifications` 过滤 `CH_MESSAGE` 频道取消，而不是依赖进程内集合。

### 2.4 B4｜消息通知无自建分组 / 摘要（**中，实测**）

- **现象**：通知栏实测 **11 条独立消息通知**（id 1662–1694）+ 1 条前台服务常驻通知（id 1001）+ 系统的 `ranker_group`；折叠态标题显示「知了 + 首条消息标题」，展开后逐条平铺。
- **证据**：`notif-shade-11-msg-notifications.png`；记录明细见 §0 的 `dumpsys notification` 输出。
- **代码位置**：`NotificationHelper.messageNotification()`（`notify/NotificationHelper.kt:85-110`）只用了 `setNumber(unread)`，**没有** `setGroup(...)` / `setGroupSummary(true)`；`ensureChannels()` 只有两个 channel，没有分组。
- **严重度**：中（体验）。修法方向（仅登记）：`setGroup` + 一条 `InboxStyle` 摘要（`setGroupSummary(true)`，列最近 N 条）。

### 2.5 B5｜前台服务常驻通知点击无反应（**中，代码级**）

- `NotificationHelper.serviceNotification()`（`notify/NotificationHelper.kt:63-71`）**没有 `setContentIntent`** ⇒ 点常驻通知不打开 App、不做任何事。
- 对照：消息通知有 `contentIntent` → `MainActivity`（同文件 `:88-97`）。
- 证据：`notif-shade-11-msg-notifications.png` 顶部「知了 / 正在后台监听消息」那张卡。

### 2.6 B6｜通知点击不定位到具体消息（**低**）

- `contentIntent` 指向 `MainActivity` 且**不带任何 extra**（`notify/NotificationHelper.kt:88-91`），点通知只回到列表，不打开对应消息详情。
- 影响：11 条通知逐条点开都落到同一个界面，用户需要自己再找。

### 2.7 B7｜通知文案硬编码，未走 `strings.xml`（**低，口径不一致**）

- 硬编码清单（`notify/NotificationHelper.kt`）：`"前台服务"`、`"保持后台连接的前台服务通知"`、`"消息通知"`、`"收到订阅消息时弹出的通知"`、`"正在后台监听消息"`；
  `service/KeepAliveScheduler.kt:227-232` 的 `statusText()`：`"正在连接…"` / `"网络异常,重连中…"` / `"已断开,等待重连"`。
- `grep -n "通知\|自启\|电池" app/src/main/res/values/strings.xml` → **零命中**（同期 U2–U7 已把设置页文案与图标资源化，此处未跟进）。

### 2.8 B8｜通知权限被拒后无恢复引导（**低**）

- 现状：`MainActivity.kt:1295-1302` 首启请求 `POST_NOTIFICATIONS`；结果回调（`:189-199`）只弹一个 Toast「通知权限未授予(仅影响通知)」。
- 设置页的设备组只有「自启 / 后台运行引导」「忽略电池优化」（`ui/SettingsRows.kt` 的 `deviceRows`），**没有**"通知权限 / 通知设置"入口。
- 影响：用户拒绝一次后，App 不会提示、也没有一键跳系统通知设置的路径，后台通知静默失效。
- 另有：`NoticeApp.onCreate` 建 channel；channel 一经创建其 importance/描述**不可由 App 修改**（只能新建 channel id），将来若要调整需注意。

---

## 3. 待裁定清单（等用户确认后再写 plan）

1. **起手顺序**：先做后台通知（B1+B2 属功能/崩溃级），还是先做渲染细节（**R2 折叠切断** / R6 行距 / R7 对比度 / R8 溢出 / R9 标题横线）？
2. **R1 的形态**：气泡折叠提示选 ①38dp 遮罩 / ②省略号 / ③「展开全文」按钮 / ④维持现状？
   ⏳ **2026-09-26 更新**：用户再次报障「列表中消息有截断时，**标记不明显**」，并裁定 **「两者都要」**（气泡 + 单列表卡片）⇒ 待定项从"气泡选哪种形态"变成"**三处折叠提示如何收敛到同一口径**"（气泡现在为零、卡片有 38dp 遮罩但弱、会话行有「…」）⇒ 形态已裁定为 **A**（见下）。
   ✅ **2026-09-26 形态已定并落地（形态 A）**：两个列表统一 **38dp 渐变遮罩、末端色 = 容器底色**（用户选 A）；实现约束（`wrap_content` 气泡不能放 `match_parent` 遮罩、末端色按侧取）见 §1.2.1。新契约 `ui/CollapseFade.kt`，提交 `8ccb27d` + `46ce5e5` + `e5230fc`；真机差分验收见 §1.2.1 的 ✅ 块。落地计划 `docs/superpowers/plans/2026-09-26-android-markdown-theme-and-collapse-hint.md` Task 2。
3. **FGS 类型选择**：`remoteMessaging` 还是 `specialUse`？（两者均需 API 35/36 实证 BOOT_COMPLETED 行为）
4. **R2 是否立项**：把"裁剪点对齐到真实行盒"作为独立任务，还是并入 R1？
   ✅ **已裁定（2026-09-25，用户「加」）**：**R2 = 单段已修、多段未修** —— 与 R6 合成 Task 5（不并入 R1）。单段走 `TextView.maxLines` 行盒边界截断、多段仍走夹高度近似（**未修**）。（§1.3）
5. **R3/R4 是否重开**：GFM 表格等扩展当年是按"设计稿未要求"排除的；若实际会收到表格消息，需要重新裁定。
6. **B4/B5/B6 的取舍**：分组摘要 + 常驻通知可点 + 通知深链，做哪几条？
7. **R6 的修法口径**（正文行距偏大 51%）：①去掉 multiplier 用自然行高 / ②按 CSS 精确钉死 `1.5 × textSize` / ③只调小 multiplier / ④维持现状。（§1.5）
   ✅ **已裁定并落地（2026-09-25，用户「加」）：R6 = 方案 2 已落地** —— `line-height = 1.5 × 字号`（提交 `6c7711c` + `f7ea92e`），真机 95px → **72px**（目标 72.45px）。（注：此处"51%"为漏 `font_scale` 的旧值，实际 **+31%**，见 §1.5 的订正块。）
   ⚠ **订正（2026-09-25 final review 修复轮）**：上面「95→72」当轮**只对 `lineCount ≥ 3` 成立**；`lines == 2`（最常见气泡形态）实测 **77px**，已由 **R6-fix3** 改用**基线差**统一修好 ⇒ **≥2 行 95 → 72px**。见 §1.5「⚠ R6-fix3」块。
8. **R6 是否与折叠预算一起改**：`lineHeightPx()` 与 `LINE_SPACING_MULTIPLIER` 是同一份公式的两个消费者，建议同任务内一并改并同步 4 处守卫（§1.5 耦合约束）。
   ✅ **已按建议执行**：R6 与 R2 合并为同一任务（Task 5），同一份行高公式一次改完。**结论：R6 = 方案 2 已落地（≥2 行；`lines == 2` 由 R6-fix3 补齐）；R2 = 单段已修、多段未修。**
9. **R7 的调色口径**（收到消息区分度低，实测 1.214:1 / 浅色 1.037:1）：①只改气泡底色与描边 / ②拉开页面底与卡片底 / ③引入第三层色做三档分明 / ④维持现状。**四档都会偏离设计稿 `mockup-b`，需先判定是"实现没照做"还是"设计稿本身不足"。**（§1.6）
10. **R8 的"刷新"具体指什么**：已在 K90 截图上坐实存在（§1.7），但 COL-AL10 注入 4 条后仍未复现。需要你补一句触发路径（切 Tab / 退出重进 / 下拉 / 收到新消息时 / 锁屏后回来），才能定点复现。**R8 与 R2 是两种不同机制（前者是气泡背景比内容小、后者是正文容器自己裁），建议分开任务。**
11. **R2 与 R1 是否合并**：R2 是硬缺陷（切在字形中间），R1 是可发现性（无提示）——建议同一任务内先修 R2 再定 R1 的形态（§1.3 修法方向：按真实行盒 `getLineBottom(n)` 取整）。
12. **R9 是否修**：H1 标题下那条 `#56595F` 横线属设计稿未定义元素；修法需先 javap 确认它出自 Markwon 的哪个默认值（§1.8）。
13. **注入授权与后续**：本轮已按授权注入 4 条（§1.9）。如需更多用例（把会话撑到触发 RecyclerView 复用以复现 R8、验 B3 进程重启残留），请再确认条数。
14. **设备现状**：COL-AL10 本地库新增 4 条 `notice/test` 消息（未读、未弹通知），设备连接配置**未改动**；如需清理可在设置页「清空全部消息」或单删。
15. **R10a 的修法取向**：**[用户口径 2026-09-25：「可以上移看看」]** 原列两案 —— (a) 上移到**详情页头部**（与右侧「详情」并排/竖排）；(b) 保留卡片底部但保证首屏可见（需给正文加高度上限，会与"详情页不折叠"冲突）。
    ✅ **实现落点 = 卡片内、主题行之下、正文之前（非台账初列的两案）；已请用户目视确认。**
    **用户原话是「可以上移看看」——落点是本计划选的，不是用户裁定。** 回退成本 = 把一个 `TextView` 挪回头部条。真机证据 `r10a-llama-detail-source-firstscreen.png`（不滚动即见「来源 crons · 4 小时前」）。（§1.10；计划 Task 1「落点说明」）
16. **R10b 是否立项 + 兼容口径**：**[用户口径 2026-09-25：「立项一起做」]** 已立项并与 R10a 同批实施。
    ✅ **口径已定：老记录无该字段 ⇒ 客户端归一为 `null`（修正台账初稿的「空串」说法），展示侧落 `-`**；服务端取 `json:"client,omitempty"`。**这是对第 15/16 项初稿「空串」说法的修正。**
    注意这是**跨端**改动、**服务端需先发布**（**本轮未发布**），且**存量补洞行不会被回填**。已用**本地同构链路**（本地 server + `adb reverse`）在真机验收：补洞消息显示「来源 android-e2e」，存量行仍「来源 -」。（§1.10；计划 Task 2/3）
17. **R8 在复现前不要动**：用户无法复述触发动作，只有"复用"方向；建议先加**取证手段**（例如把背景尺寸/内容尺寸记进运行日志）而不是直接改实现。（§1.7）
18. **R11 是否立项 + 修法口径**（2026-09-26 新增，App 主题 ≠ 系统主题时 md 配色混用）：建议 —— **(a) 让 Markwon 按「当前生效」的主题取色**（渲染入口手上就有 `tv.context`），缓存键由 `applicationContext` 的 uiMode 换成**生效 uiMode**；**(b) 同批把 `MarkdownWiringTest#markwonIsRebuiltAfterUiModeChange` 那条假信心守卫换成能表达"App 覆盖 ≠ 系统"的守卫**（否则修完仍无回归保护）。Markwon 4.6.2 在 build 时烤色 ⇒ 现实做法是 (a) 而不是"每次重新构建"。**等用户确认后再写 plan。**（§1.11）
    ✅ **已修复（`ec9465d`）**：按建议 (a)+(b) 落地 —— `ui/Markdown.kt` 改取**调用方 Context 的生效配置**（`createConfigurationContext`）并用**生效 `uiMode`** 作缓存键；**假信心守卫 `markwonIsRebuiltAfterUiModeChange` 已被删除**，由 `MarkdownWiringTest#markdownColorsFollowTheCallersEffectiveThemeNotTheApplicationContext` 取代（旧守卫用 `RuntimeEnvironment.setQualifiers` 只覆盖**系统主题驱动**的 application 配置路径 —— 该路径在旧实现下本来就会重建 ⇒ 它恒绿；它**看不见**真正的缺陷：AppCompat 的 in-app 夜间覆盖只改 **Activity** 资源、不改 application 配置）。真机 A/B 双向复测见 §1.11 的 ✅ 块。

## 4. 未验证项（如实标注）

| 项 | 状态 |
|---|---|
| B1 在 Android 15+ 真机/模拟器上的实际复现 | **已实测复现（2026-09-27，API 36 模拟器；缩短预算到 30s 的等价实验）**：崩溃 `ForegroundServiceDidNotStopInTimeException` → alarm 重拉 → `ForegroundServiceStartNotAllowedException: Time limit already exhausted…` → `exit-info reason=4 (APP CRASH)`（详见 §2.1）。**仍未验证**：K90（Android 16）上是否真的用满 6h 预算（其导出日志**未见**该崩溃特征）。缩短超时的开关：`device_config put activity_manager data_sync_fgs_timeout_duration <ms>` **实测可用**（键名一手证实），但**必须先** `device_config set_sync_disabled_for_tests persistent`，否则覆盖值会被 DeviceConfig 同步刷掉（实测丢失过一次） |
| B2 在 Android 15+ 上的实际复现 | **已实证（2026-09-27，API 36 模拟器 + 真重启）**：`ForegroundServiceStartNotAllowedException: FGS type dataSync not allowed to start from BOOT_COMPLETED!` @ `NoticeService.kt:66`，系统弹崩溃框、AM 重试再崩一次（详见 §2.2）。**仍未验证**：换 `remoteMessaging`/`specialUse` 后是否真的能开机自启（需在实现后重跑同一实验） |
| B3 进程重启后通知残留 | **未实测**（代码级推断，见 2.3 的边界说明） |
| R2 折叠切口落在字形中间 | **单一文本段已修**（最终 build 复验：正文 TextView 高 362 = 74 + 4×72，第 5 行字形完整，见 §1.3）；**含资源 URL 的多段路径仍未修、未验证** |
| `remoteMessaging` / `specialUse` 是否真能豁免 BOOT_COMPLETED 限制 | **未验证**（仅依据官方对 dataSync 的显式限制 + 对这两类未列限制） |
| 通知在 Android 15+ 上「通知渠道/权限」与 `POST_NOTIFICATIONS` 的交互 | **未验证**（本机 API 29 无该权限模型） |
| R6 行距偏差在其他机型/字体上的表现 | 本机（COL-AL10 / density 3.0 / fontScale 1.15）**修复后实测 72px**（目标 72.45px；`lines == 2` 与 ≥3 行同值，见 §1.5 R6-fix3）。em 比值与屏幕密度无关，但**与字体度量绑定**；其他 ROM 的默认字体不同则自然行高 `L` 不同 ⇒ `applyLineHeightCorrection()` 会按**基线差**重新收敛，但**未在其他设备复测** |
| **R8 消息超出卡片边框** | **用户截图已坐实存在**（K90 / 浅色 / Android 16：气泡背景比内容矮 ≈180px，meta 整个在框外，§1.7）；**COL-AL10 注入后仍未复现**（滚动 ×6 / 切过滤 / 切组织方式 / 冷启动连抓 8 帧 / 会话首帧 4 帧 / 未读强调卡，均无命中）⇒ **触发条件未知** |
| **R8 的"实绘比 `layout bounds` 短"在 COL-AL10 上的小尺度命中** | **2026-09-26 首次观测到**（会话详情气泡 #1：背景实绘比自身 `layout bounds` 短 20px，bounds `[36,288][986,854]`、实绘到 `y≈833`；仅会话详情、未见于卡片列表，见 §1.7 追补）。**与 R1 遮罩无关**（仅把 `applyToBody(body, collapsed, …)` 改成 `applyToBody(body, false, …)` 的单变量变体里同样复现，变体 sha256 `a59f4cd2…`，未入库已还原）；**根因未查明**，与 K90 ≈180px 是否同一机制未知。**取证盲区**：`uiautomator` bounds 与实绘不一致 ⇒ dump bounds 不能直接当视觉判据 |
| R9 标题下横线的来源 | **未查**（实测线色 `#56595F`、整宽、厚约 2px；未 javap 反查 Markwon 默认值，见 §1.8） |
| **R11 md 配色混用** | **双向已实测**（§1.11：A 态 1.16:1 / B 态 1.05:1，同机对照态 12.25:1 正常，均为像素级直方图），**且已在 1.1.1 构建上双向复测通过**（A 态 14.19:1 / B 态 11.69:1，均由 token 计算，见 §1.11 的 ✅ 块）。**仍未验证**：① K90（Android 16 / 浅色）未连接，未在该机复现（用户最初的深色反馈很可能来自该机或本机的 A 态，未逐台核对）；② "AppCompat 只覆盖 Activity 资源、`applicationContext` 只跟随系统"仅在 **API 29 + AppCompat 1.7.0** 实测，其他 ROM/版本未验证；③ **已覆盖 code/引用/列表/链接；未单独实测：代码块、分隔线**（"链接"是唯一没有设备像素的一项 —— m3 正文不含链接，其 5.83:1 为**由 token 计算**值） |
| **R1 折叠提示** | 现状**已实测对照**（§1.2.1：气泡=无、卡片=38dp 遮罩但弱、会话行=「…」，均在 `1.1.0`）。**已修并已在 `1.1.1` 上实测**（`8ccb27d`：两个列表统一 38dp 遮罩，气泡载体 = 正文 `foreground`；气泡同位置差分带外与"仅去掉遮罩"的变体逐像素一致；**卡片正文与 38dp 遮罩带逐像素一致（n=0，最大通道差 0）**，全屏其余差异来自状态栏时钟与两处 meta 行的字形漂移（`y[461..490)`/`y[1668..1697)`，同一 build 的不同进程亦会漂移，单像素最大差 148）—— 见 §1.2.1 的 ✅ 块）。**仍未验证**：① K90 等其它机型未复测（本机 COL-AL10 已实测）；② 「多段（含资源 URL）路径」的折叠截断本身仍未修（**仅单段已修**），提示与截断需一并考虑 |
| **折叠判据是近似**（`shouldCollapse` = `\n ≥ 5 \|\| length > 200`）⇒ "200+ 字符但不足 5 行"的消息**会显示遮罩却不真正截断** | **本轮未修**（判据不动）；**本轮未构造该形态的用例** ⇒ **未验证**是否真实命中（本轮无注入授权、未注入任何消息；库里既有消息未逐条核对其字符数/渲染行数） |
| **R10a 来源行"默认不可见"在其他机型/字号下的表现** | 本机实测：正文超一屏即把 `detailMimeMeta` 推出首屏（§1.10）。**已修**（上移到正文之前，最终 build 不滚动即可见）且**与其他机型/字号无关**（判据是视图次序，不是坐标）；**仍未在其他机型/字号复测** |
| **R10b 补洞丢 `client` 的覆盖范围** | 已实证：`/messages` 响应无 `client` 字段、`HistoryMessage` 无该字段、补洞入库的消息显示「来源 -」。**已用本地同构链路验明**（§1.10 R10b）：新补洞消息带出「来源 android-e2e」；**存量补洞行不会被回填**（去重按 `topic\|content` 指纹跳过已存在行），实测仍显示「来源 -」。**仍未验证**：① 线上服务端尚未发布 ⇒ **公网端到端未验证**（本轮发布已排除）；② 设备库里受影响的存量行数未统计 |
| R7 的"消息之间"区分度是否单指相邻气泡之间 | 采样的"气泡 vs 页面底"即相邻气泡之间的可见底色；**用户原话里的"之间"是否另有所指未确认** |
| **R12 后台被杀 → 断联（K90）** | **三段机制**：① 的 `onCreate` 11 次 / `onDestroy` 0 次、② 的空档数字**均来自用户导出日志的转述（未入库、不可从磁盘核对）**；其中"被系统强杀"是**推断**（`onCreate 有 / onDestroy 无` 这条签名**不判别**——E1c 的崩溃路径同样满足），不排除崩溃/AM 重启。**团队本轮另有两件观测**：深 Doze 下 5min 请求**实测单次推迟 +240s**、"周期 ≈9min"**按挂起 alarm 的 `expectedWhenElapsed` 推算**（真机）、`dataSync` 超时与 `BOOT_COMPLETED` 两条崩溃路径（API 36 模拟器，见 §2.1/§2.2）。**"离线积压不弹通知"为代码确定**（`!isForeground` 门控 `NoticeRepository.kt:97-98` + ON_START 先置前台并 `clearMessage` `NoticeService.kt:49-53`）。**仍未验证**：① K90 进程被终止的**原因**（`dumpsys activity exit-info` 未取）；② 精确闹钟权限（`cmd appops get … SCHEDULE_EXACT_ALARM` 未取）；③ App Standby 桶（`am get-standby-bucket` 未取）；④ 是否进过 Doze / 在白名单；⑤ 导出日志是否被 `maxChars` 截断。**用户已裁定**：离线积压要"汇总提示"（形态待 plan）。**2026-09-27 实现轮更新**：修法已落地（FGS 类型换 `remoteMessaging` + `FgsStartGuard` 启动兜底 + JobScheduler 第二路径/RECONNECTING 兜底 + 回前台自愈 + 积压汇总 + 打点），新回归基线 **389 例 / 59 suite / 0 失败**（宿主侧实测）；**仍未验证**：① K90 进程被终止的真因（"被强杀"只是推断，三段数字来自未入库的用户日志转述）；② 换 `remoteMessaging` 后 HyperOS 上是否仍会被杀；③ 修复后的 API 36 行为（6h 预算是否真规避、`BOOT_COMPLETED` 是否真不崩）—— **已在 `api36x` 模拟器重跑并实测无崩溃**（缩短预算 30s + 真重启，见 §1.12.1 矩阵行 1/2；**真机 6h 仍未跑**）；④ 深 Doze 只实测单次推迟 **+240s**，"周期 ≈9min"为按挂起 alarm 推算；⑤ 精确闹钟授权后的节奏**未验证**；⑥ 双设备验收矩阵（§1.12.1）**已由控制器执行**（真机 COL-AL10 + 模拟器 API 36；其中行 6/8 仍"未验证"，行 1/4/7 部分可逐字核对）。详见 §1.12.1 |
