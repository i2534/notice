# Notice Android UI 视觉对齐实现计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 把 `feat/android-ui` 的真机界面（当前是默认 Android 控件外观）对齐到设计稿 `docs/superpowers/design/notice-android-ui-mockup-b.html` 的视觉规范（圆角卡片、气泡、主题蓝、徽标、精致间距/字体），使 UI 与设计图一致。

**Architecture:** 纯视觉打磨，无功能/数据流改动。以设计稿 CSS 提取出的视觉规范为准，逐组件改造布局 XML + 资源 + adapter 的视觉绑定。保留既有功能逻辑（组织切换/过滤/发送/路由），只换"皮"。

**Tech Stack:** View(RecyclerView/LinearLayout/自定义 drawable)、AppCompat Material 主题、`bg_msg_card`/`bg_fade` 已有 drawable、Markwon 已接入。不引入新依赖。

**Spec:** `docs/superpowers/specs/2026-09-07-notice-android-ui-design.md`(视觉部分以 mockup-b.html 为权威)

## Global Constraints

- **目标设计规范**(来自 mockup-b.html CSS,±5% 容差):
  - 语义色: `colorPrimary=#1565C0` / `surface=#FFFFFF` / `onSurface=#1C1F26` / `textSecondary=#6B7280`(深色 values-night 覆盖: `#5AA7F0`/`#1A1D24`/`#E6E9EF`/`#9AA4AF`);`bubbleMe=#E3F0FF`/`bubbleThem=#F7F8FA`(深色 `#173A5C`/`#232733`);`green=#16A34A`;`unread=#1565C0`。
  - **卡片圆角 14dp**,消息卡片 `bg_msg_card`(白底/圆角/描边 textSecondary 1dp);**气泡圆角 14dp+**;未读卡左缘 3dp 竖条(unread)、本机卡左缘 3dp 绿(self)。
  - **顶栏**: logo(圆角 8dp **蓝渐变**方块 `<gradient>` angle=135 `#1565C0→#1E88E5`)——Android shape drawable 的 `<gradient>`+`<corners>` 完全支持, 勿降级纯色; + 标题 16sp bold;连接徽标(圆角 12dp chip, 绿点 7dp + "已连接" **colorGreen** 文字);未读角标(蓝底白字 **高 20dp 圆角 10dp** 胶囊)。
  - 列表: 会话条目(头像 44dp 圆角 12dp + topic 15sp bold + 摘要 12.5sp 灰 + 右侧时间 11sp + 未读数字角标 18dp 圆角);单列表卡片(标题 14sp bold + meta 11sp 灰 + Markdown body 14sp)。
  - 底部发送栏: 圆角输入框 + 蓝色发送按钮 + 圆角"＋";发送目标行 `/notice` 字风格。
  - 主题切换后所有颜色经语义色变量自动适配深色。
- **不改功能逻辑**: 组织切换/未读过滤/发送/详情路由/气泡对齐 全部保持;只调视觉。
- **Ruling(顶栏组织切换, P5 裁决)**: mockup-b 顶栏无组织切换按钮(组织在设置页分段), 但真机已有顶栏 `会话列表/单列表` 快捷入口。**保留顶栏组织切换, 但做成"分段控件"视觉**(选中 colorPrimary/未选 textSecondary, 圆角), 而非默认灰按钮——既保留便捷切换, 又贴近 mockup 顶栏的轻量感; 设置页仍保留组织分段。顶栏对比 mockup 的差异记录为"保留组织快捷切换(已知增强)"。
- **不新增第三方依赖**;不用 material 组件库现有未引入的东西(material 1.11 已引, 可用 MaterialButton/MaterialCardView/Toolbar/TextInputLayout 等)。
- **编译验证**: Docker `notice-android-rust-builder` 容器 `./gradlew :app:assembleDebug` 通过;真机截图对比设计稿。
- 视觉验收 = 真机截图逐组件贴合上述规范(圆角/颜色/间距/字体);与 mockup-b 对照。

---

### Task V1: 主题与全局背景 + 顶栏视觉化(对比设计稿顶栏)

**Files:**
- Modify: `client/android/app/src/main/res/values/themes.xml`(补充 colorSurface/onSurface/textSecondary/colorPrimaryContainer 等 + 工具栏/窗口背景)
- Modify: `client/android/app/src/main/res/values/colors.xml` + `res/values-night/colors.xml`(补 green/unread/chip/line/avbg 等差缺色)
- Create: `client/android/app/src/main/res/drawable/bg_logo.xml`(蓝渐变圆角 8dp 方块 `#1565C0→#1E88E5` angle 135)
- Modify: `client/android/app/src/main/res/layout/activity_main.xml`(顶栏改视觉化: logo + 标题 + 连接徽标 + 未读角标 + 组织分段 + 设置入口)
- Modify: `client/android/app/src/main/java/com/notice/android/MainActivity.kt`(顶栏组织分段控件色/替换程序化设置入口为布局内置; 观察 connection/unread 更新顶栏徽标)

**Interfaces:**
- Consumes: 现有 `viewModel.organize/connection/unread/filter`;`activity_main.xml` 既有 id(convBtn/flatBtn/stateText/filterAllBtn/filterUnreadBtn/listView/composer/addBtn/targetRow/contentInput/sendBtn/attachTray/conversationDetail)。
- Produces: 顶栏视觉(logo/标题/连接徽标/未读角标);`updateOrganizeButtons`/`updateFilterButtons` 用主题色而非默认;`updateStateText` 驱动顶栏徽标。

- [ ] **Step 1: 配色补齐** — `colors.xml`/`values-night` 确保有: `colorPrimary`/`surface`/`onSurface`/`textSecondary`/`bubbleMe`/`bubbleThem`/`colorGreen`(浅#16A34A/深#2EBD63)/`colorUnread`(=colorPrimary)/`colorChip`(浅#EEF2F7/深#242833)/`colorLine`(浅#E6E9EE/深#2A2E37)/`colorAvbg`(浅#EEF2F7/深#242833)/`colorPanel`(浅#F2F4F7/深#14161C——列表区背景, S6)。色值严格用 mockup 值。
- [ ] **Step 2: themes.xml** — `Theme.NoticeSpike` 加 `colorSurface`/`colorOnSurface`/`colorPrimaryVariant`/`android:windowBackground=@color/surface`,确保默认窗口背景/控件色走语义色。
- [ ] **Step 3: 顶栏重做** — `activity_main.xml` 顶栏 `LinearLayout` 改为视觉版:
  - 左: logo(`bg_logo.xml` **蓝渐变圆角 8dp 方块 30dp** + 白色"N"字)+ 标题 "Notice"(16sp bold onSurface)
  - 中: 连接徽标(圆角 12dp chip `colorChip` 底, 内 7dp 绿点 + "已连接" **colorGreen** 文字)
  - 右: 未读角标(蓝底白字 **高 20dp 圆角 10dp** 胶囊) + 设置入口(⚙️ 圆角)
  - **组织切换区**: 顶栏保留 `会话列表/单列表` 作为**分段控件**(选中 `colorPrimary` 文字, 未选 `textSecondary`), 而非默认灰按钮——保留便捷切换入口, 视觉做成分段(圆角/主题色)。**同步** `updateOrganizeButtons` 用 `colorPrimary`/`textSecondary`; 移除程序化"设置"按钮(改布局内置)。
  - **保留 `stateText`**(id 存在)供 `updateStateText` 驱动, 但将其并入顶栏/列表区(避免与连接徽标重复大段文字; 若保留则小字集成)。
- [ ] **Step 4: MainActivity 绑定** — 顶栏徽标观察 `connection`/`unread` 更新(保留 `stateText` id + `updateStateText`);`updateOrganizeButtons`/`updateFilterButtons` 选用 colorPrimary/textSecondary 文字色;**移除程序化追加"设置"按钮**(约 203-207 行 `Button(this)` + `(convBtn.parent as LinearLayout).addView(...)`, 改由布局内置), 同步删对应代码。
- [ ] **Step 5: 编译 + 截图** — 容器 `assembleDebug`,安装后截主界面图,与 mockup-b 顶栏对照。
- [ ] **Step 6: 提交**

```bash
git add app/src/main/res/values/themes.xml app/src/main/res/values/colors.xml \
        app/src/main/res/values-night/colors.xml app/src/main/res/drawable/bg_logo.xml \
        app/src/main/res/layout/activity_main.xml \
        app/src/main/java/com/notice/android/MainActivity.kt
git commit -m "feat(android): UI 视觉对齐 V1——主题配色/顶栏(logo/标题/连接/未读徽标/组织分段)"
```

---

### Task V2: 会话列表条目视觉(对比设计稿 .conv —— **分隔线列表,非卡片**)

**Files:**
- Modify: `client/android/app/src/main/res/layout/item_session.xml`(分隔线列表条目——**去卡片背景**, `@color/surface` 底 + 底部分隔线; 头像 44dp 圆角 12dp + topic 15sp bold + 摘要 12.5sp 灰 + 右侧时间 11sp + 未读数字角标)
- Modify: `client/android/app/src/main/java/com/notice/android/ui/SessionListAdapter.kt`(绑定头像首字符/未读数字角标)
- Modify: `client/android/app/src/main/res/drawable/`(新建 `bg_avatar.xml`(圆角12dp 灰底 `colorAvbg`)、`bg_unread_badge.xml`(18dp 圆胶囊 蓝底)、`bg_divider.xml`(条目底部 1dp 分隔线, fill `colorLine`))
- Modify: `client/android/app/src/main/res/values/colors.xml`+(night: 补 `colorAvbg`(浅#EEF2F7/深#242833))

**Interfaces:**
- Consumes: `SessionItem(topic,title,content,timestamp,hasUnread)`;现有 `sessionListAdapter.submit`。
- Produces: 会话条目(分隔线列表): 44dp 圆角头像 + topic 15sp bold + 摘要 12.5sp 一行省略 + 右侧时间 11sp 灰 + 未读数字角标(18dp 圆胶囊 蓝底, hidden 当 0);**条目间用分隔线而非每行卡片圆角**(设计稿 `.conv` 白底+`border-bottom`)。

- [ ] **Step 1: bg_avatar.xml** — 圆角 12dp 纯色 `@color/colorAvbg`。
- [ ] **Step 2: bg_unread_badge.xml** — 圆角胶囊(高 18dp, 圆角 9dp)蓝底 `@color/colorPrimary`。
- [ ] **Step 3: colors 补 colorAvbg**(浅/深; 若 V1 已定义可跳过)。
- [ ] **Step 4: item_session.xml 重做** — 分隔线列表条目:`LinearLayout` 根 **`@color/surface`** 底(勿写死 white, 保证深色适配)+ 条目**底部 1dp 分隔线 `@color/colorLine` 的 View**(勿用 RecyclerView `android:divider`——那是 ListView 属性, RecyclerView 不支持);内部: 左 44dp 头像(圆角), 中(topic bold + 摘要单行省略), 右(时间 11sp 灰 + 未读数字角标)。**去掉当前 `bg_msg_card` 卡片背景**。
- [ ] **Step 5: SessionListAdapter 绑定** — `onBindViewHolder` 设头像首字符(topic 首字)、未读数字角标(hidden 当 0)、时间格式(非 epoch)。
- [ ] **Step 6: 编译 + 截图** — 容器 assembleDebug,截主界面(会话式),与 mockup-b 会话列表对照(应见 surface 底分隔线列表 + 头像 + 未读角标, 非圆角卡片)。
- [ ] **Step 7: 提交**

```bash
git add app/src/main/res/layout/item_session.xml app/src/main/java/com/notice/android/ui/SessionListAdapter.kt \
        app/src/main/res/drawable/bg_avatar.xml app/src/main/res/drawable/bg_unread_badge.xml \
        app/src/main/res/values/colors.xml app/src/main/res/values-night/colors.xml
git commit -m "feat(android): UI 视觉对齐 V2——会话列表分隔线条目(头像/摘要/未读角标, 非卡片)"
```

---

### Task V3: 单列表消息卡片视觉(对比设计稿 .msgf)

**Files:**
- Modify: `client/android/app/src/main/res/layout/item_message.xml`(卡片圆角 14dp + 描边; 有 title 时 bold, 未读左缘蓝竖条, 本机左缘绿竖条)
- Modify: `client/android/app/src/main/java/com/notice/android/ui/list/MessageItemView.kt`(设 unread/self 左缘竖条 + 圆角; meta 用分隔/灰字)
- Modify: `client/android/app/src/main/res/drawable/`(新建本机/未读左缘竖条 drawable, 可选)

**Interfaces:**
- Consumes: `MessageItemView.bind(m, showFade)`;`MessageAdapter`。
- Produces: 消息卡片视觉(圆角 14dp + 未读蓝左缘 3dp + 本机绿左缘 3dp; title bold 若存在; meta 灰字; Markdown body)。

- [ ] **Step 1: 卡片背景** — `bg_msg_card.xml` 当前描边用 `@color/textSecondary`(#6B7280, 偏深)——不符设计稿 `.msgf` 的 `1px solid var(--line)`(#E6E9EE)。**改为 `@color/colorLine`**(浅#E6E9EE/深#2A2E37, V1 已定义)。圆角 14dp 不变。为"未读/本机"加载左缘竖条 drawable(浅色: 未读 `colorUnread`, self `colorGreen`; 深色适配)。
- [ ] **Step 2: MessageItemView.bind** — 当 `m.isOutgoing` 设 self 左缘绿竖条;当未读(`m.isRead=false` 且 `!m.isOutgoing`)设 unread 蓝竖条;主题色。**并给 self 卡片加"已发送"绿色小 badge**(设计稿 `.msgf .badge` 绿底白字 10sp 圆角, mockup-b.html:50; 复用 V4 badge 思路)。
- [ ] **Step 3: item_message.xml** — 保证 title(body 前)仅在非空时显示(auto), meta 灰字, 卡片 padding 12dp, 圆角视觉。
- [ ] **Step 4: 编译 + 截图** — 容器 assembleDebug,截主界面(单列表)与 mockup-b 对照。
- [ ] **Step 5: 提交**

```bash
git add app/src/main/res/layout/item_message.xml app/src/main/java/com/notice/android/ui/list/MessageItemView.kt \
        app/src/main/res/drawable/bg_msg_unread.xml app/src/main/res/drawable/bg_msg_self.xml
git commit -m "feat(android): UI 视觉对齐 V3——单列表消息卡片(圆角/未读竖条/本机竖条)"
```

---

### Task V4: 会话详情气泡视觉(对比设计稿 .msg/.msg.me)

**Files:**
- Modify: `client/android/app/src/main/res/layout/item_bubble.xml`(气泡圆角 14dp + maxWidth 上限 + 标题/正文/时间间距)
- Modify: `client/android/app/src/main/java/com/notice/android/ui/ConversationAdapter.kt`(气泡圆角已在; 补 maxWidth + 标题/badge 视觉: 收到标"系统"badge、本机标"已发送")

**Interfaces:**
- Consumes: `ConversationAdapter`(bubbleMeBg/bubbleThemBg);`item_bubble.xml`。
- Produces: 会话详情气泡视觉(本机右蓝泡/收到左灰泡; 圆角 14dp; maxWidth ~80%; 小字时间; 收到显示"系统"/本机"已发送"小 badge)。

- [ ] **Step 1: 气泡视觉** — `item_bubble.xml` 气泡容器 `wrap_content` + `maxWidth`=**88%** 屏宽(S1, 设计稿 `.msg{max-width:88%}`, `mockup-b.html:78`);`bubbleTitle`/`bubbleBody`/`bubbleMeta` 间距(4dp);正文行高 1.5(`lineSpacingMultiplier`);**补气泡 1px 描边**(S2, 设计稿 `--bub0border`#E2E5EA / me `--bub1border`#C5DCF7, 深色 #2B303B/#24547F)`GradientDrawable` 圆角 14dp + `stroke 1dp`。
- [ ] **Step 2: ConversationAdapter** — 气泡圆角 14dp + 描边(S2);收到/本机 badge(收到"系统"/本机"已发送"小圆角 badge);`bubbleMe`/`bubbleThem` 色;maxWidth 88%。
- [ ] **Step 2b: 会话详情头部视图**(S11) — `view_conversation_detail.xml` 返回条 `detailBack`/`detailTitle`/`detailMeta` 视觉对齐设计稿 `.dhead`(圆角 back 8dp + topic 15sp bold + "已连接" meta 11sp), 用 `bg_msg_card`(圆角)或分隔线。
- [ ] **Step 3: 编译 + 截图** — 容器 assembleDebug,截会话详情(气泡 + 头部)与 mockup-b 对照。
- [ ] **Step 4: 提交**

```bash
git add app/src/main/res/layout/item_bubble.xml app/src/main/res/layout/view_conversation_detail.xml \
        app/src/main/java/com/notice/android/ui/ConversationAdapter.kt
git commit -m "feat(android): UI 视觉对齐 V4——会话气泡(maxWidth 88%/描边/badge)+ 会话详情头部"
```

---

### Task V5: 底部发送栏视觉(对比设计稿 .composer/.sendto/.tray)

**Files:**
- Modify: `client/android/app/src/main/res/layout/activity_main.xml`(发送栏圆角输入框/蓝色发送/圆角"＋"/发送目标行)
- Modify: `client/android/app/src/main/res/drawable/`(`bg_send_input.xml` 圆角输入框, `bg_send_btn.xml` 蓝按钮)
- Modify: `client/android/app/src/main/java/com/notice/android/MainActivity.kt`(发送按钮文字色/目标行视觉)
- Modify: `client/android/app/src/main/java/com/notice/android/ui/SendToPicker.kt`(下拉用 Material/主题色, 可选)

**Interfaces:**
- Consumes: 发送栏 id(addBtn/targetRow/contentInput/sendBtn/attachTray);`SendToPicker`。
- Produces: 圆角输入框(灰底圆角)+ 蓝色发送按钮(白字圆角)+ 圆角"＋"按钮 + "发送到: xxx" 目标行(primary 色)。

- [ ] **Step 1: 发送输入框** — `bg_send_input.xml`(圆角 ~20dp, 灰底 fill);`contentInput` 用它 + hint 灰字 + 无默认边框。
- [ ] **Step 2: 发送按钮** — `bg_send_btn.xml`(圆角 20dp 蓝底 colorPrimary);`sendBtn` 用它 + 白字 + 无默认背景。
- [ ] **Step 3: ＋按钮 + targetRow** — `addBtn` 圆角(圆/20dp 圆角)色块;**`targetRow` 改为独立整行**(S9, 设计稿 sendto 是发送栏上方独立行 `发送到: <cur> ▾`, 非 composer 行内)——`activity_main.xml` 把 `targetRow` 移到 composer 上方独立行, 文字 colorPrimary + "▾" 提示;视觉圆角/主题色。
- [ ] **Step 4: attachTray 视觉** — 灰底圆角托盘, 三项 icon+标签(mockup: 文件/录音/图片)。
- [ ] **Step 5: 编译 + 截图** — vs mockup 发送栏对照。
- [ ] **Step 6: 提交**

```bash
git add app/src/main/res/layout/activity_main.xml app/src/main/res/drawable/bg_send_input.xml \
        app/src/main/res/drawable/bg_send_btn.xml app/src/main/java/com/notice/android/MainActivity.kt
git commit -m "feat(android): UI 视觉对齐 V5——底部发送栏(圆角输入/蓝色发送/圆角＋/目标行独立)"
```

---

### Task V6: 设置页 + 消息详情页视觉(对比设计稿 §设置/详情)

**Files:**
- Modify: `client/android/app/src/main/java/com/notice/android/MainActivity.kt`(设置页程序化 UI → 用主题色/卡片式分组; 连接输入框/按钮视觉)
- Modify: `client/android/app/src/main/java/com/notice/android/ui/SettingsAdapter.kt`(分段控件/行视觉)
- Modify: `client/android/app/src/main/java/com/notice/android/ui/MessageDetailFragment.kt` + `res/layout/fragment_message_detail.xml`(详情页视觉: 圆角卡片/元信息/回复栏对齐发送栏)

**Interfaces:**
- Consumes: 设置页分组(显示/连接/通知/设备);`MessageDetailFragment`。
- Produces: 设置页卡片化分组(圆角卡片) + 分段控件视觉; 消息详情页(完整 Markdown + 元信息 + 回复栏对齐发送栏)。

- [ ] **Step 1: 设置页** — MainActivity 程序化 UI 用 `bg_msg_card` 圆角卡片分组; `sectionTitle`/`infoText`/`labeledEdit` 用语义色; 按钮圆角; 分段控件(组织/主题)用主题色选中态。
- [ ] **Step 2: SettingsAdapter** — 行视觉(圆角/分隔/icon), 清空消息二次确认 AlertDialog 用 AppCompat。
- [ ] **Step 3: 详情页** — fragment_message_detail.xml 圆角卡片进度/元信息; 回复栏对齐发送栏(Task V5); 标题/元信息语义色。
- [ ] **Step 4: 编译 + 截图** — 截设置页/详情页 vs mockup 对照。
- [ ] **Step 5: 提交**

```bash
git add app/src/main/java/com/notice/android/MainActivity.kt app/src/main/java/com/notice/android/ui/SettingsAdapter.kt \
        app/src/main/java/com/notice/android/ui/MessageDetailFragment.kt app/src/main/res/layout/fragment_message_detail.xml
git commit -m "feat(android): UI 视觉对齐 V6——设置页/详情页卡片化"
```

---

### Task V7: 全局间距/字体打磨 + 真机终审

**Files:**
- Modify: 前述所有布局(统一间距/字号/主题色), 以及 `item_session.xml`/`item_message.xml`/`item_bubble.xml` 的 margin/gap 一致性。
- (可选) `res/values/dimens.xml` 统一定义 8/12/16dp 间距; `styles.xml` 定义通用 TextView/Button style。

**Interfaces:**
- Produces: 全局一致的间距/字号/主题色; 真机终审截图。

- [ ] **Step 1: dimens** — 定义 `spacing_s/xs/m/l/xl`(4/8/12/16/20dp)、`radius_md=14dp` 等, 布局引用。
- [ ] **Step 2: 间距/字号统一** — 全布局用 dimens + 语义色; 会话/单列/气泡/发送栏/顶栏 间距一致。
- [ ] **Step 3: 真机终审** — 容器 assembleDebug 装真机, 截图会话/单列/详情/设置/详情页, 逐屏对照 mockup-b; 记录残余差异(如渐变 logo、字体渲染差异)。
- [ ] **Step 4: 提交**

```bash
git add app/src/main/res/values/dimens.xml app/src/main/res/layout/ app/src/main/res/drawable/
git commit -m "feat(android): UI 视觉对齐 V7——全局间距/字号/真机终审"
```

---

## Self-Review

**1. 设计规范覆盖(对照 mockup-b):**
- 顶栏(logo 渐变/标题/连接徽标/未读角标/组织分段/设置) → V1
- 会话列表条目(分隔线/头像/摘要/未读角标) → V2
- 单列表消息卡片(圆角/未读竖条/本机竖条/已发送 badge) → V3
- 会话气泡(本机右蓝/收到左灰/圆角+描边/maxWidth 88%/会话详情头部) → V4
- 底部发送栏(圆角输入/蓝发送/圆角＋/targetRow 独立行) → V5
- 设置页/详情页卡片化 → V6
- 全局间距/字号/colorPanel 列表背景 → V7

**2. Placeholder scan:** 无 TBD;每步含明确视觉动作/资源。避免"类似 Task"泛化。

**3. 类型/资源一致性:**
- 新增 drawable: `bg_logo.xml`(V1)/`bg_avatar.xml`/`bg_unread_badge.xml`/`bg_divider.xml`(V2)/`bg_msg_unread.xml`/`bg_msg_self.xml`(V3)/`bg_send_input.xml`/`bg_send_btn.xml`(V5) — 各 Task 定义, 后续消费。
- 色值: `colorPrimary/surface/onSurface/textSecondary/bubbleMe/bubbleThem/colorGreen/colorUnread/colorChip/colorLine/colorAvbg/colorPanel` — V1 定义, 各 Task 消费; values-night 同步。
- 布局 id(convBtn/flatBtn/stateText/filterAllBtn/filterUnreadBtn/listView/composer/addBtn/targetRow/contentInput/sendBtn/attachTray/conversationDetail)—— 保持与 MainActivity findViewById 一致。
- MainActivity 程序化"设置"按钮(MainActivity.kt:201-208 `Button(this)`+`addView`)—— V1 改为布局内置, 同步删。
- `bg_msg_card.xml` 描边 `textSecondary`→`colorLine`(P1), 影响 V3/V6 卡片。

**4. 两阶段审核(P1-P6 真问题全部修复):**
- P1 bg_msg_card 描边→colorLine(设计稿 --line)已修。
- P2 RecyclerView 不支持 android:divider(备选已删, 用条目内 1dp View)已修。
- P3 会话条目白底→@color/surface(深色适配)已修。
- P4 self 卡片补"已发送"绿 badge 已加。
- P5 顶栏组织切换保留但做分段控件(Ruling 记录, 既保留便捷切换又贴近 mockup; 设置页仍有组织分段)。
- P6 logo 用 Android `<gradient>`+`<corners>`(非纯色降级)已修。
- 另采纳 S1(maxWidth 88%)/S2(气泡描边)/S3(徽标 colorGreen)/S4(圆角 10dp 措辞)/S6(colorPanel)/S9(targetRow 独立行)/S11(会话详情头部)。

自洽。执行后真机逐屏对照 mockup-b。

**Plan complete and saved to `docs/superpowers/plans/2026-09-07-notice-android-ui-visual.md`.**

7 个视觉任务(V1-V7), 按组件维度拆分、各自可独立验证、真机截图对照设计稿。请选执行方式:
1. **Subagent-Driven(推荐)** — 每任务派 subagent 实现 + 视觉审核, 真机截图对比;
2. **Inline Execution** — 本 session 顺序执行, 批截图对比;
3. 或你指定优先级(如先做顶栏/列表两个影响最大的)。

另外: 这份视觉补强是**独立新分支**还是继续在 `feat/android-ui`? 若继续, 我会在 master 合并前把之前 UI 未 push 的部分一起处理。你的选择?