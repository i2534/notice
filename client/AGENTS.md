# client/AGENTS.md — 内源 Notice 客户端（Android 端）核心结论汇总

> 用途：固化 Android 端迁移讨论中**已拍板**的设计决策。正式设计规格后续另行成文；
> 本文是「容易在讨论中丢失/被推翻」的固定结论与护栏，供后续设计与实现遵循。
> 相关背景：本项目为开源 `i2534/notice` 的**硬分叉**，`server/` 为开源 Go 服务**原样导入用于隔离**。

## 1. 独立性（代码层面）

- **Android 端代码必须内源独立实现**：不 import / 复制开源 App 的任何代码或封装
  （如开源包 `com.github.i2534.*`、`NoticeMessage.kt`、Paho / Markwon / Coil 等开源 App 自带依赖与封装）。
- 结构：`内核(Rust) + 内源自建 Kotlin 宿主层 + 第三方开源库`。
- **可用**:第三方开源库（AndroidX / JNA / kotlinx-coroutines / Coil 等）可自由使用。
- **协议保持现状并兼容**：报文格式（`gzip+base64`、`title/content/client/timestamp/id`、topic、
  `$notice/ping` 探活、`__auth_check__` 忽略）与 `server` 保持兼容；“独立”仅指**项目代码层面**。
- `server/` 原样导入即为**运行时隔离**，Android App 连它没问题。

## 2. 内核边界（谁管什么）

- **Rust 内核（`core/`，所有端复用、单一实现）**：协议 + MQTT。
  - `notice-protocol`：wire 模型、`gzip+base64` 编解码、嵌套展开、timestamp 三态、id 数字/字符串、topic 常量/校验。
  - `notice-mqtt`：MQTT 连接/重连/发布/订阅/状态机（**默认后端 rust-mqtt**，原生侧自带进程级 tokio Runtime；可选后端 `backend-rumqtt`=rumqttc v5）。客户端 MQTT 库的**单一权威定义**见 `core/README.md` 的「客户端 MQTT 库统一约定」。
  - `notice-ffi`：`NoticeClient` + DTO + 状态 + 外籍监听器 + 协议纯函数。
- **Kotlin 宿主层（`client/android`，独立实现）**：Room 存储、通知（前台服务+消息通知双 channel）、
  保活调度、媒体 URL 识别/上传/下载/缓存、历史补洞（`/messages` 分页去重）、内容分块渲染、日志、UI。

## 3. 主题转换（统一到内核）

- 内核新增纯函数 `topic::topic_for_publish(filter) -> String`，经 FFI 暴露给 Android（宿主发回复时取可发布主题）。
- **语义严格对齐** Server Go `webhook.go:topicForPublish` 与开源 Android `MqttConnectionManager.topicForPublish`
  （两者一致；`TopicResolver.convertSubscribeToPublish` 弃用，因其 `notice/# → "notice/"` 带尾斜杠）：
  ```
  topic_for_publish(filter):
    1. trim
    2. 若含 '#': 取 '#' 前部分, trim, 去【一个】尾斜杠(对齐 Go TrimSuffix), 若空回退 "notice"
    3. 若含 '+': 按 '/' 分段, '+' 段替换为 "reply", 重组
  ```
  用例：`notice/# → notice`；`notice/+ → notice/reply`；`notice/alert → notice/alert`；
  `notice/foo/# → notice/foo`；`notice/foo/+ → notice/foo/reply`；`# → notice`。

## 4. `extra` 字段

- **暂时不消费**（不展示/不解析），但 **保留透传**（`NoticeMessage.extra` 为 `Map<String,String>`，内核已透传）；
  后续需要展示/跳转时再在宿主层加。

## 5. 探活（僵尸连接检测）

- 内核提供 `probe_alive() -> bool`（选项 ②）：内部向 `$notice/ping` 发 **QoS1**、等 PUBACK、超时返回 `false`。
- **恢复会话（session_present=true）下的探活行为按后端而异**（已源码核对）：默认后端 rust-mqtt **照常发 QoS1 ping 等 PUBACK**（无特例，`rustmqtt.rs` 的 `probe_alive`）；`backend-rumqtt`(rumqttc) 则**直接跳过返回 `true`**——因 QoS1 publish 在该态会被 rumqttc 拒绝（`BrokerOnlySessionResume`），须避免「probe→false→force_reconnect→仍恢复→死循环」，此时依赖 ConnAck 已确认连接存活 + 其它保活信号。
- 宿主（Kotlin）决定**何时**调用（NetworkCallback / AlarmManager / Doze / 开机 / 周期兜底）；
  探活结果决定是否调 `force_reconnect()`。
- 其它端（GUI/CLI/Web）**不强制**探活，可只依赖内核自动重连——互不影响。

## 6. QoS

- **发布**：**恒 QoS1（at_least_once）**（默认后端 rust-mqtt，恢复会话下同样 QoS1）；仅 `backend-rumqtt`(rumqttc) 在 **broker-only 会话恢复（session_present=true）时自动降级 QoS0**（自动判定，非用户可配置）。理由：通知可靠 + 离线期间 broker 可排队
  （配合 `clean_session=false` 持久会话 + QoS1 订阅）+ 对齐开源 Android 的 QoS1 回复。
- **约束（已源码证实，仅 `backend-rumqtt`）**：rumqttc 在 broker-only 恢复模式下会**拒绝需 client packet-id 的请求（QoS1 publish 被静默丢弃）**，故该后端恢复会话 publish 只能 QoS0，QoS1 的可靠投递主要在**全新会话**生效。**默认后端 rust-mqtt 无此限制**（恢复会话下 QoS1 实测可用），故切默认后 Android 的恢复会话发布已是 QoS1。
- CLI(`send` 走 HTTP webhook) 与 Web(发送走 HTTP) **不受影响**；仅 GUI/Android 的 MQTT 发布默认变 QoS1（更可靠）。
- **订阅**：**QoS1**（已如此）。

## 7. FFI 导出面（Kotlin 拿到的 API）

- 动作原语：
  - `connect(host, port: UShort, token, subscribeTopic)`、`publish(topic, content)`（QoS1）、`disconnect()`
  - `state() -> ConnectionState`
  - `probe_alive() -> Boolean`
  - `force_reconnect()`
  - `registerNoticeListener(handler)` / `unregisterAllNoticeListener()`
- 协议纯函数（复用）：`topic_for_publish(filter)`、`is_valid_publish_topic`、`is_valid_subscribe_filter`
- DTO/类型：`NoticeMessage`（title/content/extra/timestampMs/client?/id?）、`ConnectionState`
  （DISCONNECTED/CONNECTING/CONNECTED/RECONNECTING）、错误异常、`NoticeEventListener`
  （`onMessage` / `onConnectionState`）。
- **无 `on_network_changed`**：网络变化由宿主自己决定（见 §5/§8）。

## 8. 连接生命周期与重连模型

- **内核管"动作"**：`connect/disconnect/publish/state/probe_alive/force_reconnect` + 通过 `on_connection_state`
  主动上报状态；后端负责常规断线**自动重连**（rumqttc 走内置 EventLoop；rust-mqtt 由 actor 内 abort→重建→connect）；`clean_session=false` + `session_expiry(86400s)` + QoS1 订阅
  → 离线期间 broker 排队、重连补发。
- **宿主管"调度"**：用 NetworkCallback / AlarmManager / Doze 监听 / 开机自启 / 周期强制重建，**决定何时**；
  做法 = 读 `state()` + 调 `probe_alive()` → 若假活/断开 → `force_reconnect()`。
- 内核不感知"网络"概念；宿主不碰 MQTT 后端实现 / 协议细节。

## 9. 里程碑建议（总体，供实施计划参考）

- M1：工程 + 构建链（ktgen + cargo-ndk + gradle，Docker 镜像）+ 最小 App（连接/订阅/接收/显示，**UI 先用简单占位**）。
- M2：发送（文本）+ Room 存储 + 历史补洞。
- M3：通知（前台服务/消息通知双 channel，**不做 MIUI 角标**）+ 保活（前台服务 10s 心跳 + NetworkCallback/Alarm/Doze/Boot/12h 风控）+ 探活。
- M4：**UI 与 Markdown 渲染单独设计**（不沿用开源气泡；框架/形态另定，内容须 Markdown 渲染）；媒体缓存/渲染 + 设置/日志等完善。

> 注:**UI 框架（View+Markwon vs Compose+md 库）与 UI 形态**属**独立设计项**,不在当前 spec2 范围;本期先以简单占位 UI 保证功能跑通。

## 10. 已知坑（spike 报告）

- Kotlin bindings 现由内置 `uniffi-bindgen` 单次生成到 `ffi/notice_ffi.kt`（Phase 3 起；旧 ktgen 双包生成与跨包重复文件已删除）。
- `cargo-ndk -o` 会自动追加 ABI 目录（`-o <jniLibs>` → `jniLibs/arm64-v8a/`），勿写 `-o <jniLibs>/arm64-v8a`。
- ~~每次容器构建生成新 debug keystore → 重装报签名不匹配；正式需固定 keystore。~~
  **已固定（Task 1/2 后）**：debug 变体在存在 `client/android/debug.keystore`（gitignored，JKS，alias `androiddebugkey`，store/key 口令均为 `android`）时使用它（`app/build.gradle.kts` 建 `debugPinned` 并赋给 debug 变体）；
  新克隆 / 其它 worktree 没有该文件会**回落容器随机 debug key**（连续两次构建签名不同 → `install -r` 报不匹配），需自行放置同款文件。
- rustup 走 `rsproxy.cn`（`static.rust-lang.org` 在容器内 SSL 不稳定）；cargo 用 rsproxy 镜像。
- Android 构建不再依赖内网私有 FFI git 依赖：容器构建无需 SSH 挂载或 `openssh-client`（Phase 3 起）。
- **aws-lc-sys 交叉编译需 `cmake/ninja/libclang/clang/build-essential`**——注意:默认后端切到 rust-mqtt 后该依赖**已不在构建链里**(实测默认依赖树只有 `rust-mqtt`,无 `rustls`/`aws-lc-*`;仅显式开 `backend-rumqtt` 时才会拉回)。此行保留作 opt-in rumqtt 时的参考。
- FFI `port` 为 `UShort`（Kotlin 侧 `.toUShort()`）；回调在 Rust worker 线程触发，宿主需切主线程。

## 11. 宿主层补充约束（spec2 复审确认）

- **通知运行时权限**：targetSdk=35 → Android 13(API33)+ 需 `POST_NOTIFICATIONS`；`NoticeApp.onCreate` 创建双 channel + 首启请求权限；manifest 需 `FOREGROUND_SERVICE`/`FOREGROUND_SERVICE_REMOTE_MESSAGING`/`RECEIVE_BOOT_COMPLETED` 等。
  **FGS 类型(2026-09-27 R12 起,不再是 `dataSync`)**：`AndroidManifest.xml` 的 `NoticeService` 为 `android:foregroundServiceType="remoteMessaging"`，运行期经 `FgsTypes.forSdk(sdkInt)` 选类型位；`FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING` 与 `FOREGROUND_SERVICE_REMOTE_MESSAGING` 权限都是 **API 34** 才引入，而 minSdk=29 ⇒ **API<34 一律传 type 0**（不传平台不认识的类型位，否则抛 `MissingForegroundServiceTypeException`）。
  ⚠ **旧文档（spec/plan）仍写 `FOREGROUND_SERVICE_DATA_SYNC` 属刻意保留的历史记录**，不是当前约束。
- **发送回环**：`publish` 到 `topic_for_publish` 结果（`notice`）后，mochi 默认**回环给自己订阅**；须按「`id` **或** `topic|content` 指纹」去重/时间窗抑制，识别为**自己发出的回环**：不弹通知、不计未读（本地保留 `isOutgoing`）。否则重复入库 + 自己弹通知 + 未读+1。
  ⚠ **该判重口径自 2026-09-30 起被『`topic|content` 指纹 + 5s 时间窗(同 id 同指纹另行短路)』取代**（实时路径的 `existsByFingerprint` 判重改为 `isSameMessage`；回环看 `ECHO_WINDOW_MS` 不变）。本句**刻意保留**为历史记录，当前约束以本节末尾 2026-09-30 条目为准。
- **历史补洞**：每次进入 Connected（含恢复会话）触发；**Bearer token 认证**；server 仅 `before_id`/`page_size`（无时间参数）→ **按服务端 id 水位线往回补到接上为止**（`before_id` 是**排除式**的：水位线只作**终止边界**、**不当起点**），上限 **20 页**（=1000 条）**& 7 天**（先到者为准），并带**断点续传**（水位线记补洞起点 + 未补完标记，下次从断点往更旧翻）；`topic|content` 指纹双去重、某页全已存在即停；距上次 ≥60s 节流（**`force` 绕过该节流**；恢复路径另有「**同一分钟最多一次**」限流，由 watchdog 判定并打点 `[RECOVER] throttled=true`）；补洞批量入库：徽标按**行级未读计数**（唯一事实来源 = `messages` 表的 `isRead`/`isOutgoing`，**前台补回也计入**），后台一次补回 **N>1 发一条汇总通知**、**N=1 仍单条**。
  ⚠ **修正记录(2026-10-08,spec §8 D6/D2/D7)**：本条的补洞边界、后台未读/通知口径与节流语义均按裁定更新 —— **D6** 用「服务端 id 水位线往回补到接上（20 页 & 7 天 + 断点续传）」取代「客户端按历史 timestamp 判定 24h」；**D7①/②** 用「行级未读徽标（含前台补回）+ N>1 汇总通知」取代「后台仅最新一条 +1 未读并弹通知」；**D2** 为 60s 节流补注 `force` 绕过与「同一分钟最多一次」。
  ⚠ **「`topic|content` 指纹双去重」自 2026-09-30 起被『`topic|content` 指纹 + 5s 时间窗(同 id 同指纹另行短路)』取代**（补洞改走 `NoticeRepository.historySync` 的 `isSameMessage`）。本句**刻意保留**为历史记录，当前约束以本节末尾 2026-09-30 条目为准。
- **Android 15 前台服务限时**（2026-09-23 记录；**口径已被下方 2026-09-27 的 R12 条目取代**）：targetSdk=35 下 `dataSync` 型 FGS 有 6h 上限；当前设备(API29)不受影响，API35 需评估 `specialUse`/退化方案，列入 M3 验证。
  ⚠ 上句**只描述 `dataSync` 的旧约束，不是当前实现**：2026-09-27 R12 已把 FGS 类型换成 `remoteMessaging`（见本节 2026-09-27 条目）。此处**刻意保留**，避免后人误把历史判断当现状。
- **厂商省电/自启引导**（华为/小米严格 ROM）：首启引导「自启/后台运行/忽略电池优化」。
- **普通 `publish` 仅入队即返回**（不等 PUBACK），「发送成功」不代表对方已收到。
- **ABI**：本期 `arm64-v8a`。
- **附件入口隐藏（2026-09-15）**：媒体/语音能力延后到独立里程碑，主界面 ＋ 按钮置 gone、托盘恒收起；
  AttachTrayView（文件/录音/图片灰态占位）代码保留，恢复时删除 addBtn 的 visibility="gone" 并恢复 wireControls 监听即可。
- **运行日志（2026-09-15；2026-09-20 日志页重做）**：NoticeLog 统一门面（logcat + filesDir/logs 环形文件 512KB×3,两个出口均脱敏），
  设置页「运行日志」可查看/按日期范围筛选(今天/最近3天/最近7天/全部)/复制/分享/清空；
  页面层 = ui/logs 纯函数层(解析/过滤/分组/导出, 全部 JVM 单测覆盖) + LogsActivity 视图层;
  纯 JVM 测试依赖 unitTests.isReturnDefaultValues = true（勿删）。
- **配置加密（2026-09-15）**：NoticeConfigStore 的 token 以 AndroidKeyStore AES-256-GCM 密文存于 token_enc
  （旧 token 明文在首次 load 时迁移并删除）；ConfigCipher 接口便于单测注入 fake；损坏密文回落默认值并告警。
- **签名(2026-09-23 换正式证书)**：release 用**内源自签证书**：alias `notice`、DN `CN=Simple Notice, OU=个人项目, O=zhengleilei, L=Beijing, ST=Beijing, C=CN`、RSA 4096、SHA-384 with RSA、有效期至 **2054-02-08**（10000 天，满足 Android「证书有效期需 ≥2033-10-22」要求）；apksigner 实测 SHA-256 `4386ad2867d5f0c8a562d8ee857a0db8ffbeb4fa371c67e066d88c17b4d44389`。
  私钥两份：`~/.keys/notice-release.jks`（长期保存）+ `client/android/release.keystore`（构建读取）；口令 `client/android/key`（600）。**三者都必须离线备份——丢了就无法给已安装用户升级**。
  文件与 key 口令均由 .gitignore 排除、不入库；**口令由容器内 gradle 直接读已挂载仓库的 `client/android/key`**（600）提供，
  `run-build.sh` 只透传 `BUILD_TYPE` 与 `KEY_ALIAS`（非敏感），**口令不经 `docker run -e` 传入**（避免出现在宿主 `ps`/`docker inspect`）；
  因此 **只有 `KEY_ALIAS` 可用 env 覆盖**，`KEYSTORE_PASSWORD`/`KEY_PASSWORD` 在 `build-all.sh` 路径下不生效；将来若确需 env 传口令，用 `--env-file`（临时 600 + trap 删除）而不是 `-e`。
  构建：BUILD_TYPE=release bash client/android/build-all.sh（容器内 apksigner 自动校验指纹，期望值在 `client/android/docker/build-apk.sh`，可用 `NOTICE_APK_CERT_SHA256` 覆盖）。**R8/shrinkResources 已于 2026-09-23 开启（决策 A 的"另立任务"完成）**：APK 18.79MB → 4.06MB；keep 规则见 `client/android/app/proguard-rules.pro`（JNA/uniffi 反射绑定 + native 方法名 + Room 实体），同时开 `packaging { dex/jniLibs { useLegacyPackaging = true } }`（压缩 dex 与 .so，代价是安装/首启多一次解压）。**改 keep 规则或打包开关后必须真机 E2E**：安装 → 启动 → 连接 → 收消息 → 发送 → 列表/详情(Markwon)渲染 → 设置页。
  历史：2026-09-15～09-23 曾复用上游「本地测试」证书（`CN=Notice Local Test`，SHA-256 `baa790cd…3737`）；旧私钥已备份到 `~/.keys/legacy-notice-local-test-*`，已安装的旧包与新手机会因签名不同无法互相覆盖安装。
  口令格式硬约束：PKCS12 不支持 store 与 key 口令不同，若显式传了不一致的 KEY_PASSWORD，keytool/apksigner 会忽略 keypass 或报错 —— 保持两者一致（或都不传，由 client/android/key 提供 store 口令、keypass 默认同值）。
- **edge-to-edge / 刘海 insets 适配（2026-09-23）**：`targetSdk=35` ⇒ Android 15 起系统对 targetSdk ≥ 35 的应用**强制 edge-to-edge**，Android 16 起
  `R.attr#windowOptOutEdgeToEdgeEnforcement` 亦停用（小米《Android 16 应用适配指南》§3.1）；窗口内容会绘制到状态栏/刘海之下，
  而状态栏是**上层窗口、优先吃该区域触摸** ⇒ 顶栏「看得见、点不到」（用户报障：Redmi K90 刘海屏）。
  统一由 `ui/WindowInsetPadding.padRoot(root)` 给**页面根容器**补「系统栏 ∪ 刘海，底部再与 IME 取较大者」的 padding：主界面 `R.id.root`、日志页 `R.id.logsRoot`、
  **消息详情页** `fragment_message_detail` 的根容器。**注意**:消息详情页由 `MainActivity.openMessage()` 挂在 `android.R.id.content`,
  那是 `R.id.root` 的**父级** ⇒ 详情页是 root 的**兄弟**、**不继承**安全区(2026-09-23 用户报「消息详情页没有同样处理头和脚」),必须自己接线。
  (2026-09-24 起:**由 Fragment 改为覆盖层 View `ui/MessageDetailView.kt`,经 `addContentView` 挂 `android.R.id.content` 并自调 `padRoot`;结论不变 —— 不可改挂 `R.id.root`,否则 insets 叠加两遍。详见 §11 末尾「UI 体验轮 U2–U7」。**)
  已审计:会话详情覆盖层与设置页都是 `R.id.root` 子级(自动继承);独立窗口(AlertDialog / SendToPicker)另行确认。
  基线 padding 在安装时读一次（回调里算的是「基线 + inset」）⇒ **重复回调不累加、inset 归零精确回退**；
  **非 edge-to-edge 机型 inset 已被 DecorView 消费 ⇒ 回调收到 0 ⇒ 严格 no-op**（Android 10 真机实测顶栏坐标逐项不变，见 notes）。
  新增整屏页面/全屏 View 必须同样接线；状态栏/导航栏底色继续由主题 `windowBackground`(=surface) 兜底，图标明暗仍归 `applySystemBars()`。
  **Android 16 实测**：edge-to-edge 下 `adjustResize` **不再缩窗口**(app 窗口恒为全屏 `[0,0][1080,2400]`),
  输入框是靠 `ime()` inset 顶在键盘上沿的(键盘 `touchable region` 顶边 == 发送栏底边 1517px) ⇒ 底部留白**必须**取 `max(系统栏, IME)`,只处理 systemBars 会被键盘盖住。
  API 36 模拟器验证配方(arm64 guest 被 emulator 拒绝 ⇒ 走 x86_64 + 补 x86_64 .so + cutout overlay)见 `docs/superpowers/notes/2026-09-23-android-edge-to-edge-insets.md` §5。
  守卫用例：`app/src/test/java/com/notice/android/ui/WindowInsetPaddingTest.kt`（**11 例**：padding 落点、inset=0 为 no-op、不累加、IME 优先于导航栏、日志页接线、消息详情页接线、**attach 前置调用的补发请求**(模拟 attach + 真实 attach 两例)与已 attach 立刻请求的反向守卫等）。
- **应用名 / 版本号（2026-09-23）**：桌面与应用信息里的名字从 spike 期的 **`Notice Spike` 改为 `Simple Notice`**（`values/strings.xml` 的 `app_name`），
  `versionName` 由 `0.1.0-spike` 改为 **`1.0.1`**（`app/build.gradle.kts`）；`versionCode` 仍为 1。（以上为 2026-09-23 历史记录；**当前值**后于 2026-09-24 升为 **`1.0.2`** / **`versionCode 2`**，见 `app/build.gradle.kts` 的 `defaultConfig` 与 spec §2 版本行。）
  命名理由：与证书 DN `CN=Simple Notice` / GitLab 包 `simple-notice` / 镜像 `ghcr.io/i2534/simple-notice` 统一，且避开手机上**已装上游应用 `Notice`**（`com.github.i2534.notice`）的重名；
  不选「消息」是因为系统短信应用即 `Messages/信息`，且本 App 是服务端推送接收端而非 IM。
  **内部标识未改**（不影响用户可见）：主题仍叫 `Theme.NoticeSpike`/`Theme.NoticeSpike.Base`（manifest + `values(-night)/themes.xml`）；顶栏文案当时仍为硬编码 `Notice`（`activity_main.xml`）——**已于 2026-09-24 改为「知了」并引用 `@string/app_name`**，见下条。
- **用户可见名与品牌图标（2026-09-24，用户逐条裁定）**：桌面名与顶栏标题统一改为中文 **「知了」**（`values/strings.xml` 的 `app_name`；顶栏由硬编码 `Notice` 改为引用 `@string/app_name`，一处改名不再两处漂移）。
  品牌图标换成**蝉形**（方案 1「蝉 + 声波弧」）：造型取自 8gpu 上 Qwen-Image-2.1 生成的候选 `A_blue_02`（经用户认可），但**不用位图**——按该渲染抽出的掩膜几何**重画为 VectorDrawable**（矢量、可缩放、可 tint）：
  - `ic_launcher_foreground.xml`：合翅双椭圆 + 宽钝三叶头(含复眼) + 无触角 + 左右各 3 条同心声波弧(半径 24/27.5/31，圆心 = 画布中心 (54,54)，弧度 158°~202°，描边 2)。
  - **画布口径(AOSP `AdaptiveIconDrawable` 一手源码)**：`updateLayerBoundsInternal` 把子层放到 1.5× drawable bounds(`DEFAULT_VIEW_PORT_SCALE=2/3`) ⇒ **可见区恒为中央 72×72 = [18,90]²**；`updateMaskBoundsInternal` 用 `b.width()/MASK_SIZE(100)` 缩放蒙版 ⇒ **圆形蒙版半径 = 36**(不是画布半宽 54)；`SAFEZONE_SCALE=66f/72f` ⇒ **安全圆半径 = 33**。
  - **几何守卫**：主体最大半径 31.98、整体(含描边) **32.00 ≤ 33** ⇒ 圆/圆角方形蒙版下均不裁切；由 `app/src/test/java/com/notice/android/ui/IconSafeZoneTest.kt` 解析 pathData 采样断言(含描边外扩)。
  - ⚠ **H1 修正记录(2026-09-24 两阶段审核)**：首版几何(弧 r=28/35/42、圆心 (54,48))最大半径 **46.92**，远超安全圆 33 —— 最外圈弧在圆形蒙版下**整条不可见**、圆角方形蒙版下只剩约 2 单位残端；根因是误把「圆形蒙版半径」当成 54，实际是 36。「84/108=78%、52.5<54」这个首版合规依据本身不成立。
  - `ic_launcher_monochrome.xml`：Android 13+ 主题图标层，两个 `mipmap-anydpi-v26/*.xml` 均已挂 `<monochrome>`。
  - `ic_logo_cicada.xml`：顶栏 30dp Logo(替换原 `"N"` 方块内的字母)，**只放蝉体、不含声波弧**(顶部约 20dp 下 2.0 描边会糊成一团)；视口 24×24，变换按**含描边的绘制包围盒**(x[34.49,73.51] y[22.86,82.94])计算：scale=0.366178、translate=(-7.7736,-7.3708)。
  - `ic_launcher_background.xml`：渐变终点色 `#0D47A1` → `#1E88E5`(对齐 `@color/colorPrimary` 同族 token)；原上游构图的两处光晕**保留**。
  **内部标识仍未改**：包名 `com.notice.android`、主题 `Theme.NoticeSpike`、logcat tag `Notice`、证书 DN `CN=Simple Notice`、仓库/镜像名 `simple-notice` 一律不动(用户可见名与项目标识解耦)。
  过程与证据(9 张 Qwen 候选、48px 圆裁判定、三档尺寸对比、矢量预览)见 `docs/superpowers/design/zhiliao-candidates/` 与 `design/zhiliao-icon/`；生成配方见 8gpu `/root/qwen-image/SKILL.md`(该机 GPU 必须用 4)。

- **UI 体验轮 U2–U7 落地结论(2026-09-24,分支 `feat/android-ui-experience`,提交 `161ebb6`→`1a9d17b`)**:
  设计规格/验收证据见 `docs/superpowers/specs/2026-09-24-android-ui-experience-design.md`(§8 验收、§9 证据索引),真机截图入库在 `docs/superpowers/design/2026-09-24-android-ui-experience-evidence/`。
  - **U2 设置页去重 + 拆字符串分派**:两个 Segment 行不再有「标题 ↔ 选项」重复副标题;行模型抽成纯函数 `ui/SettingsRows.kt`(`displayRows`/`deviceRows`),分段分派改为显式 `SettingsRow.Segment.action: SegmentAction`(**刻意无默认值**,漏传即编译错),**标题不再参与 `when` 分派**。守卫 `SettingsRowsTest`(2)+`SettingsAdapterDispatchTest`(1)。
  - **U3 连接说明 + hint**:文案单一来源 `ui/settings/ConnectionField.kt`(`icon/label/desc/hint`);`connectionRow` 标题行右侧为 12sp `textSecondary` 说明,`maxLines=1`+`ellipsize=END`(单行不换行、超长截断,窄屏会省略号);hint 改示例值;Token 行 desc 固定含「留空回落 `notice123`」。守卫 `ConnectionFieldTest`(4)。
  - **U4 关于页 + 构建期清单**:`ui/about/AboutNotices.kt`(纯函数)+`ui/AboutActivity.kt`+`res/layout/activity_about.xml`+`res/raw/{notice_license.txt,about_manual_notices.txt}`;设置页设备组下方「关于」卡片(版本行 + 开源许可 + 第三方组件)。第三方清单由 `app/build.gradle.kts` 的 `GenerateThirdPartyNotices` 生成 —— **机制**:artifact-only 记法 `group:module:version@pom` 的 detached configuration(公开 API、`transitive=false`、lenient artifactView、跟随仓库镜像、**不读 `~/.gradle/caches`**);**不要**用 `ArtifactResolutionQuery + MavenPomArtifact`(本工程 Gradle 8.9+AGP 8.7.3 下该 artifact type 未注册,`resolvedComponents` 恒为 0)。**产物落点**:`build/generated/assets/generateThirdPartyNotices/third_party_notices.txt`(AGP `addGeneratedSourceDirectory` 覆盖 `outputDir`),APK 内为 `assets/third_party_notices.txt`;实测 83 条、81 条真实 license。守卫 `AboutNoticesTest`(3)。**追补(2026-09-25,K90 实测)**:素材声明原写「许可见**下方**自动生成清单」,但小节顺序是 开源许可 → 第三方组件 → 素材声明,清单其实在**上方** ⇒ 改为「见**上方**『第三方组件』清单」;素材文本**唯一来源** = `res/raw/about_manual_notices.txt`(**已删**与之重复的 `AboutNotices.MANUAL_ATTRIBUTIONS` 常量),页面读不到时回落 `@string/about_read_failed`;守卫 `manualAttributionsCoverBundledAssets` 改为**读 raw 文件**断言含 `Material Symbols` + `Apache License 2.0` 且不含「见下方」。
  - **U5 返回键统一到覆盖层栈**:`ui/OverlayStack.kt` —— **注册顺序 = 视觉 z 序**(先注册者在下),`handleBack()` 先走 `dismissTransient`(U7 钩子),否则只关**栈顶可见层**,无可见层返回 false ⇒ 默认行为(退出 App)。消息详情**已由 Fragment 改为覆盖层 View** `ui/MessageDetailView.kt`(`MessageDetailFragment` 已删),经 `addContentView` 挂 `android.R.id.content` 并**自调 `WindowInsetPadding.padRoot`** —— **不可**改挂 `R.id.root`(root 已被 padRoot,会 insets 叠加两遍)。守卫 `OverlayStackTest`(6)+`MessageDetailViewTest`(2),旧 Fragment 的 `WindowInsetPaddingTest` 用例已迁移。
    **⚠ insets 接线的时序坑(2026-09-24 API 36 模拟器实测缺陷,已修)**:本页在**构造函数 `init{}`** 里就调 `padRoot`,那时 `mParent==null` ⇒ `requestApplyInsets` 被丢弃,而稍后 `addContentView` 到**已 attach** 的 `android.R.id.content` 下**不会再触发** inset pass ⇒ 返回条 top=32 压在状态栏下且**点不动**(Android 10 因 inset 恒 0 看不见)。故 `padRoot` 现为**对 attach 时序免疫**(未 attach 则挂 `addOnAttachStateChangeListener`,attach 时补发请求);**任何新增整屏页/覆盖层若在构造期接线都要遵循此法**。守卫 `WindowInsetPaddingTest` 8→**10 例**(`padRootBeforeAttachRequestsInsetsOnAttach` 修前 RED + 已 attach 立刻请求的反向守卫);注意旧守卫 `messageDetailViewWiresPaddingOnItsRoot` 是**假信心**型(测试自己 dispatch),守不住此类缺陷。
  - **U6 图标口径与例外**:工具图标 17 处 + U7 圆钮 + 2026-09-25 收起 chevron 一律单色 VectorDrawable(**自身无色,靠 tint**):`iconBox()` 30dp 盒 + 内部 **18dp** 矢量,列表行 `textSecondary`、可点击/品牌位 `colorPrimary`;**唯一例外 = 悬浮圆钮内的矢量 22dp**(它是独立的 50dp 圆钮 `@dimen/composer_fab`,不是列表行 30dp 图标盒,见 `composer_fab_icon`)。守卫 `IconWiringTest`(4,含 emoji 码点扫描与 monochrome 接线断言 `bothMipmapsWireMonochromeLayer` —— 即该类的第 4 例);`AppIconTest`(2,旧图标签)未改动。
  - **U7 发送栏状态机**:`ui/ComposerController.kt`(`expand`/`collapseByGrabber`/`collapseByEmptyTap`/`collapseByBack`/`onSendResult`)。**不变量**:收起只置 `GONE`,**不清草稿/发送目标**;「成功才清空 + 成功才收起」;未展开时的收起返回 false(不消费返回键)。四条收起路径 = 收起标记(顶部 chevron)/ 返回键(经 `overlayStack.dismissTransient`,分屏 `when`)/ 点列表空白 / 发送成功;滚动**不**收起;失败保持展开 + Toast;消息详情发送栏**常驻**。**追补(2026-09-25,K90 实测)**:原 36×4dp 圆角 pill 被误读为「可上下拖动」⇒ 换成**向下的收起箭头** `ic_ms_expand_more`(18dp、居中、tint `textSecondary`,**非拖动交互**),`composer_grabber_touch_h` **点按容器仍 32dp** 高;容器加 `contentDescription=@string/composer_collapse`;旧 `bg_composer_grabber.xml` 与 `composer_grabber_{w,h,radius}` 已删;生成脚本 `gen-material-icons.sh` 与 `IconWiringTest` 图标清单均加 `expand_more`;收起时 `hideImeIfVisible()` 只在 IME 可见时收键盘;**切会话/切消息清草稿**(Ruling R/P,同一屏内收起-展开仍保留)。守卫 `ComposerControllerTest`(6)+`ComposerGrabberTouchTest`(2)。**追补(2026-09-25)**:会话详情返回条连接状态芯片(`detailConnChip`)与主界面 `connChip` **同构并随状态更新**(此前写死「已连接」);连接状态文案/取色已抽成 `ui/ConnectionStatus.kt` 纯函数(`labelRes(state)` 返回 `@string` 资源 + `colorRes(state)`),主界面与会话详情共用,守卫 `ConnectionStatusTest`(3:资源 id 映射 + 读 strings.xml 防文案漂移 + 取色)。**三项修正已在用户 Redmi K90 真机实测通过(2026-09-25)**。
  - **回归基线(U2–U7 时点)**:全量 JVM 单测 **343 例 0 失败**(U2 3 + U3 4 + 覆盖层栈 6 + 消息详情 2 + U6 4 + U7 6 + U7-I1 2 + U4 3 + 返回键组合守卫 5 + insets attach 守卫 3,自 302 基线累加;2026-09-25 追补 +3 = `ConnectionStatusTest`);`assembleDebug`/`assembleRelease`/`compileDebugAndroidTestKotlin` 通过。**当前基线见本节末尾的 2026-09-25 条目(358)**。
  - **未验证/留档**:① `connectedDebugAndroidTest` **未在设备执行**(设备装 release 签名包,Espresso 要装 debug 变体、签名冲突,解冲突须 `adb uninstall` 清数据且未授权)⇒ 只保证**编译通过** + `assembleRelease`/`adb install -r` 手工逐条验证;② **浅色主题未单独截图**(设备为跟随系统深色;颜色全走 `@color/*` 语义 token);③ **横屏 + IME 下底部发送栏被挤压**(只露抓手 + 发送到行,输入行被 IME 覆盖),属既有 `padRoot(max(系统栏, IME))` 在窄高度下的表现,**不属 U7,未处理**;④ 已知既有 flake:`NoticeRepositoryConnectTest`(Robolectric + 内存 Room)的 `tearDown` 偶发 `db.close()` 死锁(一次卡 30 分钟,随后两次 11–12s 全绿),**非本轮引入、未修**;⑤ **API 36 x86_64 模拟器复核**(2026-09-24,用户要求补做,证据 `design/2026-09-24-android-ui-experience-evidence/emu36-*.png`、spec §9.5):About insets A/B、U7 edge-to-edge 与 IME、U5 返回键、U1–U4/U6 目视**全部通过**,并**发现并修复**了上面那条 MessageDetailView insets 时序缺陷,**修复后已于同日复验通过**:`detailMimeBack` top 32→**160**(+128=刘海 inset、无二次叠加),点返回条可正常关闭覆盖层,主界面/会话详情/关于页/日志页四个 `padRoot` 调用点均无回归(spec §9.5 有完整数值与截图);该轮同时更正:刘海实测 **128px**(非任务描述的 126px)、cutout 无法在线关闭。

- **详情来源 + 补洞 `client` + 正文行距/折叠 落地结论(2026-09-25,分支 `feat/android-render-detail-source`,提交 `1b69ac8`→`f7ea92e`)**:
  问题台账 `docs/superpowers/notes/2026-09-25-android-render-and-background-notify-open-issues.md` §1.10 R10 / §1.5 R6 / §1.3 R2;真机证据入库 `docs/superpowers/design/2026-09-25-android-render-notify-evidence/`(`r10a-*` / `r10b-*` / `r6r2-verify-*`)。最终 release build(APK sha256 `e608b0e3…b44f4`)于 2026-09-25 15:14 `install -r` 覆盖安装(签名一致 ⇒ 数据未丢)。
  1. **详情页「来源 · 时间」的位置口径**:必须在**正文之前**(`fragment_message_detail.xml` 里紧跟 `detailMimeTopicRow`),否则长正文会把它顶出首屏 —— 原位置排在 `detailMimeBody` 之后,真机实测打开 `notice/llama` 详情页时该节点**根本不在可访问树里**、须 `swipe` 6 次滚到底才见。判据是**父容器里的次序**(`meta` 的 index < `body` 的 index;Robolectric 下 inflate 不测量、坐标恒 0),不是坐标。守卫 `MessageDetailLayoutTest`(2)+ `MessageDetailSourceTest`(2,接线:`show()` **真走** `messageSourceLine` 且**切换消息会刷新** —— `MainActivity.kt:692` 缓存同一个 `messageOverlay` 实例,关掉再开第二条就是对同一实例二次 `show(id)`)。文案唯一构造点 = 文件级 `internal fun messageSourceLine(client, timestampMs)`(`null`/**全空白**统一落 `-`)。
  2. **补洞 `client` 口径**:`/messages` **可能不返回 `client`**(老记录),客户端解析归一为 **`null`**(**不是空串**:`optString` 得 `""` ⇒ `takeIf { isNotBlank() }`);服务端 `store.Message.Client` 取 `json:"client,omitempty"`(空值**整个省略键**)。**两侧必须同步改,且服务端先发布**,否则补洞仍显示「来源 -」。
     ⚠ **服务端目前尚未发布 ⇒ `client` 的公网(线上)补洞路径 NOT verified(未验证)**:线上仍是旧服务端,真机走公网补洞**仍会**显示「来源 -」。本轮实际验收的是**本地同构**(本地 `notice-server` 源码 = `8d301d8` + `adb reverse tcp:7777 tcp:7777`,设备 Broker 仍指向线上 ⇒ 注入消息只可能经 `/messages` 补洞到达设备),**不是线上端到端**;不得据此认为线上已通。详见台账 §1.10 R10b。
     **存量补洞行不会被回填** —— 去重按 `topic|content` 指纹跳过已存在行,修完只对**新**消息生效。守卫 `NoticeHistoryParseTest`(3:含 `client` / 缺 `client` / `toEntity` 落库)。
  3. **回归基线**:全量 JVM 单测 **358 例 0 失败**(**51 suite**;Task 1 350 → Task 3 353 → Task 5 357 → final review 修复轮 358,新增 R6 接线守卫);Go 侧 `go vet ./...` 零输出 + `go test -race -count=1 ./...` 全 `ok`。
  4. **已知可接受降级(勿当 bug 反复修)**:同一条消息经 **live 路径**(MQTT 载荷带 `client`)与经**补洞路径**(老记录无该字段)拿到的来源可能不同 —— 老数据补洞**恒为「来源 -」**。这是契约的历史缺口,不是渲染 bug;修完只对**新**消息生效。
  另:**R6 + R2(`6c7711c` + `f7ea92e`;`lines == 2` 的漏修由 **R6-fix3** 补上,见下)** —— 正文行距钉死 `line-height:1.5` = **1.5 × 字号**(`setLineSpacing(mult=1, add=目标−自然)`,自然行距按**实际排版**量得,**不取** paint 的 `descent−ascent`;`N=57`、`L=63`、目标 `T=72`);真机(COL-AL10 / density 3.0 / **fontScale 1.15**)**≥2 行(含最常见气泡形态)行距 95px → 72px**(目标 72.45px;10 行仍 72px)。
  ⚠ **`f7ea92e` 那版只修好 `lineCount ≥ 3`**:`lines == 2` 当轮实测 **77px** —— 两行分支用 `lineTop(1)−lineTop(0)` 减 paint 的 `ascent−top`(主字体 Roboto **7px**)反推自然行距 `L`,而首行 `includeFontPadding` 实际只垫 **2px** ⇒ `L` 少算 5 ⇒ `add` 收敛到 14 而非 9。
  **R6-fix3 改为「基线差」统一两/多行公式**:`pitch = (getLineBaseline(lines−1) − getLineBaseline(0)) / (lines−1)` = `L + ceil(add)`,与 `includeFontPadding` 无关(首行 `top` 垫高只进 `lineTop(1)`、末行 `bottom` 垫高只进 `getLineDescent(last)`,在基线差里逐项抵消);真机 **77px → 72px**(气泡与详情同值,10 行无回归;APK sha256 `c566471e…`,2026-09-25 16:20,证据 `r6r2-fix3-*.png`)。
  **不得**改用「第二行自己的行盒」`getLineBottom(1) − getLineTop(1)`:AOSP `StaticLayout.out()` 只在 `!lastLine` 时加 `lineSpacingExtra`(`mAddLastLineLineSpacing` 默认 false),两行时第二行**就是末行** ⇒ 行盒不含 `add`,`natural = pitch − add` 会**迭代发散**。守卫 `MessageBodyViewTest#lineHeightCorrectionIsWiredIntoMeasureForTwoLineBody` 兼守接线与收敛(基线差须落在 `lineHeightPx()` 上)。
  折叠截断点**按正文形态分两路**:**单一文本段**(纯文本/多段落/硬换行长文本)走 `TextView.maxLines` ⇒ **行盒边界**截断; **多段(含资源 URL)仍走 `lines × lineHeightPx()` 夹高度 ⇒「行中间下刀」未修、未验证**。守卫 `MessageBodyViewTest` / `MessageRenderPointsTest` / `MessageDetailLayoutTest` / `MessageDetailSourceTest` / `NoticeHistoryParseTest`。
- **md 主题取色 + 折叠提示 落地结论(2026-09-26,分支 `feat/android-md-theme-and-collapse-hint`,提交 `ec9465d`(R11) / `8ccb27d`+`46ce5e5`+`e5230fc`(R1))**:
  台账 `docs/superpowers/notes/2026-09-25-android-render-and-background-notify-open-issues.md` §1.11 R11 / §1.2.1 R1 / §3 第 2、18 项 / §4;计划 `docs/superpowers/plans/2026-09-26-android-markdown-theme-and-collapse-hint.md`。真机证据**不入库**(本地 `/tmp`:`/tmp/r11-{before,after}-{A,B}.png`、`/tmp/r1-{before,after}-{bubble,card}.png`)。
  1. **R11 根因**:App 内主题走 `AppCompatDelegate.setDefaultNightMode`,**只施加在 Activity 的资源上**(appcompat 1.7.0 `attachBaseContext2` → `applyOverrideConfiguration`);`ui/Markdown.kt` 原来用 `ctx.applicationContext` 构建 Markwon(Markwon 4.6.2 在 build 时把 `@color` 烤成 int)且缓存键也取自 application 的 uiMode ⇒ 同一段 md 里 **Markwon 侧 = 系统色板、正文 `TextView` 侧 = App 设置色板**,行内 `code` 的底色与字色来自相反色板(真机 A 态 1.16:1 / B 态 1.05:1)。
     **修法**:`ctx.applicationContext.createConfigurationContext(生效配置)` + **生效 `uiMode`** 作缓存键(不持有 Activity、与原先同样不泄漏)。**已审计无第二处 md 取色错位**(2026-09-26):Markwon/`DesignSpans` 的唯一构建点是 `Markdown.kt:60-61` 与 `:100`(`DesignSpans.install` 在 `:100`);三个渲染入口全部经 `MessageBodyView` → `Markdown.applyNormalized(tv, …)` 取 `tv.context`;`MessageBodyView.kt:277` 的正文色用 Activity 上下文取 `onSurface`;`Markdown.render(ctx, …)` **生产无调用方**(只有测试);其余 `applicationContext` 用法(图片加载 / 仓库 / 保活调度)不参与取色。
  2. **R1 统一契约**:`ui/CollapseFade.kt` —— `CollapseFadeSpec(endColor, heightPx, overlapPx)` + `CollapseFade.spec(ctx, endColorRes)` + 两个载体 `applyToFadeView`(**卡片**,既有遮罩 View)/ `applyToBody`(**气泡**,正文自己的 `foreground`)+ `specOf(carrier)` 读回 + 文件级 `bubbleFadeEndColorRes(isOutgoing)`;新增 `@dimen/msg_card_fade_overlap`(36dp)、删 `bg_fade.xml`(**旧 XML 渐变 `transparent → surface`、`angle=270`,与新的代码 `GradientDrawable(TOP_BOTTOM, [TRANSPARENT, surface])` 同色同向** ⇒ 卡片真机差分逐像素一致)。
     **两种载体不是随意选的**:卡片根是 `match_parent` ⇒ 独立 View 不影响测量;**气泡 `bubble` 是 `wrap_content`** ⇒ 不放整宽 View。该约束的**实测机制**(不是"加了整宽子就一定撑宽"):vertical `LinearLayout` **仅当全部直接子 View 都是 `match_parent`** 时才把 `wrap_content` 容器撑到可用整宽;气泡里始终有 `wrap_content` 兄弟(标题行/正文/meta)时单个 `match_parent` 子会被**反向拉伸到内容宽、气泡宽度不变**(实测证据 `/tmp/task2-fix1-evidence/02-mutation-probe.txt`、`03-synthetic.txt`)。故气泡载体 = 正文 `foreground`(**测量零参与**、不在 `wrap_content` 容器里加 View、`View.draw` 在 `dispatchDraw` 之后画);结构约束由 `CollapseFadeTest` 的**结构断言**守("`bubble` 的直接子不得为 `MATCH_PARENT`")。
  3. **新回归基线(2026-09-26 实际运行)**:全量 JVM 单测 **369 例 / 0 失败 / 0 错误 / 0 跳过(52 suite)**(`bash client/android/rebuild-ui.sh :app:testDebugUnitTest`;由 `app/build/test-results/testDebugUnitTest/*.xml` 统计;落地时点为 368 例,**终审修复波** +1 = 气泡遮罩绘制几何的像素断言)。`assembleRelease` 通过;**本轮真机验收所用** release APK sha256 **`87cad306f44469656890f7315a76de6818ad2d1c5298bbe78f4077513a0bfcc5`**(与设备侧 `pm path` + 拉回 `base.apk` 的 sha256 逐字节一致),`versionName 1.1.1` / `versionCode 4`(**该包尚未发布**;分支合并进 master 后版本号已升为 `1.1.2` / `versionCode 5`,同样**尚未发布**)。
  4. **登记的"已删假信心守卫"**:`MarkdownWiringTest#markwonIsRebuiltAfterUiModeChange` —— 它用 `RuntimeEnvironment.setQualifiers("+night")` 切夜间,**只覆盖"系统主题驱动"的 application 配置路径** —— 那条路径在旧实现下本来就会重建,所以它恒绿;它**看不见**真正的缺陷:AppCompat 的 in-app 夜间覆盖只改 **Activity** 资源、不改 application 配置。已由 `MarkdownWiringTest#markdownColorsFollowTheCallersEffectiveThemeNotTheApplicationContext`(按**调用方生效配置**取色/作缓存键,覆盖了该条件)取代。
  5. ⚠ **多段(含资源 URL)路径的折叠截断仍未修**(仍走 `lines × lineHeightPx()` 夹高度 →「行中间下刀」),38dp 遮罩只是盖在硬裁边上的渐隐 —— **不得**写成"R2 已全修"或"折叠已完备";本轮真机用例(`notice/llama`、m3)均为**单段**路径。
  6. **本轮实测的诚实缺口(勿引用成已验)**:① m3 正文**不含链接** ⇒ R11 的"链接"色只有**由 token 计算**值(`#5AA7F0` on `#232733` = 5.83:1),**未取到设备像素**;② 折叠判据的近似("200+ 字符但不足 5 行会显示遮罩却不截断")本轮**未构造用例、未验证**;③ 本 ROM 上"预装包 vs 新包"的像素级同位置差分**不可靠**(粗体标题字宽在不同进程之间会漂移 ±1~2px,同一 build 的两个进程可复现),R1 的干净判据用的是"正式包 vs 仅去掉 `applyToBody` 的临时变体"(变体 sha256 `a59f4cd2…`,**未入库、已还原**)。

- **后台保活修复（R12）落地结论(2026-09-27,分支 `feat/android-background-keepalive-recovery`,本段代码基线（分支真实起点 `d370cd7`）)**:
  需求/台账:`docs/superpowers/notes/2026-09-25-android-render-and-background-notify-open-issues.md` §1.12 R12 / §2.1 B1 / §2.2 B2 / §4;计划与分任务见 `.superpowers/sdd/2026-09-27-android-background-keepalive-recovery/`。
  1. **本轮落地内容(四个代码任务)**:
     - **① FGS 类型更换(Task 1)**:`NoticeService` 的 manifest `foregroundServiceType` 与运行期类型位由 `dataSync` 改为 **`remoteMessaging`**(`FgsTypes.forSdk(sdkInt)`;API<34 传 0),并补 `Service.onTimeout`(无参 `stopSelf()`)。**动机**:`dataSync` 在 targetSdk≥35 上有 6h/24h 预算、且 Android 15+ 禁止从 `BOOT_COMPLETED` 启动(§2.1/§2.2)。
     - **② FGS 启动兜底(Task 1)**:新增 `FgsStartGuard.start/startForegroundSafely`,**4 个启动点**(`NoticeService.onCreate`、`MainActivity`、`BootReceiver`、`KeepAliveScheduler.onAlarm`)全部改走它,系统拒绝起 FGS 时记日志 + 降级退出,**不再崩溃**。
     - **③ 保活兜底(Task 2)**:`shouldForce(st, alive, reconnectingMs)` 三参 + `RECONNECTING_FORCE_MS=3min`(RECONNECTING 卡死可自愈);新增第二唤醒路径 `JobScheduler`(15min、`setPersisted(true)`,经 `KeepAliveJobService`);job 起不了 FGS 时退化为 `withContext(Dispatchers.IO)` 的 HTTP 补洞(`jobActionFor`);精确闹钟授权检测与一次性提示(`NoticeConfigStore.exactAlarmPromptedOnce`)。
     - **④ 回前台自愈 + 积压汇总(Task 3)**:`NoticeService` ON_START → `KeepAliveScheduler.handleKeepAlive`(回前台立即探活,不等 5min alarm);离线积压汇总 `BacklogSummary.kt`(`countsAsOfflineBacklog` 4 参纯函数 + `backlogText`,配合 `NoticeRepository` 的 `_backlog`/`lastConnectedAtMs`/`awaySinceLastConsume`/`foregroundSinceMs`)经 `MainActivity` Toast 提示。
     - **⑤ 打点补强(Task 4,本任务)**:新增日志约定 `[MQTT] state=<state>`(每次连接状态变化一行,`NoticeRepository.onConnectionState`)、`[KEEPALIVE] tick state=… alive=…`(10s 心跳里每 5min 一行,`lastTickLogAt` 限流;`alive=` 为**最近一次 `handleKeepAlive` 探活读数**,心跳本身**不额外发 probe**)、`[KEEPALIVE] alarm scheduled at=… exact=…`(`scheduleAlarm` 末尾,`exact` 复用已求值的 `canExact`)。`[FGS] …` 为 Task 1 既有。
     - **⚠ 打点 tag 增补(2026-10-08,后台冻结恢复 D1/D2/§5.4)**:在上面的 tag 之外**新增** `[SUSPEND]`/`[RESUME]`/`[RECOVER]` 三行(仍走既有 `NoticeLog` → logcat + `filesDir/logs` 环形 512KB×3;`LogParser` 对 tag 无白名单,无需改解析器,设置页「运行日志」直接可读):
       - `[SUSPEND]`:挂起判定的**每次命中**一行,记 `kind=<…>` 与 `gapElapsedMs=`/`gapUptimeMs=` **两个原始数字**(`kind` 只是粗标 —— 两钟同步推进 ≠ 进程被冻,判据以原始数字为准);
       - `[RESUME]`:记恢复(解冻/回前台恢复);
       - `[RECOVER]`:记实际执行的恢复,格式 `force=… inserted=… reconnected=…`;被 D2「同一分钟最多一次」限流时记 `throttled=true`;
       - **`kind=NONE` 只在状态变化或整点后首次打**(不接 10s 心跳)⇒ 环形日志保留期不得低于现状。
  2. **测试基线(2026-09-27 实际运行,权威)**:全量 JVM 单测 **389 例 / 59 suite / 0 失败 / 0 错误 / 0 跳过**(`bash client/android/rebuild-ui.sh :app:testDebugUnitTest --rerun`,由 `app/build/test-results/testDebugUnitTest/*.xml` 聚合);`assembleDebug` 与 `:app:compileDebugAndroidTestKotlin` BUILD SUCCESSFUL。**本任务(打点+文档)不新增用例** ⇒ 仍为 389/59/0。(计划文档里写的 379/384 **已过期**,勿引用。)
  3. **未验证项清单(必须如实引用,勿写成"已修复")**:
     - **K90(Android 16 / HyperOS)进程被终止的真因**:**始终未验证**。R12 的三段数字(`[SVC] onCreate` **11 次** / `[SVC] onDestroy` **0 次** / `[KEEPALIVE]` 相邻间隔 **7min~8h30m**)**均来自用户导出日志的转述,未入库、不可从磁盘核对**;其中"被系统强杀"是**推断**(`onCreate 有 / onDestroy 无` 这条签名**不判别**——崩溃路径同样满足,不排除崩溃/AM 重启)。`dumpsys activity exit-info`/精确闹钟 appops/standby 桶/是否进过 Doze 均**未取**。
     - **修复后的 API 36 行为**:`remoteMessaging` 是否真的规避 6h 预算、`BOOT_COMPLETED` 路径是否真的不再崩 —— **已在 `api36x` 模拟器重跑并实测无崩溃**:缩短 `data_sync_fgs_timeout_duration` 到 30s + 退后台(`[FGS] startForeground ok type=512`、`isForeground=true … types=0x00000200`、crash 无异常;`/tmp/r12-emu-sweep/A-shortbudget.log`),真重启后 `BOOT_COMPLETED` 起 FGS 无崩溃(`C-boot.log`,对照修复前 E1c/E3 崩溃);**真机 6h 实跑仍未验证**。
     - **真机 Doze 复跑**:深 Doze 下 5min alarm 的表现**只观测到 1 次实际触发、晚 240s**(+240s 为直接观测);"周期 ≈9min"是按当时**挂起 alarm 的 `expectedWhenElapsed` 推算**,**不是第二次实测** ⇒ 只能写"实测单次推迟 +240s;按挂起 alarm 推算周期 ≈9min"。**当前源码的新一轮真机 Doze 复跑未执行**。
     - **精确闹钟授权后的节奏**:授权(`canScheduleExactAlarms()==true`)后 alarm 是否恢复到 5min 精确节奏、以及 Doze 下实际被推迟多少,**未验证**。
     - **双设备验收矩阵**:见台账 §1.12.1 的矩阵表(9 行),**已由控制器执行**(真机 COL-AL10/API 29 + 模拟器 `api36x`/API 36;原始日志 `/tmp/r12-sweep/*.log`、`/tmp/r12-emu-sweep/*.log`)。被测 release APK sha256 `3e3664df1ff969ae6ed4ad1362a8a456f86626fa85dfbb463e09044d20d7b57e`;扫描时点 HEAD=`4345094`(相对代码随 `8c53356` 仅注释/台账改动,行为等价)。**已实测**:真机 `isForeground=true foregroundId=1001`、`[FGS] startForeground ok type=0`、alarm `exact=true` 且 `13:53:42.336→13:58:42.354`(**300.0s**)连续 2 周期(每次伴随 `[SVC] onStartCommand` + `[KEEPALIVE] state=CONNECTED alive=true force=false`)、连续 5 次切前后台 = **恰好 5 行** `[KEEPALIVE]` 且**无新 `[MQTT] connect`**、深 Doze 回前台 `14:00:38.783` 出现探活行、`job tick id=19266`→`startForegroundService ok`、crash buffer 干净;模拟器 `[FGS] startForeground ok type=512`、运行时 `types=0x00000200`、缩短预算 + 后台化无崩溃、真重启后 `BOOT_COMPLETED` 起 FGS 无崩溃、无精确闹钟权限时 `[KEEPALIVE] 无精确闹钟权限,降级 setAndAllowWhileIdle(…)` + `exact=false`。
       ⚠️ **必须保持"未验证"**:K90 进程被终止的真因、"通知不静默"(窗口内无真实消息到达)、离线积压 Toast 的**设备侧显示**、"进程真死且 AM 未重启、只剩 alarm 唤醒"(隔离实验 B2 未隔离成功)、6h 预算的真机实跑。⚠️ 本波(B14 `NEW_TASK` / Ruling 23 补排 job)两处**行为**改动在扫描之后,**未重跑**。
  4. **既有 flake(非本轮引入、未修)**:`NoticeRepositoryConnectTest`(Robolectric + 内存 Room)的 `tearDown` 偶发 `db.close()` 死锁(历史一次卡 30 分钟,随后多次 11–12s 全绿)。本任务的全量回归(389/59/0)未命中该 flake。
  5. **版本号**:当前源码 `client/android/app/build.gradle.kts` 为 **`versionCode = 5` / `versionName = "1.1.2"`**;**已装真机(COL-AL10 / API 29)的是本轮 release 包**(Task 1 真机验收通过:`isForeground=true`、`[FGS] startForeground ok type=0`、无崩溃)。该版本**尚未发布**(与 §11「md 主题取色」条目末尾的 1.1.2/5 一致)。
  6. **旧文档口径**:`docs/superpowers/specs/2026-09-04-notice-android-design.md` 与 `docs/superpowers/plans/2026-09-04-notice-android.md` 仍写 `FOREGROUND_SERVICE_DATA_SYNC`/`dataSync` —— 那是**刻意保留的历史记录**(不改历史文档),**不是当前约束**;当前约束以本节第 1 条与「通知运行时权限」条为准。
  7. **耐久披露(deferred 清单原本只在被 gitignore 的 `.superpowers/sdd/2026-09-27-android-background-keepalive-recovery/progress.md`,**不随分支合并** ⇒ 以下两条已知限制必须在此耐久文档登记)**:
     - **A9(D4 已并入:冷启动也计数;原「代码延后」结论作废)**:`countsAsOfflineBacklog` 的 **4 参签名未变**,`wasAway` 的**第三个来源** = 持久化的 `FreezeStats.lastSeenAtMs` 距现在 **≥ `SUSPEND_THRESHOLD_MS`(10 分钟)即视为断档**(`NoticeRepository.outOfForegroundRecovery()`:`stalePersistentEvidence = seen != 0L && now - seen >= SUSPEND_THRESHOLD_MS`;`lastSeenAtMs == 0` 的全新安装/数据被清按无记录处理,不制造假信号);另两个来源仍是同进程的 `awaySinceLastConsume` 与回前台锚点 `foregroundSinceMs`(取或)。⇒ 冷启动/进程被杀后重开的最严重场景(K90 的 11 次冷启动)**也计数**,用户裁定的「离线积压要汇总提示」**已落地**。原「修它要动计划固化的 4 参接口并重走评审 + 复验」的判断,在有了持久化 `lastSeenAtMs` 后**不再成立**。
       ⚠ **修正记录(2026-10-08,spec §8 D4)**:本条原登记为「已知限制 —— 代码延后,披露必须做」,旧结论的前提(只看同进程 `awaySinceLastConsume`)**已作废**,勿再引用。
     - **A5(从未观测到的分支)**:`BACKFILL_ONLY`(job 起不了 FGS 时退化为 HTTP 补洞,`jobActionFor(fgsStarted=false)`)**从未在设备上观测到** —— 真机/模拟器上 FGS 都起来了(`type=0` / `type=512`)⇒ 该降级分支只有单测覆盖。
- **判重时间窗 + 会话列表名称序 落地结论(2026-09-30;回归实测 2026-10-01,分支 `feat/android-dedupe-window-and-session-order`,提交 `b0bb8ef`→`beb554a`)**:
  计划与分任务见 `.superpowers/sdd/2026-09-30-android-dedupe-window-and-session-order/`;bug 记录见 `docs/superpowers/notes/2026-09-30-android-dedup-identical-content-bug.md`(状态已改为「已修(A 案)」)。
  1. **判重口径(A 案,2026-09-30 起)**:`data/NoticeRepository.kt` —— `DEDUPE_WINDOW_MS = 5000`(:44,与 `server/web/src/lib/dedupe.js:14` 同值,边界 `<=`)、纯函数 `isSameMessage(sameIdRow, existingTs, incomingTs, existingIsOutgoing, windowMs)`(:75-82;`existingIsOutgoing` 默认 `false`,置于 `incomingTs` 之后、`windowMs` 之前)、`dedupAction(isDuplicate, isEcho)`(:89-93);实时路径 `handleIncoming`(:446-449)与补洞路径 `historySync`(:567-571)都改走它。**决策 D1(有意取舍)**:同 id 且同指纹视为重投递、**不看时间窗**(id 权威,`:60`);**`existingIsOutgoing` 短路(2026-10-01 终审修复波)**:已存同指纹行是**本机发出**时一律判为同一条(不看时间窗)—— 自发消息本地主键 `local-<now>`、时间戳用设备墙钟,而服务端/回环给的是数字 id + 另一侧时间戳,`sameIdRow` 与 5s 窗都不成立,靠 isOutgoing 认领,恢复旧行为;跨窗(>5s)同文不同 id 且已存行是他人消息 ⇒ 新消息两条都入库,窗内(≤5s)、同 id 或已存行 isOutgoing ⇒ 判重只留一条。
  2. **会话列表口径(2026-09-30 起)**:`ui/NoticeViewModel.kt` `groupSessions`(:32-44)改为 `sortedBy { it.topic }`(**topic 名称序**);单列表 / 会话详情仍「最新在下」,**未改**(设计稿 `docs/superpowers/design/notice-android-ui-mockup-b.html:182`/`:289`)。
  3. **测试基线(2026-10-01 实际运行)**:全量 JVM 单测 **403 例 / 59 suite / 0 失败 / 0 错误 / 0 跳过**(终审修复波 +2 例)(`bash client/android/rebuild-ui.sh :app:testDebugUnitTest --rerun`;由 `app/build/test-results/testDebugUnitTest/*.xml` 聚合 —— 59 个 XML 同一批时间戳);`assembleRelease` BUILD SUCCESSFUL(release APK sha256 `6560500054d932420e3d2415c1271aa5e266458bbb5d7e7b92952c63fe4c55ce`,`versionName 1.1.2` / `versionCode 5`,签名指纹仍 `4386ad28…4389`);**该包已于 2026-10-01 18:10 `adb install -r` 覆盖安装到真机 COL-AL10**(设备侧 `pm path` 拉回的 `base.apk` sha256 与本地包逐字节一致,数据保留)。
  4. **⚠ 修正记录(2026-10-08):补洞判重接线已由 `NoticeRepositoryHistorySyncTest` 守卫(原「无自动化守卫」的判断作废)** —— G2 给补洞引入了**可注入的取页接缝**(`NoticeRepository.historyFetcher`;生产走 HTTP `/messages` 分页、测试注入 fake),配**内存 Room** 后「判定 / 翻页停止 / 入库 / 通知」这套接线第一次能在 JVM 上被测到;该 suite 覆盖计划 Task 3/4/5 的接线用例(#1/#2/#3/#4/#7/#8/#13/#14/#15/#17、#5/#5b/#12/#10、#16/#18/#11)。**真机验收(Task 7.3)已于 2026-10-01 18:10–18:15 在 COL-AL10/API 29 执行通过**:会话列表＝topic 名称序;单列表/会话详情仍「最新在下」;同文跨窗(8.4s)两条都入库、窗内(1.85s / 0.215s)各被去重一条;后台同文两条弹 2 条通知。**仍未验证**:线上 `/messages` 补洞路径的端到端(该轮走实时 MQTT 路径)。
  5. **未验证/留档**:双来源时间语义(实时份用载荷时间戳、历史份用服务端保存时间)可能差 >5s ⇒ 会走 `NOTIFY` 分支重复 +未读/弹通知(**他人消息**靠 `sameIdRow` 兜底;**本机自发消息该兜底不成立**,靠 `existingIsOutgoing`);无 id 报文的双来源去重退化(A 案引入的已知回归,仅非 JSON 载荷可能命中);**`existingIsOutgoing` 的代价**:与自发内容逐字相同的**他人**新消息会被判重(旧代码亦如此,非新增回归);`trimToSize` 淘汰同指纹行;`title` 不参与指纹(Web 参与)。逐条见计划「风险」节与 bug 文档。
- **后台冻结与消息补收(D1–D7)落地结论(2026-10-08,分支 `feat/android-background-freeze-recovery`)**:
  spec/计划:`docs/superpowers/specs/2026-10-08-android-background-freeze-recovery-design.md`(§8 裁定 D1–D7)、`docs/superpowers/plans/2026-10-08-android-background-freeze-recovery.md`;打点 tag `[SUSPEND]/[RESUME]/[RECOVER]` 的约定见本节 R12 条目内的 2026-10-08 增补。
  1. **D7③ 回前台不再全量置读,改为按会话置读(⚠ 新增约束,非订正)**:`NoticeRepository.setForeground(true)` 里**已删除** `markAllRead()` 调用;置读只发生在用户**打开会话/详情**时(`NoticeViewModel.openConversation(topic)` → `NoticeRepository.markTopicRead(topic)` → `MessageDao.markTopicRead`;单条详情另走 `markRead(id)`)。`markAllRead()` 仅保留为显式 API 与单测使用(注释已标 ⚠ 不得接回 `setForeground(true)`)⇒ 未读点/徽标**跨前后台保留**,直到用户真正打开该会话。**AGENTS 此前并无「全量置读」约束,故本条属新增。**
  2. **D7① 前台补回也计入徽标(⚠ 新增约束,非订正)**:全局未读徽标的**唯一事实来源** = `messages` 表的**行级未读计数** —— `MessageDao.observeUnreadCount()`(`isRead = 0 AND isOutgoing = 0`),`NoticeRepository.unread` 直接暴露该 Flow;`handleIncoming`/`historySync` **不再**累加 prefs 计数器(`unreadDelta` 的写入方已退役)⇒ **前台补回/前台入库的消息也计入徽标**(旧行为恒 0)。同一口径同时用于**会话未读点**(`NoticeViewModel.groupSessions` 的 `hasUnread`)与**未读筛选**(`filterUnread`),三处必须同值。
  3. **真机验收记录(2026-10-09,K90/HyperOS 3,release sha256 `a92f8f028ed1fc368f135e5969cf48a6e085bd903e8cccb534a9adc535c8cdb9`)**——先实测通过:判定与两分量行频(`[SUSPEND] kind=NONE` 1 行/小时;`[RECOVER] force=true …` **5 分钟一次=12 行/小时**)、并发 `[RECOVER] throttled=true`、进程死亡 12 分钟的跨进程判定(`[SUSPEND] kind=FREEZE_HINT gapElapsedMs=720107 gapUptimeMs=null`,null 不被当深睡)、`svc wifi/data disable` 6 分 40 秒下的退避重连(2/5/8/16→30s,**无风暴**;B 兜底 `[RECOVER] watchdog 入口异常: ConnectFailed` 证明确实尝试 forceReconnect;恢复后 **7 秒内 CONNECTED**)、无 ANR。**未验证(勿写成已验证)**:真实 MIUI 冻结自 2026-10-08 12:34 `reboot,shell`(当天「重启 A/B/A」实验)后 `greezer` 对本包恒 `frozenTime=0/count=0`,四条制造路径全失败——`am freeze <pid>` 抛 NPE(根因 `settings get global cached_apps_freezer = disabled`,AOSP 冻结器未初始化,开启需重启)、`kill -STOP` 无权限、`am set-standby-bucket` 对不上 MIUI 刻度(`set 5` 报 `Cannot set the standby bucket to 5`)、自然发生未出现。**产能/预算**:`[SUSPEND]`1 + `[RECOVER]`12 ≈ **13 行/小时**,与计划验收项「≤5 行/小时」冲突(计划与 D1 的 T=5 分钟自相矛盾,口径待裁定);512KB×3 环形日志保留期须按此速率重估。


- **重要消息未读再提醒(声音)落地结论(2026-10-18;真机验收 2026-10-19,分支 `feat/android-important-reminder`,提交 `ea0801d`→`09bb500`)**：
  spec/计划：`docs/superpowers/specs/2026-10-17-android-important-message-reminder-design.md`(§3.4 判定 / §3.5 通知 / §3.6 设置项)、`docs/superpowers/plans/2026-10-18-android-important-message-reminder.md`；台账(被 gitignore)`.superpowers/sdd/2026-10-18-android-important-message-reminder/progress.md`。
  1. **档位契约**：`extra.priority ∈ normal|important|urgent`(中文别名 `常规|重要|加急`)，解析 `trim().lowercase()`；契约外的值 ⇒ `null` + 一行日志，**永不提醒**。**迁移后的老行 priority=NULL ⇒ 不追溯升级**(实测 52 条未读老消息不响)。
  2. **DB v3**：`messages` 增 `priority/firstUnreadAtMs/remindCount/lastRemindAtMs`(`MIGRATION_2_3`，已注册生产 builder)；未读起点 = **入库时刻**(补洞入库取补洞当时，不是服务端时间)。
  3. **判定纯函数**(`service/reminder/ImportantReminder.kt`)：门槛 / 免打扰 / 次数 / 间隔。免打扰 `quietStartMin<0 或 quietEndMin<0` 视为关闭，支持跨零点；`maxReminders=0` = **不限** ⇒ SQL 与判定两侧都必须写 `(:maxReminders <= 0 OR remindCount < :maxReminders)`。
  4. **调度**：`ReminderChecker` 是**进程内单例**(`NoticeApp.ensureReminderRuntime()`；单飞 AtomicBoolean 与 60s 限流都是实例态，不得各入口 new)；入口 = Service ON_START / `KeepAliveScheduler.handleKeepAlive`(放在 probing 早退**之前**) / `ReminderReceiver`(alarm 到点，**force=true 绕过 60s 限流** —— 否则到点检查会被限流吞掉且不重排，真机发现)；一次性 alarm 由 `ReminderScheduler` 唯一出口排，`onAlarmFired()` 必须在 receiver 开头复位内存态，**过去时刻钳到 now+60s**(否则被免打扰跳过的到期行会造成 5s 级唤醒循环，真机发现)；**不自我续排**。
  5. **通知**：channel `notice_reminder`(IMPORTANCE_HIGH，用户可单独静音) + 固定 id **1003**，**不登记 activeMessageIds**(否则回前台被 `clearMessage` 清掉)；聚合正文最多 3 个会话名 + 「等」；退场条件 = 未读重要行数 == 0(次数用尽但仍未读**不撤**)；`postReminder` 返回 Boolean，false ⇒ **不消耗**提醒次数。
  6. **设置页**：`重要消息提醒` 分组 6 项(开关/门槛/首延迟/重复间隔/次数/免打扰)，位置 = 设备组之后、关于之前；分段分派按 `SegmentAction`(**不用标题字符串**)；参数变更立即生效(关闭 ⇒ 撤 alarm + 撤 1003；开启/改档 ⇒ 排一次 +1s 的检查)。默认值按 spec §6(开启/重要/15min/30min/3 次/免打扰关)。
  7. **真机验收(2026-10-19，COL-AL10 / API 29，release `8835e4b` + 临时 debug 测试包)**：v2→v3 迁移在真实数据上通过(老消息完整、无崩溃)；冷启动恢复(alarm 唤醒新进程并重算排期)、到点响(1003 + `notice_reminder` channel `mSound=content://settings/system/notification_sound`)、聚合(「2 条重要消息长时间未读」+「notice/agg-a、notice/agg-b」)、设置项生效(UI 改 5 分钟 → prefs `first_delay_ms=300000` + alarm 重排)、免打扰(`due=2` 仍 `quiet=true skip=quiet post=0`)全部通过。
  8. **未验证 / 留档**：①**到点响 / 聚合 / 免打扰的通知弹出路径是在 debug 变体上验证的** —— release 包因 `MainActivity.kt:239` 的 `if (BuildConfig.DEBUG)` 门控无法注入测试消息，而 `android:allowBackup="false"` 使 `adb backup` 为空、无法在改动用户连接配置前做快照；release 上已实测安装 / 迁移 / 老数据 / 检查器运行 / 排期 / 退场 / channel 存在。②真机 Doze 下提醒 alarm 推迟量、通知权限被拒 / 通道被关闭的行为**未验证**。③免打扰期间仍按「最快 1 次/分钟」唤醒(可优化为直接排到免打扰结束时刻)。④T14(CLI `--priority`)/ T15(置读)/ R6 深链按裁定未做。
  9. **测试基线(2026-10-19 实际运行)**：全量 JVM 单测 **76 suite / 588 例 / 0 失败 / 0 错误**(排除已知 flake `NoticeRepositoryConnectTest`，该类单跑 6 例全绿)；release APK 证书指纹仍 `4386ad28…4389`。

- **消息详情页复制(长按选择 + 复制全文)落地结论(2026-10-19,分支 `feat/android-detail-copy`)**：
  1. **两个口径的唯一定义点** = `ui/DetailCopy.kt`：**纯文本** = `MessageBodyView.renderedText()`(渲染后可见文本，`TAG_TEXT` 段按顺序、段间空行；图片/音频/文件**占位行不计**)；**原文** = 仓储 `content`(未 normalize，标记保留)。长按选择走系统行为，选中的也是渲染后字符(与「纯文本」同源，都不等于原文)。
  2. **⚠ 选中态必须补回 `LinkMovementMethod`**(评审阻断项)：`setTextIsSelectable(true)` 会装入 `ArrowKeyMovementMethod`，而 Markwon 4.6.2 的 `CorePlugin.afterSetText` **只在 `movementMethod == null`** 时才装 `LinkMovementMethod` ⇒ 详情页正文链接**点不动**；本工程 `autoLinkMask == 0`(无兜底)。修法：`MessageBodyView.textBlock()` 在 `Markdown.applyNormalized` 之后 `if (textSelectable) applyLinkMovement(tv)`；`textSelectable` 的 setter 也只对 `TAG_TEXT` 子 View 生效并同样补回。
  3. **选择能力只在详情页开启**(`MessageDetailView.init` → `body.textSelectable = true`)；列表/会话详情气泡默认**关**(长按会与卡片点击打架)，由 `bubblesKeepSelectionOffByDefault` 守卫。
  4. **守卫 13 例** `ui/MessageDetailCopyTest`；其中接线级 4 条做过**变异验证**(拆掉 init 开选择 / 拆掉 LinkMovementMethod 补回 / 拆掉 `TAG_TEXT` 过滤 / 拆掉菜单监听 ⇒ 均 BUILD FAILED，还原后全绿)。
  5. **未验证 / 留档**：①真机未验(链接修复后长按选区、ScrollView 选区拖拽与边缘滚动、选择态返回键与 ActionMode 交互、媒体消息剪贴板内容、超长正文复制)；②菜单文案与 Toast 仍是硬编码常量(与设置页同惯例，仅 `detail_copy_label` 走 strings.xml)，「复制」触点 36dp(低于 48dp 无障碍指南)。
  6. **测试基线(2026-10-19)**：全量 JVM 单测 **77 suite / 601 例 / 0 失败 / 0 错误**(排除已知 flake `NoticeRepositoryConnectTest`)。

- **消息删除 + 长文三处截断 落地结论(2026-10-22,分支 `feat/android-message-delete`,提交 `002d767`→`5b9d67d`)**：
  spec/计划：`docs/superpowers/specs/2026-10-21-android-message-delete-and-preview-design.md`、`docs/superpowers/plans/2026-10-21-android-message-delete.md`；台账(被 gitignore)`.superpowers/sdd/2026-10-21-android-message-delete/`。
  1. **DB v4**：新增墓碑表 `deleted_msgs(key_kind,key_value,fp,deleted_at)`，复合主键 `(key_kind,key_value)`(天然幂等，**无自增主键**)；`MIGRATION_3_4` **只建表、不动 `messages`**。迁移的**唯一注册清单** = `NoticeMigrations.ALL`(v1→v2 / v2→v3 的实现仍留在 `NoticeDatabase` companion)，生产 builder 必须 `.addMigrations(*NoticeMigrations.ALL)`(`NoticeApp.kt:50`)，由 `MigrationRegistryTest` 扫源码守 —— **漏注册时各 Robolectric 迁移用例自己 addMigrations 仍全绿，真机升级却直接「打不开消息库」**。迁移覆盖：`NoticeMigrationV3ToV4Test`(v3→v4) 与 `NoticeMigrationV2ToV3Test`(类名保留历史；用例实际是 **v2→v4** 与 **v1→v4** 连续迁移，断言 `version == 4` + 墓碑表存在 + 旧行/`isRead` 保留)。
  2. **墓碑双维键**：`id` 维(服务端数值 id；撞号派生主键 `<id>#<ts>` **只剥数字后缀**，纯数字取整串，**其它一律 fp 维**、连 `#` 也不截断) + `fp` **自校验** —— `TombstoneKeys.decide` 先判 id 且命中即短路：`fp` 相同 ⇒ 拦；`fp` 不同 ⇒ 判 **id 复用**、**放行入库**(服务端 id 随存储代际回退/复用，只看「这 id 删过」会把新消息永久吞掉)。`fp` 维只对**本机发送行**(`local-<now>`)与**指纹兜底行**写(`fp` 列存 `null`)，**7 天窗**(`FP_WINDOW_MS`；指纹会随「同主题周期性同文」重现，永不过期会永久吞掉后续同文)。行数上限 **20000**，**仅** `COUNT(*) > CAP` 时才按 `deleted_at DESC, rowid DESC` 淘汰最旧(gate 不能省：无条件清理 = 每次删除都对两万行全表排序；`rowid` 只作同毫秒的兜底排序键)。
  3. **删除入口**：`deleteMessages(ids)`(**500** 一批，`DELETE_BATCH_SIZE`)/`clearTopic`/`clearAll` 全走 DAO 的 `@Transaction` 组合(`deleteWithTombstones` / `clearTopicWithTombstones` / `clearAllWithTombstones` = 枚举行 → 写墓碑 → 删行，同一事务；否则中途失败留下「行已删、墓碑没写」的半态，消息会复活)；**空集返回 0 且不动墓碑**(重复调用不刷新 `deleted_at`)。`clearAll` **签名不变但改为写墓碑** ⇒ **「清空全部」不可逆**(补洞不再补回；设置页 desc 已改成「删除后不会再从服务端补回」；**墓碑上限 20000，超限后最早删的 id 可能被补回**)。`trimToSize()` 的容量淘汰**不写**墓碑(那是本机容量策略，不是用户意图)。
  4. **拦截**：实时 `handleIncoming`(**两处 `dao.upsert` 的共同上游**：NOTIFY 与 STORE_ONLY 回环补存)与补洞 `runPagePhase` 共用同一个 `tombstoneHit`(口径只有一份，各写一份迟早漂移)；`sendReplyTo`(用户主动发送)**不拦**；拦下只 `return` ⇒ **不写库 / 不计未读 / 不 reload / 不弹通知**。被删 ≠ 已存在：补洞整页都删过时**不得**判成「某页全已存在即停」。
  5. **水位线语义改为「已见过的最大 id」**：`observeWatermark` **只升不降**、`watermarkLock` 加锁(补洞走 IO、实时入库走 Main，两边都会推进)；补洞**必须在 `upsertAll` 成功之后逐行推进**(崩溃方向落在安全侧：重补重复行好过漏补)；**「接上即停」是证据驱动** —— 只有该行判重命中或墓碑命中**且** `id ≤ 有效水位线`，并且**该行之后本页仍有未知行则作废这个边界**；**纯数值比较会永久漏补缺口**(评审实测形态：缺口 101..199 + 实时收到 200)；**id 空间重置检测**只在 Phase 1 **首页**、处理任何消息之前、`maxPageId < 水位线` 时把水位线写低并清 `resumeCursor`(Phase 2 `stopAtWatermark=false`：断点之后的数据本来就比水位线旧)。

     ⚠ **修正记录**：本节「历史补洞」旧条目里『水位线记补洞起点』的说法实为 **`FreezeStats.resumeCursor`**(往更旧翻的续传游标，`before_id` 排除式的**起点**)，**不是水位线** —— 水位线 = 已见过的最大 id，只作**终止边界**。
  6. **A1 三处截断**：`PreviewText.markdown` = `Markdown.normalize(truncate(2000))`(**先截断再归一化，顺序不可反**；limit 量的是原始正文) / `PreviewText.plain` = `truncate(500)`(不归一化)；接线点 = **两个列表气泡**(`MessageItemView.bind` + `ConversationAdapter`) + 会话摘要 `summaryOf`(`SessionListAdapter`) + 通知 `bodyPreview`；通知**第二处**(BigText 展开态)保留 `plainSummary(…, 200)`，**不可复用 `bodyPreview`**(其默认 120 会把 200 吃掉)。折叠判据仍按**原文**(`showFade` 由调用方算)，不受截断影响。
  7. **多选**：`SelectionState` 是**普通类**(非 data class —— 构造处要 `selected.toSet()` 防御拷贝，data class 主构造参数无法在 init 重写；相等语义手写 `equals/hashCode`，**无 `copy()`**)；`enter(id)` 即使 id 已在集合内也必须把 `mode` 置 true，`toggle` 只增删成员、**不改 `mode`**。长按经 `MessageBodyView` 的子 View(文本段 / 图片块 / 占位行)**转发到容器**，**仅在 `!textSelectable` 时安装** —— 详情页「长按选段」必须保住(置 true 时只摘不装，要恢复必须重新 bind)；勾选态 = `itemView.isActivated` + `foreground` 半透明覆盖(**不换 background**，卡片底色与未读竖条不能被覆盖)，holder 复用时未选中显式清 `foreground = null`。
  8. **返回键**：`OverlayStack.register(layer, beforeHide, afterHide)`(参数顺序 `beforeHide` 在 `afterHide` **之前** —— 尾随 lambda 绑最后一个参数，反之会打断既有写法：生产侧 3 处 `register` 中 **2 处**是尾随 lambda `register(layer) { afterHide }`、**另 1 处**是无 lambda 的 `register(v)`)，`handleBack()` = **栈顶可见层 `beforeHide`(返回 true 即消费) → `dismissTransient` → 关层**；会话详情走 `beforeHide`(`ConversationDetailView.onBackIntercept`)，**主列表不是覆盖层**，多选态在 `handleBack()` **之前**判断；多选态**只看 `mode`**(已选 0 条同样要消费返回键，不能拿 count 当判据)。
  9. **未验证 / 留档**：①真机未验 —— 240 KB 正文的滚动与摘要改善**幅度**、多选手感与工具条触控(删除/取消触点)、删除后提醒通知 **1003** 的退场、**v3→v4 真机升级**、窄屏返回条放不下「⋮」、勾选高亮的「整行矩形」观感、**ARM 下 `plainSummary` 耗时**(≤500 字正文，11 趟正则；单测只跑在 x86_64 主机，无 ARM 设备实测)、**长按与选区在真机的竞争**(`MessageBodyView` 只在 `textSelectable == false` 时装长按监听，「详情页选段不与长按打架」是**代码级推断**，未同屏实测)；②`androidTest` **仍不执行**(设备装 release 签名包、Espresso 要 debug 变体)⇒ 只做 `compileDebugAndroidTestKotlin` + **源码整句守卫**(`MessageDeleteDialogTest` 读 `src/androidTest/.../UiInteractionTest.kt` 断言文案逐字一致)；③两个已知 Robolectric 死锁 flake 类：`NoticeRepositoryConnectTest` 与 `SuspendWatchdogDispatchTest`(`@After` 里 `RoomDatabase.close()` 与 SQLite `ProcessLock` 死锁，非本轮引入)。

  **测试基线(2026-10-22 实际运行，含终审 fix wave)**：全量 JVM 单测 **94 suite / 731 例 / 0 失败 / 0 错误 / 0 跳过**(`--rerun` 一次跑通，XML 聚合；`@Test` 源码计数 727，差值来自参数化/循环生成的用例)。⚠ 已知 Room `close()` 死锁 flake **两类**(`NoticeRepositoryConnectTest`、`SuspendWatchdogDispatchTest`)，命中时该轮会挂死 ⇒ 用排除法跑其余类 + 单跑被排除类，并记录两批的并集。

  **已知残留(2026-10-22 终审登记 —— 均为已知限制，不是本轮待修缺陷)**：
  - **fp 维墓碑也算「已知证据」**：补洞「接上即停」把 fp 维墓碑与非 `id-reuse` 的 id 维墓碑同权（见第 4 条）。7 天内**同内容**的 fp 墓碑（可能是**另一条**本机发送消息留下的）会让补洞提前判定「已接上」，最坏跨过更旧的缺口 —— 受 20 页上限 / 7 天窗 / 60s 节流约束，缺口不会无限扩大。
  - **`clearAll`/`clearTopic` 与在途补洞的窗口**：墓碑判定发生在**逐页处理时**、落库在**全部页跑完之后**；若清空恰好落在这个窗口内，**本页新发现、当时还不在本地库的行**会被插回来（「已清空」后列表又冒出若干条）。窗口通常 <1s，慢网 20 页可达数十秒。**未加护栏**（`clearGeneration` 方案留待需要时）。
  - **多选态点链接**：含链接的消息在**多选态**里点链接区域会打开链接、而不是切换勾选（`LinkMovementMethod` 消费了点击；该能力必须保留，不能为了多选而摘掉）。
