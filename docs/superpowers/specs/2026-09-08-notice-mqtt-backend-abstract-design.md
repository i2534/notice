# Notice MQTT 传输层后端抽象设计 — 可切换 rumqttc / rust-mqtt

- 日期:2026-09-08（最近更新:2026-09-10——默认后端切至 `backend-rustmqtt`，见下方变更记录）
- 状态:设计待审查
- 关联文档:
  - `docs/superpowers/specs/2026-09-01-notice-ntp-ffi-internal-design.md`（总体设计：`core/` 内核、`notice-mqtt` 为 MQTT 传输层）
  - `docs/superpowers/specs/2026-09-03-notice-web-wasm.md`（M4：Web 接入 WASM，当前 MQTT 连接保留 `mqtt.js`）
  - 前置可行性验证（本次会话实测，见 §5）：`rust-mqtt 0.5.1` 在原生（tokio）与 WASM 均端到端连通真实 broker；持久会话恢复、恢复会话下 QoS1 发布、订阅跨重连保留、username-only 认证均通过。
- 目标改动范围:`core/notice-mqtt/`（内部抽象：新增后端 trait + 门面委托 + 两个后端实现；**对外接口/类型不变**）、`core/notice-mqtt/Cargo.toml`（新增 feature `backend-rumqtt` / `backend-rustmqtt`）、（可选）`.gitlab-ci.yml`（wasm 构建验证阶段）。

> **变更记录(2026-09-10,实施后回填)**：默认后端已由 `backend-rumqtt` **改为 `backend-rustmqtt`**。
> 理由:客户端(CLI / Android `notice-ffi` / 浏览器 wasm)应统一走同一后端实现,才符合「单一内核、跨端一致」的设计;
> `backend-rumqtt`(rumqttc-v5-next)保留为**可选后端**——它是行为等价基准,CI 单独跑一行回归防止腐烂。
> 两点随之而来的既成事实:①wasm 构建不再需要显式 `--no-default-features`(既有显式写法保留以自证意图);
> ②默认路径下**恢复会话发布恒 QoS1、探活不再跳过**——本文 §2 差异表仍是「后端差异」的正确描述,只是默认选中的一侧变了。
> 决策依据仍以本文为准,仅「默认选哪个」这一项被覆盖。

## 1. 背景与目标

`notice-mqtt` 当前**硬依赖 `rumqttc-v5-next`**，两者存在不可调和的约束，且已影响 Web/WASM 接入：

- `rumqttc-v5-next` 的 `Transport` 是**闭合枚举**（`Tcp/Tls/Unix/Ws/Wss`，无 `Custom` 变体），**不能注入自定义传输**；
- 它**不能编译到 `wasm32-unknown-unknown`**（实测卡在 tokio 依赖的 `mio`）；
- 因此 M4 只能把 MQTT **连接保留在浏览器 `mqtt.js`**，协议层入 WASM。

已评估的替代 `rust-mqtt 0.5.1`（MQTT v5，`embedded_io_async` **开放可插拔 transport**，`no_std` 友好）在原生与 WASM 均实测可用（见 §5），可补上「跨端统一 + WASM + 可插拔 transport」的能力。

**目标**：
- 把 `notice-mqtt` 的 MQTT 传输层**抽象成一个后端 trait + 一个门面**，使实现可在 **rumqttc / rust-mqtt 之间切换（编译期 feature 选择，见 K2）**；
- **对外接口不变**：`MqttClient`、`MqttConfig`、`MqttEventListener`、`ConnectionState`、`MqttError` 保持现状，接入方（CLI/GUI/Android/Web）无感知；
- 为后续「WASM 端直接用 rust-mqtt 后端做 MQTT 连接（而非保留 `mqtt.js`）」留出接缝。

**非目标**：
- 不改 `MqttClient`/`MqttConfig`/`MqttEventListener`/`ConnectionState`/`MqttError` 等对外类型与语义；
- 本次不实现 `RustmqttBackend` 的**全部**细节（只立骨架并明确职责边界，细节在实施阶段补）；
- 不改 `server/`、不改其它端接入方式、不做系统通知/UI 改动。

## 2. 关键决策（待审查确认）

| # | 决策 | 结论 |
|---|---|---|
| K1 | 抽象方式 | **`trait MqttBackend` + 门面 `MqttClient`（委托）**。门面负责 notice 专属逻辑，后端负责真实 MQTT 传输/连接/重连/会话/回调；对外接口不变。 |
| K2 | 切换方式 | **编译期 feature + 依赖门控**：`core/notice-mqtt/Cargo.toml` 加 feature `backend-rumqtt`/`backend-rustmqtt`，并令 `rumqttc`/`tokio` 为 **optional 依赖**（由 feature 启用——`#[cfg]` 只控源码、不控 Cargo 依赖，否则 wasm 仍会编译 rumqttc→mio 失败，见 §6-6）。用 `#[cfg]` 选 `SelectedBackend`（**互斥条件**，见 §4.1）；无 `dyn`/无 `async_trait`，trait 原生 `async fn`。wasm 构建用 `--no-default-features --features backend-rustmqtt`（Cargo **不支持按 target 设 default**；**自 2026-09-10 起 `backend-rustmqtt` 即默认**，该显式写法保留以自证意图——见变更记录）。 |
| K3 | QoS 由后端自决 | trait 的 `publish` 收**编好码的 payload 字节**与 topic，**QoS 由各后端自决**：rumqttc 后端按 `session_present` 用 QoS0（其怪癖：恢复会话拒绝 QoS1）；rust-mqtt 后端恒 QoS1（实测恢复会话下 QoS1 可用）。该差异**留在后端**，门面不感知（详见 §2 已知行为差异表）。 |
| K4 | 职责划分 | notice 专属逻辑（`validate_publish_topic`、`encode_content`、`NoticeMessage`→JSON）**留在门面**；后端只负责「真实 MQTT 传输 + 连接/重连/会话状态/事件回调」。 |
| K5 | wasm 约束 | `rumqttc`+**`tokio`** 均为 **optional 依赖**、仅随 `backend-rumqtt`（原生）启用；wasm 下只有 `backend-rustmqtt`，其 actor 用 **`wasm_bindgen_futures::spawn_local`**（无 tokio）。 |
| K6 | 两后端独立状态机 | **不合并**：rumqttc 后端保留现有「事件循环 + 代次守卫 + 契约 + 自动重连」；rust-mqtt 后端用「actor（单 `Client` 驱动 + mpsc Cmd）」，各自内部实现。 |
| K7 | 事件回调分发 | `set_listener` 由**后端持有**并分发到 `MqttEventListener`（`on_connection_state`/`on_message`）；host 实现必须轻量（fire-and-forget，防阻塞后端）——沿用现有约定。 |

**已知后端行为差异（有意为之，属「后端差异」，不违反“门面对外语义不变”）**：

| 维度 | `RumqttBackend` | `RustmqttBackend` |
|---|---|---|
| 恢复会话下发布 QoS | QoS0（规避 rumqttc 拒 QoS1） | QoS1（实测可用） |
| 自动重连 | 内置（EventLoop） | 手动（actor 内 abort→重建→connect） |
| SubAck/PubAck 契约 | `subscribe_tracked`/`publish_tracked` | 手动 `poll()` 关联 `packet_identifier` |
| 会话恢复策略 | `BrokerSessionResumePolicy::AllowBrokerOnly` | `clean_start=false` + `session_expiry_interval` + 稳定 client_id |
| keepalive | EventLoop 自动 | 手动 `client.ping()`（周期） |

> 门面公开 API（`connect`/`disconnect`/`publish`/`state`/`session_resumed` 等）语义尽量归一；上述差异固化在各后端内部。

## 3. 架构与仓库布局

```
core/notice-mqtt/
├── Cargo.toml            # [features] backend-rumqtt=["dep:rumqttc","dep:tokio","dep:embedded-io-adapters"] / backend-rustmqtt=["dep:rust-mqtt", ...]；rumqttc/tokio 为 optional
├── src/
│   ├── lib.rs                  # 门面 `MqttClient` + 对外类型（委托 backend）+ notice 专属逻辑
│   ├── backend/
│   │   ├── mod.rs              # `trait MqttBackend`（原生 async fn）+ `SelectedBackend` 类型别名（#[cfg]）+ 工厂
│   │   ├── rumqtt.rs           # `RumqttBackend`：把现有 rumqttc 逻辑整体迁入（行为等价）
│   │   └── rustmqtt.rs         # `RustmqttBackend`：actor 骨架（见 §4）
├── tests/                      # 现有集成测试保持（对 MqttClient 行为断言，不关心后端）
（注：crate 级 feature 放 `core/notice-mqtt/Cargo.toml`，非 workspace `core/Cargo.toml`）
```

## 4. 设计细节

### 4.1 后端 trait（原生 `async fn`，无 `dyn`）

```rust
// core/notice-mqtt/src/backend/mod.rs
pub trait MqttBackend: Send + Sync {
    fn set_listener(&self, l: Arc<dyn MqttEventListener>);
    async fn connect(&self) -> Result<(), MqttError>;
    async fn disconnect(&self) -> Result<(), MqttError>;
    /// topic + 已编码 payload；QoS 由后端自决（见 K3）
    async fn publish(&self, topic: &str, payload: Vec<u8>) -> Result<(), MqttError>;
    async fn probe_alive(&self) -> bool;
    async fn force_reconnect(&self) -> Result<(), MqttError>;
    fn state(&self) -> ConnectionState;
    fn session_resumed(&self) -> bool;
}

/// 编译期选定后端
#[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32"), not(feature = "backend-rustmqtt")))]
pub type SelectedBackend = RumqttBackend;
#[cfg(feature = "backend-rustmqtt")]
pub type SelectedBackend = RustmqttBackend;
// 注：Rumqtt 分支要求 not(feature="backend-rustmqtt")，避免 --all-features 下两分支同时命中 → SelectedBackend 重复定义。
```

> 说明：trait 用**原生 `async fn`（Rust 1.75+）**，不做 `dyn`（K2 定，不引入 `async_trait`）。`Send` 问题不归因于 uniffi，而在于**后端 actor 任务如何 spawn**：`MqttClient` 门面方法只经 mpsc Cmd + oneshot 委托给 actor 任务并 await 回复（通道 oneshot 是 `Send` 的，故门面 future 可 `Send`）；`!Send` 状态（如 wasm `web_sys::WebSocket`）**留在 actor 任务内部、不跨 spawn 传递**——原生 actor 用 tokio `spawn`（要求 future `Send`），wasm actor 用 `wasm_bindgen_futures::spawn_local`（不要求 `Send`）。因此 trait 本身无需强制 `Send`，由各后端在“驱动层”自行保证。

### 4.2 门面 `MqttClient`（对外不变）

```rust
#[derive(Clone)]
pub struct MqttClient { inner: Arc<SelectedBackend> }   // Arc 保留现有 Clone 契约
impl MqttClient {
    pub fn new(cfg: MqttConfig) -> Self;   // 工厂：按 #[cfg] 构造 Arc::new(SelectedBackend::new(cfg))
    // connect/disconnect/state/session_resumed/probe_alive/force_reconnect/set_listener => inner.xxx()
    pub async fn publish(&self, topic: &str, content: String) -> Result<(), MqttError> {
        validate_publish_topic(topic).map_err(|_| MqttError::Publish)?;              // 门面
        let (payload, encoding) = encode_content(&content, DEFAULT_GZIP_MIN_CHARS);  // 门面
        let json = /* NoticeMessage JSON */;
        self.inner.publish(topic, json.into_bytes()).await                            // 后端定 QoS（payload 为 bytes）
    }
}
```

- `MqttClient::new(cfg)` 签名不变（只收 `MqttConfig`），内部据 `#[cfg]` 构造 `SelectedBackend`——**对外无需传后端参数**，接入方零改动。
- `state()`/`session_resumed()` 为同步；后端自行维护原子状态（现状已有 `AtomicBool`/`Mutex`）。
- `probe_alive()`/`force_reconnect()` 语义由后端实现（rumqttc 现有逻辑；rust-mqtt 用 actor 内 ping/重建）。

### 4.3 `RumqttBackend`（现状迁入，行为等价）

把现有 `Inner`（连接状态机、代次守卫 `loop_gen`、ConnAck→写槽→置 Connected、`subscribe_tracked` 契约、自动重连退避、`publish_options(session_present)`、`probe_alive`、`disconnect` 超时处理）原样搬进来，仅将「持有 `AsyncClient` + `EventLoop`」的部分封装到该后端，`MqttClient` 对外方法委托给它。

### 4.4 `RustmqttBackend`（actor 骨架）

- 单个专属异步任务持有 `rust_mqtt::Client<'_>`（含其借用 buffer，二者同生命周期，置于同一 task 内）。
- 外部方法经 mpsc `Cmd`（`Subscribe{..}`/`Publish{..}`/`Disconnect`/`Probe`）+ oneshot 回结果 与之交互。
- `connect`：构建 transport（原生 `embedded_io_adapters::tokio_1::FromTokio(TcpStream)`；wasm 为浏览器 WebSocket `embedded_io_async` 适配）→ `client.connect(transport, &ConnectOptions, client_id)`；`session_present` 取自返回的 `Info`。
- **订阅/发布契约**：无 `subscribe_tracked`/`publish_tracked` → 发件后 `poll()` 关联 `Suback`/`Puback` 的 `packet_identifier`，再回 oneshot。
- **重连**：错误 → `client.abort()` → 重建 transport → `connect()`，复用现有指数退避 + 抖动。
- **会话恢复**：`clean_start=false`（默认）+ `session_expiry_interval(Seconds(N))` + 稳定 client_id；重连后据 `session_present` 决定是否重订阅。
- **keepalive**：按 keepalive 周期手动 `client.ping()`（待核 rust-mqtt 是否自动 ping，见 §6 风险）。
- **命令超时/错误映射**：每个 Cmd 的 oneshot 带超时（连接/发布/契约 5s、探活沿用 `PROBE_TIMEOUT` 10s），超时映射到 `MqttError`；Cmd 错误（网络/会话）归一为 `MqttError::{Connect|Publish|NotConnected}`。
- **背压/生命周期**：mpsc 用**有界**通道（容量设定，防无界堆积）；`disconnect` 后停 actor 任务、清理 `Client`/`buffer`、置 `Disconnected`、允许再次 `connect`（沿用现有 `shutdown`/`spawned` 语义）。
- **接收路径归属**：actor 把收到的 `Publish` 报文 →（notice 协议层 `parse_payload`）→ `NoticeMessage`，再回调 `on_message(topic, message, raw)`；`parse_payload` 属 notice 协议层、由后端调用（避免二义：门面不重复解析）。
- **rust-mqtt 依赖面**：features 默认 `["v5","alloc","log-level-info"]`；会话属性形状 `session_expiry_interval(SessionExpiryInterval::Seconds(u32))`（v5 属性），`keep_alive(KeepAlive::Seconds(NonZero<u16>))`。

## 5. 可行性依据（本次会话实测）

| 验证项 | 结果 |
|---|---|
| rust-mqtt 编到 `wasm32-unknown-unknown` | ✅ |
| rust-mqtt 原生 + tokio（`FromTokio(TcpStream)` 连 TCP 9091） | ✅ 连 broker、订阅、发布、回环 |
| rust-mqtt WASM（浏览器 WebSocket transport） | ✅ 连 `ws://127.0.0.1:9092/`、订阅、发布、回环 |
| 持久会话（`clean_start=false` + `session_expiry=60s` + 固定 client_id）重连 | ✅ `session_present` 由 `false`→`true` |
| 恢复会话下 **QoS1 发布** | ✅ 成功（**无 rumqttc 的"QoS1 被拒"限制**） |
| **订阅跨重连保留**（不重订阅仍收到回环） | ✅（broker 侧保留） |
| **username-only（无 password）** 连 mochi | ✅（不设 password 即不发送空 flag） |
| SubAck / PubAck 契约通过 `poll()` 关联 | ✅ |

## 6. 风险与开放问题

1. **trait 无 `dyn`（K2 定）**：用具体类型 `SelectedBackend`（`#[cfg]`）；trait 用原生 `async fn`，无需 `async_trait`。但 `#[cfg]` 须覆盖所有目标（wasm 下 `backend-rumqtt` 分支不选），否则缺 `SelectedBackend` 编译失败；另外，default feature 若含 `backend-rumqtt`（Phase 1 时如此），wasm 构建须显式 `--no-default-features --features backend-rustmqtt`（避免 on wasm 无 `SelectedBackend`）；**2026-09-10 起默认已是 `backend-rustmqtt`**，该约束不再触发。
2. **`Network(NotConnected)` = 真断连（C4 修正）**：经 `rust-mqtt 0.5.1` 源码核实（`Error::Network(ErrorKind::NotConnected)` 仅由 `RxError::UnexpectedEOF`（read 返回 0 字节）映射），**`Network(NotConnected)` == EOF == 对端关闭连接**；健康连接上 `poll()` 阻塞（Pending）不会吐 `NotConnected`。故**`NotConnected` 及任何 `Network(IO)` 错误都应视为断连** → 触发重连（`abort`→重建→`connect`）。此前“可能是正常空闲信号、不作为重连触发”的假设**与源码不符**，已按此处修正实施。
3. **keepalive 手动 ping**：需核实 rust-mqtt 是否自动 ping；若否，actor 需按 keepalive 周期调用 `client.ping()`，否则长连接可能被 broker 判超时。
4. **`Client` 生命周期/借用**：`rust_mqtt::Client` 借用其 `buffer`，两者同生命周期，必须放入同一 actor task 内持有（不能轻易跨任务共享）。
5. **行为差异收敛**：rumqttc 的 `session_present→QoS0` 怪癖与 rust-mqtt 的「恒 QoS1」不同，靠 K3（QoS 后端自决）隔离，门面输出保持稳定。
6. **依赖级门控（`#[cfg]` 不够）**：`#[cfg]` 只控源码、不控 Cargo 依赖。`rumqttc`（→`mio`）与 `tokio` 在 wasm 下均不可用，必须设为 **optional 依赖**并仅随 `backend-rumqtt` 启用；`backend-rustmqtt` 拉取 `rust-mqtt`+（wasm 下）`web-sys`/`js-sys`/`wasm-bindgen-futures`，原生拉 `embedded-io-adapters`。
7. **测试矩阵**：①`core` 单测/集成对 `MqttClient` 行为断言（broker 不在则 `SKIP`，沿用现有探测）；②feature 矩阵：`--features backend-rumqtt`（行为等价基准）与 `--features backend-rustmqtt`（原生）各跑一遍；③wasm 冒烟：`--no-default-features --features backend-rustmqtt` + `wasm32-unknown-unknown` 至少**编译过**（连接测试延后到 M4）。
8. **tokio 在 wasm 不可用**：现 `notice-mqtt` 无条件依赖 workspace `tokio`（`rt-multi-thread`+`net`+`sync`+`time`）并用进程级 Runtime；wasm 下这些均不可用。`backend-rumqtt`（原生）保留 tokio 依赖，`backend-rustmqtt` 的 wasm 分支必须**不带 tokio**，actor 用 `wasm_bindgen_futures::spawn_local` + `web_sys` 定时/通道替代。

## 7. 实施建议（分阶段）

- **Phase 1（低风险、行为等价、可先行合并）**：引入 `trait MqttBackend` + `SelectedBackend`（`#[cfg]` 默认 `backend-rumqtt`）+ `RumqttBackend`（把现有 rumqttc 逻辑原样迁入）+ 门面委托。**对外行为不变**，`core` 测试全绿即视为等价。`backend-rustmqtt` 分支先 `unimplemented!()` 或未启用。注意 `lib.rs` 测试模块内约 ~25 处直接构造 `Inner`/`dummy_client()` 的用例需随重构同步调整（避免误判工作量）。
- **Phase 2（能力落地）**：实现 `RustmqttBackend`（actor 骨架）+ 原生/ wasm transport 适配；核实 keepalive 与 `Network(NotConnected)`；用 `--no-default-features --features backend-rustmqtt` 编译并跑通现有测试（原生）；wasm 目标仅编译冒烟（连接测试留待 M4）。
- **Phase 3（可选，推进 M4）**：把 Web 端 MQTT 连接从「`mqtt.js`」切换到「rust-mqtt wasm 后端」，实现「连接也在 WASM」的纯 Rust 跨端形态。

> 备注：本 spec 只定义结构与边界；Phase 1/2 的对外语义等价性以 `core` 单测 + 集成测试（含真实 broker）为准。