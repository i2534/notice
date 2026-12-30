# Notice 内源版 · ntp-ffi 重构设计

- 日期:2026-09-01(最近更新:2026-09-02)
- 状态:设计待审查(已通过自查 + 独立复审一轮修复)
- 源仓库(开源):`https://github.com/i2534/notice.git`(继续独立维护;内源于 v1.0.4 硬分叉,基线记录于内源 README)
- 内源仓库:`git@ksogitlab.kso.net:inner-source/individual/simple-notice.git`(`simple-notice`)
- ntp-ffi 仓库:`ssh://git@ksogit.kingsoft.net/arch-platform/ntp/foundation/ntp-ffi.git`(金山内部上游;当前钉 `v0.0.5`,发布构建钉不可变 tag,联调期可钉 `develop`)
  - **实际依赖用内源镜像**:`ssh://git@ksogitlab.kso.net/inner-source/individual/ntp-ffi.git`(与内源主仓同 host,已实测可达;上游路径对开发/CI 无读权限,见 §11)

## 1. 背景与目标

notice 目前是 GitHub 开源的多平台消息推送系统(Go server + 7 个客户端)。核心协议逻辑——JSON 消息信封、`gzip+base64` 编解码、MQTT topic 约定——在 8 处各自重复实现:GUI `message.rs`、Web `utils.js`、Android `NoticeMessage.kt`、Hermes `payload.py`、XiaoAi `xiaoai.py`、Openclaw `index.ts`、CLI `main.go`(`maybeWebhookCompress`)、OpenCode `opencode.py`。其中 CLI 将随本次重写消除;Hermes/XiaoAi/Openclaw/OpenCode 不迁移(留开源),不计入消除收益。

本设计将项目**迁移所需部分**到金山内部 GitLab(内源),并用 ntp-ffi(内部跨端 Rust FFI 框架,基于 UniFFI)重构客户端核心:

- **目标**:内源化为主仓库(只含改造相关组件 + 依赖的 server);核心协议 + MQTT 客户端 Rust 化;Android / GUI / CLI / Web 复用同一内核;**与开源版硬分叉**:开源版继续独立维护,内源以其 v1.0.4 为基线且不自动同步。
- **非目标(明确不做)**:server 换 Rust(保持 Go);Python 三端(xiaoai / hermes / opencode)与 Openclaw **不迁移、不接入,留开源仓库,以后需要时再评估**;iOS / OHOS 端。

## 2. 关键决策(已确认)

| # | 决策 | 结论 |
|---|---|---|
| 1 | 重构范围 | 迁移内源(改造相关组件 + server 随迁);不改造组件(Openclaw/Python 三端)留开源;开源版继续独立维护(硬分叉,见 #9) |
| 2 | 重构深度 | 客户端 Rust 化;Server 与 Python 各端保持现状;CLI 改 Rust 重写(见 #5) |
| 3 | 内核边界 | 协议层 + MQTT 客户端进内核(GUI/CLI/Android native;Web 仅协议层) |
| 4 | 目标端 | Android(ntp-ffi Kotlin bindings)、Web(现有管理界面接入 WASM)、CLI(Rust 重写)、GUI(直接依赖内核);**client 各端基于开源功能在内源重新实现,不迁移开源代码**;Openclaw 不迁移不接入 |
| 5 | CLI | 改为 Rust 重写,依赖内核;`send` 子命令**保持 HTTP webhook 语义**(与现状一致,见 §5) |
| 6 | Web 形态 | 改造现有 Web 管理界面:`server/web/` 前端接入 WASM bindings,替换 `utils.js` 编解码/归一化;MQTT 连接保留 `mqtt.js`(WSS,浏览器生态最成熟) |
| 7 | 仓库组织 | 分层单仓:新增 `core/` Rust workspace(protocol / mqtt / ffi) |
| 8 | CI | GitHub Actions → GitLab CI |
| 9 | 开源版处置 | **与开源版硬分叉**:内源以开源 v1.0.4 为基线;**开源版继续独立维护**——内源不修改开源仓库(README/Actions/发布均不受影响) |
| 10 | client 代码 | client 各端**不迁移**开源代码,基于开源功能在内源重新实现(GUI/CLI/Android)或接入既有前端(server/web);上游变更:人工评估后 cherry-pick/对照移植(无自动同步) |

## 3. 仓库布局

```
simple-notice(内源, ksogitlab.kso.net:inner-source/individual/simple-notice.git)
├── core/                      # Rust workspace(内核)
│   ├── notice-protocol/       #   纯协议:消息模型、gzip+base64、topic 约定、错误枚举(零 IO)
│   ├── notice-mqtt/           #   MQTT 客户端:rumqttc-v5-next 封装(连接/重连/心跳/发布/订阅/遗嘱)
│   └── notice-ffi/            #   ntp-ffi facade:#[final_export] 导出各端 bindings
├── server/                    # Go 原样随迁(已导入,基线 v1.0.4);web/ 前端后续接入 WASM bindings
└── client/                    # 内源自建(不迁移开源代码):基于开源功能重新实现
    ├── gui/                   # Tauri 待建:Rust 直接依赖内核
    ├── cli/                   # Rust 待建(替换开源 Go CLI;目录名保留、命令重新设计,见 notice-cli 设计)
    ├── android/               # Kotlin 待建:UI/存储/保活 + ntp-ffi Kotlin bindings
    └── web/                   # (前端位于 server/web,随迁存在)
    # openclaw / xiaoai / hermes / opencode:不迁移、不接入,继续留在开源仓库演进
```

## 4. 内核设计

### 4.1 notice-protocol(纯协议,零 IO)

- **wire 模型 `NoticeMessage`**(仅协议字段;宿主本地字段如 Android 的 `topic`/`isOutgoing`/本地 UUID、GUI 的存储扩展不属于 wire 模型,由宿主层维护):
  - `title: String`、`content: String`、`content_encoding: Option<String>`、`extra: serde_json::Value`(Rust 内部)、`timestamp: i64`(毫秒,统一输出)、`client: Option<String>`、`id: Option<String>`
  - `id`:server 会注入 **JSON 数字** id(`server/broker/broker.go` 的 `ID uint64` + `InjectStoreIDIntoPayload` 写 `obj["id"]=id`);Android/Web 现状均兼容数字与字符串。内核用**自定义 Deserialize**接受数字与字符串,内部统一 `Option<String>`
- **timestamp 解析策略**(与 Android `MessageHistorySync.parseTimestamp` 启发式一致,应对现有协议分裂):
  1. 数字:值在 `1_000_000_000_000..=9_999_999_999_999` 视为毫秒,否则视为秒并 ×1000(与 Android `parseTimestamp` 闭区间一致,契约测试覆盖边界)
  2. RFC3339 字符串(server webhook 发布,`time.Time` 序列化)→ 解析为毫秒
  3. 解析失败:兜底当前时间
- **编解码**:JSON 信封解析(非 JSON 兜底为 `content` 原样 + 当前时间戳)、`gzip+base64` 解压、发送侧压缩(默认阈值 256,见下)
- **嵌套 JSON 信封展开**:与 Android `unwrapNestedNoticeContent` / Web `normalizeMessagePayload` 一致——`content` 内含 `{title,content,...}` JSON 时展开为消息字段(行为增强,不会破坏现有报文)
- **topic 约定**(现状枚举,内核边界见 §4.4):默认订阅 `notice/#`(GUI/CLI/hermes/Android);常规主题 `notice/<client>`、`notice/from-<client>`;Android 另有 `$notice/ping` 僵尸连接探测、`notice/# → notice/reply` 回复转换;Web `notice/# → notice` 转换;Hermes 回复主题按 chat_id 解析;CLI 经 `-topic` 指定
  - **内核范围**:提供主题常量与校验;**不**内置转换规则(各端现状不一致,转换保留宿主层,见 §12 遗留问题);`NoticeClient.publish` 的 topic 由宿主显式传入,内核不重写
- **媒体承载方式**:图片/音频/视频**不以独立协议字段承载**,而是以签名 URL 内嵌在 `content` 中(server 提供统一资源出入口:`POST /api/res` 上传、`GET /api/res/<id>/<exp>/<sig>.<ext>` 签名访问;旧的 `/api/upload`、`/api/image`、`/api/media/upload`、`/api/media` 已按硬切移除,见 `2026-09-16-server-resource-gateway-design.md`;媒体二进制不经 MQTT);内核协议层只处理文本 content,**不处理媒体二进制**;媒体 URL 识别/上传/下载缓存为宿主职责(现状各端各自实现,见 §4.4)
- **FFI 类型适配**(ntp-ffi 约束):
  - `timestamp` 导出 `i64` 毫秒(不导出一等 `Duration`/日期类型)
  - `extra` **两层结构**:wire 模型 Rust 内部为 `serde_json::Value`(可承载任意 JSON);FFI DTO 才映射为 `HashMap<String, String>`(嵌套结构转 JSON 字符串承载)
  - 错误枚举 `NoticeError`:无字段枚举。内核 M2 实现(见 `core/notice-ffi/src/lib.rs`):`NotConnected` / `ConnectFailed` / `PublishFailed` / `Decode` / `InvalidTopic`;`Serialize` / `PayloadTooLarge` / `UnsupportedEncoding` 为远端/大载荷场景预留,后续版本如需再扩展
  - 不支持 `u64`、元组、带字段枚举;`String`/`i64`/`Option`/`Vec`/`HashMap<String,T>` 之外的 DTO 不出现

### 4.2 notice-mqtt(仅 native 目标)

- **MQTT 客户端库:rumqttc-next 系列,主用 `rumqttc-v5-next 0.34.0`**(2026-08-13 发布,当前 Rust 生态最活跃的 MQTT 5 客户端;纯 Rust、tokio;支持 TCP/TLS(rustls aws-lc/ring)/WebSocket、proxy、auth-scram、tracing;**lib 名为 `rumqttc`**,spike 即 `use rumqttc::…`;`rumqttc-next` 为同系列的独立 facade 包,re-export v5-next)
  - 候选排除:paho-mqtt(C 依赖,拖累 Android/NDK 交叉编译);rumqttc 0.25.1(稳定但官方主线近一年无新发布,仅作 fallback)
- 封装:AsyncClient + Eventloop → connect / disconnect / subscribe / publish、自动重连、keep-alive、遗嘱(可选)
- **tokio Runtime 归内核自持**(OnceLock lazy init,FFI 首次创建 Client 时初始化);FFI `async fn` 内部经 `Handle` 驱动;**禁止裸 `tokio::spawn`**(FFI poll 线程不在 tokio worker 内,统一 `Handle::spawn`)
- **MQTT 版本:默认 MQTT 5.0**(server 侧 mochi-mqtt v2 为 MQTT v5 完全合规且与 v3.1.1 客户端共存,协议按 CONNECT 级别协商,老客户端不受影响);MQTT 5 特性(Content Type、User Properties、Message Expiry、Topic Alias)仅作为**可选演进**,本轮 wire 应用层(JSON + content URL)保持不变;注意:MQTT 标准没有内建"图片"类型,媒体仍以 URL 承载(见 §4.1)
- 事件通道:`on_message(topic, NoticeMessage)`、`on_connection_state(Connecting/Connected/Reconnecting/Disconnected)`
- 支持 TCP / TLS / WSS
- **Web(WASM)构建不含本 crate**(feature gate:仅 native 编译;rumqttc-v5-next 的 WebSocket 基于 async-tungstenite(tokio native 栈),浏览器 wasm32-unknown-unknown 不可行)

> **✅ 前置验证(P0 spike)已完成(2026-09-02)**:最小导出面 + `rumqttc-v5-next 0.34` + mochi-mqtt v5 全链路已验证通过——①非 tokio worker 线程 poll、`Handle::spawn` + oneshot/timeout 的 Waker 唤醒无死锁;②connect/publish 验证通过(**subscribe 请求已发出,SUBACK 未校验**——spike 存在"订阅未生效即发布"的竞态窗口,契约意义有限);③foreign-trait 回调从 tokio 任务上行成功。实现见 `simple-notice/spike/`(path 依赖 ntp-ffi)。**注意**:a) 本验证覆盖 Rust 侧 poll 线程模型,各端 binding(JS/Kotlin)驱动 async 导出面的线程模型待 M2 用生成代码 smoke 复验;b) M2 的 connect 契约必须等待 SUBACK(或显式超时),并实现事件循环生命周期/connected 状态机/重连退避(spike 中失败后事件循环仍无限重试、connected 不复位,均为已知局限)。**认证注意**:mochi 2.7.9 拒绝 password flag 置位但值为空的 CONNECT(`protocol violation`;paho v5 同样被拒),notice-mqtt 统一 `username = token`、不设置 password。

### 4.3 notice-ffi(ntp-ffi facade)

- `ffi_setup!(prefix = "Nt")`
- **导出面按目标裁剪**:
  - native 目标(Android/GUI/CLI):`NoticeClient`(connect / disconnect / subscribe / publish / 连接状态 / force_reconnect)、`NoticeMessage`、`NoticeError`、`NoticeEventListener`(`on_message` / `on_connection_state`)
  - Web/WASM 目标:仅 protocol 面(消息模型、编解码/归一化函数、`NoticeError`),**不导出** `NoticeClient`/回调(无 MQTT 组件)
- 跨语言回调:`#[final_export(with_foreign)] NoticeEventListener`;回调 fire-and-forget + 日志,不阻塞内核;**注意回调在 Rust 工作线程触发**,宿主(Android)需自行切回主线程(Handler/协程)
- 通用能力:暴露 `on_network_changed(online: bool)` 与 `force_reconnect()`,供宿主在网络变化/定时兜底时驱动重连(Android 侧由 `NetworkCallback`/闹钟调用)

### 4.4 各端现状 → 内核统一行为对照表(M2 契约测试输入)

| 维度 | 现状(各端) | 内核统一行为 |
|---|---|---|
| 消息 id | server 注入数字;Android/Web 兼容数字+字符串 | 自定义反序列化,内部 `Option<String>` |
| timestamp | server RFC3339;多数端毫秒整数;Android 另有秒级启发式 | RFC3339 / 毫秒 / 秒级(×1000)三态解析,输出 `i64` 毫秒 |
| extra | server 任意 JSON;hermes `dict` 可嵌套;Android/GUI 无 | 内部 `Value`;FFI DTO `HashMap<String,String>`(嵌套转 JSON 字符串) |
| 嵌套 JSON 展开 | Android/Web 有;hermes/xiaoai/CLI 无 | 内核统一补齐(行为增强) |
| 压缩阈值 | hermes 256、xiaoai ≥256、CLI/Web **255+更短**(同一判据,`SendPanel.svelte`/`maybeWebhookCompress`)、Openclaw 按 cfg(默认 0) | 内核默认 256(rune 计数 + 压缩后更短判据),可配置;与 CLI/Web 的 255 存在 ±1 差异,接入时逐端确认或对齐 |
| 主题转换 | Android `notice/# → notice/reply`;Web `notice/# → notice`;Hermes 按 chat_id 回复 | 内核仅常量+校验;转换规则保留宿主层(遗留问题) |
| gzip+base64 | 6+ 端各自实现 | 内核唯一实现 |
| 媒体 URL 识别 | openclaw `extractMediaUrls`/音频识别、Web `isAudioUrl`、Android `MediaCacheDownloader` 各自匹配 | 内核可选提供纯函数(签名 URL/音频 URL 识别),宿主按需使用;上传/下载/缓存仍为宿主职责 |

## 5. 各端接入

| 端 | 接入方式 | 工作量 | 改动要点 |
|---|---|---|---|
| GUI(Tauri) | **基于开源 GUI 功能重新实现**(不迁移开源代码),直接依赖 `notice-protocol` + `notice-mqtt` | 小-中 | 新建 `client/gui/`;实现时**对齐开源参数**避免行为回归(`set_clean_session(false)`、keep-alive 30s、断线重试 5s、TCP/TLS/WS/WSS 四种 transport);wire 模型/解码用内核,存储(messages.json)留在 GUI 侧;主题转换(`notice/# → 发布主题`)保留 GUI 宿主层(同 §4.1 内核范围);**M3 验收覆盖断线重连/会话恢复用例**(开源 rumqttc 0.25 → v5-next 存在会话语义差异) |
| CLI | **Rust 重新实现**(不迁移开源 CLI 代码),依赖内核 | 中 | **`send` 子命令保持 HTTP webhook 语义**(现状 `-server`+`/webhook`,经服务端校验/清洗/入库并返回 clientCount):CLI 引入轻量 HTTP 客户端(如 reqwest),复用 `notice-protocol` 的模型与编解码组包,不切 MQTT;publish 仅用于订阅/接收场景;**命令行重构**(参数不保证与开源 CLI 兼容),设计见 `docs/superpowers/specs/2026-09-03-notice-cli-design.md` |
| Web 管理界面(server/web,已随迁) | WASM bindings 替换 `utils.js` 编解码/归一化(`decodeNoticeMqttPayloadIfEncoded`/`gzipBase64Encode`/`normalizeMessagePayload`);MQTT 仍用 `mqtt.js` | 小-中 | UI(Svelte 视图)不动;**JS `i64` 为 `bigint`**:timestamp 等需显式 `Number()` 转换;wasm 为单线程(feature `wasm-unstable-single-threaded`),重活勿放 UI 线程;构建链 `npm run build` 前先生成 bindings |
| Android | **基于开源 Android 功能重新实现**(不迁移开源代码);ntp-ffi Kotlin bindings;MQTT/编解码进内核;Kotlin 保留 Room / MediaCache / AlarmManager / NetworkCallback / 前台服务 / BootReceiver | **大(最难)** | 渐进:先协议层(编解码/模型/归一化),再 MQTT 连接全量;**注意 Paho(`libs.paho.mqtt.*`)→ rumqttc-v5-next 的会话语义差异**(断线缓冲、会话恢复、离线队列),阶段二验收标准须覆盖;保活策略留在 Kotlin,网络状态经 `on_network_changed` 通知内核;内核提供 `force_reconnect()` 供定时兜底 |
| Openclaw | **不迁移、不接入**,留开源仓库 | — | 将来需要时再评估(届时新增 ntp-ffi Node bridge) |

## 6. 数据流(与 server 协议完全兼容,报文不变)

- **发送按端区分,保持现状链路**:
  - CLI / Web 管理界面:`send` 走 **HTTP webhook**(`POST /webhook`,经服务端校验、清洗、入库、返回 clientCount;Web 发送为现状 `api.js` HTTP,不因 WASM 接入而变化)
  - GUI / Android:宿主 → `NoticeClient.publish(topic, content)` → 内核按阈值 gzip+base64 → MQTT 发布
- 接收:MQTT 消息 → 内核解析(含 timestamp 三态、id 数字/字符串、嵌套展开、gzip 解压)/归一 → `on_message` 回调宿主 → UI/存储
- Web 管理界面:MQTT 接收仍走 `mqtt.js`(WSS),仅编解码/模型归一化经 WASM

## 7. 错误处理

- 内部:`thiserror` 错误类型
- FFI 边界:`NoticeError` 无字段枚举
- JSON 解析失败:与现有 hermes/Web 一致,兜底为 `content` 原样 + 当前时间戳
- 回调异常:fire-and-forget,记录日志,不影响内核后续事件

## 8. 测试

- 内核单测:以 §4.4 对照表为契约测试输入——round-trip 编解码、timestamp 三态、id 双形态、嵌套展开、压缩阈值、topic 校验、JSON 兜底;各端 golden 以**自构造的协议报文样例**为准(仅参照开源现状的行为,不复制其他仓库代码)
- 各端冒烟:GUI `make build`、CLI send(webhook)+ 订阅、Android 现有测试保留 + 新增接入冒烟、Web 前端现有 vitest/playwright 保留(编解码用例迁移后以内核单测为准)

## 9. CI(GitLab CI,替代 GitHub Actions)

Pipeline 阶段(镜像当前 build.yml/release.yml 能力):

1. `check` — 内核 `cargo test`(含 wasm32 target 编译验证)、Go `go test ./...`(端构建如 CLI 另行接入,当前阶段不含)
2. `android` — 复用现有 `make docker`(Docker 构建 Debug APK,Gradle 缓存 `.gradle-cache/`)
3. `web` — WASM bindings 生成 + 前端构建
4. `release` — tag 触发:Rust 内核/CLI 交叉编译、Docker 镜像 push 内网 registry

> WASM 工具链(ntp-sdk xtask / ubrn / wasm-bindgen / wasm-opt)在 GitLab CI 的可用性需在 M1 验证(见 §11)。

## 10. 里程碑

1. **P0 spike(已完成,2026-09-02)**:tokio×ntp-ffi 异步兼容性验证(见 §4.2)— 最小导出面 + rumqttc-v5-next + mochi-mqtt v5 全链路;**4 检查点全部通过**,进入 M2
2. **M1 内源化(已完成,2026-09-02)**:server 随迁(开源 **v1.0.4** 基线,硬分叉);client 各端**不迁移**、基于开源功能重新实现;根 README 硬分叉声明;GitLab CI check 阶段已配置(待 runner 实测;WASM 工具链验证延后到 M4)
3. **M2 内核(已完成,2026-09-02)**:建 `core/` workspace;`notice-protocol` + `notice-mqtt` + `notice-ffi` 完成,契约测试通过
4. **M3 GUI + CLI 重新实现**(低风险,先验证内核可用)
5. **M4 Web 管理界面接入 WASM**(协议层)
6. **M5 Android 接入**(最后,最高风险;先协议层,再 MQTT 全量)
7. **M6 发布**:内源 tag `v2.0.0`、Docker 镜像;开源版不受影响(继续维护)

## 11. 风险与对策

| 风险 | 对策 |
|---|---|
| ntp-ffi 早期版本(v0.0.5,内部迭代) | 钉 tag 依赖,升级跟随内部节奏;core 与 ntp-ffi 版本记录在案 |
| ntp-ffi 拉取权限 | **已确认(2026-09-03)**:内源实际使用 `ssh://git@ksogitlab.kso.net/inner-source/individual/ntp-ffi.git`(与内源主仓同 host,可行);上游 `ksogit.kingsoft.net` 路径对开发/CI 无读权限。原「跨实例」风险因此消除;仅需 CI runner 对上述内源 ntp-ffi 仓库有 SSH 读权限(与主仓 clone 凭据相互独立) |
| **Paho → rumqttc-v5-next 会话语义差异**(断线缓冲/会话恢复/离线队列) | Android 阶段二验收标准明确覆盖:断线重连、离线消息、会话恢复用例;保活仍留 Kotlin |
| Android 保活/回调线程复杂 | 生命周期(前台服务/AlarmManager/NetworkCallback)留 Kotlin;渐进接入;foreign-trait 回调在 Rust 工作线程触发,宿主切回主线程;Kotlin 回调实现保持轻量 |
| WASM 无法跑 tokio/rumqttc;wasm 单线程 + i64→bigint | Web 端 MQTT 保持 `mqtt.js`,仅协议层入 WASM;前端显式 `Number()` 转换;避免重活在 UI 线程 |
| WASM 工具链(ntp-sdk xtask/ubrn/wasm-bindgen/wasm-opt)在 GitLab CI 可用性 | M1 验证;不可用则 WASM 构建在预装工具链的专用 runner/镜像中执行 |
| `extra` 任意 JSON 与 ntp-ffi 类型约束冲突 | 两层结构:wire 模型 `Value`,FFI DTO `HashMap<String,String>`(嵌套转 JSON 字符串) |
| 协议分裂(id 数字/字符串、timestamp 三态、压缩阈值、嵌套展开、主题转换) | §4.4 对照表先行;契约测试固化;不影响既有 server/报文 |
| GUI/CLI/Android 行为差异(历史存储、UI) | 各自保留,内核只负责协议 + 连接,不强求统一 |
| 内源 GitLab CI runner 能力(Android SDK/Docker) | M1 阶段验证,必要时沿用本地/Docker 构建方式 |
| 仓库内敏感信息:本地 `client/opencode/config.yaml.local` 含真实凭据(**未入库**,被 `.gitignore` 忽略;已入库的 `config.yaml` 仅为占位符);`server/config.yaml` 的默认 token `notice123` 已跟踪(开源历史公开,属示例默认值);`release.keystore`/`key*`/`*.apk` 已 gitignore 未入库(本地存在) | 迁移时**不复制本地未入库文件**(`config.yaml.local`、keystore/key/APK/构建产物)进内源,目标机重新生成凭据;`server/config.yaml` 迁移后保留占位默认值(真实 token 为运行时配置,重新生成) |
| 硬分叉后凭据管理 | 内源仓库重新生成凭证;AUTH_TOKEN 等不迁移(运行时配置) |

## 12. 遗留问题

- 内源仓库 CI runner 具体能力(含 WASM 工具链、Docker)待 M1 验证
- 内核版本与主仓 tag 的绑定策略(随主仓 tag 发布 vs 独立 tag)待 M2 确定
- Android 接入的颗粒度(协议层先行)在 M5 前最终确认
- 各端主题转换规则差异是否纳入内核统一(当前设计保留在宿主层),待 M2 评估
- 各端压缩阈值现状不一致(CLI/Web 255+更短、hermes 256、xiaoai ≥256、Openclaw 默认 0),内核统一默认 256 的行为变化影响面在接入时逐端确认(与 CLI/Web 存在 ±1 差异)
- 不迁移组件(Openclaw / xiaoai / hermes / opencode)继续留在开源仓库演进(随开源版维护,内源不跟进)
- 内源与上游同步:上游变更人工评估后 cherry-pick/对照移植(无自动同步;基线 v1.0.4 已记录于 README)
- 是否利用 MQTT 5 的 Content Type / User Properties 承载媒体元数据(可选演进;本轮 wire 不变,server 无需改动)
