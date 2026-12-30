# 客户端 TLS/WSS 传输设计 — 让 Android 能连公网 HTTPS/WSS 部署

- 日期:2026-09-22(v2)
- 状态:**已实现并回填(2026-09-22)**;§8 为裁决记录,§9 为实现后回填与正文订正
- 关联文档:
  - `core/README.md`「客户端 MQTT 库统一约定」(单一权威定义,本设计不改变它,见 K1)
  - `core/AGENTS.md` §2 原句:「内核(Rust,所有端复用、单一实现):**协议 + MQTT**」/「Kotlin 宿主层…独立实现:Room 存储、通知、保活、媒体、历史补洞、渲染、日志、UI」
  - `docs/superpowers/specs/2026-09-08-notice-mqtt-backend-abstract-design.md`(可插拔 transport)、`2026-09-04-notice-android-design.md`(宿主层与 FFI 动作原语)
  - `client/AGENTS.md` §4(会话式/单列表切换)、§10(构建链已知坑)、§11(宿主层约束)
- 目标改动范围:`core/notice-mqtt/`、`core/notice-ffi/`、`client/android/`、文档口径;`client/cli/` 仅保持编译与行为不变(不加 scheme)。

> **变更记录(2026-09-22,v1 → v2,依据两阶段审核)**
>
> 阶段 1(自审):补 wasm target 门禁、两个 lockfile、`NoticeConfigAccess.kt` 漏项、K7 默认端口口径、§4.5 E2E 假失败修法;核对 `rust-mqtt` 的 `Transport` 为 blanket impl(§5)。
>
> 阶段 2a(spec 设计审核:**两个**独立审核者,干净上下文,分别覆盖 内核/FFI 与 Android/验收):**结论均为"未达到可照着实现的程度"**,共 3 条阻断 + 12 条重要 + 16 条次要。**原始审核报告未随仓库提交,以上计数转自 SDD 过程记录,无法独立复核。** v2 修订要点:
> ① 补 `core/notice-mqtt/src/wasm.rs:81`(全字段字面量,加字段即编译失败,与旧版"wasm 分支不改"矛盾);
> ② K6 迁移/清理策略由自相矛盾改为**单一策略**,并补哨兵判据与两条用例;
> ③ 新增**原生 WS 驱动任务**设计(旧版把可行性押在"照抄 wasm 桥"上,属过度断言);
> ④ K4 的 cfg 门禁补 `feature = "backend-rustmqtt"`,明确依赖接线与 feature 归属;
> ⑤ WSS 改为显式 `Connector::Rustls`(否则 K8 注入对 WSS 无效);
> ⑥ 删除 webpki-roots「两个版本」误诊(0.26.11 是指向 v1 的 semver-trick);
> ⑦ §7 验收清单改为 CI 原样命令 + 补回归项与真机步骤/留证;
> ⑧ 修正 §4.2 Rust 符号名、命名冲突、预填口径等次要项。

## 1. 背景与目标

公网部署形态:群晖 nginx(443 / 自定义 HTTPS 端口 7777 终止 TLS)+ Caddy 边车按 `Upgrade` 头分流到 notice-server 的 9090/9092,对外只有 **HTTPS/WSS**。(该形态目前**只存在于会话实测**,仓库内尚无文档留证 → §8.3。)

实测(2026-09-22,真机 COL-AL10 / Android 10 + 公网域名):

| 客户端 | 传输 | 公网结果 |
|---|---|---|
| Web 控制台(浏览器) | `wss://` | 已连接、实时收消息 ✅ |
| Android App | 明文 MQTT over TCP(9091) | `[MQTT] connect 9e6.myds.me:7777` → `state=RECONNECTING alive=false` ❌ |
| Android App | 硬编码 `http://`(9090) | 历史补洞/图片同样不可达 ❌ |

证书链**已实测核实**:`openssl s_client` → `subject=CN = 9e6.myds.me`、`issuer=Let's Encrypt (CN = YE2)`、`notAfter=Oct 29 2026` → 可被 `webpki-roots` 内置根覆盖(非"浏览器点过警告"的推测)。

两条硬约束(代码级):

- 内核原生传输只有 TCP:`rustmqtt.rs:235` 的 `type NativeTransport = FromTokio<TcpStream>`;`connect_ws` 仅在 `#[cfg(target_arch = "wasm32")]` 分支(`rustmqtt.rs:1112`)。
- Android 的 HTTP 基址写死 `http://`,且**全仓仅此两处**业务基址:`NoticeRepository.kt:352`、`ResourceUrlResolver.kt:36`。

**目标**

1. 内核 `notice-mqtt` 原生侧支持 **TCP / TLS(mqtts) / WS / WSS**;
2. FFI 暴露传输选择,Android 可配 `wss://`;
3. Android 的 HTTP 基址支持 `https://`(历史补洞 + 资源图片);
4. 验收口径:真机连现有公网部署(`wss://9e6.myds.me:7777` + `https://9e6.myds.me:7777`)。

**非目标**

- 自签名证书 / 自定义 CA 信任(生产用内置 Mozilla 根;测试用 K8 门禁);
- HTTP 代理、客户端证书(mTLS);
- 自定义 WS 路径(恒 `/`,与 mochi `mux.HandleFunc("/")` 一致);
- CLI 的 `--broker` 支持 scheme;
- 服务端(broker)侧 TLS —— 维持"TLS 在反代终止";
- **Android 侧 TLS/WSS 的离线端到端验证**(K8 只覆盖内核 Rust 集成测试,见 §4.4)。

## 2. 关键决策

- **K1 传输只能在默认后端 `rust-mqtt` 内实现。** `core/README.md:19` 规定 `rust-mqtt 0.5.1` 是「默认且唯一启用的底层库」,`:33` 规定 `backend-rumqtt`「任何客户端的默认构建都不启用」;`core/AGENTS.md` §2 规定 MQTT 属内核。→ 不换库、不在 Android 侧另写 MQTT。
- **K2 原生传输用单一枚举 + trait 委托,并改名避开既有别名。** 可行性已核对 crate 源码:`rust-mqtt-0.5.1/src/io/net.rs:4-6` 是 `pub trait Transport: Read + Write {}` + 全量 blanket impl;`embedded-io-async 0.7.0` 中 `Read`/`Write` 共用同一 `ErrorType::Error`;`client/mod.rs:244-252` 的 `connect(net: N)` 只要求 `N: Transport`(无 `Send`/`'static`)。→ 枚举只需实现 `embedded_io_async::{Read,Write}` 即自动成立,**只单态化一次**。⚠️ `rustmqtt.rs:235` 已有同名 `type NativeTransport`(以及 `:237` 的 `NativeClient`),新枚举改名 `NativeIo`,并明写替换关系。
- **K3 WS/WSS 用 `tokio-tungstenite`,但必须自建"驱动任务 + 有界通道"桥,不能照抄 wasm。** wasm 版靠浏览器事件回调推帧(`ws_transport.rs:111-128`,满即 close),**没有异步驱动器**;而 actor future 非 `Send`/非 `'static`(`rustmqtt.rs:19,80-83` 注释:不能 `runtime().spawn`),`WebSocketStream` 也不实现 `tokio::io::AsyncRead/AsyncWrite`。→ 另起驱动任务(静态化持有所有权,`select` 读写两路),细节见 §4.1。另:WSS **显式**传 `Connector::Rustls(`tls.rs` 构造的 ClientConfig)`,不用库自带 connector(否则 K8 注入无效);并发送子协议 `mqtt`(对齐 wasm `ws_transport.rs:87`)。
- **K4 TLS = `rustls(ring) + webpki-roots`,依赖接线与门禁必须写全。** 新依赖放 `[target.'cfg(not(target_arch = "wasm32"))'.dependencies]`(仓内先例:`tokio`,`Cargo.toml:38-39`),**并加入 `backend-rustmqtt` 的 dep 列表**(`Cargo.toml:18` 的 `dep:` 写法);三个新模块统一门禁 `#[cfg(all(feature = "backend-rustmqtt", not(target_arch = "wasm32")))]`(只写 `not(wasm32)` 会让 CI 的 `--no-default-features --features backend-rumqtt` job 在无依赖下编译而失败,`.gitlab-ci.yml:49`)。实现期**硬门禁**:`cargo tree -i aws-lc-rs` 必须报"不存在"。注意 `webpki-roots 0.26.11 → 1.x` 是上游 semver-trick(`webpki-roots-0.26.11/Cargo.toml:36-38` 与 `src/lib.rs:17`),**不是版本冲突**。
- **K5 FFI 加方法而非改签名,但破坏面按实际写全。** 保留 `connect(...)` 为 TCP 别名,新增 `connect_with(..., ca_pem: Option<String>)`(形参始终存在,内核未启用 feature 时忽略,见 §4.4);Rust 侧类型是 `NoticeClient`(`notice-ffi/src/lib.rs:124,136`),`NtNoticeClient` 是 `ffi_setup!(prefix="Nt")` 生成的 **Kotlin** 名。新增导出方法会改 uniffi API checksum(`:151` 注释约定)→ 必须重生成绑定(`notice_ffi.kt` 全量重写,**勿手改**),并补**两处**手写实现:`app/src/test/.../data/NoopKernelClient.kt:14` 与 `app/src/androidTest/.../data/NoopKernelClient.kt:14`。
- **K6 Android 用两个 URL 字段,迁移策略唯一且明确。** 字段:`brokerUrl` + `httpUrl`。**迁移只读不写额外键**:`load()` 读到旧 `host/port` 时**在内存中**推出 `brokerUrl`(不落盘);`save()` 恒写新键 + 旧键镜像(`host/port/httpPort`)以支持回滚;**旧键永不删除**;哨兵判据 `hasUserConfig() = contains("brokerUrl") || contains("host")`。这样升级用户不会"不拨号"(`NoticeService.kt:119-127` 依赖该哨兵),也不会因迁移写默认值而误拨号。
- **K7 默认端口按 scheme 惯例(`parse` 省略端口时取默认),UI 不预填。** tcp 1883 / tls 8883 / ws 80 / wss 443;http 80 / https 443。默认值**只对"省略端口"生效**。原计划「UI 按所选 scheme 预填本项目默认(`tcp`→9091、`ws`→9092、`wss`→443 或自定义)」已**裁剪**:自由文本 URL 形态无 scheme 选择器,UI 只保留静态默认输入,不随 scheme 联动(回填与理由见 §9.5)。既有先例:`server/web/src/lib/mqtt.js:61`(wss→443/ws→80)。
- **K8 测试信任注入走编译期门禁,内核与 Android 共用一套**(已裁决 §8.2 进本期,细节见 §4.4)。feature `test-tls-root` 默认关闭;关闭时**消费侧注入路径不编译**(字段常驻、默认 `None`,见 §4.4),生产 .so 无任何入口;FFI 形参 `ca_pem` 始终存在但被忽略。新测试文件须 `#![cfg(feature = "test-tls-root")]`,否则 CI 默认路径(`.gitlab-ci.yml:48`)会编译失败而非跳过。
- **K9 URL 解析契约必须在实现前定稿**(见 §4.3):非法值在 `load()` 的降级、裸 `host:port` 的判别、尾斜杠归一化、解析产物是否缓存。
- **K10 `transport` 在 rumqtt / wasm 下的行为显式化。** 两者都**忽略** `transport`(rumqtt 分支只读 host/port/token;wasm 恒按 `location.protocol` 选 ws/wss,`rustmqtt.rs:1124-1131`)且**不报错**,但必须在 doc 注释写明,避免"静默失效"被误认为缺陷。

## 3. 改动面(已核对清单,附检索方式)

```
core/notice-mqtt/
  src/lib.rs                       # + MqttTransport;MqttConfig.transport(Default=Tcp)
  src/wasm.rs                      # ★必改:wasm.rs:81-90 是全字段字面量(无 ..Default::default()),加字段即 E0063
  src/backend/mod.rs               # 新模块挂载 + 门禁
  src/backend/rustmqtt.rs          # 原生分支按 MqttTransport 分派;NativeTransport 别名替换为 NativeIo
  src/backend/native_io.rs         # 新增:NativeIo 枚举 + Read/Write 委托 + 统一 ErrorType(新名,避 K2 冲突)
  src/backend/ws_native.rs         # 新增:tungstenite 驱动任务 + 有界通道桥
  src/backend/tls.rs               # 新增:rustls ClientConfig(含 test-tls-root 分支)
  tests/tls_ws_integration.rs      # 新增:#![cfg(feature = "test-tls-root")] + 环境变量门禁
  Cargo.toml                       # + 新依赖(仅原生 target)并加入 backend-rustmqtt 的 dep 列表;+ test-tls-root
core/Cargo.lock                    # 同步(CI 用 --locked:.gitlab-ci.yml:48,49,51,57)
core/notice-ffi/
  src/lib.rs                       # + NoticeClient::connect_with(transport, host, port, token, topic, ca_pem)
client/cli/Cargo.lock              # 同步(notice-mqtt 是 path 依赖;client/cli 无 CI job,靠人工核实)
client/android/app/src/main/java/com/notice/android/
  data/NoticeConfigStore.kt        # 字段/读写/K6 迁移/哨兵
  data/NoticeRepository.kt         # :194 日志、:197 connect_with、:352 httpUrl
  ui/markdown/ResourceUrlResolver.kt   # :36 httpUrl(:42 绝对 URL 透传语义见 §4.3)
  ui/markdown/NoticeConfigAccess.kt    # 取图配置来源(仍只提供 HTTP 侧)
  MainActivity.kt                  # :543-554 输入行重排、:670-694 回填/保存/校验(含 :682 的 ?: 9091)、
                                   # :408,:464-478 organize 注入(§4.5 需要)、:174 E2E 注入块
  util/E2eLaunchConfig.kt          # + notice_e2e_broker / notice_e2e_http / notice_e2e_organize
  ffi/notice_ffi.kt                # 生成物(ktgen 全量重写,勿手改;NtNoticeClientInterface:1741,1748)
client/android/app/src/test/.../data/NoopKernelClient.kt        # 补 connect_with(手写实现 1/2)
client/android/app/src/androidTest/.../data/NoopKernelClient.kt # 补 connect_with(手写实现 2/2)
client/android/app/src/test/.../
  ui/markdown/ResourceUrlResolverTest.kt   # :46,65,81 构造
  ui/markdown/MessageBodyViewTest.kt       # :694,709,733,773 构造
  data/NoticeConfigStoreTest.kt            # :23,60,86 构造 + :88 字段访问 + :58-62 断言语义
  util/E2eLaunchConfigTest.kt              # :28,38 构造 + :21-26,35-37,44-48,52-57 extras ← v1 漏列
client/android/build-all.sh        # + 可选 NOTICE_TEST_TLS_ROOT=1 → 以 feature test-tls-root 构建 debug .so(§4.4)
client/android/e2e/run-e2e.sh      # 注入参数 + 第 9 步 organize 机制(§4.5);+ notice_e2e_ca_pem_b64(单行 base64;多行 PEM 经 adb 会被截断)
docs/、core/README.md               # 口径同步(传输列表)
```

检索方式(可复跑):`grep -rn "MqttConfig {" core client/cli`;`grep -rn "NoticeConfig(" client/android/app/src`;`grep -rn "notice_e2e_" client/android`。

## 4. 设计细节

### 4.1 内核:传输选择、驱动任务与超时

1. `MqttTransport { Tcp, Tls, Ws, Wss }`(`Default = Tcp`);`MqttConfig.transport` 新增;**wasm 门面须同步该字段**(语义不变,但 `wasm.rs` 的结构体字面量必须改)。
2. `NativeIo` 枚举:`Tcp(FromTokio<TcpStream>)` / `Tls(FromTokio<TlsStream<TcpStream>>)` / `Ws` / `Wss(WsBridge)`;自己 `impl ErrorType`(统一错误枚举:`io::Error` 与 ws 错误映射),四变体均须 `Send`。
3. **WS/WSS 桥 = 驱动任务 + 有界通道**:经 `crate::runtime()` 的 Handle `spawn` 一个任务持 `WebSocketStream`,`select` 帧流与出站队列;帧→字节流进有界通道(满 = 传输故障,close 让读侧感知,照 `ws_transport.rs` 口径);`Drop` 时 abort 任务 + 发 Close。驱动任务须 `'static + Send`(actor future 不满足,故不能由 actor 自身 spawn)。
4. **超时预算要重算**:`CMD_TIMEOUT = 5s`(`rustmqtt.rs:216`)目前被 connect 阶段复用,且同一 deadline 还登记 `Contract::Suback`(`:543,546,584`)。新增原生 `CONNECT_TIMEOUT`(照 wasm 的 10s 口径,`:812-823`),**TLS/WS 握手必须落在该超时内**(不能放在枚举构造里变成无界),SUBACK 契约不与之共用。
5. 握手/升级失败、无 CONNACK 超时 → 统一 `MqttError::Connect`(既有变体:`Connect/Publish/NotConnected`,`lib.rs:127-133`);重连退避、`probe_alive`、`force_reconnect`、`session_present` 语义不变。

### 4.2 FFI

```rust
#[final_export]                    // 注意:#[final_export(object)] 标在 struct 上(:124),impl 块只写 final_export
impl NoticeClient {
    /// transport: "tcp" | "tls" | "ws" | "wss"(大小写不敏感、去首尾空白);非法值 → NoticeError::ConnectFailed
    pub async fn connect_with(&self, transport: String, host: String, port: u16,
                              token: String, subscribe_topic: String,
                              ca_pem: Option<String>) -> Result<(), NoticeError>;
    /// 兼容保留:等价 connect_with("tcp", ...)
    pub async fn connect(&self, host: String, port: u16, token: String, subscribe_topic: String)
        -> Result<(), NoticeError>;
}
```

### 4.3 Android 宿主层:URL 规格与解析契约(K9)

| 字段 | 取值 | 解析结果 |
|---|---|---|
| `brokerUrl` | `tcp/tls/ws/wss://` + host[:port] | transport + host + port(MQTT) |
| `httpUrl` | `http/https://` + host[:port] | scheme + host + port(HTTP) |

- 判别规则:前缀命中四个已知 scheme 才按 URL 解析;否则整体当 `host[:port]`(裸 `host:port` 用 `URI`/`URL` 解析会被当成 `scheme=host` —— 该坑已有记录:`server/web/src/lib/mqtt.js:45-49`)。
- 尾斜杠:解析后 base **去掉尾部 `/`**(否则 `base + "/api/res/…"` 会产生 `//`)。
- 解析产物:随 `ResourceUrlResolver` 的 **per-instance `cachedHttp`** 缓存(base 由它现算;读配置失败**不缓存**;改配置后需重建视图)。
- **非法值降级**:`save()` 校验并报错(UI 提示,不写入);`load()` 读到非法/损坏值 → **降级为空串**(= 未配置,不抛异常,沿用 `NoticeConfigAccess.kt:22` 的 `runCatching` 约定),使 `NoticeService` 不拨号;`connect` 侧解析失败同样**降级不抛**(日志 + 不拨号,`NoticeRepository.kt:197-202`)。
- **绝对 URL 策略(已裁决 §8.1 = 客户端改写 scheme)**:`ResourceUrlResolver.kt:42` 现为原样返回绝对 URL;改为:**当配置的 `httpUrl` 为 https 且主机(host:port 归一后)一致时,把 `http://` 改写为 `https://`**;主机不一致则原样返回(不猜他人域名)。签名只覆盖路径段(`/api/res/<id>/<exp>/<sig>.<ext>`),改 scheme 不影响校验。单测三条:host 一致→改写、host 不一致→原样、已是 https→原样。为何需要:反代未设 `X-Forwarded-Proto` 时上传接口会产出绝对 `http://`(`server/README.md:233,383`),在只开 HTTPS 的部署上必失败。

**迁移策略**:见 K6(单一策略 + 两条用例:全新安装 `hasUserConfig()==false`;仅旧键存在时 `hasUserConfig()==true` 且迁移出的 `brokerUrl` 正确)。

### 4.4 测试信任注入(K8)与离线验证边界

```rust
// backend/tls.rs(仅 feature test-tls-root 编译)
#[cfg(feature = "test-tls-root")]
fn extra_test_roots() -> Option<rustls::RootCertStore> { /* 读 NOTICE_TEST_TLS_ROOT_PEM */ }
```

- **mqtss 与 wss 必须共用 `tls.rs` 的 ClientConfig 构造**;WSS 走 `connect_async_tls_with_config(..., Some(Connector::Rustls(cfg)))`,禁用库自带 connector,否则注入无效(K3)。
**Android 侧离线验证(§8.2 裁决为进本期;应用进程读不到环境变量,故另设通道)**

1. `MqttConfig.extra_tls_root_pem: Option<Vec<u8>>` **字段常驻**(默认 `None`;免逐点 cfg 且安全等价,审核 M4),TLS/WSS 的 ClientConfig 并入 RootCertStore(仍走显式 Connector)。**编译期门禁落在消费侧 `tls.rs`**:未启用 `test-tls-root` 时不编译注入路径,生产 .so 无任何入口。
2. FFI `connect_with(..., ca_pem)` 形参始终存在(绑定只有一份,debug/release 一致);**内核未启用 feature 时忽略该形参** → release 侧即使被传入也不生效。
3. Android debug 路径:`E2eLaunchConfig` 增 `notice_e2e_ca_pem_b64`(**仅 `BuildConfig.DEBUG` 消费**)。
4. 构建:`build-all.sh` 增可选开关(`NOTICE_TEST_TLS_ROOT=1`)→ 以 `--features "notice-mqtt/test-tls-root"` 构建 debug .so;release 构建不带该开关。
5. 本地世界线(命令写进 note):openssl 生成 CA + 服务端证书;`socat OPENSSL-LISTEN` 终止 mqtts;caddy(本地证书)终止 wss;内核测试用 `NOTICE_TEST_TLS_ROOT_PEM`,Android 用 `notice_e2e_ca_pem_b64`。
6. 安全声明:注入只影响**证书信任集合**,不触碰鉴权/签名逻辑;feature 默认关闭且不进发布构建(§7 有自查项)。

### 4.5 E2E harness 的 UI 模式修复(带机制)

2026-09-22 实测:第 9 步(资源真加载)在设备处于**会话列表**模式时必假失败 —— 列表项走 `PlainSummary`(`PlainSummary.kt:28` 把 `![](url)` 换成文字「图片」),不创建 `MessageBodyView`,故不取图;切到**单列表**后计数 `0 → 1` 即 PASS。

**修法**:新增注入项 `notice_e2e_organize`,`MainActivity` 注入块调用 `configStore.saveOrganize(...)`(一行;`MainActivity.kt:408,464-478` 已有读写路径,默认值 `Organize.CONV` 见 `NoticeViewModel.kt:64`);同步加进 §3 改动面。

### 4.6 服务端/代理前置(验收前必须成立)

1. 反代必须设 `X-Forwarded-Proto: https`,否则 `/api/res` 返回绝对 `http://` URL(`server/README.md:233,383`)。
2. 公网证书链须被 `webpki-roots` 覆盖(本次已核实 Let's Encrypt,§1);自签/私有 CA 不在本期。
3. WS 升级须能穿透反代(本次已实测 `101 Switching Protocols`)。

## 5. 可行性依据(实测)

**spike(一次性 crate `/tmp/ndk-spike`,仍在;版本/产物体积/符号数已由独立审核者复核)**

```
rustc 1.98.0 / cargo-ndk 4.1.2 / NDK 27.1.12297006
rustls 0.23.45(default-features=false, ring) / tokio-rustls 0.26.5 / tokio-tungstenite 0.24.0
webpki-roots 0.26.11(+ 1.0.9,上游 semver-trick)
cargo ndk -t arm64-v8a build --release
产物 libndk_spike.so = 1,882,208 B;ELF64 aarch64;readelf -sW | grep -ci ring = 601
cargo tree -i aws-lc-rs → 不存在
```

**可离线复核**:体积/类型/符号数/Cargo.lock 均可从 `/tmp/ndk-spike` 复现;**11.40s 耗时不可离线复现**,且仓库内无该 spike 留证 → 阶段 0 需把"可复跑命令 + 原始日志"落进 note。

**crate 源码核对(K2)**:`rust-mqtt-0.5.1/src/io/net.rs:4-6` blanket impl;`client/mod.rs:244-252` 仅要求 `N: Transport`;`embedded-io-async 0.7.0` 的 `Read/Write: ErrorType` 共用一个 `Error`。

## 6. 风险与开放问题

1. **原生 WS 驱动任务的生命周期**(K3/§4.1):abort 与 close 的竞态、Drop 顺序、通道背压的"假连接"风险 —— 实现时按 §4.1 口径补单测。
2. **连接超时预算**(§4.1-4):TLS+WS 升级叠加后 5s 可能不足;新增 `CONNECT_TIMEOUT` 后需实测 WSS 首连时延(公网 RTT + Let's Encrypt 链)并留证。
3. **`webpki-roots` 内置根的时效**:不跟随系统自定义 CA(非目标);跟随上游升级即可。
4. **绝对 `http://` 资源 URL**(§4.3):已裁决为客户端改写 scheme;边界风险是**主机判定**(host+port 归一后才改写,避免替他人域名改写)。
7. **debug 变体 .so**(§4.4):带 `test-tls-root` 的 .so 只用于本地/E2E 验证,不得进发布产物;`build-all.sh` 开关须在构建日志显式打印,避免误发布。
5. **真机验收依赖公网服务在线**(唯一 TLS/WSS 目标);离线替代只覆盖内核 Rust 侧(K8/§4.4)。
6. **Android 全链构建风险**:ktgen 跨包重复文件清理(`build-all.sh:41`)、`client/AGENTS.md` §10 的已知坑 —— 阶段 3 先跑一次空改动全链构建再动手。

## 7. 实施建议与验收清单

**阶段**

0. 编译可行性 + 留证:加依赖(原生 target + feature 接线)并复刻 §5;把可复跑命令与日志写进 note。
1. 内核 TCP/TLS:`MqttTransport` + `NativeIo` + TLS(含 `wasm.rs` 字段同步)→ 单测 + 本地 mqtts 集成测试。
2. 内核 WS/WSS:驱动任务 + 桥 + 显式 Connector → 本地 wss 集成测试。
3. FFI + Android:`connect_with` + 绑定重生成 + 2 处 `NoopKernelClient` + 配置模型/K6 迁移/UI/两处 base + 单测。
4. 验收:本机 TCP E2E 9/9 回归 → 真机公网 WSS 验收;顺带 §4.5。
5. 口径同步:`core/README.md` 补传输列表;本 spec 回填实测(§9);部署 note 依 §8.3 裁决**不补**。

**验收清单(硬口径,命令与 CI 一致)**

- [ ] 内核:`cargo test -p notice-protocol -p notice-mqtt --locked -- --test-threads=1` 与 `cargo test -p notice-mqtt --no-default-features --features backend-rumqtt --locked -- --test-threads=1`(对应 `.gitlab-ci.yml:48,49`)
- [ ] FFI/wasm:`cargo test -p notice-ffi --features ffi_uniffi --locked`、`cargo build -p notice-web --features ffi_uniffi --target wasm32-unknown-unknown`、`cargo build -p notice-mqtt --no-default-features --features backend-rustmqtt --target wasm32-unknown-unknown`(`.gitlab-ci.yml:51,55,56`)
- [ ] 门禁:`cargo tree -i aws-lc-rs` 报不存在;生产构建不含 `test-tls-root` 代码路径
- [ ] CLI:`cd client/cli && cargo build --locked`(该 lockfile 无 CI 门禁,须人工核实)
- [ ] 本地集成(内核,`--features test-tls-root`):`tcp`(既有)/`mqtts`/`ws`/`wss` 各一条"连上→订阅→收到消息"(按 §4.4 第 5 项世界线,命令写进 note);WSS 首连时延实测见 §9.3
- [ ] Android 离线 WSS(§4.4):`NOTICE_TEST_TLS_ROOT=1 bash client/android/build-all.sh` + `notice_e2e_ca_pem_b64` 注入 → 真机连本地 wss 成功收消息;并确认 release 产物不含该 feature(`cargo tree -e features` 自查 + 构建日志留证)
- [ ] Android 单测:URL 解析契约、K6 两条迁移用例、`ResourceUrlResolver` 的 https base、`NoticeConfigStoreTest` 语义
- [ ] Android 全链:`bash client/android/build-all.sh`(ktgen 重生成 + 容器交叉编译 + gradle)+ Espresso(`Injected*Test` 走 `NoopKernelClient`)
- [ ] 本机真机 E2E:`SKIP_BUILD=1 bash client/android/e2e/run-e2e.sh` **9/9 PASS**(§4.5 修复后不依赖设备 UI 模式)
- [ ] 真机公网 WSS 验收(步骤 + 留证):填 `wss://9e6.myds.me:7777` + `https://9e6.myds.me:7777` → 断言:①连上(`logcat` 出现 CONNECTED、无 `RECONNECTING`);②实时收消息:webhook 触发后 `logcat` 出现 `[MSG] recv` **且** Room 落库(或滚动到最新后 `uiautomator dump` 含该标题);③历史补洞(`logcat` 出现 `[SYNC] history sync done`);④图片加载(服务端 `/metrics` 的 `route="/api/res/" status="200"` 计数增长 + 截图)。
- [ ] 文档:`core/README.md` 传输列表、spec 回填(§9;部署 note 依 §8.3 不补)

## 8. 裁决记录(2026-09-22,用户已定)

| # | 事项 | 裁决 | 落点 |
|---|---|---|---|
| 1 | 绝对 `http://` 资源 URL | **客户端改写 scheme**(host:port 归一一致且配置为 https 时才改写) | §4.3 绝对 URL 策略 + §6.4 边界风险 + 三条单测 |
| 2 | Android 侧 TLS/WSS 离线验证 | **进本期** | §4.4 K8 扩展(内核 feature + FFI `ca_pem` 形参 + `notice_e2e_ca_pem_b64` + `build-all.sh` 开关)+ §7 对应验收项 |
| 3 | 补部署 note | **暂不补** | §1 保留"该形态只存在于会话实测、仓库内无留证"的标注;§5 的 spike 留证仍按阶段 0 落 note |

> 仍待确认的开放项(非阻塞):§6 的 6 条风险需在实现期逐条留证(尤其 WSS 首连时延、驱动任务生命周期);实现期留证见 §9.2/§9.3,**§6 其余风险项的留证状态见 note 与 SDD 过程记录**。

## 9. 实现后回填(2026-09-22)

> 本节按**实际代码与实测证据**回填;与正文冲突时以本节为准。命令与原始输出留档:`docs/superpowers/notes/2026-09-22-tls-wss-spike-and-worldline.md`(世界线 / 首连时延)与 SDD 过程记录(未入库)。

### 9.1 实现结果

- **内核 `notice-mqtt`**:`MqttTransport { Tcp, Tls, Ws, Wss }`(`Default = Tcp`,含 `MqttTransport::parse`)与 `MqttConfig.transport`;`backend/native_io.rs` 的 `NativeIo { Tcp, Tls, Ws, Wss }` 枚举 + 统一 `NativeIoError`;`backend/tls.rs` 构造 rustls `ClientConfig`;`backend/ws_native.rs` 的**驱动任务 + 有界通道**桥(WSS 经显式 `Connector::Rustls`,与 mqtts 共用同一 ClientConfig)。四传输均落地并有集成用例。
- **FFI**:`connect_with(transport, host, port, token, subscribe_topic, ca_pem)`(`core/notice-ffi/src/lib.rs`);`transport` 由 `MqttTransport::parse` 解析,非法值 → `NoticeError::ConnectFailed`;`connect(...)` 保留为 `Tcp` 别名。
- **Android**:配置模型改为 `brokerUrl` + `httpUrl` 两 URL(`NoticeConfigStore`);`NoticeRepository` 走 `connectWith(broker.transport, broker.host, broker.port, …, caPem)`;`ResourceUrlResolver` 在「配置为 https 且 host:port 一致」时把绝对 `http://` 升级为 `https://`(两 URL 模型与迁移策略见 K6 / §4.3)。

### 9.2 验证矩阵与证据

| 验证项 | 口径(命令) | 结果 |
|---|---|---|
| 内核单测/集成(世界线 8883/8443) | `cargo test -p notice-mqtt --features test-tls-root --test tls_ws_integration -- --test-threads=1`<br>`cargo test -p notice-mqtt --test mqtt_integration -- --test-threads=1` | `mqtts_connects_and_receives` + `wss_connects_and_receives` **2 passed / 0 failed**;`mqtt_integration`(含明文 `ws` 用例)9 passed / 1 ignored |
| Android 单测 | gradle 全量(Task 16 控制器复核,标签计数法) | **34 suites / 284 testcases / 0 failures** |
| 真机本机 E2E | `SKIP_BUILD=1 bash client/android/e2e/run-e2e.sh` | **9/9 PASS**(第 9 步资源成功读计数 0 → 1) |
| 真机公网验收 | `wss://9e6.myds.me:7777` + `https://9e6.myds.me:7777` | ① 连上:**PASS** —— `[MQTT] connect wss://9e6.myds.me:7777`,全会话 `state=RECONNECTING` 命中 **0**;② 实时:**实质 PASS** —— `[MSG] recv` + Room 落库 +(滚动后)`dump` 含标题;③ 历史:**PASS** —— `[SYNC] history sync done`;④ 图片:**PASS** —— `/metrics` 的 `GET route="/api/res/" status="200"` **1 → 2** + 截图 |
| 公网证书链 | `openssl s_client` | `subject=CN = 9e6.myds.me` / `issuer=… Let's Encrypt, CN = YE2` / `notAfter=Oct 29 17:36:10 2026 GMT` → 可被 `webpki-roots` 覆盖 |
| 默认产物无注入路径 | 解包默认 APK → `strings lib/arm64-v8a/libnotice_ffi.so \| grep -c NOTICE_TEST_TLS_ROOT` | **0**(`libnotice_mqtt.so` 同为 0);带 `NOTICE_TEST_TLS_ROOT=1` 的对照构建为 2 |

### 9.3 WSS 首连时延实测

**135.0 ms**(首次实测;复跑一次 **161.2 ms**)。口径:从 `connect()` 调用到进入 `Connected` 状态,含 **TCP + TLS(Caddy)+ WS 升级 + MQTT CONNECT/SUBACK** 全程,本地回环,样本量 2(不代表蜂窝网络)。原始输出见 note §3「Task 8 实测输出」。

### 9.4 未验证 / 超范围项

- 本地世界线下的 **App HTTP 侧 HTTPS 经自签 CA 未端到端断言**:`HttpURLConnection` 不信任注入的世界线 CA,该路径由**公网真实证书**覆盖(§9.2「真机公网验收」④)。
- 「新消息到达列表**不自动滚到最新**」**现象已复现、根因未定(可能为设计行为)**:`MainActivity.kt:109` 初值 `singleListAtBottom = true`、`:282` 离开底部置 false、`:341-342` 仅在标志为真时 `scrollToPosition`(注释即"翻看旧消息不打断")→ 若取证期间向上滚动过即属设计内行为,`task-17-artifacts` 无法证明 dump 时刻的标志值。本次验收因此把 ② 判据改为可判定形态(§9.5 第 5 条)。是否应"自动滚到最新"须**另开任务加埋点**判定,**不按既有缺陷修复**。
- `backend-rumqtt` 与 wasm 分支**忽略** `transport`(rumqtt 只读 host/port/token;wasm 恒按 `location.protocol`),仅在 doc 注释说明(K10),未加运行时告警。

### 9.5 正文订正(原文 → 现口径)

| # | 位置 | 原文 | 现口径 |
|---|---|---|---|
| 1 | K7 | 「默认端口按 scheme 惯例,**并按 scheme 预填**…UI 按所选 scheme 预填本项目默认」 | 自由文本 URL 形态下**不做预填**;**仅** `parse` 省略端口时按惯例取默认(tcp 1883 / tls 8883 / ws 80 / wss 443;http 80 / https 443) |
| 2 | §4.3 | 「解析产物:随配置对象缓存(与 `ResourceUrlResolver` 的 per-instance 缓存语义一致)」 | 落地为 `ResourceUrlResolver` 的 **per-instance `cachedHttp`**(解析产物 + base);读配置失败不缓存 |
| 3 | §4.3 | 「`load()` 读到非法/损坏值 → 降级为未配置(不抛异常)」 | 明确为**降级为空串**(= 未配置);`connect` 侧解析失败同样**降级不抛**(日志 + 不拨号) |
| 4 | §4.4 / K8 | 「默认关闭时字段与代码路径**不编译**」 | 字段**常驻**(`extra_tls_root_pem: Option<Vec<u8>>`,默认 `None`);门禁改为**消费侧 `tls.rs`**(未启用 feature 不编译注入路径) |
| 5 | §7 | 「②实时收消息(webhook 触发 + 截图)」 | 「②实时收消息:webhook 触发后 `logcat` 出现 `[MSG] recv` **且** Room 落库(或滚动到最新后 `uiautomator dump` 含该标题)」 |
| 6 | §7 | 阶段 5 与验收清单含「补部署 note(§8.3)」 | **删除**:与 §8.3「暂不补」裁决一致;spike / 世界线留证落在 note |

### 9.6 审核留痕

- **两阶段审核**:实施计划阶段 1 自审 8 项(SDD 记录);spec 阶段 1 自审 6 项见文首变更记录。阶段 2a **spec 设计审核**(两名独立审核者:内核/FFI 与 Android/验收)**3** 阻断 / 12 重要 / 16 次要 → 产出 v2;阶段 2b **实施计划审核**(三名独立审核者:内核/FFI、Android、验收)17 阻断 / 23 重要 / 18 次要,结论均为「否」,逐条采纳。其中 **3 条部分采纳**并写明理由:(a) K7 预填 → **裁剪** + §9.5 回填(自由文本形态无 scheme 选择器);(b) §4.4 字段 cfg 门禁 → 采用「**字段常驻 + 消费侧门禁**」,理由更正为「免逐点 cfg 且安全等价」(审核 M4);(c) §7 部署 note → 依 §8.3 裁决**删除**。**原始审核报告(阶段 2a 两份 + 阶段 2b 三份)均未随仓库提交**,故上述汇总计数(2a 3/12/16、2b 17/23/18)**无法独立复核**,仅转自 SDD 过程记录(`.superpowers/sdd/2026-09-22-notice-client-tls-wss-transport/progress.md`)。
- **实施期与计划的偏离**:
  - Android **T11+T12+T13 合并为一个编译原子单元**:只改数据模型(`NoticeConfig`)会让整个模块编译不过,三任务无法各自独立验证;提交序列 0b7e168 / df11110 / 626bfe7,验证点为 626bfe7。
  - 控制器裁决(相对 brief / 计划的修正):T6 世界线 `down` 补 `docker rm -f`(容器世界线无 `socat.pid`);T6 守卫加 **8883 端口探活**(只看 `ca.pem` 会把「已停」误判为就绪);T7 WS 桥发送改**有界**(`CLOSE_TIMEOUT=300ms` / `WRITE_TIMEOUT=5s`);T7 brief 的 `continue` 包进 `loop{}`(原片段不在循环体内,rustc E0268);T16 的 CA 注入改**单行 base64**;T8 的 Caddyfile 加 `auto_https off`(否则容器无权限绑 `:80` 而 `Exited (1)`)。

