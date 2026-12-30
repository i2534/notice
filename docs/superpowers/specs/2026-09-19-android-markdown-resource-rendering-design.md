# notice-android Markdown 渲染保真与资源展示设计(方案 C)

- 日期:2026-09-19
- 状态:待评审
- 关联:
  - 视觉权威(设计稿):`docs/superpowers/design/notice-android-ui-mockup-b.html`
  - 服务端资源契约:`docs/superpowers/specs/2026-09-16-server-resource-gateway-design.md`(§6.1 / §6.3 / §6.5 / §6.6 / §9.7)
  - 客户端现状取证:`docs/superpowers/notes/2026-09-18-notice-android-ui-gap-verify.md`
- 代码基线:`55c0cbd`(Android Markdown 渲染回归测试 10 例已入库)
- 上游决策:用户选定**方案 C** = 对齐设计稿的 Markdown 样式 + 资源(图片)真加载(此前的"方案 B 只做占位"被取代)
- 评审记录:第 1 轮,用户裁决 **D4 要做**(已并入 G8 与 §8.4);第 2 轮"按默认走"定案 D0–D3;**第 3 轮为两阶段审核**(Stage-1 自审 10 项已修;Stage-2 两个独立 subagent 复审,共 22 条阻断/重要 + 10 条次要,已全部处置,见 §14)

---

## 1. 背景与本次实测证据

设计稿对"消息正文"这一块共 8 条样式规则(两个作用域 `.msgf .md` 与 `.msg .mm` 内容一致;`.msgf .md` 另有 `margin-top:6px;position:relative` 位置规则)。前 6 条是元素样式,后 2 条是折叠相关(本期已实现,不再改动):

| 选择器 | 样式(CSS 原文) |
|---|---|
| .md | font-size:14px;line-height:1.5;color:var(--ink) |
| .md b | font-weight:700 |
| .md code | background:var(--codebg);border-radius:4px;padding:1px 4px;font-family:ui-monospace,monospace;font-size:12.5px |
| .md a | color:var(--brand) |
| .md .quote | border-left:3px solid var(--mut);padding-left:8px;color:var(--mut) |
| .md .img | height:90px;border-radius:10px;background:linear-gradient(135deg,#cfe0f5,#e7d8f5);display:flex;align-items:center;justify-content:center;color:var(--mut);font-size:12px;margin-top:6px |
| .md .clamp | -webkit-line-clamp:5(已实现:COLLAPSE_LINES) |
| .md .fade | height:38px 渐变遮罩(已实现:msg_card_fade_h) |

本次用三种手段取证(不靠推测):**跑真实渲染的探针**、**javap 反编译 Markwon core 4.6.2 的注册表**、**读服务端源码与 Maven POM**。结论分三档:

### 1.1 已正确(已由 MarkdownRenderTest 10 例钉住)

粗体 StrongEmphasisSpan、斜体 EmphasisSpan、行内代码 CodeSpan、引用 BlockQuoteSpan、链接 LinkSpan、无序/有序列表 item span、HeadingSpan、ThematicBreakSpan;渲染后不残留 ** / 反引号 / ]( / ![ 标记。

### 1.2 可量化的样式偏差:主题色板全是 Markwon 默认值

ui/Markdown.kt 目前是裸的 Markwon.create(ctx),而 **Markwon core 4.6.2 的 AAR 里没有任何 markwon_* 主题属性**(res/values/values.xml 只有两个 id;R$attr 中无 markwon_* 常量),Markwon 4 把主题配置整体改成了 builder API。应用侧也**一个 markwon_* 属性都没有定义**。因此:

- 链接色取 textColorLink(AppCompat 默认),**不是**设计稿 --brand;
- 行内代码底色/字号取 Markwon 内置默认,**不是** --codebg + 12.5px;
- 引用竖线宽度/颜色取 Markwon 默认,**不是** 3px solid --mut。

这类偏差 DesignTokenTest 覆盖不到(它比对的是布局 dimens/colors 资源,而不是运行期 span 属性)。

### 1.3 图片:渲染器完全不产出图片

javap io.noties.markwon.core.CorePlugin 显示它只注册 **9 个 span factory**(BlockQuote / CodeBlock / Code / Emphasis / Heading / Link / ListItem / StrongEmphasis / ThematicBreak),**没有 ImageSpanFactory**;它**已经实现了** Image 节点的 visitor(CorePlugin 内部类 $8),但在缺 factory 时只 `visitChildren` —— 即把 alt 文本当普通文本拼出来,不产生任何图片元素。

探针实测:

| 输入 | 渲染结果 |
|---|---|
| !\[\](https://example.com/p.png) | 文本只剩 alt 文本"图片",**无任何 span** |
| !\[\](https://example.com/p.png =120x90) | 整段**原样字面量**。原因**不是**"Markwon 没有尺寸解析器":CommonMark 的 link destination 不允许含空格,该写法在**解析阶段**就失败(AST 实测 `Document > Paragraph > Text`,根本没有 Image 节点),与是否注册 factory 无关 ⇒ 该现象**不能作为验收项**(任何实现下都恒真) |
| !\[\](/api/res/ab12/1789000000/sig.png) | 同第一行 |

也就是说:收到带图的消息,用户看到的是 alt 文本,既没有图、也没有设计稿画的 90dp 占位框。

### 1.4 其他既有缺口

- 链接不可点:全仓库无 LinkMovementMethod;
- 资源网关签名 URL(/api/res/<id>/<exp>/<sig>.<ext>)在客户端**没有任何识别与展示**;
- GFM 表格 / 删除线 / 任务列表未启用 → 按字面量输出(表格会显示成一堆竖线);
- 内联 HTML 标签被吞:<b>x</b> 只剩文本、没有粗体 —— 而**设计稿示例文案自己就是 HTML**(<b>10:00</b>、<div class="img">);
- 裸 URL(autolink)不可点:探针实测 Markwon 对裸链接**不产出任何 span**(D4 已决定修复,机制见 §8.4)。

---

## 2. 目标与非目标

### 目标

| 编号 | 目标 | 验收方式 |
|---|---|---|
| G1 | 设计稿 .md 定义的样式(**除 §7 末尾声明的 code chip 圆角/内边距偏差外**)全部由**设计 token**驱动,不硬编码 | JVM 断言:把渲染出的 span 拿去 `updateDrawState(paint)` 后读 Paint 属性 == 从 @color/@dimen 解析出的真实值(`MarkwonTheme` 的链接色/代码字号等**无公开 getter**,只能这样观测,见 F21) |
| G2 | 图片能加载时显示真图;不能加载时显示设计稿 .img 占位(满宽/90dp/圆角10dp/渐变/居中"图片") | JVM 断言占位 drawable 的几何/配色 + 自定义 `ImageSizeResolver` 在给定 canvasWidth 下的返回值;真机 Espresso 断言 span 存在(F24:占位不是 View) |
| G3 | 资源 URL 识别**逐字镜像**服务端 resURLRe,支持绝对与相对两种形式 | JVM 用例 + **从服务端源码提取正则字符串做相等断言**(样例比对盖不住字符级漂移) |
| G4 | 按**资源 id**(内容寻址、不可变)做内存+磁盘缓存键 | JVM 断言 `ImageRequest` 的 `memoryCacheKey`/`diskCacheKey` == id;**不**断言缓存文件名(条目名是键的哈希) |
| G5 | 任何加载失败(403 过期 / 404 回收 / 网络失败 / 语法非法)都落到占位,不崩溃、不空白 | Espresso 真机用例(过期 URL / 坏 URL) |
| G6 | 显式 Markdown 链接可点,交给系统处理 | Espresso 用例 + 无 Activity 时的降级分支 |
| G7 | 设计稿示例文案里的常用内联 HTML 标签不再丢失语义(见 §12 D1) | JVM 用例(纯函数) |
| G8 | 裸 URL(autolink)自动可点,且**代码块/行内代码里的 URL 不得被链接化** | JVM 纯函数用例 + Espresso 点击断言 |

### 非目标(明确排除)

1. **不引入 io.noties.markwon:image / image-coil**(理由见 §3 F3:后者硬绑 coil-base:0.13.0);
2. 不做音频/视频**播放器**、不做文件下载管理、不做上传(＋ 入口保持 gone,与既定决策一致);
3. 不启用 GFM 表格 / 删除线 / 任务列表 / 语法高亮扩展(设计稿未要求);
4. 不引入 Markwon 的 linkify 扩展依赖(io.noties.markwon:ext-linkify)——裸 URL 可点由**自有预处理**实现(见 §8.4),因此它仍在 C1 的约束内;
5. 不做图片全屏查看 / 保存 / 分享;
6. 不新增客户端换签接口(网关 spec **§2 非目标(第 40 行)**与 **§17(第 651 行)** 明确排除 POST /api/res/<id>/sign;注意**不在** §6.6);
7. 不改 MQTT 报文格式、不改 core/ 协议、不改 Room schema;
8. 不改设计稿已定的其他视觉参数(折叠 5 行 + .fade 38dp 等)。

---

## 3. 已验证的关键事实(设计前提)

> 全部为本次实测:javap 反编译本机 Gradle 缓存里的 AAR、Maven Central 实测 POM、仓库源码逐行核对。

| 编号 | 事实 | 证据 |
|---|---|---|
| F1 | CorePlugin 只注册 9 个 span factory(共 10 次 setFactory,CodeBlock 复用),**不含** ImageSpanFactory;但它**已实现** Image visitor(CorePlugin$8):无 factory 时只保留 alt 文本,有 factory 时才 setSpans | javap -p -c io/noties/markwon/core/CorePlugin.class |
| F2 | core 提供全部所需扩展点且均为 public:ImageSpanFactory() 无参构造、MarkwonSpansFactory.Builder.setFactory(Class,SpanFactory)、MarkwonConfiguration.Builder.asyncDrawableLoader(...)/imageSizeResolver(...)、抽象类 AsyncDrawableLoader{load,cancel,placeholder}、AsyncDrawable{getDestination,setResult,hasResult,initWithKnownDimensions}、AbstractMarkwonPlugin.configureTheme(MarkwonTheme.Builder)、MarkwonTheme.Builder 的 23 个 setter | javap 逐个签名核对 |
| F3 | io.noties.markwon:image:4.6.2 只依赖 core;**image-coil:4.6.2 依赖 coil-base:0.13.0**(Coil 0.x) | Maven Central 实测 POM |
| F4 | 官方适配器跨了一个 API 世代:它绑定 **coil-base 0.13.0**(Kotlin 1.4.0 世代),而我们要用的 2.x 是 Kotlin 1.9/2.0 世代;`coil-base` 这一坐标在 2.x **仍然存在**(2.6.0 POM 仍引用它),所以风险不是"模块消失",而是"按 0.13.0 编译的适配器在 2.x 运行期是否二进制兼容"⇒ 本设计**不依赖它** | F3 + coil-base 0.13.0/2.6.0 POM 与类清单实测 |
| F5 | **依赖版本必须取 2.6.0,不能取 2.7.0**:2.7.0 的 POM 依赖 **kotlin-stdlib 2.0.0**(Kotlin 2.0 编译),而项目是 **Kotlin 1.9.24**;1.9 编译器拒绝 2.0 metadata(报 `binary version of its metadata is 2.0.0, expected 1.9.0`;此为 Kotlin 已知行为,本轮**未实编译复现**,但 POM 版本差已实测)。实测各版本:2.7.0→stdlib 2.0.0 / **2.6.0→1.9.22** / 2.5.0→1.9.10 / 2.4.0→1.8.21;coil 2.6.0 的 AAR minSdk=21 ≤ 项目 29 | POM + AAR manifest 实测 |
| F6 | AndroidManifest 已设 android:usesCleartextTraffic="true" ⇒ Coil 可加载 http:// 资源 | AndroidManifest.xml:21 |
| F7 | 服务端读取端点:GET /api/res/<id>/<exp>/<sig>.<ext>;id 22 / exp 6 / sig 22,扩展名在最后且 1-5 位;签名在**路径**里;**无认证头**,仅验签 | server/handlers/resource.go Read;server/resource/sign.go ParseReadPath |
| F8 | 读取响应头:Content-Type(扩展名白名单映射,含 audio/*)、ETag: "<id>"、Cache-Control: public, max-age=<cache_max_age_seconds>(默认 3600)、X-Content-Type-Options: nosniff | server/handlers/resource.go:279-282;server/config/config.go:87-88 |
| F9 | 错误码:过期或签名不符 403;索引无此 id / ext 不符 404;路径段语法非法 400;enabled=false 404 | 服务端 spec §6.3/§6.4 + 源码 |
| F10 | 服务端识别正则在 server/resource/parse.go:10(见 §6.1) | 源码 |
| F11 | /messages 读出口会**重签**:Rewriter.Rewrite(content, baseURL) 只重签本服务的 /api/res/...,库内 content 不变。推进条件是"剩余有效期 < access_window_advance_seconds"(默认 = expiry/2 = 302400s;expiry 默认 604800s);推进**不会**让已发出的旧 URL 立即失效 —— `Signer.Verify` 只校验 `exp > now` 与 HMAC,旧 URL 在**其自身 exp 之前一直有效** ⇒ 客户端真要遇到"URL 过期"需离线 > 7 天 | rewrite.go:47、sign.go:96-120、config.go:75-76/111-114/319-320 |
| F12 | id = base64url_raw(sha256(blob)[0:16]) ⇒ **内容寻址、内容不可变**,ETag 就是 "<id>" ⇒ 按 id 做缓存键是安全的 | 服务端 spec §6.1/§6.5 |
| F13 | 设计 token 与 Android 资源名的既有映射:--brand→@color/colorPrimary、--mut→@color/textSecondary、--codebg→@color/colorCodebg、--line→@color/colorLine、--ink→@color/onSurface | DesignTokenTest.kt:122-140 |
| F14 | 三处正文渲染入口共用 Markdown.render:MessageItemView(列表卡片,折叠 5 行)、ConversationAdapter(会话详情)、MessageDetailFragment(详情,不折叠)⇒ 改一处三处生效 | 仓库 grep |
| F15 | Markwon 提供 setMarkdown(TextView,String) / setParsedMarkdown(TextView,Spanned);AsyncDrawableScheduler.schedule/unschedule(TextView) 是 public static | javap io/noties/markwon/Markwon.class、.../image/AsyncDrawableScheduler.class |
| F16 | Markwon 里图片落点是**内联** ReplacementSpan(AsyncDrawableSpan),而设计稿 .img 是**块级 div** ⇒ "独占一行、满宽 90dp"需额外界定,见 §5 | javap AsyncDrawableSpan + 设计稿 CSS |
| F17 | **commonmark 0.13.0(com.atlassian.commonmark)原生支持尖括号 autolink**:`<https://example.com/a>` 渲染后产出 Markwon 自己的 **LinkSpan**,文本即 URL ⇒ 裸 URL 可点可零新增依赖实现;而裸 `https://...` 不产出任何 span | 探针实测(产物 `client/android/app/build/link-probe.txt`);AST 已复核为 `Paragraph > Link > Text` |
| F18 | 渲染后跑 `Linkify.addLinks(spanned, WEB_URLS)` 虽然能给裸 URL 加 **URLSpan**,但**会把行内代码里的 URL 也链接化**(探针实测:含裸 URL 的行内代码段落得到 CodeSpan + 2 个 URLSpan),且颜色走 textColorLink 而非 Markwon 主题 ⇒ 该机制被否 | 探针实测产物 `link-probe.txt` |
| F19 | **`setParsedMarkdown` 不绑定图片刷新调度**:`MarkwonImpl.setParsedMarkdown` 只做 beforeSetText → setText → afterSetText;**整个 core 只有 AsyncDrawableScheduler 自己的内部类引用它**;而 `loader.load()` 只在 `AsyncDrawable.setCallback2(非空)` 的 `result==placeholder` 分支被调用 ⇒ **赋值后必须显式 `AsyncDrawableScheduler.schedule(tv)`**,否则图片永远停在占位 | javap MarkwonImpl / AsyncDrawable.setCallback2 / AsyncDrawableScheduler |
| F20 | **正文会变 clickable**:`CorePlugin.afterSetText` 在 `movementMethod == null` 时**自动** `setMovementMethod(LinkMovementMethod)`;AOSP 的 TextView 在 movementMethod 非空时会 `setClickable(true)`,触摸事件被正文消费 ⇒ 条目点击(进详情)会失效,必须把正文点击转发到条目 | javap CorePlugin.afterSetText + AOSP TextView 字节码 |
| F21 | `MarkwonTheme` **只公开 6 个 getter**(getBlockMargin/getBlockQuoteWidth/getBulletWidth/getCodeBlockMargin/getCodeBackgroundColor(Paint)/getCodeBlockBackgroundColor(Paint));linkColor/codeTextSize/blockQuoteColor/codeTextColor 是 protected 字段**无 getter** ⇒ 断言只能观测 span 的 Paint | javap MarkwonTheme |
| F22 | `blockMargin` **同时是列表缩进**:BulletListItemSpan/OrderedListItemSpan.getLeadingMargin 都用 `theme.getBlockMargin()`,默认 24dp ⇒ 不能拿它当引用块缩进 | javap BulletListItemSpan + MarkwonTheme.builderWithDefaults |
| F23 | core 的 SoftLineBreak **只 append 字符 0x20(空格)**,不是换行 ⇒ D1 的 br→换行必须落成 hard break(行尾两空格+换行) | javap CorePlugin$12 |
| F24 | `AsyncDrawable.<init>` 里**先**调 `loader.placeholder(this)` 再 setPlaceholderResult(此刻 canvasWidth=0);可用宽度只在 `AsyncDrawableSpan.draw` → `initWithKnownDimensions` 之后才有 ⇒ 占位只能给**静态宽度**,"满宽 / 240dp 上限"必须由自定义 `ImageSizeResolver.resolveImageSize(AsyncDrawable)` 实现 | javap AsyncDrawable.<init> / AsyncDrawableSpan.draw / ImageSizeResolver |
| F25 | 内容消费点**共 5 处**:3 处 `Markdown.render` + `PlainSummary`(会话摘要:裸 URL 不处理,会把整条签名 URL 显示出来)+ `NotificationHelper`(通知正文直接 setContentText/BigTextStyle,原样显示 markdown 与 URL) | PlainSummary.kt:11-24、NotificationHelper.kt:100-101 |

---

## 4. 设计约束

- **C1 只用 Markwon core**:不新增任何 io.noties.markwon: 扩展依赖(F2 已证明 core 的扩展点足够)。
- **C2 唯一新增依赖**是 **io.coil-kt:coil:2.6.0**(版本理由见 F5:2.7.0 是 Kotlin 2.0 编译,与项目 Kotlin 1.9.24 不兼容),且只为"取图 + 缓存";不得为了取图再引入自研 okhttp 下载器(避免两套网络栈)。若将来升级项目 Kotlin,再评估升 Coil。
- **C3 不硬编码视觉数值**:颜色/尺寸一律走 @color/@dimen,并被测试比对。
- **C4 识别规则防漂移**:客户端正则与服务端 `resURLRe` 必须**逐字相同**,断言方式 = 从 `server/resource/parse.go` 提取正则**字符串相等**(样例比对盖不住字符级漂移)。另:客户端的"像资源"与服务端的"可读"不是同一判据(服务端还要 validID + **Strict** base64url + `/api/res/` 大小写敏感,见表 §6.1),两者都要各自设断言。ext→kind 的真值源是 **`config.AllowedKinds` 的 `KindForExt`**(config.go:135),不是 `handlers.mimeForExt`。
- **C5 降级方向安全**:任何失败都必须落到占位,不允许空白、抛异常、撑破布局。
- **C6 不可变假设**:按 id 缓存的前提是 F12;若服务端将来允许资源内容替换,本缓存策略必须重评。
- **C7 不动既有边界**:不改 core/ 协议、不动 MQTT 报文、不动 Room schema、不隐藏既有能力、不引入开源 App 代码。
- **C8 离线可用**:已缓存图片离线可见;未缓存且 URL 失效 → 占位(见 §9)。

---

## 5. 架构与实现方案选择

### 5.1 需要先拍板的技术选择:图片怎么变成"块"

设计稿 .img 是块级 div(独占一行、满宽、固定 90dp 高),而 Markwon 的图片是内联 ReplacementSpan(F16)。三条路线:

| 方案 | 做法 | 优点 | 代价/风险 |
|---|---|---|---|
| **A1 内联图片 + 自研 loader** | 注册 core 的 ImageSpanFactory,注入 Coil 支撑的 AsyncDrawableLoader;占位 drawable 自带固有尺寸;normalize 阶段保证图片独占段落 | 改动最小(只动 Markdown.kt + 新增 plugin/loader);三处渲染点把直接赋值换成 setParsedMarkdown | "满宽"要与 ImageSize/AsyncDrawable 的尺寸解析机制搏斗(core 无尺寸语法解析器);窄屏/长文换行边界多 |
| **A2 拆分文本块 + 图片块** | 正文按"文本段 / 图片块"切成多个视图,图片块用真 ImageView + 渐变 shape + 居中"图片"TextView | 与设计稿块级语义完全一致;样式全走 XML,Espresso 好断言 | 三处布局要从"单个 TextView"变成"容器 + 动态子视图";**列表卡片的折叠 5 行 .clamp + .fade 依赖单 TextView 的 maxLines,多子视图下要重新实现** —— 代价最大 |
| **A3 折中(推荐先做)** | 正文仍保持 Markwon 单 TextView(**折叠机制完全不动**);图片走内联 span。尺寸必须分两段(F24):`placeholder()` 期只能给**静态**尺寸(资源里定死的高度/宽度上限),真正的"满宽"由**自定义 `ImageSizeResolver.resolveImageSize(AsyncDrawable)`** 在 draw 期提供(此处能拿到已注入的 `getLastKnownCanvasWidth()`,用 `getResult()==placeholder` 区分占位/真图并可施加 240dp 上限);normalize 保证独占段落;**赋值后必须显式 `AsyncDrawableScheduler.schedule(tv)`**(F19) | 保留现有折叠逻辑,改动可控;真机验证成本低 | 必须自研 `ImageSizeResolver`(默认 `ImageSizeResolverDef` 在 IMAGE_SIZE==null 时**只缩不放**,做不到满宽);第 0 步真机判定 = 占位满宽、独占一行、窄屏 360dp 不裁切不撑破卡片;不达标升级 A2 |

**推荐 A3,并把 A2 作为已设计的退路**:若第 0 步真机验证发现占位无法稳定满宽/无法独占一行,则按 A2 重做(此时代价集中在折叠逻辑,需另行评估)。

### 5.2 新增

| 文件 | 职责 |
|---|---|
| ui/markdown/ResourceUrl.kt | ResourceUrl.findAll(text): List<ResourceRef>(镜像 F10 正则);ResourceRef(id, exp, sig, ext, rawUrl);ResourceKind(image/audio/other,映射对齐服务端 **config.AllowedKinds 的 KindForExt**,默认 image/audio) |
| ui/markdown/MarkdownNormalizer.kt | 纯函数(编号即管线顺序):(1) D1 的常用内联 HTML→Markdown(**分段处理,代码区与既有 `<...>` 不动**;br→hard break,见 F23);(2) **裸资源 URL 转成可渲染形态**(image kind → `![](url)`,audio/other → 对应占位),见 §8.2/§8.3;(3) 图片独占段落;(4) 其余裸 URL 交 BareUrlLinker |
| ui/markdown/BareUrlLinker.kt | 纯函数:把裸 URL 包成 `<url>` 尖括号 autolink(F17);跳过行内代码、围栏代码、既有链接目标、既有 `<...>`、以及被资源渲染接管的 `/api/res/...` |
| ui/markdown/DesignMarkdownTheme.kt | AbstractMarkwonPlugin 子类,把 §7 的映射表写进 configureTheme(MarkwonTheme.Builder) |
| ui/markdown/DesignSpans.kt | 自定义 `BlockQuoteSpanFactory`:竖线沿用 core,额外返回 `ForegroundColorSpan(--mut)` 实现"引用块文字色";缩进由覆写 `getLeadingMargin()` 返回 `md_quote_width + md_quote_pad`(3 + 8 = 11dp),**不动 blockMargin**(F22) |
| ui/markdown/MessageLinkResolver.kt | 自定义 `LinkResolver`:`ACTION_VIEW` 抛 `ActivityNotFoundException` 时 Toast + 日志(core 默认 `LinkResolverDef` 只 `Log.w`,不会 Toast) |
| ui/markdown/ResourceImagesPlugin.kt | AbstractMarkwonPlugin 子类:注册 ImageSpanFactory、注入 AsyncDrawableLoader 与 ImageSizeResolver |
| ui/markdown/CoilAsyncDrawableLoader.kt | AsyncDrawableLoader 实现:`placeholder()` 返回占位 drawable(**只用静态尺寸**,因为此刻没有 canvasWidth,F24);`load()` 用 Coil 按 id 缓存键取图并 `setResult()`;`cancel()` 取消请求(触发时机见 §5.3 的 adapter 行:I1) |
| ui/markdown/ImagePlaceholderDrawable.kt | 自绘:圆角 10dp + 135 度渐变 + 居中 12sp"图片"(--mut) |
| ui/markdown/MessageResources.kt | 把正文里的资源引用解析成"可展示项"列表(供音频/文件占位与测试使用) |
| res/values/md_dimens.xml + res/values/md_colors.xml | 尺寸:md_img_h=90dp、md_img_radius=10dp、md_img_gap=6dp、md_img_label=12sp、md_code_text=12.5sp、md_quote_width=3dp、md_quote_pad=8dp;颜色:md_img_from=#CFE0F5、md_img_to=#E7D8F5(设计稿里的**字面量色**,不随主题变,故不进 values-night) |

### 5.3 修改

| 文件 | 改动 |
|---|---|
| ui/Markdown.kt | 按 uiMode 缓存 `Markwon.builder(ctx).usePlugin(DesignMarkdownTheme(ctx)).usePlugin(DesignSpans(ctx)).usePlugin(ResourceImagesPlugin(loader)).usePlugin(自定义 linkResolver).build()`(builder 会自动带 CorePlugin);`render()` 先过 MarkdownNormalizer(顺序见 §5.2);新增 **`apply(tv, content)` = `setParsedMarkdown(tv, spanned)` + `AsyncDrawableScheduler.schedule(tv)`** —— 必须显式 schedule(F19:`setParsedMarkdown` 不会绑定;`loader.load()` 只由 `setCallback2(非空)` 触发) |
| ui/list/MessageItemView.kt、ui/ConversationAdapter.kt、ui/MessageDetailFragment.kt | 正文改为 `Markdown.apply(body, content)`;**正文会因 LinkMovementMethod 变成 clickable 并吞掉条目点击(F20)⇒ 必须给正文 `setOnClickListener` 转发到条目点击回调**(MessageAdapter.kt:19 / ConversationAdapter.kt:89 / 详情页的卡片点击);alt 文本无需额外处理(留作 span 覆盖文本,见 §8.1) |
| 两个 adapter(MessageAdapter / ConversationAdapter) | 新增 `onViewRecycled`:对正文 `AsyncDrawableScheduler.unschedule(tv)`,以触发旧 drawable 的 `setCallback2(null)` → `loader.cancel()`,避免 in-flight 请求泄漏与旧结果回调到已回收 View(I1) |
| ui/theme/ThemeController.kt 或 Markdown 单例 | **运行时切深色必须失效 Markwon 缓存**:主题切换走 `AppCompatDelegate.setDefaultNightMode`(只重建 Activity,不杀进程),而 Markwon 在构建时就把 `@color` 解析成了 int ⇒ 按 `uiMode` 缓存/重建(I2) |
| NoticeApp.kt | Coil `ImageLoader` **惰性单例**(`by lazy`,共享磁盘缓存),注入 ResourceImagesPlugin(与 §11"惰性初始化"口径统一,I7) |
| app/build.gradle.kts(测试依赖) | `androidTestImplementation("androidx.test.espresso:espresso-intents:3.5.1")`(用例 11 要断言 ACTION_VIEW) |
| ui/PlainSummary.kt | 摘要里**裸资源 URL 折叠为「图片/音频/文件」**(现状只处理 `![](url)`/`[t](url)`,裸签名 URL 会整条显示,I9) |
| notify/NotificationHelper.kt | 通知正文与摘要同口径折叠 markdown 标记与资源 URL(现状直接 setContentText,会把 `![](/api/res/...)` 原样显示,I9) |
| app/build.gradle.kts | implementation("io.coil-kt:coil:2.6.0")(**不要写 2.7.0**,见 F5) |
| res/values/colors.xml + values-night/colors.xml | 仅当 §7 需要新语义色时新增(优先复用 F13 既有映射) |

### 5.4 删除

无。

---

## 6. 资源识别与 URL 解析契约

### 6.1 识别正则(必须与服务端逐字一致)

服务端 server/resource/parse.go:10:

```
(?i)(https?://[^\s"'<>)\]]*)?(/api/res/([A-Za-z0-9_-]{22})/([A-Za-z0-9_-]{6})/([A-Za-z0-9_-]{22})\.[A-Za-z0-9]{1,5})
```

- 第 2 组是**带路径的整体**;id/exp/sig/ext 分别是第 3/4/5 组与末段。
- scheme+host 前缀是**可选**的:相对形式 /api/res/... 真实存在(server/broker/broker_test.go:233 就是一例)。
- 去重语义服务端为**按 id 去重、保持出现顺序**(ExtractIDs);客户端识别时可去重,但**渲染不去重**(同一 URL 出现两次要产生两个占位)。
- **客户端"像资源"≠服务端"可读"**:服务端 `Read` 还要 `validID(id)`、`exp`/`sig` 必须 **`base64.RawURLEncoding.Strict()`** 解码成功(长度 6/22)、路径前缀 `strings.CutPrefix(urlPath, "/api/res/")` **大小写敏感**(`(?i)` 只作用于客户端与我方正则)。因此存在"正则匹配但服务端 400/403"的输入(如 `/API/RES/...`、非严格 base64url)。

### 6.2 URL 补全

| 形式 | 处理 |
|---|---|
| 绝对(http(s)://host/...) | 原样使用。**不做任何 host 改写/重编码**,避免破坏签名路径 |
| 相对(/api/res/...) | 用 NoticeConfigStore.load() 的 **host + httpPort(默认 9090)** 拼 `http://<host>:<httpPort>`——**`port` 是 MQTT 的 9091,用错必失败**(history sync 已是此口径:NoticeRepository.kt:352;`/messages` 与 `/api/res` 同属 HTTP mux:server/main.go:293)。配置缺失 → 占位 + 记一次日志 |

### 6.3 缓存键

- **内存与磁盘缓存键都用资源 id**(依据 F12:内容寻址、不可变;ETag 即 id)。
- 实现:ImageRequest.Builder(ctx).data(absoluteUrl).memoryCacheKey(id).diskCacheKey(id)(2.6.0 已确认这两个 setter 存在)。
- **可测性**:缓存键能在 JVM 直接断言(arguments 不受实现细节影响)——构造 request 后取 `memoryCacheKey`/`diskCacheKey` == 资源 id。**不要**用"磁盘缓存文件名"来断言:Coil/OkHttp 的磁盘缓存条目名是键的哈希,不是明文 id。
- 目的:签名 URL 每次重签都会变(段值变化),若以 URL 为键则每次重进页面都重新下载;以 id 为键则一次下载长期复用。
- **已知限制**:scheme 硬编码 `http://`。服务端 baseURL 会用 `X-Forwarded-Proto` 推导 https,而签名 URL 本身不含 scheme ⇒ 相对形式在 TLS 部署下会拼错。本期接受(内网明文部署),记为已知限制。
- **未验证**:“URL 已过期但磁盘缓存命中 ⇒ 不发网络请求”依赖 Coil 在走网络前先查磁盘缓存。本轮只核实了缓存键 API 与 `Cache-Control/ETag` 的存在,**未运行验证**;实现后需专门验一次(§10.1 用例 9、R12)。

### 6.4 过期语义(F11 的直接后果)

| 情况 | 行为 |
|---|---|
| URL 未过期 | 正常加载 |
| URL 已过期,但磁盘缓存有该 id | 命中缓存,**不发请求**(用户仍看到图) |
| URL 已过期且无缓存 | 403 → 占位 + 日志。**不做自动重签**(非目标 6);下次 history sync(F11)会带来新签名,重新进入即可加载。按 F11,URL 有效期 7 天,真正过期需长期离线 |

---

## 7. Markdown 样式映射表(设计 token -> MarkwonTheme)

全部取自 §1 的设计稿原文与 F13 映射;设计稿未定义的项目**只取既有语义色,不臆造新数值**。

| 设计稿 | 目标值 | MarkwonTheme.Builder |
|---|---|---|
| .md a | --brand(@color/colorPrimary:浅 #1565C0 / 深 #5AA7F0) | linkColor(...) + isLinkUnderlined(false)(设计稿无下划线) |
| .md code 底色 | --codebg(@color/colorCodebg:#ECEEF1 / #262B34) | codeBackgroundColor(...) |
| .md code 字号 | 12.5px | codeTextSize(**px**)——MarkwonTheme 的尺寸按 px 使用,故取 resources.getDimensionPixelSize(R.dimen.md_code_text);12.5sp 在 density 3 下取整为 38px(≈12.67sp),偏差 0.17sp 记录在容差内 |
| .md code 字体 | ui-monospace,monospace | codeTypeface(Typeface.MONOSPACE) |
| .md 文字色(代码继承) | --ink | **无需设置**:`codeTextColor` 默认 0,`applyCodeTextStyle` 在 0 时不改色,代码文本自然继承 TextView 的 --ink(原表把它列为 setter 是多余的) |
| .md .quote 竖线 + 文字色 | 3px --mut;文字 color:--mut | 竖线:blockQuoteWidth(3dp) + blockQuoteColor(@color/textSecondary);**文字色 core 没有通道**(整个 core 无任何类引用 ForegroundColorSpan),由自定义 BlockQuoteSpanFactory 额外返回 `ForegroundColorSpan(--mut)` |
| .md .quote 缩进 | padding-left:8px | **不能用 blockMargin**:它同时是列表缩进且默认 24dp(F22),改了会连带移动列表符号 ⇒ 由自定义 QuoteSpan 覆写 `getLeadingMargin()` 返回 `md_quote_width + md_quote_pad`(3 + 8 = 11dp;等价于 CSS 的 `border-left:3px + padding-left:8px`) |
| .md .img | 90dp / 圆角 10dp / 渐变 / "图片" 12sp --mut / 上边距 6dp | 不走 theme,见 §8 |

设计稿**未定义**、因此沿用既有语义色(不新增创意):

| 项 | 取值 | 理由 |
|---|---|---|
| thematicBreakColor / thematicBreakHeight(分隔线) | @color/colorLine / 1dp | 与 .flist 分隔线同色 |
| headingBreakColor / headingBreakHeight | **保持 Markwon 默认(透明、不画)** | 原表设成 --line 会在 H1/H2 末尾画出一条设计稿没有的 1dp 线,故不设;标题字号倍数保持默认(设计稿未定义标题样式) |
| listItemColor / bulletWidth / bulletListItemStrokeWidth | @color/textSecondary / 保持默认 | 设计稿未定义列表符号 |

**本期不实现 / 必须记录的偏差**:

- `code` chip 的 `border-radius:4px` 与 `padding:1px 4px`:**不实现**。core 的 `CodeSpan` 只把 `TextPaint.bgColor` 设成底色(直角、贴字),复刻圆角与内边距需要自绘 ReplacementSpan;收益小、风险高,故只对齐底色/字号/等宽。
- `code` 字号 12.5sp 在 density 3 下取整为 38px(≈12.67dp)。

---

## 8. 图片与资源展示规格

### 8.1 图片(jpg/jpeg/png/gif/webp)

| 状态 | 展示 |
|---|---|
| 加载中 / 加载失败 / URL 过期且无缓存 | 设计稿占位。**尺寸分两段**(F24):`placeholder()` 只能给静态尺寸,因此占位 drawable 以"资源里定的宽度上限 x md_img_h(90dp)"构造;真正满宽由自定义 `ImageSizeResolver` 在 draw 期用 `getLastKnownCanvasWidth()` 覆盖。圆角 md_img_radius(10dp)、135 度线性渐变 md_img_from -> md_img_to(设计稿字面量色,不随主题)、居中 md_img_label(12sp)"图片"(--mut) |
| 加载成功 | 真图满宽等比(同样由上述 resolver 定尺寸),高度上限 240dp(D3);圆角用 coil-base 自带的 `RoundedCornersTransformation`(无额外 artifact)或自绘。**未验证**:Coil 默认 `DisplaySizeResolver` 的下采样尺寸与"满宽"是否一致,实现第 0 步一并验证 |
| 点击行为 | **本次图片不可点**(非目标 5);可点的只有链接 |
| 独占一行 + 上下 6dp | MarkdownNormalizer 保证"仅由图片组成的段落"前后各留一个空行;`md_img_gap`(6dp)对内联 ReplacementSpan **没有 margin 通道**,只能由占位 drawable 自绘上/下内边距实现(设计稿 `.img{margin-top:6px}`,下边距按段落空行体现) |
| alt 文本 | Markwon 没有 contentDescription 通道:alt 文本作为 ReplacementSpan 覆盖的**文本内容**留在 TextView 里(视觉被 drawable 取代),读屏据此朗读,无需额外处理 |
| 列表卡片折叠 | 列表卡片仍用 5 行 `maxLines` clamp(不动):图片占位参与行数计算,一张 90dp 图在 5 行内**可能被裁切**——这是既有折叠语义的预期结果;详情页不折叠、完整显示 |
| 裸资源 URL(非 `![](url)`) | 由 MarkdownNormalizer 步骤 (2) 转成 `![](url)`(image kind)或对应占位行(audio/other),见 §8.2/§8.3 |

### 8.2 音频(m4a/mp3/webm/ogg/wav;服务端白名单 F8 包含音频)

设计稿只定义了图片占位,**没有**音频样式。本次按 §12 D2 的默认处理:**一行可点占位**("音频" + 文件名/主机),点击交给系统;不播放、不预下载。

落地方式:裸音频 URL 由 MarkdownNormalizer 步骤 (2) 替换为该占位;若是 `[文案](audioUrl)` 形式,则替换文案为占位文本。

### 8.3 其他

同上,**一行可点占位**("文件")。

> **可达性提示**:默认配置下服务端只允许 image/audio 两组扩展名,未知扩展名上传直接 400(`server/handlers/resource.go:122-126`);因此本节的"文件"占位**只在服务端通过 `allowed_kinds` 扩展了种类时才可能出现**,默认配置下不可达。保留它是为了不静默吞掉未知类型(属防御性分支,不是必需功能)。

### 8.4 链接(G6 + G8,D4 已决定要做)

两类链接都要可点,且都走**同一套 Markwon 链接管线**(LinkSpan + `linkColor` 主题 + LinkMovementMethod),因此颜色自动等于设计稿 `--brand`,无需额外配置:

| 形态 | 处理 |
|---|---|
| 显式 `[文案](url)` | Markwon 原生;点击交系统 `ACTION_VIEW` |
| 裸 `https://...` | **预处理包成 `<url>` 尖括号 autolink**(F17),再交给 Markwon;零新增依赖 |
| HTML `<a href="url">文案</a>` | 由 D1 的 HTML→Markdown 转成显式链接 |

`BareUrlLinker` 的语义(纯函数,逐条可测):

- **必须跳过**:行内代码(单反引号包裹)、围栏代码块(三反引号)、既有显式链接的目标 `](...)`、既有 `<...>`、以及被资源渲染接管的 `/api/res/...`(含相对与绝对形式,它们由 §8.1/§8.2/§8.3 的占位接管,避免出现"同一 URL 既是占位又是链接");
- **URL 边界**:从 `https?://` 起到空白或 `<>"` 止;再去掉结尾的 ASCII 标点 `.,;:!?` 与全角标点 `，。；：！？、`,以及未成对的 `)`/`]`/`}`;
- **不做**:裸 `www.` 前缀、裸邮箱、非 `http(s)` 协议(YAGNI,设计稿未涉及)。

- 点击:`LinkMovementMethod`(注意 **F20**:它会让正文变 clickable 吞掉条目点击,必须把正文点击转发到条目) + **自定义 `LinkResolver`** 交系统 `ACTION_VIEW`;`ActivityNotFoundException` → Toast + 记日志(核心默认的 `LinkResolverDef` 只 `Log.w`,要 Toast 必须自己注入 resolver)。

**为什么不采用"渲染后 Linkify"**(已在 F18 实测否决):它不产出 Markwon 的 `LinkSpan`,颜色会退回 `textColorLink`,并且**会把行内代码里的 URL 也变成可点**——这是语义错误。

---

## 9. 错误与降级矩阵

| 场景 | 服务端 | 客户端行为 | 是否重试 |
|---|---|---|---|
| 签名过期 | 403 | 有缓存 → 命中缓存;无缓存 → 占位 + 日志 | 不重试(等 history sync 换签) |
| 资源被 GC 回收 | 404 | 占位 + 日志 | 不重试 |
| 客户端正则**不匹配** | - | 不认为是资源 → 按普通文本/链接渲染 | - |
| 正则匹配但服务端拒绝(非严格 base64url、`/API/RES/` 大小写不匹配、ext 与索引不符) | 400 | **占位 + 日志**(不是"当普通文本"——见 §6.1"客户端像资源 ≠ 服务端可读") | 不重试 |
| resource.enabled=false | 404 | 占位 | 不重试 |
| 网络失败 / 超时 | - | 占位;Coil 按自身默认策略重试 | Coil 默认 |
| 配置缺 host(相对 URL) | - | 占位 + 记一次日志 | 不重试 |
| 磁盘缓存命中 | 不发请求 | 直接显示 | - |
| 图片解码失败 | 200 | 占位 | 不重试 |

---

## 10. 测试策略与验收标准

### 10.1 JVM(Robolectric / 纯 JVM,无设备无网络)

| # | 用例 | 断言要点 |
|---|---|---|
| 1 | ResourceUrlTest | 绝对/相对、大小写不敏感、22/6/22 边界、id 长度错、sig 非 22、ext 超 5 位;非法输入返回空。**注意**:客户端只判"像资源"(与服务端"可读"不同,见 §6.1),因此这里**不**断言服务端语义 |
| 2 | ResourceUrlTest#regexMatchesServerSource | 从 `server/resource/parse.go` 提取正则**字符串**,与客户端常量做 **`assertEquals` 字符串相等**(样例比对盖不住字符级漂移);另设一组"服务端会拒绝但正则匹配"的用例(`/API/RES/...`、非严格 base64url 的 exp/sig),断言客户端**仍识别为资源**且走占位路径 |
| 3 | ResourceKindTest | ext -> kind 与服务端 **`config.AllowedKinds` 的 `KindForExt`**(config.go:135、默认表 config.go:127-131)一致(从源码读表比对);**不是** `handlers.mimeForExt`(那是 MIME 表) |
| 4 | MarkdownNormalizerTest | (a) 图片独占段落、同段图文混排拆分正确;(b) 裸资源 URL → `![](url)`(image)/ 音频占位(audio);(c) D1:标签转换 + **代码区与裸 `<` 不动**(`List<String>`、`a < b` 不被拆)+(d) **br 渲染级结果**:转换产物交给 Markwon **真的换行**(F23:br 必须落成 hard break,否则只会是一个空格)——只测纯函数属无牙 |
| 5 | BareUrlLinkerTest | 裸 URL 被包成 `<url>`;行内代码/围栏代码/既有链接目标/既有 `<...>`/`/api/res/...` **都被跳过**;结尾中文与 ASCII 标点被排除;`a < b` 这类不含 URL 的尖括号文本不被误伤;幂等(重复调用不二次包裹) |
| 6 | ImageSizingTest | **不**断言 `placeholder()` 的宽度(F24 下不可能拿到可用宽度):断言自定义 `ImageSizeResolver` 在给定 canvasWidth(如 1080/360dp 两档)与"这是占位/这是真图"两种输入下,分别返回 满宽+90dp 与 满宽+min(等比高,240dp) |
| 7 | DesignMarkdownThemeTest(观测 span,不读 theme) | 因 F21 无 getter:渲染 `[t](u)`/`` `c` ``/`> q` 后取 `LinkSpan`/`CodeSpan`/`QuoteSpan` 调 `updateDrawState(paint)`,断言 `paint.color == colorPrimary`、`paint.bgColor == colorCodebg`、`paint.textSize == md_code_text 的 px 值`;引用块断言自定义 span 的 `getLeadingMargin()` == md_quote_pad 且存在 `ForegroundColorSpan(textSecondary)`;**日夜两套**均校验 |
| 8 | ImagePlaceholderDrawableTest(几何为主) | 断言 drawable 的固有尺寸 == 静态上限 x 90dp、圆角半径 == md_img_radius、渐变端点为 md_img_from/md_img_to、文字 == "图片"。**像素断言不作为 JVM 主判据**:135 度渐变下左右中点是混色、圆角处角像素是透明,"四角为背景色"与"端点色"不能同真;像素判定移到真机(§10.2 用例 12) |
| 9 | CacheKeyTest | 用 Coil 的 `ImageRequest.Builder` 按实现构造请求,断言 `request.memoryCacheKey.toString() == id` 且 `request.diskCacheKey == id`(2.6.0 已确认有 `getMemoryCacheKey`/`getDiskCacheKey`) |

### 10.2 Espresso(真机 COL-AL10,非破坏性)

| # | 用例 | 断言 |
|---|---|---|
| 10 | 注入含 `![](/api/res/<合法段>/p.png)` 的消息 | 用**自定义 ViewAssertion 检查 span**(A3 下占位是 span 内的 drawable,不是 View,`matches(isDisplayed())` 无效):正文的 Spanned 里存在 `AsyncDrawableSpan` 且其 drawable 是我们的占位 |
| 11 | 注入过期/非法签名的资源 URL | 仍是占位 span,无崩溃、正文不空白 |
| 12 | 注入三点内容:显式链接 + 裸 URL + 行内代码里的 URL | 前两者可点并触发 `ACTION_VIEW`(需 `espresso-intents`);**行内代码里的 URL 不可点**;并对真图场景做一次**像素采样**(渐变占位 vs 真图的可区分特征) |
| 13 | **点卡片仍能进详情**(F20 回归) | 点击正文区域后仍进入消息详情页 —— 现有 6 个用例都不点正文,这条是新增的保护 |

### 10.3 E2E(run-e2e.sh 扩展,新增第 9 步)

起 broker -> `POST /api/res` 上传一张真实 PNG(token 已在脚本里:`notice123`) -> webhook 发含其 URL 的消息 -> 断言:

(1) **真图被真正拉取**:断言服务端 `/api/res/` 的请求计数/访问日志**增加**(工具无关、无需像素分析;脚本已具备 `adb reverse` 9090 与 `/metrics` 能力);
(2) **缓存生效**:kill broker 且**把 `BROKER_PID` 置空**(否则顶层 `trap cleanup EXIT` 会与"先停机再断言"打架)后重进页面,断言 `/api/res/` 计数**不再增加**且 App 无异常。

> 原稿曾要求"屏幕像素采样"与"停服后图片仍可见":脚本现状只有 `uiautomator dump`(文本)与末尾一次 `screencap -p`,**没有任何像素分析工具**。若坚持像素判定,必须新增宿主机 Python **虚拟环境** + Pillow 工具链并写进脚本;本轮把它降级为 §10.2 用例 12 的真机像素断言,E2E 只保留上面两条可用现有能力完成的断言。

### 10.4 负向对照(每条都要证明"测试有牙")

| 故意破坏 | 期望红 |
|---|---|
| 去掉 setFactory(Image::class.java, ImageSpanFactory()) | 用例 6 / 10 |
| 去掉 apply() 里的 `AsyncDrawableScheduler.schedule(tv)`(F19) | 用例 10 / 12 |
| 正文不转发点击(F20) | 用例 13 |
| linkColor 改回默认 | 用例 7(观测 span 版本) |
| 识别正则改坏 | 用例 1 / 2 / 11 |
| 缓存键改为 absoluteUrl | 10.3 的 (2) 与 §6.4 的"过期但有缓存"用例 |
| BareUrlLinker 不跳过行内代码 | 用例 5 / 11 |

### 10.5 验收标准

JVM 用例由 118 增至 **220**(25 个 suite)且 0 失败(实际交付实测,见 Task 11 报告;A2 改走块级 View 后 §10.1 的用例编号已不完全对应,数量以实际交付为准);真机 Espresso 基线由 6 增至 **11**(A2-5 改写真机用例后的实测基线,见 §15.8;原计划的用例 10/11/12/13 已按 A2 改写)且 0 失败;run-e2e.sh 9/9 PASS。

---

## 11. 依赖、体积与性能

| 项 | 说明 |
|---|---|
| 新增依赖 | io.coil-kt:coil:2.6.0(传递 okhttp / okio);**不用 2.7.0**(Kotlin 2.0 metadata,见 F5) |
| APK 体积 | 预估 +0.6-0.9MB,**实现后实测并记录**(不作为结论) |
| 磁盘缓存 | 沿用 Coil 默认:`maxSizePercent=0.02`,并**夹在 [10485760, 262144000](10MiB–250MiB)**(javap DiskCache$Builder 实测);不额外配置(YAGNI),实现后记录实际值 |
| 内存 | Coil 默认 BitmapPool + 按显示尺寸下采样(Coil 自动),解码在后台线程,不阻塞 UI |
| 冷启动 | ImageLoader 惰性初始化(首次渲染图片时),不在 NoticeApp.onCreate 同步构造 |
| Robolectric | 不实际发起网络请求:测试只断言占位几何/主题映射/缓存键,真实加载由 E2E 覆盖。**注意** `@GraphicsMode(NATIVE)` 依赖 `android-all-instrumented` SDK jar,而本机 `~/.robolectric/android-all-instrumented/` 为空(测试期需联网下载);离线容器里可能跑不了,故 §10.1 用例外把像素判定移到真机 |
| **未验证项**(实现前必须实测) | ① Coil 2.6.0 引入 okhttp 后与 JNA/uniffi 的运行期共存;② "URL 过期但磁盘缓存命中不发请求"的 Coil 内部顺序;③ A3 在真机 COL-AL10 上的满宽/独占行稳定性;④ APK 体积增量;⑤ `@GraphicsMode(NATIVE)` 在离线容器内是否可用 |

---

## 12. 待裁决项与已定案

**已定案**(用户 2026-09-19 裁决"按默认走"):D0=A3 先行(§5.1)、D1=纳入 HTML→Markdown、D2=音频/文件一行可点占位、D4=裸 URL 可点(§8.4)。下表保留原始权衡以便回溯:

| 编号 | 问题 | 推荐默认 | 影响 |
|---|---|---|---|
| **D0** ✅已定 | 图片块化路线 A1/A2/A3(§5.1) | **A3 先行**,第 0 步真机验证满宽占位;不达标升级 A2 | 决定 §5 的实现结构与工作量 |
| **D1** ✅已定 | 设计稿示例文案是 HTML,内联标签会被吞 | **纳入**:纯函数转换,标签清单 = b/strong→**、i/em→*、code→反引号、a href→[文案](url)、br→**hard break(行尾两空格+换行)**;`div.img` 这类无 URL 的装饰 div **解包保留内部文本**;其余未知标签一律解包去标签;**代码区与既有 `<...>` 不动**(F23 + 用例 4)。零新依赖、可测 | 不纳入则"按设计稿原文发消息看不到粗体" |
| **D2** ✅已定 | 音频/文件的展示方式(设计稿未定义) | **一行可点占位**("音频" / "文件"),不播放不下载 | 决定是否出现"未知类型静默消失" |
| **D3** ✅已定 | 真图版式(设计稿只画了占位) | 满宽等比,**高上限 240dp**。实现落点 = 自定义 `ImageSizeResolver`(§5.1 A3),占位与真图**共用同一个 resolver** 以保证宽度一致 | 与占位的固定 90dp 不一致是否可接受 |
| **D4** | 裸 URL 自动可点 | **已决定:要做**(G8,见 §8.4)。机制 = 预处理包 `<url>` 尖括号 autolink(F17):零新增依赖,且复用既有 LinkSpan/linkColor,颜色自动等于 `--brand` | 已定稿。否决"渲染后 Linkify"(F18:不产出 LinkSpan,且会把行内代码里的 URL 也链接化) |

---

## 13. 风险与影响面

| 编号 | 风险 | 缓解 |
|---|---|---|
| R1 | **图片永不加载**(已由复审证实的硬约束):`setParsedMarkdown` 不绑定调度,`loader.load()` 只由 `AsyncDrawable.setCallback2(非空)` 触发(F19) | `apply()` 内**显式** `AsyncDrawableScheduler.schedule(tv)`;rebind/回收前 `unschedule(tv)`。**实现第 0 步先做最小真机验证** |
| R2 | Coil 引入 okhttp 与现有 HttpURLConnection history sync 并存 | 两套互不干扰;实测 APK 构建 + 真机启动 + E2E |
| R3 | URL 过期且无缓存时用户看到占位 | 服务端既定非目标(网关 spec §2 第 40 行 / §17),本设计接受;history sync 后恢复。按 F11,实际需离线 > 7 天才遇到 |
| R4 | 相对 URL 补全依赖配置 host + **httpPort**(9090,不是 MQTT 的 port) | 用例覆盖 host/httpPort 组合(含端口写错会失败的断言);配置缺失时安全降级 |
| R5 | A3 的"满宽"在真机上不稳定 | 第 0 步验证;退路为 A2(已设计) |
| R6 | 折叠 5 行逻辑被破坏 | A3 不触碰;A2 需重做该逻辑(额外评估) |
| R7 | 裸 URL 预处理的边界(中文标点、代码区、资源 URL、`<` 文本) | 定为**纯函数 + 逐条用例**(用例 5)+ 负向对照;`BareUrlLinker` 幂等,重复规范化不产生 `<<...>>` |
| R8 | **正文 clickable 吞掉条目点击**(F20):SetMovementMethod 后正文可点,卡片进详情失效 | 正文点击转发到条目回调 + 新增回归用例 13 |
| R9 | **运行时切深色后 Markwon 仍用旧色**(I2):主题切换只重建 Activity,Markwon 在构建时已把 @color 解析成 int | Markwon 按 `uiMode` 缓存/重建;用例 7 覆盖日夜两套 |
| R10 | **RecyclerView 复用未取消请求**(I1):`cancel()` 只在 `setCallback2(null)` 触发 | adapter `onViewRecycled` → `unschedule(tv)`(触发 cancel) |
| R11 | okhttp 与 JNA/uniffi 运行期共存未验证 | 实现后实测构建 + 真机启动 + E2E(见 §11 未验证项) |
| R12 | Coil"磁盘缓存命中即不发请求"未验证 | 实现后按 §10.1 用例 9 与 E2E 第 9 步专门验一次;若不成立则 §6.4 的口径要改成"过期后仍可能发一次请求" |

影响面:ui/(**5 处内容消费点**:3 处 `Markdown.render` + `PlainSummary` + `NotificationHelper` + 新增 markdown 子包)、两个 adapter、NoticeApp、build.gradle.kts(含测试依赖 espresso-intents)、资源文件与测试。**不触及** core/、server/、MQTT 协议、Room schema。

---

## 14. 两阶段审核记录

### Stage-1(自审,2026-09-19)

自审对每条"suspect"断言做了**二次实测**,不靠印象。发现并已修复:

| # | 缺陷 | 级别 | 影响 | 修正 |
|---|---|---|---|---|
| S1-1 | 依赖版本写 2.7.0,而其 POM 依赖 kotlin-stdlib **2.0.0**;项目 Kotlin 1.9.24 无法消费 2.0 metadata | **阻断** | 一编译就报 metadata 版本不兼容 | 改 **2.6.0**(实测 stdlib 1.9.22);同步 F5/C2/§5.3/§11 |
| S1-2 | F4 写"Coil 2.x 已移除 coil-base"**与事实不符**(2.6.0 POM 仍引用 coil-base) | **阻断** | 以错误理由做技术选型 | 改为"适配器绑定 0.13.0 世代,风险是二进制兼容而非模块消失";结论(不依赖它)不变 |
| S1-3 | 用例 8 用 Robolectric 做**像素断言**,但默认 LEGACY 图形模式下 Canvas 绘制是 no-op | 重要 | 测试会假通过或假失败,等于没有保护 | 加 @GraphicsMode(NATIVE)(已确认 4.10.3 支持),并给"降级为几何/配色属性断言 + 真机像素"的退路 |
| S1-4 | 用例 10.3 断言"磁盘缓存文件以资源 id 命名" | 重要 | Coil/OkHttp 缓存条目名是键的**哈希**,断言必然失败 | 缓存键改在 JVM 断言(`memoryCacheKey`/`diskCacheKey == id`);E2E 改断言**断网/停服后图片仍可见** |
| S1-5 | 写"alt 文本作为 contentDescription 保留" | 重要 | Markwon 无该通道,属不可实现的要求 | 改为"alt 作为 span 覆盖的文本留在 TextView 内,读屏据此朗读" |
| S1-6 | codeTextSize 直接写 @dimen(12.5sp) | 次要 | MarkwonTheme 尺寸按 **px** 用,单位错会得到 1/3 大小 | 明确取 getDimensionPixelSize,并记录 38px≈12.67sp 的取整差 |
| S1-7 | 图片点击行为未定义 | 次要 | 实现时可能随手做出非目标行为 | 明确"本次图片不可点,可点的只有链接" |
| S1-8 | D1 未覆盖设计稿的 `div.img` 装饰 div | 次要 | 该片段处理无判据 | 明确"解包保留内部文本";未知标签统一解包 |
| S1-9 | A3 的"可用宽度"没落到具体 API | 次要 | 第 0 步验证无判据 | 写明取 AsyncDrawable.getLastKnownCanvasWidth()/initWithKnownDimensions,并给定判定标准 |
| S1-10 | 颜色与尺寸混写在同一 md_dimens.xml | 次要 | 与仓库分文件惯例不一致 | 拆 md_dimens.xml + md_colors.xml |

另:S1-3 与 S1-4 属"测试看起来有保护、实际没有"的假保护,是最危险的一类缺陷 —— 这正是两阶段审核的价值所在。

### Stage-2(两个独立 subagent,全新上下文,2026-09-19)

两个复审各自独立作业、互不可见:**审核 A(可行性与代码事实)**结论「需修订后执行」;**审核 B(设计稿覆盖度与测试设计)**结论「需修订后执行(有明显缺陷)」。

**说明**:下表所有 `javap` 结论我都**独立复现过一次**(证据列在 §3 F19–F24),不是直接采信复审报告。两轮交叉重合的条目即为"两个独立见证同时命中",可信度最高。

| 编号 | 结论 | 级别 | 处置 |
|---|---|---|---|
| A1 / B1(两轮重合) | "`apply()` 走 setParsedMarkdown 即可绑定图片刷新调度"——**错**。`MarkwonImpl.setParsedMarkdown` 不碰 `AsyncDrawableScheduler`;`loader.load()` 只由 `AsyncDrawable.setCallback2(非空)` 触发 | **阻断** | §5.3 改为 `setParsedMarkdown + AsyncDrawableScheduler.schedule(tv)`,回收/rebind 前 `unschedule`;新增 F19;R1 重写 |
| A3 / B3(两轮重合) | "占位 drawable 用 `getLastKnownCanvasWidth()` 报固有尺寸"——**不可实现**(`placeholder()` 在 `AsyncDrawable` 构造器内被调用,此刻 canvasWidth=0) | **阻断** | 机制改为"占位只给静态尺寸 + 自定义 `ImageSizeResolver` 在 draw 期定满宽/240dp";§5.1/§8.1/用例 6 同步改;新增 F24 |
| A2 / B2(两轮重合) | §8.1"真图满宽"在 core 默认 resolver 下不成立(只缩不放);D3 的 240dp 上限无落点 | **阻断** | 由自定义 resolver 实现;新增 F24;R5 口径更新 |
| A4 / B4(两轮重合) | "裸资源 URL → 占位"**缺转换步骤**,与 §8.4 自相矛盾(Markwon 只对 Image 节点走 factory,而 BareUrlLinker 又跳过资源 URL) | **阻断** | MarkdownNormalizer 增加步骤 (2);§8.2/§8.3 写明落地方式 |
| A-B2 / Bs-B5(两轮重合) | 相对 URL 用 host/**port** 会打到 MQTT 9091 | **阻断** | 改 host + **httpPort**(默认 9090);R4 同步 |
| B-A5(仅 B) | LinkMovementMethod 让正文变 clickable 吞掉条目点击;且 `CorePlugin.afterSetText` 在 movementMethod 为空时**自动**设置 | **阻断** | 正文点击转发到条目点击回调;新增 F20、R8、回归用例 13 |
| Bs-B4(仅 B) | E2E 第 9 步无落地工具(脚本只有 uiautomator dump 与 screencap,无像素分析),且顶层 `trap cleanup` 与"先停机再断言"冲突 | **阻断** | E2E 改为**服务端 `/api/res/` 请求计数**证据 + 停机时把 `BROKER_PID` 置空;像素判定移到 Espresso 用例 12 |
| Bs-B3(仅 B) | §2 目标表 G4 仍写"E2E 断言缓存文件按 id 命名",与 Stage-1 的 S1-4 矛盾 | **阻断** | G4 验收方式改为 JVM 断言缓存键 |
| A-I1(仅 A) | RecyclerView 复用未取消请求(`cancel()` 只在 `setCallback2(null)` 触发) | 重要 | adapter 增 `onViewRecycled` → `unschedule(tv)`;新增 R10 |
| A-I2(仅 A) | Markwon 单例把 @color 烤成 int ⇒ 运行时切深色不生效(`setDefaultNightMode` 只重建 Activity,且用的是 applicationContext) | 重要 | Markwon 按 `uiMode` 缓存/重建;新增 R9 |
| A-I3(仅 A) | `MarkwonTheme` 无链接色/代码字号 getter,用例 7 取不到断言值 | 重要 | 改为观测渲染 span 的 Paint;新增 F21 |
| A-I4(仅 A) | `blockMargin` 同时是列表缩进(默认 24dp),不能当引用块缩进 | 重要 | 自定义 QuoteSpan 覆写 `getLeadingMargin()`;新增 F22 |
| A-I5(仅 A) | core 的 `SoftLineBreak` 只追加空格(0x20)⇒ D1 的 br→换行不成立 | 重要 | 转 hard break;新增 F23;用例 4 补渲染级断言 |
| B-I1(仅 B) | §7 漏"引用块**文字色** --mut"(core 全 jar 无 ForegroundColorSpan) | 重要 | 自定义 `BlockQuoteSpanFactory` 追加 `ForegroundColorSpan(--mut)` |
| B-I2(仅 B) | §7 漏 `code` chip 的**圆角/内边距**(core 只有直角 `bgColor`) | 重要 | 明确列为**本期不实现的偏差**并记录 |
| B-I3(仅 B) | D1 缺代码区/裸 `<` 保护,且与裸 URL 步骤顺序耦合 | 重要 | D1 改为分段处理;用例 4 覆盖 |
| B-I5(仅 B) | "逐字镜像正则"盖不住服务端真实判据(Strict base64url、`/api/res/` 大小写) | 重要 | §6.1 补服务端判据;用例 2 改为**字符串相等** + 服务端拒绝用例;§9 补行 |
| B-I6(仅 B) | ext→kind 真值在 `config.KindForExt`,不是 `mimeForExt`;§8.3 默认配置下不可达 | 重要 | C4/§5.2/用例 3 改源;§8.3 标注可达性 |
| B-I7(仅 B) | §10.1 无缓存键用例,§10.4 的负向对照悬空 | 重要 | 新增用例 9 CacheKeyTest |
| B-I8(仅 B) | 用例 8 像素断言自相矛盾(135° 渐变下左右中点是混色;圆角角像素透明) | 重要 | JVM 改几何断言,像素移到真机 |
| B-I9(仅 B) | `PlainSummary` 是第 4 个消费点(裸签名 URL 会整条显示),另有 `NotificationHelper` | 重要 | 新增 F25;§5.3 加两个改动点;影响面改 5 处 |
| B-I10 / A-I6(两轮重合) | Espresso 用例需 `espresso-intents`;A3 下占位是 **span 不是 View**,现有断言写法无效 | 重要 | §5.3 补测试依赖;用例 10/11/12 改用自定义 ViewAssertion |
| 次要(两轮合计 10 项) | headingBreak 会凭空画出标题下划线;`contentDescription` 说法残留;Toast 需自定义 resolver;F11"旧 URL 立即失效"与 `Verify` 不符;`=120x90` 是**无牙断言**;Coil 缓存夹取范围;F13 行号;`codeTextColor` 无必要;设计稿规则计数;"通知正文原样显示" | 次要 | 逐条修入 §7/§8/§9/§11/§12/§13 与相关用例 |

**两轮一致确认正确、未改动**:F1(9 个 factory / 10 次 setFactory / 无 ImageSpanFactory,但 `CorePlugin$8` 已有 Image visitor)、F2(扩展点全部 public;23 个 setter 精确成立)、`Markwon.builder` 自动带 CorePlugin、core AAR 确无 `markwon_*` attr、core 无 `=WxH` 解析器、F3/F4/F5(逐条 POM 实测)、Coil 缓存键 API 与 `RoundedCornersTransformation` 在 coil-base 内、F6、F7–F12(端点/响应头/错误码/id 语义/正则逐字一致)、F13/F14/F15/F17/F18、全仓库无 LinkMovementMethod/Linkify/markwon_*、Robolectric 4.10.3 有 `@GraphicsMode(NATIVE)`、`run-e2e.sh` 1/8–8/8 结构、JVM @Test 基线 118 / androidTest 6。

**两轮都未能证实、留给实现阶段**:真机 A3 满宽稳定性;E2E 像素方案可行性;Coil"磁盘缓存命中免网络"的内部顺序;okhttp 与 JNA/uniffi 运行期共存;离线容器内 NATIVE 图形可用性;`MarkwonTheme` 之外是否有其他隐式通道(未穷举)。这些已列入 §11"未验证项"与 §13 R11/R12。


---

## 15. 方案变更(2026-09-19 用户裁决):图片改为块级 View(A2)

### 15.1 决策与理由

- **用户裁决:放弃 A3(内联 ReplacementSpan),改走 A2(块级 View)。**
- 触发事实:Task 8/10 的真机实测显示 A3 的占位**上下留白严重不对称** —— 渐变块本身正好 90dp,但其上方留白 106.0dp、下方仅 38.7dp(差约 67dp)。根因是内联 `ReplacementSpan` 的竖直位置由正文的 `lineSpacingMultiplier=1.5` 决定,行距全落在图片上方;这不是参数没调好,而是 A3 的结构性限制。
- 因此 §5.1 里 "A3 先行、A2 作为退路" 的推荐**作废**,改为直接实施 A2。

### 15.2 A2 的实现形态

- 正文不再是一个 TextView,而是一个**容器**:按规范化后的内容切成若干**段**(text 段 / image 段 / audio 段 / file 段),text 段仍用 Markwon 渲染成 TextView(主题、引用块、链接、代码那些能力全部保留),image 段用真 `ImageView`(或专用占位 View)+ 渐变背景 + 居中「图片」文字。
- 图片尺寸完全由布局参数决定:占位固定高 90dp、宽 match_parent;真图按宽等比、上限 240dp(设计稿未定义,沿用 D3)。**不再需要 ImageSizeResolver 那种"draw 期算尺寸"的机制。**
- 取图仍用 Coil 2.6.0,但目标是 ImageView;缓存键仍必须是**资源 id**(内容寻址不可变),这条口径不变。
- 段间距即块级间距,直接由布局参数控制 ⇒ A3 的不对称问题从结构上消失。

### 15.3 折叠语义的替代实现(本方案最大代价)

- 现状:A3 下折叠靠单 TextView 的 `maxLines = COLLAPSE_LINES(5)` 加 `itemMessageFade`(38dp 渐变遮罩)。
- ~~A2 下改为:给正文容器设 **`maxHeight` = 5 倍正文行高**(按当前 sp/行距现算)+ 裁剪,并保留既有 38dp 遮罩贴在容器底部;详情页不设上限、不显示遮罩。~~
  ⚠ **本行已被 2026-09-25 的 Task 5(R6+R2,提交 `6c7711c` / `f7ea92e`)取代** —— 正文容器**不再统一靠夹高度裁剪**:
  - **单一文本段**(含纯文本 / 普通多段落 / 硬换行长文本)改走该 TextView 的 `maxLines` ⇒ 由 `StaticLayout` 在**行盒边界**截断,容器高度天然贴合;
  - **多段**(文本 + 图片/音频/文件)才**退回**旧的 `maxHeightPx = lines × lineHeightPx()` 夹高度近似(与上面这行同款做法);
  - 行距口径同步钉死为 **`line-height:1.5` = 1.5 × 字号**(`setLineSpacing(mult=1, add=目标−自然)`,自然行距按**实际排版**量得,不取 paint 的 `descent−ascent`)。
- **已知偏差(R2 的残留;2026-09-25 Task 4 补记 —— 必须如实引用,不得写成"已按真实行盒落地")**: **多段(含资源 URL)消息的折叠仍是 `lines × lineHeightPx()` 的高度近似,裁剪线可能落在行盒内** —— 即"把末行从字形中间切断"的缺陷在该路径上**未修、未验证**;R2 只对**单一文本段**修好。`lineHeightPx()` 的预算不含 `includeFontPadding` 的首末行 pad、标题 break、列表项间距、图片块高度 ⇒ 与真实排版仍有系统性差额。
- **已知偏差**:含图的卡片上,"5 行"是近似语义 —— 图片按下其自身高度计入折叠预算,不再等同于"5 行文字"。这条必须写进验证记录。
- **已知偏差(音频/文件占位点击;控制方 2026-09-19 裁定:本轮不记录为缺陷、本轮不实现)**:§8.2/§8.3 要求"一行可点(音频 + 文件名/主机)、点击交给系统",而 A2-3 的接线片段**明文写死**本次仅 `NoticeLog.i` 记录日志 ⇒ 占位行可点但无任何行为,且相对 A3 少了"经卡片进详情"这条回退通道(那时 F20 会把点击转发到卡片)。文件名/主机文案与 `ACTION_VIEW` 均未落地。**待办:先定 UX**(点击交给系统 `ACTION_VIEW`,还是转发条目点击),再实现。
- **~~已知偏差(气泡折叠无提示)~~ → 已统一 38dp 遮罩(2026-09-26;原偏差:控制方 2026-09-19 裁定本轮不实现)**:会话气泡的长文本原先被折叠后**既无「…」也无遮罩**(base 版本是 `maxLines=5 + ellipsize=END`,有「…」),因为 `LinearLayout` 没有 `ellipsize` 通道、`item_bubble.xml` 里也没有 `itemMessageFade` 对应物。**2026-09-26 用户裁定形态 A 并落地**(分支 `feat/android-md-theme-and-collapse-hint`,提交 `8ccb27d`+`46ce5e5`+`e5230fc`):新增单一契约 `ui/CollapseFade.kt`(`CollapseFadeSpec(endColor, heightPx, overlapPx)` + `applyToFadeView`(卡片,既有遮罩 View)/ `applyToBody`(气泡,正文自己的 `foreground`)),两个列表统一 **38dp 渐变遮罩、末端色 = 承载容器底色**(卡片 = `surface`;气泡 = 该侧 `bubbleMe`/`bubbleThem`);新增 `@dimen/msg_card_fade_overlap`(36dp),删除 `bg_fade.xml`(卡片侧改由代码 `GradientDrawable(TOP_BOTTOM, [TRANSPARENT, surface])` 现算,同色同向)。气泡不能用整宽遮罩 View 的原因:`bubble` 是 `wrap_content`;结构约束由 `CollapseFadeTest` 的结构断言守。**原登记的候选修法 = 给气泡加同款 `bg_fade` 遮罩(属 UI 变更,mockup 未定义气泡折叠提示),需用户裁定 —— 2026-09-26 用户裁定采用统一 38dp 遮罩(形态 A),故上面的"已统一 38dp 遮罩"是用户裁定后的落地结果,不改变"mockup 未定义气泡折叠提示"这一设计限定。** 真机差分(COL-AL10 / `1.1.1` 构建)见台账 §1.2.1 的 ✅ 块。
  **但多段(含资源 URL)路径的截断本身仍是夹高度近似,未修** —— 遮罩只是盖在硬裁边上的渐隐,「行中间下刀」依旧(见上一条「已知偏差(R2 的残留)」);**不得**据此认为"折叠已完备"或"R2 已全修"。

### 15.4 被 A2 取代、必须从最终代码中移除的产物

| 产物(来自 Task 6/7/8) | 处置 |
|---|---|
| `ui/markdown/MessageImageSizeResolver.kt` | **删除**(尺寸改由布局参数) |
| `ui/markdown/CoilAsyncDrawableLoader.kt` | **删除**(改为直接加载进 ImageView) |
| `ui/markdown/ResourceImagesPlugin.kt` 里的 `ImageSpanFactory` 注册 | **删除**(不再走 Markwon 的 Image 节点) |
| `ui/Markdown.kt` 的 `apply()` 里的 `AsyncDrawableScheduler.schedule/unschedule` | **删除**(没有 AsyncDrawable 了) |
| `ui/markdown/ImagePlaceholderDrawable.kt` | 可保留作占位背景(或改为 XML shape + TextView);若保留需同步改 Task 6 的测试口径 |
| 测试:`MessageImageSizeResolverTest`、`CacheKeyTest`、`ImagePlaceholderDrawableTest` | 相应改写(缓存键断言改为 ImageView 的 Coil 请求;占位断言改为 View) |
| 真机用例 `InjectedResourceUiTest` 的 `hasPlaceholderSpan`(断言 `AsyncDrawableSpan`) | **改写为断言占位 View**(比原来更强、更直接) |

### 15.5 不受 A2 影响、继续有效的产物

`ResourceUrl.kt`、`BareUrlLinker.kt`、`MarkdownNormalizer.kt`、`DesignMarkdownTheme.kt`、`DesignSpans.kt`(引用块/主题/链接仍走 Markwon)、`MessageLinkResolver.kt`、`NoticeImageLoader.kt`、`PlainSummary.kt`、`NotificationHelper.kt`,以及 §6(识别与缓存键口径)、§9(降级矩阵)、§8.2/§8.3(音频/文件占位)。

### 15.6 A2 的任务拆分(替代原计划 Task 12;编号续原计划)

| 任务 | 内容 |
|---|---|
| **A2-1** | 分段模型:把规范化后的内容切成 text/image/audio/file 段(纯函数 + 用例,含与 `ResourceUrl.kind` 的分流) |
| **A2-2** | 容器视图:新增可容纳多段的正文容器(含 image 段 = ImageView + 渐变背景 + 居中文字,audio/file 段 = 可点行),并接进三处渲染点 |
| **A2-3** | 折叠替代实现:容器 `maxHeight = 5 行高` + 裁剪 + 既有 38dp 遮罩;详情页不折叠 —— **已被 2026-09-25 Task 5 取代**(见 §15.3):单一文本段改 `maxLines` 行盒边界截断,多段才退回夹高度 |
| **A2-4** | 取图改为 ImageView 目标(缓存键仍为资源 id)+ 失败降级为占位 View |
| **A2-5** | 删除 §15.4 里被取代的产物与测试,改写真机用例为断言 View |
| **A2-6** | 真机复核:间距对称(上下都应≈6dp 级别)、图片不被裁切、折叠遮罩仍生效、详情页完整显示 |

### 15.7 风险与代价(如实记录)

- 三处布局要从"单 TextView"改成"容器 + 动态子视图",列表卡片的折叠逻辑必须重写 ⇒ A2 的主要成本在这里。
- 已完成的 Task 6/7/8 中与内联图片相关的代码与测试会被删除或改写(其提交仍在 git 历史里),**这部分工作量不可回收**;Task 1/2/3/4/5/9 与 Task 8 的点击转发/回收取消/主题缓存等仍然有效。
- 真机用例会**变简单且更强**:占位是可断言的 View,不再依赖自定义 ViewAssertion 检查 span。

### 15.8 A2 真机复核记录(2026-09-19)

真机环境:HUAWEI COL-AL10 / Android 10(API 29)/ 1080×2280 / physical density 480 ⇒ **density 3.0,dp = px / 3.0**。
基线 commit `97c9574`(A2-5-fix1 之后);本次复核**未改任何生产代码或测试代码**。
量法两种互相印证:(a) `uiautomator dump` 的 `bounds`(px ÷ 3);(b) `adb exec-out screencap` + PIL 像素扫描。

**真机用例(只走 `make -C client/android ui-test`,带 `leaveApksInstalledAfterRun`)**:Step1 单类
`InjectedResourceUiTest` **5/5 通过**;整套 **11/11 通过**(InjectedMessageUiTest 2 + InjectedResourceUiTest 5 +
UiInteractionTest 4,`tests="11" failures="0" errors="0" skipped="0"`)。A2-5 的 `hasPlaceholderView()`
(占位 View + `isDisplayed()`)在真机可匹配,占位可见性兜住。

逐条实测数字(裁定 10 条):

1. **上下间距**(A3 对照:上 106.0dp / 下 38.7dp,不对称 ≈2.74 倍):A2 下
   **布局盒口径 上 6.00dp / 下 0.33dp**(图片块顶 y=1449、`前缀文字A` 框底 1431 ⇒ 18px=6.00dp;
   块底 1718、`后缀文字B` 框顶 1719 ⇒ 1px=0.33dp);**视觉字形口径 上 9.33dp / 下 6.00dp**。
   ⇒ A3 的大不对称**已消失**,两者都进了个位数 dp,但**仍不等**(下边距这一半缺失)⇒ 见下 D2。
2. **图片不被裁切**:占位 **宽 936px = 312.0dp(满宽),高 270px = 90.0dp**,圆角 10dp,「图片」居中(块中心)。
   真图:(见 D1)三种固有尺寸(600×200 / 200×1200 / **600×600**)渲染高度**全为 90.0dp**,即**不按宽等比放大**。
3. **渐变方向**:`bg_md_image.xml` `android:angle="315"`(TL_BR)。像素采样:最左/上端 **#D0E0F5**、最右/下端
   **#E6D9F5**,水平 ΔR=**+21**、垂直 ΔR=**+2**(≈10.5:1)⇒ **确认不是竖直(270)**;但 936×270 的扁盒把 45° 对角
   压成视觉近水平(有效倾角 **≈5°**)⇒ 见 D3。
4. **折叠遮罩**:`itemMessageFade` 高 **114px = 38.00dp**(= `msg_card_fade_h`),正文被夹到
   **256px = 85.33dp ≈ 5 倍行高**(单列表与会话气泡一致);点卡片进详情后 `detailMimeBody` 含
   **ENDMARK 全文**未截断 ⇒ F20 回归通过。
5. **详情页完整显示**:`detailMimeBody` 完整渲染占位 + 前后文本段,无裁剪。
6. **降级**:坏/过期资源 URL 仍渲染占位渐变块 + 「图片」文字、正文不清空、不崩;logcat 仅
   `[MessageBodyView] 取图失败: HttpException`(W 级)。
7. **气泡宽度上限**:短消息气泡 **319px = 106.3dp(屏宽 29.5%)≪ 上限**;长消息/图片气泡 **950px = 316.7dp = 恰好
   88.0% 屏宽上限**(`maxBody = 1080×0.88 − 24×3 = 878px`)⇒ 短气泡贴合内容、不撑满。
8. **无崩溃 / 无 ANR**:整轮(14:30~14:42)logcat `grep -iE 'FATAL EXCEPTION|E AndroidRuntime|ANR in com.notice'`
   **0 命中**;/data/anr 只有 9-02、9-03 的陈旧轨迹。
9. **正文文字颜色**:浅色实测像素众数 **`(28,31,38)` = #1C1F26 = `@color/onSurface`**;夜间(经 App 设置页
   「主题→深色」切入,设备 `cmd uimode night yes` 在此 ROM 无效)实测 **`(230,233,239)` = #E6E9EF =
   `@color/onSurface`(night)** ⇒ 两态都**不是框架默认色**。
10. **真机用例基线 = 11**:与 A2-5 改后的期望一致(见上)。

**发现的缺陷与偏差(已报控制方;基线 `97c9574` 当时未改代码,后由 A2-7 修复 D1)**:

- **D1(高)**:**已由 A2-7 修复**。原现象:真图从不按宽等比放大,渲染高度恒 = 占位 90dp;
  原记录把原因写成「`frame.layoutParams.height = h` 未生效」,**该原因已订正(见下)**。
  A2-7 的字节码级诊断给出**真因**:`.target(ImageView)` 让 Coil 的 `ViewSizeResolver` 把**占位盒 936×270**
  当请求尺寸,而 `RoundedCornersTransformation.calculateOutputSize` 在两个 Dimension 都是 Pixels 时
  **直接返回请求尺寸**、再按 `Scale.FILL` 重绘 ⇒ `SuccessResult.drawable` 被拉成 936×270、宽高比被毁 ⇒
  `imageDisplayHeightPx` 由被毁的"固有尺寸"算出的 h 恰好 = 占位高(三张图全 90dp)。赋值语句本身是生效的。
  原证据仍然成立:600×600 方图(1:1,正确高度必为 312dp)也只渲染 90dp;Coil 磁盘缓存内为**完整解码原图**
  (600×200 / 200×1200 / 600×600);占位「图片」label 已消失(证明 `onSuccess` 确实执行)。
  JVM 侧 `MessageBodyViewTest` 的 `imageDisplayHeight*` 三条只钉**纯函数**,测不到"赋值是否真的改变视图高度" ——
  这是当时漏判的**覆盖缺口**。
- **D1 修复(A2-7)**:提交 `29f2e37` / `781d6cc` / `c5778b4`。删除该 transformation(圆角改
  `outlineProvider` + `clipToOutline`,且 ImageView 尺寸设为 FIT_CENTER 的**实际绘制尺寸**使 outline 贴合图片四角);
  解码盒改「屏幕宽 × `md_img_max_h`」;尺寸只在 frame 宽已知时应用(未布局则挂 `OnLayoutChangeListener` 应用一次)。
  新增 JVM 看守用例 `successCallbackBeforeLayoutSizesWideImageInnerToFrameNotScreen`。
- **D1 状态**:**真机复算(期望 104 / 240 / 240dp)与超上限图圆角尚未在真机验证**(用户未授权真机执行);
  JVM 侧有用例看守。下面第 2 条里的"三种固有尺寸渲染高度全为 90.0dp"是**基线 `97c9574` 当时的实测**,保留作缺陷证据。
- **D2(中)**:上下留白仍不对称(布局盒 上 6.00dp / 下 0.33dp)。设计稿口径
  (本 spec §15.2 表格「独占一行 + 上下 6dp」一行)是"**下边距按段落空行体现**",A2 的图片块没有下边距,
  分段后图片段与后续文本段之间也没有段落空行落到布局上 ⇒ 该通道**未实现**。
- **D3(低,已裁定:保留角到角,记为已接受的平台语义偏差 —— 2026-09-19 用户授权控制方决定)**:当前保留**角到角**渐变,已知与 CSS
  `135deg` 的固定 45° 语义不同 —— 936×270 扁盒实测过渡几乎水平(水平 ΔR **+21** : 垂直 ΔR **+2**);
  代码本身正确(`angle=315`/TL_BR,单测钉 `getOrientation() == TL_BR`)。**裁定(2026-09-19):不再改代码,记录为已接受的平台语义偏差。** 理由:①粗错(竖直 270)已修;②残差源于平台语义 —— Android `shape`/`GradientDrawable` 只能表达**角到角**渐变,而 CSS `linear-gradient(135deg)` 是**固定 45°**、渐变线长 = |w·sin135| + |h·cos135|,故在 936×270 扁盒里表现为 ≈5° 近水平;③两端色为近似浅色(`#CFE0F5`→`#E7D8F5`,ΔR=24),方向差异可测但观感轻微,且保持与 A3 既有观感一致。**将来若要像素级忠实 CSS 的配方**:把 `bg_md_image.xml` 的 `<gradient>` 换成代码绘制的 `LinearGradient`(过中心、方向 (0.7071,0.7071)、长 = 0.7071×(w+h)、端点 = 中心 ± 长/2 × 方向),用纯函数钉端点 + 保留 10dp 圆角。
- **D2 裁定(2026-09-19 控制方)= 接受**:设计稿只写 `margin-top:6px`,视觉字形口径 上 9.33dp / 下 6.00dp 属同数量级;
  强行对称会**新增 CSS 里没有的下边距**,故不修。实现口径 = 图片块只有 `md_img_gap`(6dp) 的上边距。

**副作用说明**:本次为拿到可截图的持久消息,经 debug 构建的 `E2eLaunchConfig` + `adb reverse` + 本机
notice-server 推消息进真机库;host/port/subscribeTopic 与原值相同,`organize` 已还原。此机 `run-as` **只读**
(对 `/data/data/com.notice.android/**` 任何写均 `Permission denied`,`Enforcing`),故 `token_enc` 无法由 adb 还原,
**本机并未配置真实 broker token**(测试服务由控制方本地启动),故 `token_enc` 保持测试值属预期、无需还原;若将来接入真实 broker,再在设置页填入该 token。详见 SDD workspace 的 `a2-6-report.md`(该目录被 gitignore)。

### 15.9 A2-7 修复后的真机复算(2026-09-19)

用户已明确授权真机执行。设备同上(HUAWEI COL-AL10 / API 29 / 1080×2280 / density 3.0 ⇒ dp = px / 3.0)。
**基线 commit `c943676`**(HEAD 实跑;即 A2-7 / fix1 / fix2 / 最终 fix wave 之后)。本次**只测不改**,`git status` 干净。
量法沿用 §15.8:uiautomator `bounds`(px ÷ 3)+ `screencap` 后 ImageMagick 像素扫描;消息经 debug 构建的
`E2eLaunchConfig` + `adb reverse` + 本机 notice-server 走生产 onMessage 路径落真机 Room 库。

**T1 设备用例(只走 `make -C client/android ui-test`,带 `leaveApksInstalledAfterRun`)**:整套 **11/11 通过**
(`tests="11" failures="0" errors="0" skipped="0"`,BUILD SUCCESSFUL in 31s;含 `InjectedResourceUiTest` 5 例)。

**T2 D1 复算(A2-7 修法的核心)**:一条消息含 3 张真图(独占文本段分隔),详情页正文容器 `detailMimeBody` 宽 **936px**。
三张图用 ImageMagick 造(600×200 红 / 200×1200 绿 / 600×600 蓝),上传后经 webhook 注入。实测:

| 注入图 | 期望高度 | uiautomator bounds(帧 / ImageView) | 像素 bbox | 实测高度 | 结论 |
|---|---|---|---|---|---|
| 600×200 | 936×200/600 = **312px = 104dp** | 帧 [72,476][1008,788] / IV [72,476][1008,788] | x[72..1007] y[476..787] 936×312 | **312px = 104.0dp** | ✅ 逐字符合 |
| 200×1200 | 等比 5616px → 夹到 **720px = 240dp** | 帧 [72,872][1008,1592] / IV [480,872][600,1592] = 120×720(居中) | x[480..599] y[872..1591] 120×720 | **720px = 240.0dp** | ✅ 逐字符合 |
| 600×600 | 936px → 夹到 **720px = 240dp** | 滚动后 帧 [72,902][1008,1622] / IV [180,902][900,1622] = 720×720(居中) | x[180..899] y[902..1621] 720×720 | **720px = 240.0dp** | ✅ 逐字符合 |

即 A2-6 的 D1(真图渲染高度恒 = 占位 90dp)**在真机上确认已消失**;高度语义「按容器宽等比 + 上限 `md_img_max_h`」
与期望值逐字相同。ImageView 的 bounds 恰等于 FIT_CENTER 实际绘制矩形(A2-7-fix1 的几何),在真机成立。
注:第三张图在详情页超出 `ScrollView` 视口,滚动到底后才量全 —— 视口裁剪不是渲染高度。

**T2 圆角结论**:**两张被夹到上限的图(200×1200、600×600)四角圆角均贴合图片本身**。逐角行剖面与半径
r=30px 的圆弧理论值吻合(实测 0:27 / 1:22 / 2:19 / 3:17 / 5:13 / 10:8 / 20:2 / 27:0,理论 30 / 22.3 / 19.2 / 17.5 / 13.4 / 7.6 / 1.7 / 0.07),
即 **≈30px = 10dp = `md_img_radius`**;两张图四角原始像素均为背景色(如 (209,223,245) / (229,217,245)),
而边中点为图片色 ⇒ **是图片本身被圆角**,不是「直角图浮在圆角渐变块上」。A2-7-fix1 的修法在真机成立。

**T2 截图与 dump 证据**(SDD workspace,gitignore):
`a2-8-t2-01-list.png`(列表卡片)、`a2-8-t2-02-detail.png`(详情页滚动前:104dp 与 240dp 两图全可见)、
`a2-8-t2-03-detail-scrolled.png`(详情页滚动到底:600×600 的 720×720 四角圆角完整可见);
对应 dump `a2-8-t2-0{1,2,3}-*.xml`。

**T3 E2E 9/9**:`SKIP_BUILD=1 SERIAL=9YE0218516009203 bash client/android/e2e/run-e2e.sh` → **`E2E PASS`,exit 0**,
第 5/6/7 步全 PASS;第 9 步打印**真实计数**(已由 sed 取值,不再是 `grep -c` 数行):
`== 9/9 资源:成功读计数 0 -> 1,停机后 0 -> 0 ==`(`PASS: 图片真加载(服务端成功读计数 0 -> 1)`、
`PASS: 停机后无新增成功资源读(mid=0 after_stop=0)`);停机后两次 `WARN: /metrics 请求失败` 是脚本已声明的预期输出。

**T4 崩溃检查**:`adb -s 9YE0218516009203 logcat -d -v time | grep -iE 'FATAL EXCEPTION|E AndroidRuntime|ANR in com.notice'`
⇒ **0 命中**(grep exit=1)。日志窗口 16:52:54 → 16:57:27,覆盖 T2 + T3 全过程且无缓冲回绕;/data/anr 只有 9-02、9-03 的陈旧轨迹,
本轮无新 ANR;dropbox 里两条 `No app ops listener found for com.notice.android(.test)` 时间戳是 **9-18 23:18**(上一轮遗留),非本轮。

**仍未验证**(与 §15.8 一致的保留项):Coil 磁盘缓存命中「完全免网络」(E2E 第 9 步只能证明停机后无新的**成功**服务端读);
A2-7-fix2 假设的「内存缓存命中时 Coil 在 `enqueue` 内同步回调」缺少直接真机证据(渲染全部正确仅与其相容);
okhttp 与 JNA/uniffi 同进程长跑、多 ROM/多密度版式、APK 体积增量;**D3** 已裁定(保留角到角,见 §15.8 的 D3 条)⇒ 不再是未验证项;
**D2** 控制方已裁定接受,本轮复测上下留白未变(上 6.00dp / 下 0.00dp)。

**副作用**:与 §15.8 同款 —— `E2eLaunchConfig` 与 E2E 第 4/9 步会把真机 `token_enc` 再次写成测试 token `notice123`
(脚本无还原逻辑,此机 `run-as` 只读),**本机没有真实 broker token**(测试服务由控制方本地启动),故 `token_enc` 保持测试值 `notice123` 属预期、无需还原;真机库新增 T2/T3 的测试消息。
完整量法与原始输出见 SDD workspace 的 `a2-8-report.md`。