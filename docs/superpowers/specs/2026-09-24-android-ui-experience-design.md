# Notice Android 客户端 — UI 体验优化设计 — inner-source

- 日期:2026-09-24
- 状态:**U1–U7 已实现、逐个评审并提交到 `feat/android-ui-experience`;U8 不在本计划内(另立)**。收尾回归见 §8/§9(Task 8,HEAD `1a9d17b` 之后)。
  - 落地提交:U2 `161ebb6`、U3 `3221daf`(+修复 `4bca1d3`)、U5-P2 `44e0afe`+`656dd49`、U6 `b9f9dc0`(+修复 `7b5e962`)、U7 `a8c32bd`(+修复 `8a6d9fc`)、U4 `1a9d17b`;计划修正 `f106148`。
- 关联:
  - 既有 UI 规格 `docs/superpowers/specs/2026-09-07-notice-android-ui-design.md`(本文在其之上做体验层增补)
  - 二次调整 `docs/superpowers/plans/2026-09-20-notice-android-ui-second-pass.md`
  - 既定护栏 `client/AGENTS.md`(§11 宿主层补充约束)
  - 草图为设计依据的可视化证据:`docs/superpowers/design/2026-09-24-zhiliao-icon-sketch.html`、`2026-09-24-u7-composer-sketch-v2.html`
- 决策方式:**用户在 2026-09-24 的会话中逐条拍板**;本文只记录裁定与可执行要求,不重新论证方向

## 0. 决策台账(逐字)

| # | 事项 | 用户原话/裁定 | 状态 |
|---|---|---|---|
| U1 | App 名与顶栏标题 | 「app的名字和标题都改成中文」→ 选项定为 **知了**;图标「9张的右上我觉得挺好, 但主内容偏小」→ 主体放大档位定为 **78%**;品牌符号 **方案 1(蝉+声波)**;前景层 **接,A(矢量重画)**。**两阶段审核 H1:首版几何越出安全圆,已按「可见区 72×72 / 圆蒙版 r=36 / 安全圆 r=33」重做** | 已实现 |
| U9 | 图标几何守卫 | 由 H1 触发的定向改进:`IconSafeZoneTest` 断言前景与 monochrome 的绘制点(含描边)⊆ [18,90]² 且到中心距离 ≤ 33 | 已实现 |
| U2 | 设置页文案重复 | 「设置中, 显式中, 会话式/单列表 lable 和 选项重复, 主题也是」→ 裁定 **方案 1:删副标题** | 已实现 |
| U3 | 连接分组说明 | 「连接中, Broker/HTTP既然换行了, 就加点说明」→ 裁定 **方案 A:标签右侧灰字说明 + hint 改示例值**;补充裁定:Token 说明**写出**留空回落 `notice123` | 已实现 |
| U4 | 关于页 | 「缺少了关于, 包含版本号, license, 依赖包声明等」→ 依赖声明裁定 **方案 2:构建期生成** | 已实现 |
| U5 | 返回键失效 | 「消息详情返回的虚拟键在红米K90上不起作用」;复现补充:三键导航返回键、Android 16、**会话式路径需按两次、单列表一次即正确**、**第一次返回屏幕完全不变** | 已实现(P2 统一导航建模) |
| U6 | 图标体系 | 「配置按钮的图标不美观」→ 裁定 **方案 B:图标体系化**;风格判据 **A:Material Symbols Outlined** | 已实现 |
| U7 | 发送栏自动隐藏 | 「发送/回复框要能自动隐藏, 使用的时候展开」→ 范围 **消息详情常驻, 其他地方隐藏**;圆钮样式 **B(灰底蓝图标)**;展开 **不弹键盘(B)**;发送成功 **自动收起(A)** | 已实现 |
| U8 | 与上游脱钩 + Web 品牌统一 | 「彻底脱离和i2534/notice的关系, 虽然那个也是我的项目」;上游**仅用户一个贡献者** ⇒ 无第三方署名义务;边界定为 **范围 A 并入本 spec** 并升级为 **选项 2**(追加 Web 控制台品牌统一);镜像名**不变** | 待实施 |

## 1. 范围与非目标

**范围**:
① Android 宿主 UI/交互层——应用名与品牌图标、设置页信息密度、连接配置说明、关于页、图标体系、发送栏展开收起、返回键行为修复;
② **与上游脱钩(U8)**——对外表述 + server 声明/元数据 + Web 控制台品牌统一 + Android 图标素材去上游构图。

**非目标**:
- 不改内核(`core/`);不改 server 的**业务逻辑/协议/接口**(U8 只动声明、元数据与 Web 品牌字样,文件级清单见 §6);
- 不改镜像名 `ghcr.io/i2534/simple-notice` 及其全部引用;
- 不改历史 `docs/superpowers/**` 与运行产物(`server/logs/*`、`client/android/e2e/artifacts/*`);
- 不动会话头像 `TopicEmoji`(按 topic 映射 emoji,是内容身份标识而非工具图标;纯函数,当前**无测试引用**);
- 不动附件托盘 3 个 emoji(当前 `visibility="gone"`,恢复媒体能力时一并处理);
- 不改 Web 端**代码标识符**(如 `decodeNoticeMqttPayloadIfEncoded` —— 是实现名不是品牌名)。

## 2. 现状基线(均可复核)

| 项 | 事实 | 出处 |
|---|---|---|
| 应用名 | `app_name = 知了`(U1 已改) | `res/values/strings.xml` |
| 顶栏标题 | 引用 `@string/app_name`(U1 已改),原为硬编码 `Notice` | `res/layout/activity_main.xml` |
| 顶栏 Logo | `ImageView` + `ic_logo_cicada`(U1 已改),原为 TextView 字母 `N` | 同上 |
| 启动图标 | 自适应图标;`mipmap-anydpi-v26/{ic_launcher,ic_launcher_round}.xml` 三层(background/foreground/monochrome) | `res/mipmap-anydpi-v26/` |
| SDK | `compileSdk=35` `targetSdk=35` `minSdk=29` | `app/build.gradle.kts` |
| 返回相关依赖 | `androidx.activity:1.8.2`、**`androidx.fragment:1.5.4`**(经 appcompat 1.7.0 传递) | `gradlew :app:dependencies` |
| manifest | **无** `android:enableOnBackInvokedCallback` | `AndroidManifest.xml` |
| 设置页结构 | 单页 + 四个分组卡片:显示 / 连接 / 通知 / 设备;`SectionTitle` + `SettingsAdapter` 行 | `MainActivity.buildSettingsView` |
| 发送区 | 三处同构:主界面 `mainSendBar`、会话详情、消息详情;`托盘 + targetRow + composer` | `activity_main.xml`/`view_conversation_detail.xml`/`fragment_message_detail.xml` |
| 发送栏高度 | 原「按 dimens 纸面实算 ≈98dp」**已被 U7 真机实测取代**:展开态 `mainSendBar` **308px = 102.7dp**(COL-AL10 / 1080×2280 / 480dpi);其中抓手点按容器 32dp(评审 I1 把 4dp 视觉条 + 6dp margin 包进 32dp 容器,较 U7 首版净增 ≈22dp)。收起后只剩 50dp 圆钮 ⇒ 相对展开态净省 ≈52.7dp | Task 8 真机 `uiautomator` bounds 实测 |
| 图标现状 | **17 处**工具图标用 emoji(见 §3 U6 表;含运行日志页 4 处) | `MainActivity.kt`、`res/layout/activity_logs.xml` |
| 版本 | `versionName 1.1.0` / `versionCode 3`(spec 成稿与设备实测时为 1.0.2 / 2;2026-09-25 发布 1.1.0 时升级) | `app/build.gradle.kts` |
| 许可 | MIT,`Copyright (c) 2026 lan`;全仓**仅此一份** LICENSE,**无** THIRD-PARTY 声明 | `LICENSE` |

## 3. 逐项设计

### U1 · 应用名与品牌图标 ✅ 已实现

**裁定**:桌面名与顶栏标题统一为**知了**;品牌符号 = 蝉 + 两侧各 3 条声波弧;主体宽 **78%**;矢量重画(非位图)。

**实现**(已完成):
- `res/drawable/ic_launcher_foreground.xml`:合翅双椭圆 + 宽钝三叶头(含复眼) + 无触角 + 左右各 3 条同心声波弧(半径 24/27.5/31,圆心 = 画布中心 (54,54),弧度 158°–202°,描边 2)。
  - **画布口径(AOSP `AdaptiveIconDrawable` 一手源码,2026-09-24 审核修正)**:`updateLayerBoundsInternal` 把子层放到 1.5× drawable bounds(`DEFAULT_VIEW_PORT_SCALE=2/3`)⇒ **可见区恒为中央 72×72 = [18,90]²**;`updateMaskBoundsInternal` 用 `b.width()/MASK_SIZE(100)` 缩放蒙版 ⇒ **圆形蒙版半径 = 36**(不是画布半宽 54);`SAFEZONE_SCALE=66f/72f` ⇒ **安全圆半径 = 33**。
  - **几何守卫**:主体最大半径 31.98、整体(含描边) **32.00 ≤ 33**;由 `app/src/test/java/com/notice/android/ui/IconSafeZoneTest.kt` 解析 pathData 采样断言两条(⊆ [18,90]² 与 ≤ 33)。
  - ⚠ **H1 修正(两阶段审核)**:首版几何(弧 r=28/35/42、圆心 (54,48))最大半径 **46.92** ⇒ 最外圈弧在圆形蒙版下整条不可见;首版依据「52.5 < 54」不成立(52.5 为中心线包围盒角点近似,且基准 54 本身错误)。
- `res/drawable/ic_launcher_monochrome.xml`(新增,Android 13+ 主题图标层);两个 `mipmap-anydpi-v26/*.xml` 已挂 `<monochrome>`。
- `res/drawable/ic_logo_cicada.xml`(新增,顶栏 30dp Logo:**只放蝉体、不含声波弧**;视口 24×24;变换按含描边的绘制包围盒计算:scale=0.366178、translate=(-7.7736,-7.3708))。
- `res/drawable/ic_launcher_background.xml`:渐变终点色 `#0D47A1 → #1E88E5`(对齐品牌 token);上游构图的两处光晕**U1 实施时予以保留**,将由 **U8 移除**(见 §6 D:改纯品牌渐变,使顶栏 Logo 与桌面图标符号统一)。
- `res/values/strings.xml`:`app_name → 知了`。

**验证证据**:332 个 JVM 单测 0 失败(U1 实施时基线为 302,收尾时为 332)(`AppIconTest` 2、`MainTopBarLayoutTest` 4、`DesignTokenTest` 6、**`IconSafeZoneTest` 2**);`processDebugResources`/`mergeDebugResources` 实际执行 ⇒ 矢量与 adaptive-icon XML 通过 AAPT2 校验;`MainTopBarLayoutTest` 在 inflate 顶栏时解析新 `ic_logo_cicada`(含 group scale/translate)无异常 ⇒ Robolectric 路径已实测。

**未验证**:真机桌面图标外观(无设备);API 29 上 `<monochrome>` 被忽略的行为(预期,未复验)。

### U2 · 设置页「标签 ↔ 选项」去重 ✅ 已实现(Task 1,`161ebb6`)

**裁定**:删掉两个 Segment 行的副标题(不改标题)。

**现状**:行结构 = `[图标] [标题/副标题] [紧凑分段]`(`SettingsAdapter.segmentView`)。两行副标题把右侧分段选项逐字又列了一遍:

| 行 | 标题 | 副标题(删) | 分段选项(保留) |
|---|---|---|---|
| 组织方式 | 消息组织方式 | 会话式 / 单列表 | 会话列表 · 单列表 |
| 主题 | 主题 | 浅色 / 深色 / 跟随系统 | 浅色 · 深色 · 跟随系统 |

**实现要点**:
1. `MainActivity.refreshSettingsRows()` 的两处 `SettingsRow.Segment(... subtitle = ...)` 去掉 `subtitle` 实参。
2. **必须同时拆除字符串分派耦合**:`SettingsAdapter` 的点击处理是 `when (row.title) { "消息组织方式" -> ...; "主题" -> ... }` —— 改标题文案会**静默改坏功能**且不报编译错。改为显式字段(如 `Segment.onSelect: (Int) -> Unit` 或 `Segment.key: SegmentKey`),标题只作显示。
   - 这是本次改动**直接相交**的既有缺陷,属"顺带定向改进",不是无关重构。
3. `Segment.subtitle` 字段在去重后无引用:可保留(零风险)或一并删除;推荐**保留字段、只删实参**,把删除留给后续统一清理。

**影响面**:`SettingsAdapter.kt`、`MainActivity.kt(refreshSettingsRows)`。

**测试**:新增守卫"两个 Segment 行不带 subtitle";字符串分派改成显式字段后,新增一例"点击分段 idx=1 触发对应 action"(现有单测未覆盖该分派)。

### U3 · 连接分组补说明 ✅ 已实现(Task 2,`3221daf` + 修复 `4bca1d3`)

**裁定**:方案 A —— **标签行右侧**加灰字说明(不增行高),并把输入框 hint 从"重复标签"改成**示例值**。

**现状**:`connectionRow` = `[图标盒 30dp][竖排: 标题 + 输入框]`;标题行右侧为空;输入框 `hint` 由 `labeledEdit(label)` 传入,内容与标题重复(如标题 `Broker` / hint `Broker 地址`)。

**说明文案(语义已对源码核实)**:

| 行 | 标签 | 说明(灰字,12sp,`textSecondary`) | 依据 |
|---|---|---|---|
| 🖥 | Broker | MQTT 接入地址,支持 tcp / tls / ws / wss | 校验分支报错文案 |
| 🔌 | HTTP | 历史补洞与消息内图片的 HTTP 基址 | `NoticeConfigStore` 字段注释 + `ResourceUrlResolver` 拼相对路径 |
| 🔑 | Token | broker 与 HTTP 接口共用的鉴权 token;**留空回落 `notice123`** | MQTT `connect(token)` + HTTP `Authorization: Bearer` + `saveConnection` 的 `ifEmpty` 分支 |
| 📡 | 订阅主题 | 支持 `#`、`+` 通配符 | `is_valid_subscribe_filter` + `client/AGENTS.md` §3 |

**实现要点**:标题行改为水平容器 `[title(bold) ... 说明(gray, 右对齐或紧随)]`;hint 改为示例值(如 `tcp://10.0.0.1:1883`);说明文字**单行**,窄屏不得换行(超长即截断,不撑高行)。

**已裁定(2026-09-24)**:Token 行**写出**回落行为 —— 说明文案为「broker 与 HTTP 接口共用的鉴权 token;留空回落 `notice123`」。理由:该默认值在 `saveConnection` 里无条件生效,不写出来会让用户误以为是「不鉴权」。

### U4 · 「关于」页 ✅ 已实现(Task 7,`1a9d17b`)

**裁定**:依赖声明 = **方案 2(构建期生成)**。

**位置(已裁定 2026-09-24:按本 spec 执行)**:设置页底部新增**「关于」分组**(与现有分组卡片同构),行内含版本行;「开源许可」与「第三方组件」为行式次级入口,点开独立页(沿用日志页用独立 Activity 的既有做法)。

**页面内容**:
1. 版头:蝉形 Logo + 「知了」+ `版本 ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})`(实测 1.0.2 / 2);
2. 许可:MIT © 2026 lan → 可读全文(全文放 `res/raw` 或 `assets`);
3. 第三方组件:构建期生成的清单(见下);
4. **素材声明**一行:图标素材 Material Symbols(Apache-2.0)——**手工维护**,因为它不是 Gradle 依赖,不会出现在生成清单里(见 U6)。
   - **追补(2026-09-25,K90 真机实测)**:文案里「Markwon / Coil / AndroidX 等第三方库 — 许可见**上方**『第三方组件』清单。」—— 小节真实顺序是 开源许可 → 第三方组件 → 素材声明,原「见下方」指向的是一处空位。
   - **单一来源**:文本只存于 `res/raw/about_manual_notices.txt`;页面读不到时回落 `@string/about_read_failed`(与同页许可全文的回落方式一致),**不再**在 Kotlin 常量里另存一份(原 `AboutNotices.MANUAL_ATTRIBUTIONS` 已删)。

**实现要点(构建期生成)**:
- 新增 Gradle task(如 `generateThirdPartyNotices`),扫 `debugRuntimeClasspath`/`releaseRuntimeClasspath` 解析出的模块集合,产出 `group:artifact:version` + license 名 → 生成到 `build/generated/` 下的 JSON/文本资源,随 APK 打包;
- **license 名的来源(已实测两次修正)**:Gradle 解析 API 不暴露 license;**Gradle Module Metadata(`.module`)里也没有 license 字段**(实测 `fragment-1.5.4.module` 命中 0,同版本 `.pom` 命中 3)⇒ **必须走 POM**。
  - ⚠ **机制修正(Task 7 实测,Gradle 8.9 + AGP 8.7.3)**:本 spec/计划原推荐的 **`ArtifactResolutionQuery` + `MavenPomArtifact` 在本工程不可用** —— `query.resolvedComponents` **恒为 0**(83/83 全部回落);`withArtifacts(JvmLibrary)`(不带 POM)能返回 1 ⇒ 根因是 **`MavenPomArtifact` 这个 artifact type 未注册**(试 `apply(plugin = "maven-publish")` 仍为 0;legacy `maven` 插件在 Gradle 7+ 已移除)。
  - **实际实现**:artifact-only 记法 `group:module:version@pom` 的 **detached configuration**(公开 API、`transitive=false`、`artifactView { isLenient = true }` 容忍个别失败、跟随 `dependencyResolutionManagement` 的仓库镜像),**不读 `~/.gradle/caches`**;实测 **81/83 从 POM 取到真实 license**,仅 2 条(父 POM / 空壳 POM)回落。
  - **产物落点修正**:不是 `build/generated/notices/`,而是 `build/generated/assets/generateThirdPartyNotices/third_party_notices.txt`(AGP 的 `addGeneratedSourceDirectory` 覆盖了 `outputDir`),合并进 APK 后为 `assets/third_party_notices.txt`。
- POM 缺 license 字段时回落为"见项目主页",不得伪造;
- task 接入 `preBuild`,保证每次构建重算(**不漂移**)。
- 生成物需有单测或构建期断言(清单非空 + 条目数 ≥ 直接依赖数)。

**影响面**:新增 1 个 Gradle task、1 个独立页(Activity + layout + 在 `AndroidManifest.xml` 注册 `<activity>`,现有两个 activity 在 :23/:34)、设置页新增分组、`res/raw` 放 LICENSE。`buildConfig` 已开启(`app/build.gradle.kts:95`)⇒ `BuildConfig.VERSION_NAME`/`VERSION_CODE` 可直接用。

### U5 · 消息详情返回键失效(根因已定位)✅ 已实现(Task 3 `44e0afe` 建栈 + Task 4 `656dd49` 消息详情入栈)

**复现(用户实测,红米 K90 / Android 16 / 三键导航返回键)**:
- 会话式:会话列表 → 点会话 → 点消息 → **按返回一次:屏幕完全不变**;再按一次:回到会话列表;
- 单列表:点消息 → 按返回一次:**正确回到列表**。

**根因(代码机制 + 观察双向印证)**:
1. `MainActivity.registerBackHandler()` 在 [L206] 注册,晚于 `super.onCreate()`(L168);而 **FragmentManager 的 `OnBackPressedCallback` 是在 `super.onCreate()` 期间注册**的。
2. `OnBackPressedDispatcher` 按**注册逆序**调用 ⇒ **主界面回调享有更高优先级**,它会先于 Fragment 返回栈拿到返回事件。
3. 主界面回调的 `when` 分支顺序是:设置页 → **会话详情覆盖层** → (禁用自身 + 重分发 → Fragment 栈)。而**视觉层级恰好相反**:会话详情是 `R.id.root` 的子级覆盖层,消息详情是挂在 `android.R.id.content` 的 Fragment,**盖在会话详情之上**。
4. 因此会话式路径下:第一次返回被用于把**看不见的**底层覆盖层置 `GONE`(`openMessage` 不碰 `detailView`,它仍是 `VISIBLE`)⇒ **屏幕无任何变化**;第二次返回才会话详情已 `GONE`,走 else 分支 → 重分发 → pop Fragment → 露出列表。
5. 单列表路径:同一回调走到 else 分支(覆盖层本就 `GONE`)→ 重分发 → pop ⇒ 一次即正确。

**证据(字节码级,2026-09-24 反编译 `fragment-1.5.4.aar` 得到)**:
- `FragmentActivity.onCreate` → `FragmentController.attachHost(…)`;
- `FragmentController.attachHost` → `FragmentManager.attachController(…)`;
- `FragmentManager.attachController` 内部 → `OnBackPressedDispatcher.addCallback(LifecycleOwner, OnBackPressedCallback)`;
- `FragmentManager.updateOnBackPressedCallbackEnabled` 读 `getBackStackEntryCount()` 并 `setEnabled(…)` ⇒ 该回调仅在返回栈非空时启用。

⇒ 四条合起来证明:**FragmentManager 的回调在 `super.onCreate()` 期间就已注册**;而 `registerBackHandler()`(L206)在其之后 ⇒ 主界面回调**后注册、先被调用**。本假设不再是推断。

**一个机制解释两条路径,无需任何"路径依赖"假设。**

**已被排除**:
- ~~忘记 `addToBackStack`~~ —— [L467] 存在;
- ~~预测性返回 × `androidx.fragment 1.5.4`(支持关系见 §5 R3,本 App manifest 亦无 `enableOnBackInvokedCallback`)~~ —— **单列表路径正常**即证明 FragmentManager 的返回回调在 Android 16 上工作,该假设不解释本 bug(依赖升级仍建议做,但属独立事项)。

**修复方向(已裁定 2026-09-24:选 P2)**:
- ~~**P1 顺序修正(最小)**~~ **未采用** —— 做法是在 `handleOnBackPressed` 开头先判断「Fragment 返回栈非空 ⇒ 先让 Fragment 处理」(禁用自身 → 重分发 → 再启用)。它能消除现象,但「可见性覆盖层 + 字符串分支」这套第二导航机制仍在,同类错位会复发。
- **P2 结构性统一(采用)**:统一为**覆盖层栈**建模 —— Activity 维护一个按 z 序的覆盖层列表(设置页 / 会话详情 / 消息详情均入栈),返回键只关闭**栈顶可见层**;消息详情由 Fragment 改为同构的覆盖层 View,删除 `addToBackStack` / `popBackStack` 用法。
  - **机制验收点**:新增一个覆盖层时**无需修改返回逻辑** —— 若仍需手改 if 顺序,就说明没有真正统一。
  - **返回键分派顺序(与 U7 的集成点)**:① **transient 层** —— 发送栏处于展开态时先收起它(它不是覆盖层、不占栈);② 覆盖层栈的**栈顶可见层**;③ 都没有 ⇒ 默认行为(退出 App)。⇒ U7 的「展开态返回键只收起」正是本顺序的第 ① 步,两处规则不冲突。
  - **影响面(已量化)**:`app/src/test/.../ui/WindowInsetPaddingTest.kt:115` 直接构造 `MessageDetailFragment.newInstance("msg-1")` 并断言 `padRoot`(paddingTop=126) ⇒ **该守卫必须随迁移重写**(改为针对新的覆盖层 View);`MessageRenderPointsTest.kt:27` 仅注释提及,无影响。
  - **备选(未采用)**:把会话详情也做成 Fragment 统一到返回栈 —— 与 App 既有「单 Activity + View 覆盖层」架构(设置页 / 会话详情)不一致,且要重写 `ConversationDetailView` 的宿主。
- 无论 P1/P2,都需保证:返回键在**无任何可退层**时仍走默认行为(退出 App),且不得复现"回调永久禁用"的老坑(`isEnabled` 禁用/重启用)。

**测试(现状零覆盖,已验证)**:单测与 androidTest 中搜 `BackPressed` **均无命中**。需新增守卫用例:会话式 → 开会话 → 开消息 → 返回一次 → 断言`消息详情已弹出`且`会话详情仍可见` → 再返回 → 断言回到列表;并覆盖单列表路径与"无栈时退出"。

### U6 · 图标体系化 ✅ 已实现(Task 5,`b9f9dc0` + 修复 `7b5e962`;圆钮由 Task 6 落成)

**裁定**:方案 B(体系化替换)+ 风格 **A(Material Symbols Outlined)**。

**17 处工具图标点位**(全部改为 VectorDrawable,单色 + tint):
| 位置 | 现 emoji | 出处 |
|---|---|---|
| 顶栏·设置入口 | ⚙️ | `activity_main.xml` |
| 连接·Broker/HTTP/Token/订阅主题 | 🖥 🔌 🔑 📡 | `MainActivity.kt:564-570` |
| 显示·消息组织方式/主题 | 🧩 🎨 | `MainActivity.kt:645-652` |
| 设备·自启引导/忽略电池优化/清空消息/运行日志 | ⚡ 🔋 🗑 📄 | `MainActivity.kt:663-682` |
| 通知·消息通知 | 🔔 | `MainActivity.kt:885` |
| 设备·开机自动连接 | 🚀 | `MainActivity.kt:920` |
| **运行日志页**·日期筛选/复制/分享/清空 | 📅 📋 📤 🗑 | `res/layout/activity_logs.xml:67/117/131/145` + `ui/LogsActivity.kt:84`(📅 在代码里拼接) |

U7 的悬浮圆钮图标(气泡)按同一体系新增 ⇒ 合计 **18 个**;2026-09-25 追补发送栏收起 chevron(`ic_ms_expand_more`,18dp 单色,居中,非拖动交互)后又 +1 ⇒ **19 个**(主界面/会话详情两处共用同一 drawable)。

**统一口径**:图标盒保持 30dp、内部矢量 18dp;**单色 + tint** —— 列表行 `textSecondary`、可点击/品牌位 `colorPrimary`。这同时消除 emoji 的三个机制性问题:跨 ROM 字形不一致、无法 tint 跟随主题、跨 ROM 字形度量不同导致居中与行高不可控(本仓虽用 `gravity=center` 摆放,但字形自身重心/行高随 ROM 变)。
  - **显式例外(Ruling S)**:U7 悬浮圆钮内的矢量是 **22dp**(不是 18dp)—— 因为它是**独立的 50dp 圆钮**(`@dimen/composer_fab` 50dp / `@dimen/composer_fab_icon` 22dp),不是列表行的 30dp 图标盒。除该例外,其余 17 处点位(含日志页 4 处)一律 30dp 盒 + 18dp 矢量。

**署名**:Material Symbols 为 **Apache-2.0** ⇒ 在 U4 关于页加**一条素材声明**(注意:素材不是 Gradle 依赖,**不会**出现在构建期生成的清单里,必须手工维护)。

**实现要点**:改动集中在 `iconBox()`/`connectionRow()`/`SettingsRow.icon` 三个集中入口,不做散点替换。

**测试**:新增守卫"设置/连接/通知行的图标资源 id 均为 vector drawable(`VectorDrawableCompat` 可加载)",并断言**不含 emoji 字符**(以 `\p{So}` 之类扫描行标题/图标字段)。

### U7 · 发送栏展开/收起 ✅ 已实现(Task 6,`a8c32bd` + 修复 `8a6d9fc`)

**裁定**:消息详情**常驻**;会话详情 + 主界面(单列表)**默认收起**;圆钮 = **灰底 + 蓝色气泡**;点圆钮**只展开、不弹键盘**;**发送成功后自动收起**。

**现状**:三处同构发送区;主界面 `mainSendBar` 在会话式下 `GONE`、单列表下常驻(`MainActivity.kt:324`);会话式/消息详情常驻。收起可省 **≈102.7dp(真机实测,Task 8)**—— 展开态 `mainSendBar` 308px=102.7dp,其中抓手点按容器 32dp;原纸面估计 ≈98dp 已过时。收起态只剩 50dp 圆钮 ⇒ 净省 ≈52.7dp。

**交互规格**:
| 事件 | 行为 |
|---|---|
| 收起态 → 点圆钮 | 升起完整发送栏(托盘 + 发送到行 + composer);**不自动聚焦、不弹键盘** |
| 展开态 → 返回键 | **只收起**(主界面:不退出 App;会话详情:不关详情);再按一次才走各自默认行为 |
| 展开态 → 点收起标记 | 收起(发送栏顶部为**向下的收起箭头图标** chevron-down / `ic_ms_expand_more` 18dp —— **非拖动交互**;原 36×4dp 圆角 pill 会被误读成"可上下拖动",2026-09-25 K90 实测后替换。**点按区域不小于 32dp 高**这一要求不变) |
| 展开态 → 点列表空白 | 收起(与 item 点击"打开消息详情"不冲突,仅空白区域生效) |
| 展开态 → 发送成功 | 收起(主栏已有 `sendToWithFeedback` 成功分支;**会话详情需先补发送回执**,见下「实现约束」) |
| 展开态 → 发送失败 | **保持展开** + Toast + 保留输入(与现状"成功才清空"一致) |
| 滚动列表 | **不触发**收起(用户会边翻历史边打字,滚动会打断输入且易误触) |

**硬规则**:
1. **草稿与发送目标不丢**:收起仅 `visibility = GONE`,`contentInput` 文本与 `currentTarget`("发送到")保留在内存,再展开原样恢复;**不得清空**。
2. **失败不收起**(见上表)。
3. **现状三条发送路径的清空行为并不一致(已核实)**:主栏**成功才清空**(`MainActivity.kt:435-437`);消息详情**无条件清空**(`MessageDetailFragment.kt:100-107`);会话详情**不自动清空**。U7 要求「成功才收起」⇒ 三条路径需统一为「成功才清空 + 成功才收起」,这是**行为变更**,实现时逐条确认。

**实现约束(审核发现,2026-09-24)**:主栏发送走 `viewModel.sendToWithFeedback`(**有成功回调**),但会话详情走 `viewModel.sendTo`(**无回调**)—— `MainActivity.kt:454` 的 `onSend = { content, target -> viewModel.sendTo(target, content) }`、`ConversationDetailView.kt:87` 直接调 `onSend(it, currentTarget)`。因此「发送成功即收起」**必须连带改造 `ConversationDetailView.onSend` 的签名**(改为带结果回调),影响面补 `ui/ConversationDetailView.kt` 与 `MainActivity.openConversation`。

**影响面**:主界面 `mainSendBar` 的可见性逻辑由"按组织方式切换"改为"收起态语义"(两种组织方式都默认收起);会话详情 `view_conversation_detail.xml` 增加同一套收起/展开;
消息详情**的发送栏不改**(U7 范围内保持常驻;但它**整个页面的呈现方式**由 U5-P2 从 Fragment 改为覆盖层 View,见 §3 U5);新增圆钮 View(圆钮需落在 `max(系统栏, IME)` padding 之内)。

**追补(2026-09-25)**:会话详情返回条的**连接状态与主界面同构**(`detailConnChip` = colorChip 圆角底 + colorLine 1dp 描边 + 7dp 圆点 + 状态文字)且**随连接状态更新**(此前只有一根写死「已连接」的纯文本,断连时仍显示已连接);文案/取色抽成纯函数 `ui/ConnectionStatus.kt`,主界面与会话详情共用。

**测试影响(已验证,必须改)**:`androidTest/java/com/notice/android/UiInteractionTest.kt`
- L76 断言会话式下 `mainSendBar` 不可见;**L78 断言单列表下 `mainSendBar` 可见 —— U7 后不再成立**;
- L85-88 直接点 `targetRow` 断言文案,**需先点圆钮展开**。
处置:改为"收起态 `mainSendBar` 不可见 → 点圆钮 → 断言可见 → 再点 targetRow 断言文案"。

**风险(必须覆盖)**:展开/收起改变底部高度,而 `WindowInsetPadding.padRoot` 按 `max(系统栏, IME)` 给根容器补 padding —— 动画与 inset 回调并发时**不得累加、不得抖动**。现有 `WindowInsetPaddingTest` 8 例覆盖的是原行为,新增收起/展开态需补用例。

### U8 · 与上游脱钩 + Web 控制台品牌统一

**裁定(2026-09-24)**:范围 A(对外表述 + 素材 + 关于页)并入本 spec,并**升级为选项 2** —— 追加 **Web 控制台品牌统一**;镜像名**保持不变**;历史 `docs/superpowers/**` **保留**;上游仅用户一个贡献者 ⇒ 无第三方署名义务。

**升级到选项 2 的理由**:只改文档的话,server 仍有**用户可见的上游出口** —— CLI `--version` 与启动日志里的 `ProjectURL`、Web 关于弹层的 GitHub 外链、镜像 OCI 元数据;且 Web 控制台品牌仍是 `N`/`Notice`,与 U1 的「知了」不一致。

**护栏(不得越界)**:
- **不改** server 业务逻辑、协议、MQTT/Webhook 行为;
- **不改** Web 端代码标识符(`decodeNoticeMqttPayloadIfEncoded` 等)与测试;
- **不改**镜像名及其引用(含 `server/README.md` 的 3 处 —— 已核实**全部是镜像名**,无需改);
- **不改**历史 `docs/superpowers/**` 与运行产物;
- `ProjectURL` / OCI label 的替换目标 = 内源 GitLab 项目地址 `https://ksogitlab.kso.net/inner-source/individual/simple-notice`。

**前端产物链路(硬要求)**:Web 改动后**必须重建** `server/web`(`npm ci && npm run build`)并跑 `npm test` —— `server/main.go` 用 `//go:embed web/dist/*` 打包,**不重建就会把旧品牌打进二进制**。

**已核实的有利事实**:server 侧**没有任何测试**断言品牌字样或 `ProjectURL`(web vitest 中 `Notice` 仅出现在函数名里;Go 测试无命中)⇒ U8 的改动不破坏既有测试。

**文件级清单见 §6。**

## 4. 测试影响清单

| 测试 | 影响 | 处置 |
|---|---|---|
| `ui.AppIconTest`(2 例) | U1 已过(加 `<monochrome>` 不破坏"根节点 adaptive-icon 且含 background/foreground"断言) | 保持(2 例未改动);monochrome **接线**断言已在 Task 5 落地为 `ui/IconWiringTest` 的**第 4 例** `bothMipmapsWireMonochromeLayer`(见 §5 R9),未新增第 5 例 |
| `ui.MainTopBarLayoutTest`(4 例) | U1 已过(只断言顶栏子 View 结构,不校验文案) | 保持 |
| `ui.AttachEntryHiddenTest` | U6/U7 不应影响(附件入口保持隐藏) | 保持 |
| `ui.WindowInsetPaddingTest`(8 例) | ① **U5-P2**:L115 直接构造 `MessageDetailFragment` 并断言 `padRoot`,迁移到覆盖层后**必须重写**;② U7 新增收起/展开态需补 | **已完成**:旧 Fragment 用例改为 `messageDetailViewWiresPaddingOnItsRoot`(`MessageDetailView`),仍 8 例;收起/展开的 inset 由真机验证(R2) |
| `androidTest.UiInteractionTest` | **U7 直接推翻 L78、需前置展开 L85-88** | **已改**(先点圆钮展开再断言 + 新增 IME 未弹出断言);`compileDebugAndroidTestKotlin` 通过,**未在设备执行**(R10) |
| `androidTest.InjectedResourceUiTest` | **L162** 点击消息卡片后断言 `R.id.detailMimeBody` 可见,依赖消息详情的呈现路径 | **已复核**:U5-P2 后消息详情覆盖层 View 仍含 `detailMimeBody`,断言路径不变(未重写);`compileDebugAndroidTestKotlin` 通过,**未在设备执行**(R10) |
| 返回键行为 | 现状**零覆盖**(单测与 androidTest 均无 `BackPressed`) | U5 **新增**守卫 |
| 设置分段点击分派 | 现状**零覆盖** | U2 **新增**守卫 |
| `server/web` vitest(`npm test`) | **已核实无品牌文案断言** | 跑一遍确认不回归 |
| `server` Go 测试 | **已核实无 `ProjectURL`/品牌断言** | 跑 `go test ./...` 确认 |
| `server/web` 产物 `web/dist` | U8 改品牌后**必须重建**,否则 `//go:embed web/dist/*` 打包旧品牌 | **重建 + 复核 dist 时间戳** |

## 5. 风险与未验证项

| # | 项 | 状态 |
|---|---|---|
| R1 | 真机桌面图标外观(K90 / API 29 机型)、`<monochrome>` 在 API<33 的行为 | **已在设备验证(COL-AL10 / API 29,Task 8)**:应用信息页图标实测为蝉形,圆角方蒙版下 6 条声波弧齐全未裁(截图 `t8_27_appinfo.png` / `t8_27_icon_zoom.png`);圆蒙版几何由 `IconSafeZoneTest`(≤33)守护。**API<33 下 `<monochrome>` 被忽略仍未复验**(预期行为) |
| R2 | U7 展开/收起与 IME inset 的并发行为 | **已在设备验证(Task 6/8)**:展开 308px→收起→再展开 bounds 稳定不累加;收起态 IME 由 Ruling Q 隐藏(`hideImeIfVisible`),实测 `mInputShown=false` |
| R3 | `androidx.fragment 1.5.4` 落后(1.7.0+ 才支持预测性返回) | 与本 bug 无关(已排除),但建议独立升级并真机 A/B |
| R4 | U4 构建期生成清单对少量缺 license 字段的 POM 的回落 | **已验证**:83 条中 81 条从 POM 取到 license;2 条回落「见项目主页」(`com.atlassian.commonmark:commonmark:0.13.0` 的 license 在父 POM、`com.google.guava:listenablefuture:1.0` 空壳 POM)—— 属 POM 事实,非查询失效 |
| R5 | 顶栏 Logo(`ic_logo_cicada`)在深色模式下的对比度 | **已在设备验证(深色,Task 8)**:顶栏与关于页版头均为白蝉 + 蓝底,可读(截图 `t8_20_settings.png` / `t8_24_about_top.png`);**浅色主题未单独截图**(颜色全走 `@color/*` 语义 token,`values-night` 已有覆盖) |
| R6 | U8 若未重建 `server/web` 产物,二进制内仍是旧品牌(`go:embed`) | 硬要求已写入 §3 U8;验收须复核 `web/dist` |
| R7 | U8 触及 `server/`,与 UI 体验改动性质不同 ⇒ 回滚粒度不同 | 实施计划中**必须独立任务 + 独立提交** |
| R8 | 蝉体「头底↔翅顶」接缝约 1.15 单位、双翅中线缝约 0.62 单位(审核 B 采样所得) | **接受**:48px 下 < 0.6px,肉眼不可辨;若真机观感需要可后补(把三叶头与双翅连成单一轮廓) |
| R9 | 审核 B 指出的测试盲区:monochrome 层**接线**仍无正向断言(U9 只守几何,不守『两个 mipmap 已挂 monochrome』) | **已补**:Task 5 在 `ui/IconWiringTest` 中新增 `bothMipmapsWireMonochromeLayer`,断言两个 `mipmap-anydpi-v26/*.xml` 均已挂 `<monochrome>`。该例并入既有类、是该类的**第 4 例**(**非**新增第 5 例),故 U6 增量为 4;`ui.AppIconTest`(2 例)未被改动 |
| R10 | **androidTest(Espresso)未在设备执行** | **未验证**:设备装的是 release 签名包(与 `release.keystore` 同证书,数据保留);`connectedDebugAndroidTest` 要装 debug 变体,签名冲突,解冲突须 `adb uninstall`(清数据、未授权)⇒ 全程只做 `compileDebugAndroidTestKotlin`(BUILD SUCCESSFUL),各条行为改由 `assembleRelease` + adb/uiautomator 手工逐条验证 |
| R11 | **横屏 + IME 下底部发送栏被挤压** | **已知未处理**:横屏且键盘弹出时只露出抓手 + 发送到行,输入行被 IME 覆盖;属既有 `padRoot(max(系统栏, IME))` 在窄高度下的表现,**不属 U7 范围**(竖屏正常)。Task 6 留档 |
| R12 | **既有 flake:`NoticeRepositoryConnectTest` 的 `tearDown` 偶发 `db.close()` 死锁** | **未修,非本轮引入**:Robolectric + 内存 Room,一次卡 30 分钟(线程栈:主线程 `ProcessLock.lock`,`arch_disk_io_0` 在 `SQLiteOpenHelper.getWritableDatabase→onInvalidationTracker`),随后两次全量 11–12s 全绿。Task 7 报告留档 |

## 6. U8 执行矩阵(文件级)

### A. 对外表述(文档)

| 文件 | 位置 | 现状 | 处置 |
|---|---|---|---|
| `README.md` | :3 | 「基于开源 [i2534/notice](…)]」的硬分叉定位 | 改写为**独立内源项目**定位 |
| `README.md` | :6 引用块 | 「开源版继续独立维护…本仓库与上游**不自动同步**,上游变更按需人工评估后 cherry-pick / 对照移植」 | **删除** |
| `README.md` | :20 整节 | 「## 与上游(开源版)的关系」,含 :22 基线 `github.com/i2534/notice` 的 `main`(v1.0.4,2026-09 快照) | **删除该节**;版本沿革如需保留则改为一句中性事实 |
| `README.md` | :57 | 「tag 序列:与上游开源仓库**脱钩**,从 `v1.0.0` 另起」 | 中性化(只讲 tag 起点) |
| `RELEASE.md` | :3 | 「本仓是 `i2534/notice` 的**硬分叉**,发布链路与上游**完全脱钩**」 | 改写为独立项目发布链路 |
| `RELEASE.md` | :219、:239 | 证书历史「替换了上游"本地测试"证书」;命名理由「避开手机上**已装上游应用 `Notice`**」 | 保留事实、去掉上游指代 |
| `client/AGENTS.md` | :5 | 「本项目为开源 `i2534/notice` 的**硬分叉**,`server/` 为开源 Go 服务**原样导入用于隔离**」 | 改写为独立项目 |
| `client/AGENTS.md` | :10 | 独立性护栏列举 `com.github.i2534.*` 等上游包 | **保留护栏意图**,表述改为「不使用任何外部 App 的实现代码与封装」 |
| `client/AGENTS.md` | :146 | 命名理由含上游应用包名 `com.github.i2534.notice` | 中性化 |
| `.gitlab-ci.yml` | :2 | 「基于开源 i2534/notice(v1.0.4)硬分叉」 | 改写 |
| `README.md` | :63 | 「MIT(与上游一致,`LICENSE`)」+「默认 token `notice123` 为开源示例值」 | 去掉「与上游一致」的对照表述(许可仍是 MIT);token 提示保留 |
| `client/AGENTS.md` | :14 | 「`server/` **原样导入**即为运行时隔离」 | 改写为中性表述(server 为本项目内置服务) |
| `client/AGENTS.md` | :128 | 证书历史「曾复用**上游**『本地测试』证书」 | 保留事实、去掉上游指代 |
| `client/AGENTS.md` | :154 | 「**原上游构图**的两处光晕**保留**」 | **随 §6 D 同步改为「已移除」** —— 该条使 `client/AGENTS.md` 正式进入 U8 修订清单 |
| `RELEASE.md` | :237-241 等历史发布记录 | 记载当时的命名与决策(app_name = `Simple Notice`、顶栏 `Notice`) | **保留**(属历史记录);如需补注只加一句「已于 2026-09-24 变更」 |
| `server/README.md` | :551、:571、:589 | **全部是镜像名** `ghcr.io/i2534/simple-notice` | **不改**(已核实) |

### B. server 声明 / 元数据

| 文件 | 位置 | 处置 |
|---|---|---|
| `server/main.go` | :36 `ProjectURL` | 改为内源 GitLab 项目地址;影响 `--version` 输出(:49)与启动日志(:71) |
| `server/Dockerfile` | :80 `org.opencontainers.image.source` | 改为同一地址 |
| `server/web/src/components/layout/Topbar.svelte` | :118 | GitHub 外链改为本项目;图标与文案(现 GitHub 图标 + 「GitHub」)同步替换 |

### C. Web 控制台品牌统一

| 文件 | 位置 | 现状 | 处置 |
|---|---|---|---|
| `server/web/index.html` | :6 | `<title>Notice · 消息中心</title>` | → `知了 · 消息中心` |
| `server/web/src/components/layout/Sidebar.svelte` | :35 | `<span class="logo-text">Notice</span>` | → `知了` |
| `server/web/src/views/AuthView.svelte` | :35 | `<h2>Notice</h2>` | → `知了` |
| `server/web/src/components/layout/Topbar.svelte` | :110-111 | `.about-icon` 字母 `N` + `<h3>Notice</h3>` | → 蝉形 SVG + `知了` |

### D. Android 图标素材

| 文件 | 处置 |
|---|---|
| `res/drawable/ic_launcher_background.xml` | **U1 已把渐变端点改为 `#1565C0 → #1E88E5`**;U8 剩余动作 = 删除两处上游光晕(左上 `#1E88E5` 18%、右下 `#42A5F5` 12%)**并修正文件头过期注释**(现仍写 `#1565C0 -> #0D47A1`)⇒ 顶栏 Logo 与桌面图标符号统一 |

### E. 明确不做

镜像名及其全部引用 · 历史 `docs/superpowers/**` 与运行产物 · server 业务逻辑/协议 · Web 代码标识符 · 会话头像与附件托盘 emoji(见 §1)。

### F. 已验证的耦合事实(故代码层无需改动)

Go 模块路径为 `notice-server`(非 `github.com/i2534/notice`)· Android 包名 `com.notice.android` · Rust crates 无上游引用 · server 侧无任何测试断言品牌字样或 `ProjectURL`。

## 7. 已裁定 / 未决

**已裁定(2026-09-24,用户逐条拍板)**:
1. U3:Token 说明**写出**留空回落 `notice123`;
2. U5:修复走 **P2(统一导航建模)**;
3. U4:「关于」入口按本 spec 执行(设置页底部新增分组);
4. U8:镜像名**保持不变**;
5. U7:收起时**不**加「草稿」小圆点提示(保持极简)。

**已无待定项**:原「另立 spec B」已并入本 spec —— 见 §3 U8 与 §6 执行矩阵。

## 8. 验收标准(可执行)

> **收尾结论(Task 8,HEAD 在 `1a9d17b` 之后)**:下表凡标「已在设备验证」的项,均用 `assembleRelease` + `adb install -r`(Ruling L,未 `adb uninstall`)+ adb/uiautomator/screencap 实测;原始证据见 §9。`connectedDebugAndroidTest` **未执行**(仅编译通过),原因见 R10。

1. **U2**(已在设备验证):`refreshSettingsRows` 两个 Segment 行无 `subtitle`;两行不再出现「标题 ↔ 选项」重复(标题行 + 右侧分段,无副标题);点击分段仍正确切换(新增守卫 `SettingsRowsTest` 2 例 + `SettingsAdapterDispatchTest` 1 例通过;真机点击「单列表」后列表切为扁平模式、切回正常);
2. **U3**(已在设备验证):连接四行标题行右侧显示说明文字,Token 行文案含「留空回落 `notice123`」,输入框 hint 为示例值,行高不变。**注意**:本机 1080px + 当前字体下四条说明均为**单行省略号截断**(符合「单行不换行、超长即截断」),Token 行的命中短语靠 uiautomator 读取**完整文本**确认,目视可见部分被省略号截断;
3. **U1 几何**(已在设备验证):`IconSafeZoneTest` 通过 —— 前景与 monochrome 的所有绘制点(含描边外扩)落在 [18,90]² 内且到 (54,54) 距离 ≤ 33;真机(API 29)应用信息图标蝉形 + 6 条声波弧齐全未裁;
4. **U4**(已在设备验证):关于页显示版本 `1.0.2 (2)`(与 `versionName`/`versionCode` 一致)、MIT 全文可读可滚、第三方组件列表非空(**83 条**,构建期生成,APK 内 `assets/third_party_notices.txt`);底部「素材声明」两行在列;
5. **U5**(已在设备验证):会话式路径**一次返回**从消息详情回到会话详情(屏幕有可见变化),第二次回到列表;单列表路径一次返回回到列表;设置页返回回列表;无栈时返回退出 App;`OverlayStackTest` 6 例 + `MessageDetailViewTest` 2 例守卫;`isEnabled` 无永久失效;
6. **U6**(已在设备验证):17 处 + 圆钮图标均为 VectorDrawable 且跟随主题 tint;**U6 清单全部点位(17 处 + 圆钮)不再有 emoji**(守卫 `IconWiringTest` 4 例扫描;会话头像 `TopicEmoji` 与附件托盘按 §1 非目标保留);深色模式下设置页 / 日志页 / 顶栏 / 圆钮实测可读;圆钮内矢量 **22dp** 为显式例外(见 §3 U6);
7. **U7**(已在设备验证):主界面/会话详情默认无发送栏(只剩 50dp 圆钮,展开态净省 ≈52.7dp);点圆钮展开且**不弹键盘**;返回键 / 抓手 / 点列表空白 / 发送成功四条路径均可收起(两屏);发送失败保持展开 + Toast + 输入不丢;草稿与目标跨收起-展开保留;滚动列表不收起;消息详情发送栏常驻;收起态隐藏 IME(Ruling Q);`UiInteractionTest` 与 `ComposerGrabberTouchTest` 更新后通过;
8. **U8**:不在本计划内(另立);本 spec 只保留其执行矩阵(§6);
9. **回归**(已在设备/本地验证):全部 JVM 单测通过 —— **当前基线 340 例 0 失败**(基线从 302 经 U2 3 + U3 4 + U5 6 + U5-P2 2 + U6 4 + U7 6 + U7-I1 2 + U4 3 增至 332,再经整支评审修复波 **+5**(返回键组合守卫 `MainActivityBackNavigationGuardTest`)、API 36 模拟器复核缺陷修复 **+3**(`WindowInsetPadding` attach 时序守卫)增至 **340**;下文 §9.2 表里的 `332` 是**当时那次运行的历史记录**,非当前值);`assembleDebug`/`assembleRelease`/`compileDebugAndroidTestKotlin` 均 BUILD SUCCESSFUL;真机 E2E(安装 → 启动 → 连接 → 收消息 → 发送 → 列表/详情渲染 → 设置页)逐条通过,参照 `client/AGENTS.md` §11 的 E2E 清单。

## 9. 附:证据与产物索引

### 9.1 设计产物

| 产物 | 路径 |
|---|---|
| 品牌图标草图(蝉形 + 蒙版核对) | `docs/superpowers/design/2026-09-24-zhiliao-icon-sketch.html` |
| Qwen-Image 候选(9 张 + 48px 判定) | `docs/superpowers/design/zhiliao-candidates/` |
| 图标验收图(正确口径:可见区/圆蒙版 r=36/安全圆 r=33) | `docs/superpowers/design/zhiliao-icon/vector-preview-v2.{png,html}`;该目录 `README.md` 列明**已作废**的错误口径产物 |
| U7 展开收起草图 v1/v2 | `docs/superpowers/design/2026-09-24-u7-composer-sketch{,-v2}.html` |
| 生图配方(8gpu,Qwen-Image-2.1,GPU 必须用 4) | 8gpu:`/root/qwen-image/SKILL.md` |

### 9.2 收尾回归命令与原始输出摘要(Task 8,HEAD 在 `1a9d17b` 之后)

命令一律在 `client/android` 下执行。

| # | 命令 | 原始结果 |
|---|---|---|
| 1 | `./gradlew cleanTestDebugUnitTest testDebugUnitTest` | `BUILD SUCCESSFUL in 11s`;聚合 `app/build/test-results/testDebugUnitTest/TEST-*.xml`(46 套件)= **tests 332 / failures 0 / errors 0 / skipped 0** |
| 2 | `./gradlew assembleDebug` | `BUILD SUCCESSFUL`(AAPT2/资源回归) |
| 3 | `./gradlew assembleRelease` | `BUILD SUCCESSFUL`;APK 4,083,979 B |
| 4 | `apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk` | Signer #1 SHA-256 `4386ad28…d44389`(= `client/AGENTS.md` §11 期望值) |
| 5 | `./gradlew compileDebugAndroidTestKotlin` | `BUILD SUCCESSFUL`。**未执行 `connectedDebugAndroidTest`**(debug/release 签名冲突,见 R10) |
| 6 | `adb install -r app/build/outputs/apk/release/app-release.apk` | `Success`(未 `adb uninstall`,设备数据保留) |
| 7 | `./gradlew generateThirdPartyNotices` + `unzip -l app-release.apk \| grep third_party` | 83 条(81 条真实 license,2 条回落);`assets/third_party_notices.txt` 7596 B |

设备:COL-AL10 / Android 10(API 29)/ 1080×2280 / 480dpi / 系统深色。

### 9.3 收尾设备逐条结果(Task 8)

| 项 | 实测结果 | 入库截图(相对仓库根) |
|---|---|---|
| 安装→启动→连接→收/发消息→设置页 | 连接 `已连接`;前台服务通知标题 **「知了」**;logcat `[MSG] sent topic=notice` / `[MSG] recv topic=notice id=35` | `t8_01_launch.png`、`t8_02_notif.png` |
| 列表/详情 Markdown 渲染 | 详情正文 `**T8bold**` 渲染为粗体 `T8bold`(星号被解析掉) | `t8_30_markdown_detail.png` |
| **U1** 图标 | 应用信息页蝉形 + 圆角方蒙版下 **6 条声波弧齐全未裁** | `t8_27_appinfo.png`、`t8_27_icon_zoom.png` |
| **U2** 去重 + 分段切换 | 两个 Segment 行无副标题;点「单列表」后主列表切为扁平项(`itemMessageTitle`),切回会话列表正常 | `t8_07_settings_top.png`、`t8_20_settings.png` |
| **U3** 连接说明 | 四行右侧灰字均为**单行**(高度 56px);uiautomator 读到 Token 行完整文案「broker 与 HTTP 接口共用的鉴权 token;留空回落 notice123」;**本机 1080px + 当前字体下四条均被省略号截断**(符合「单行、超长即截断」) | `t8_20_settings.png`、`t8_07_settings_top.png` |
| **U5** 返回键 | 会话式:消息详情→返回一次→`detailList` 仍在(核心 bug 已修)→再返回→列表;单列表:一次返回→列表;设置页返回→列表;列表页无栈时返回退到 launcher | `t8_14_conv_back_detail.png`、`t8_15_conv_back_list.png`、`t8_11_single_back_list.png`;Task 4:`t4_07_back_conv.png`、`t4_12_back_after_settings.png` |
| **U7** 展开/收起 | 两屏默认只剩圆钮;点圆钮展开且 `mInputShown=false`;抓手收起 + IME 隐藏;返回收起(详情/App 不退出);点列表空白收起(会话详情单条消息上方空白);发送成功收起且输入清空;发送失败(目标 `notice/#`)**保持展开 + Toast + 草稿 T8fail 保留**;滚动不收起;消息详情发送栏常驻 | `t8_05_main_collapsed.png`、`t8_03_main_expanded.png`、`t8_16_conv_expanded.png`、`t8_18_send_fail_toast.png`;Task 6:`t6_*.png`、`i2_conv_fail_toast.png` |
| **U6** 图标体系 | 设置页 6 处 + 日志页 4 处 + 顶栏齿轮 + 圆钮(22dp 例外)均为单色矢量,深色可读 | `t8_20_settings.png`、`t8_29_logs.png`、`t8_05_main_collapsed.png`;Task 5:`notice_main.png`、`notice_settings.png`、`notice_settings2.png`、`notice_logs.png` |
| **U4** 关于页 | 设置页「关于」卡片:知了 1.0.2(versionCode 2);关于页版头「版本 1.0.2 (2)」;MIT 全文可滚;83 条第三方清单非空;滚到底见「素材声明」 | `t8_22_settings_about.png`、`t8_24_about_top.png`、`t8_23_about_license.png`、`t8_25_about_tp.png`、`t8_26_about_tp_bottom.png`;Task 7:`about_top.png`、`about_license.png`、`about_tp.png`、`about_bottom.png` |
| 发送到选择器 | 常用目标 chips(notice / notice/reply / notice/#)+ 自定义 topic 输入 | `t8_17_sendtopicker.png`(仅本地,未入库) |

### 9.4 逐任务落地与证据对照

| Task / 项 | commit | 全量单测(0 失败) | 设备验证 | 截图 |
|---|---|---|---|---|
| 1 / U2 | `161ebb6` | 305 | 无(当时 `debug` 包签名冲突,Ruling H) | 本轮 Task 8 真机复验(见 9.3) |
| 2 / U3 | `3221daf` + `4bca1d3` | 309 | 无(同上) | 本轮 Task 8 真机复验(见 9.3) |
| 3 / U5-P2 建栈 | `44e0afe` | 315 | 无(同上;栈逻辑由纯 JVM 用例守卫) | 由 Task 4 真机覆盖 |
| 4 / U5-P2 消息详情 | `656dd49` | 317 | 真机 9 步(含核心 bug) | `t4_02`…`t4_12` |
| 5 / U6 | `b9f9dc0` + `7b5e962` | 321 | 真机目视(设置/日志/顶栏) | `notice_*.png` |
| 6 / U7 | `a8c32bd` + `8a6d9fc` | 327 → 329 | 真机 12 + 8 条(`uiautomator`+`dumpsys input_method`) | `t6_*.png`、`i2_conv_fail_toast.png` |
| 7 / U4 | `1a9d17b` | 332 | 真机目视(版本/MIT/清单/素材声明) | `about_*.png` |
| 8 / 收尾 | 本任务提交 | 332(历史值;后续修复波 337 → 模拟器轮缺陷修复后**当前 340**,见 §9.5) | 见 9.3 | `t8_*.png` |

> 说明:Task 1/2/3 当时**未留下入库截图**(当时设备只装了 release 签名包,`install -r` 报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`,`uninstall` 未获授权 ⇒ 判为环境限制而非缺陷,见 Ruling H);其行为的**证据在实现者报告中**(⚠ **仅本地、未入库** —— `.superpowers/sdd/` 的 `.gitignore` 为 `*`,克隆后**无法**复核,实现者文件只存在于已按收尾流程**清理**的流程工作区中,不再随盘保留)。Task 4 起改用 `assembleRelease` + `adb install -r`(Ruling L),截图得以保留并随本目录入库。

**截图目录**:`docs/superpowers/design/2026-09-24-android-ui-experience-evidence/`(本任务新增,含 `README.md` 逐图说明)。

### 9.5 API 36 x86_64 模拟器复核(2026-09-24)

**为什么补这一轮**:9.2/9.3 全部是 **Android 10(API 29)真机**。API 29 上 `WindowInsetPadding.padRoot` 是**严格 no-op**
(系统栏 inset 已被 DecorView 消费,回调收到 0),因此本轮 (1) `ui/AboutActivity` 的整屏 insets 接线、(2) U7 发送栏在
Android 15+/16 **强制 edge-to-edge** 下的表现,**从未在真正生效的条件下被执行过**。本轮在 `api36x`
(Android 16 / x86_64 / 1080×2400 @420dpi / KVM) + `cmd overlay enable-exclusive --category
com.android.internal.display.cutout.emulation.tall`(实测 `mDisplayCutout=DisplayCutout{insets=Rect(0,128,0,0)}`;
`statusBars=[0,0][1080,128]`;`navigationBars=[0,2337][1080,2400]`=63px)上补测。
APK = 临时把 `x86_64` 加入 `app/build.gradle.kts` 的 `abiFilters` 的 debug 包(测完已 `git checkout` 还原,见收尾 diff)。

| 项 | 命令 / 取值 | 原始数值 | 结果 |
|---|---|---|---|
| **a. AboutActivity insets** | `uiautomator dump`(设置页→关于) | `aboutRoot=[0,0][1080,2400]`;`aboutBack=[42,149][188,219]`、`aboutTitle=[209,155][1038,213]`;`aboutScroll=[0,243][1080,2337]`;滚到底 `aboutManual=[42,2080][1038,2274]`(< navbar 2337) | ✅ 版头 top=149 = **128(刘海)+ 21(`spacing_xs` 8dp)**;底部内容未被导航栏遮挡 |
| **a'. A/B 反证** | 临时注释 `AboutActivity` 的 `padRoot` 后重编 | A(不接):`aboutBack=[42,21][188,91]`、`aboutScroll=[0,115][1080,2400]`;B(接线):`[42,149][188,219]`、`[0,243][1080,2337]` | ✅ 恰好差 **128(top)/ 63(bottom)** = 刘海 / 导航栏 inset,证明并非“天然避开” |
| **b. U7 edge-to-edge** | `uiautomator` + `dumpsys window/input_method` | 圆钮 `[907,2164][1038,2295]`(底 2295 < navbar 2337);展开后 `mInputShown=false`、发送栏 `[0,1988][1080,2337]`;点输入框后 IME `frame=[0,1517][1080,2400]`、发送栏 `[0,1168][1080,1517]`(底=1517=键盘上沿),app 窗口 `[0,0][1080,2400]`;点抓手 → 收起 + `mInputShown=false`;返回 → 仅收起不退出 | ✅ 符合 `max(系统栏, IME)` |
| **c. U5 返回键** | `input keyevent KEYCODE_BACK` + `uiautomator` | 会话详情→消息详情→返回一次:消息详情隐藏(`detailMimeBack`=0)**且会话详情仍在**(`conversationDetail`=1);再返回 → 回列表;设置页返回 → 回列表;列表无栈返回 → 退到 launcher | ✅ 本轮核心 bug 在 edge-to-edge 下同样成立 |
| **d. U1/U2/U3/U6 目视** | 截图 + drawable 检查 | 桌面/顶栏「知了」+ 蝉形(6 弧)齐全;设置页两个 Segment 行无重复副标题;连接四行右侧灰字单行(Token 行省略号);`ic_ms_*` 17 个工具图标 + 圆钮图标全为 `<vector>` | ✅ |
| **e. U4 内容** | `uiautomator dump` | 版头「版本 1.0.2 (2)」;MIT 全文首行 `MIT License` / 末行 `SOFTWARE.`;第三方清单 **83** 条(= `generateThirdPartyNotices` 构建日志) | ✅ |

**⚠ 本轮发现的真实缺陷(已修,复验待 KVM)**:

- **`ui/MessageDetailView` 覆盖层未收到任何窗口 inset**:顶栏 top=**32** < 128(uiautomator 层级:根 `FrameLayout [0,0][1080,2400]` → 顶栏 `LinearLayout [0,0][1080,143]`(无顶部 padding)→ `detailMimeBack [42,32][121,111]`);
  同屏对照 `conversationDetail`(挂已 pad 的 `R.id.root` 下)为 `[0,128][1080,2337]`。实测点击 `detailMimeBack` 中心 (81,71) **关不掉**(触摸被状态栏窗口吞掉)= 本轮要消除的「看得见、点不到」。
  与 notes 6 的 Fragment 版(接线后 B 组 `detailMimeBack=[160,239]`)相比,**这是 U5-P2 由 Fragment 改为覆盖层 View 引入的回归**。
  证据图 `emu36-05-msgdetail-defect.png`(状态栏图标与「验证消息-1」标题重叠)。
- **根因(2026-09-24 控制器读码确认)**:`MessageDetailView` 在**构造函数 `init{}`** 里就调 `WindowInsetPadding.padRoot(this)`(MessageDetailView.kt:49),此时 `mParent == null` ⇒ `ViewCompat.requestApplyInsets` 被系统**丢弃**(没人记住这次请求);随后 `addContentView` 挂到**已 attach** 的 `android.R.id.content` 下并不会再触发一次 inset pass ⇒ 监听器永不回调、padding 恒为 0。
  Fragment 形态在 `onViewCreated`(视图已被 FragmentManager 加入容器)**才**接线,父链已存在,故当时不犯此病;**AboutActivity/主界面/日志页** 走 `setContentView` 亦正常(见 a)。
- **修法**:`WindowInsetPadding.padRoot` 改为**对 attach 时序免疫** —— 已 attach 就立刻请求;未 attach 则注册 `addOnAttachStateChangeListener`,在 attach 时补发请求并摘掉监听。守卫新增 2 例:`padRootBeforeAttachRequestsInsetsOnAttach`(修前 RED)、`padRootOnAttachedRootRequestsImmediately`;`WindowInsetPaddingTest` 8 → **10 例**,全量 337 → **339 例**。
- **为什么不补齐旧守卫没用**:原 `messageDetailViewWiresPaddingOnItsRoot` 由**测试自己** `dispatchApplyWindowInsets`,只要监听器注册了就绿 —— 它证明不了「生产里有人发起这次派发」,属**假信心守卫**(这正是该缺陷躲过 JVM 守门的原因)。
- **复验状态:已于同日复验通过(2026-09-24)**。修法与守卫 JVM 通过(**340 例 0 失败**,`WindowInsetPaddingTest` 11 例);模拟器端(同 AVD `api36x`、同配方、cutout 仍 128px)实测:
  - `detailMimeBack=[42,160][121,239]` ← 修复前 `[42,32][121,111]`,**恰好 +128 = 刘海 inset**;元素高度不变(79),底部 `detailMimeInput` 底 2305 < 导航栏 2337 ⇒ **只加一次、无二次叠加**;
  - 点 `detailMimeBack` 中心 (81,199) ⇒ 覆盖层关闭、回到会话详情(修复前该点被状态栏窗口吞掉、**点不动**)⇒ **功能缺陷已消除**;
  - 回归核对(四个 `padRoot` 调用点全正常):主界面 `settingsBtn` top=149、会话详情 `conversationDetail=[0,128][1080,2337]`、关于页 `aboutBack` top=149 且 `aboutScroll` 底 2337、日志页 `logsBack` top=156 且 `logsList` 底 2337;
  - 证据图 `emu36-fix-01-msgdetail-insets.png`(消息详情)、`emu36-fix-02-about-regression.png`(关于页)。
  - 复验流程与临时改动(`abiFilters` 临时加 x86_64 出 debug 包)已于测毕还原:`git status` 零未提交、`TEMP-EXP` 无残留。
- **刘海 inset 实测为 128px**(而非任务描述的 126px);`statusBars` 同为 128,`navigationBars` 63。
- **cutout 无法在线关闭**:`cmd overlay disable <tall>`(overlay dump `STATE_DISABLED`)+ `adb reboot` 后 `mDisplayCutout` 仍为 `Rect(0,128,0,0)`(statusBars 一度降到 63)⇒ 未能用“关刘海”做 A/B,改用上面的 `padRoot` 开关 A/B。属环境限制,非产品缺陷。

**未覆盖 / 仍受限**:`connectedDebugAndroidTest` 未在设备执行(同 9.2/9.3);浅色主题未单独截图(跟随系统深色);x86_64 `.so` 需在构建镜像内先 `rustup target add x86_64-linux-android`(镜像 `notice-android-rust-builder` 只预装 `aarch64-linux-android`,与 notes 5 的配方有出入);`AboutActivity` 因 `android:exported=false` 不能 `am start`,只能走 UI 导航进入。

### 9.6 K90 真机复核与 1.1.0 发布(2026-09-25)

用户在 **Redmi K90**(刘海屏、较新系统)装 `notice-android-v1.1.0.apk` 实测,三项跟进修正**全部通过**:

| 项 | 内容 | 结果 |
|---|---|---|
| #1 | 发送栏顶部标记由 36×4dp 圆角 pill(易被误读为「可上下拖动」)换成向下**收起箭头** `ic_ms_expand_more`(18dp、tint `textSecondary`、**非拖动交互**);32dp 点按容器不变,容器加 `contentDescription=@string/composer_collapse` | ✅ 不再误导拖动,点箭头即收起 |
| #2 | 会话详情返回条连接状态与主界面**同构**(colorChip 圆角底 + colorLine 1dp 描边 + 7dp 圆点 + 状态文字)且**随连接状态更新**(原为写死「已连接」,断连时误导);文案/取色抽成 `ui/ConnectionStatus.kt`(`labelRes(state)` 返回 `@string` + `colorRes(state)`) | ✅ 与首页一致且随状态变化 |
| #3 | 「关于」页素材声明由「许可见**下方**自动生成清单」(实际清单在**上方**)改为「见**上方**『第三方组件』清单」;**唯一来源** = `res/raw/about_manual_notices.txt`(删掉重复的 `AboutNotices.MANUAL_ATTRIBUTIONS` 常量) | ✅ 指向正确 |

- 同时补上整支复核指出的 4 条 Minor:注释与事实对齐(`detailView` 急加载 + StateFlow 必发 ⇒ 守卫恒真)、状态文案进 `@string`(新增 `conn_state_{connected,connecting,disconnected,reconnecting}`)、素材声明专用回落串 `@string/about_notices_read_failed`、`AboutNoticesTest` 补**正向**断言(必须含「上方」+「第三方组件」)。
- 全量单测 **343 例 0 失败**(新增 `ConnectionStatusTest` 文案守卫:资源 id 映射 + 读 `strings.xml` 防文案漂移 + 取色)。
- 版本升级:`versionName 1.1.0` / `versionCode 3`;发布产物与内源 GitLab Release 见 `RELEASE.md §9` 发布记录(`v1.1.0`)。
- **未验证**:三项改动在**深/浅主题下的 tint 对比度**未单独截图(颜色全走 `@color/*` 语义 token);`connectedDebugAndroidTest` 仍未在设备执行(同 9.2/9.3)。

#### 9.6.1 v1.1.0 在第二台真机复验(COL-AL10 / Android 10 / API 29,2026-09-25)

用**已发布的** `notice-android-v1.1.0.apk`(`sha256 859349f0…3c8f`)在主机真机 `COL-AL10`(Android 10 / API 29 / 1080×2160)上覆盖升级
(同证书 `4386ad28…d44389` ⇒ 数据保留、`Success`),逐条复验:

| 项 | 原始证据(uiautomator bounds / dumpsys) | 结果 |
|---|---|---|
| 装机版本 | 设备侧 `versionName=1.1.0` / `versionCode=3` | ✅ |
| #1 收起箭头 | 点 `composerFab` ⇒ `mainSendBar=[0,1752][1080,2060]`;`composerGrabber` FrameLayout(`content-desc=收起发送栏`)=`[0,1752][1080,1848]`(96px=32dp 点按容器),内含 `ImageView=[513,1773][567,1827]`(54px≈18dp 居中)=向下箭头;**点容器中心 (540,1800) ⇒ `composerFab` 回来、`mainSendBar` 消失** | ✅ |
| #2 状态同构 | 主界面 `connChip=[690,125][894,205]` + `connDot=[714,154][735,175]`(21px=7dp) + `connLabel=已连接`;会话详情 `detailConnChip=[828,131][1032,211]` + `detailConnDot=[852,160][873,181]`(21px) + `detailConnLabel=已连接` | ✅ |
| #2 随状态更新 | `svc wifi/data disable` 后**同一次 dump** 里两处同步变 `重连中`;恢复网络后两处同步回 `已连接`(约 20~25s 重连退避) | ✅ |
| #3 版本与文案 | 设置页 `知了 1.1.0(versionCode 3)`;关于页**截图**可见「版本 1.1.0 (3)」;底部 `aboutManual`:「…许可见**上方**『第三方组件』清单。」且 `aboutThirdParty` 小节确在其上方 | ✅ |

- 证据图:`hw-v110-01-composer-chevron.png`、`hw-v110-02-convdetail-chip.png`、`hw-v110-03-about-version.png`。
- 两台设备互补:本机 `targetSdk=35` 但系统 API 29 ⇒ insets 回调恒 0、`padRoot` 严格 no-op ⇒ **功能在此机验、edge-to-edge 在 K90 与 API 36 模拟器验**。
- 过程中三条实测经验已回写 `real-machine-testing` skill:①**列表组织方式会被持久化**(该机停在「单列表」⇒ `sessionTopic` 节点不存在、按 id 定位落空);②**a11y 树不覆盖全部可见文本**(关于页 `aboutVersion` 节点缺失,但截图里可见版本号 ⇒ 关键文本需截图交叉验证);③**恢复网络后 UI 先「重连中」再回「已连接」**(退避延迟,别急着判失败)。
