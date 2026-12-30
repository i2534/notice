# notice-mqtt 后端抽象（Phase 2）实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans. Steps use checkbox (`- [ ]`).

**Goal:** 实现 `RustmqttBackend`（基于 `rust-mqtt 0.5.1` 的 actor：单 `Client` 驱动 + mpsc `Cmd`），支持原生（tokio + `FromTokio(TcpStream)`）与 WASM（浏览器 WebSocket）两种 transport，并在 `backend-rustmqtt` feature 下启用；把 `rumqttc`/`tokio` 改为 **optional** 依赖（wasm 不拉取）。

**Architecture:** 复用 Phase 1 的 `trait MqttBackend` + `SelectedBackend` cfg（本阶段给 `backend-rustmqtt` 分支接上 `RustmqttBackend`）。`RustmqttBackend` 由 **actor 任务**承载：任务内持有 `rust_mqtt::Client<'_>` 与其借用 `buffer`（同生命周期），外部经 mpsc `Cmd` + oneshot 交互；任务 `poll()` 驱动订阅/发布契约 + 分发 `Publish` 到监听器。原生用 `wasm_bindgen_futures::spawn_local`(无 tokio)，原生用 tokio `spawn`。

**Tech Stack:** Rust 1.89+、`rust-mqtt 0.5.1`（默认 features `["v5","alloc","log-level-info"]`）、`embedded-io-async 0.7`、`embedded-io-adapters 0.7`(tokio-1)、`tokio`(native)、`wasm-bindgen-futures`/`web-sys`(wasm)、`futures`。

**Spec:** `docs/superpowers/specs/2026-09-08-notice-mqtt-backend-abstract-design.md`（§4.4 Renovated + §6 风险 2/3/4 的 keepalive/NotConnected/Client 生命周期）
**Builds on:** Phase 1（`feat/notice-mqtt-backend`，`trait MqttBackend` + `SelectedBackend` rumqtt 分支已成）。

## Global Constraints

- Phase 2 只实现 `RustmqttBackend` + 原生/wasm transport + 依赖门控；**不改** `MqttClient` 公开 API / `MqttBackend` trait 签名 / 既有 rumqtt 路径（`RumqttBackend` 不动）。
- `rumqttc`/`tokio` 改为 **optional 依赖**（`backend-rumqtt` 启用）；`backend-rustmqtt` 启用 `rust-mqtt` + 原生 `embedded-io-adapters`(tokio-1) / wasm `web-sys`/`js-sys`/`wasm-bindgen-futures`。
- **`--all-features` 不支持**（`SelectedBackend` 互斥）；CI/常规用 `--no-default-features --features backend-rustmqtt` 或默认 `backend-rumqtt`。
- actor 任务：native 用 `tokio::spawn`（future 需 Send）；wasm 用 `wasm_bindgen_futures::spawn_local`（无需 Send）。`Client`+`buffer` 同生命周期置于任务内，`!Send`(wasm `web_sys::WebSocket`) 留在任务内部。
- 原生测试：`cargo test -p notice-mqtt --no-default-features --features backend-rustmqtt` 全绿（复用现有集成测试，行为等价）；wasm：`wasm32-unknown-unknown` **编译冒烟**（`cargo build -p notice-mqtt --no-default-features --features backend-rustmqtt --target wasm32-unknown-unknown`）。
- `Network(NotConnected)` **即真断连（EOF=UnexpectedEOF，rust-mqtt 0.5.1 源码核实）**，应视为重连触发；重连基于连接丢失（含 NotConnected/IO 错误/keepalive 超时）。
- 命令主要在 `core/` 下；broker 冒烟用 `cd /home/lan/workspace/rust/simple-notice/server && go run .`。
- **lib.rs 测试门控**：lib.rs `#[cfg(test)] mod tests` 中依赖 `Inner`/`RumqttBackend`/rumqttc 的用例（`inner_with_gen`/`dummy_client`/`publish_options_*` 等）必须 `#[cfg(all(feature="backend-rumqtt", not(target_arch="wasm32")))]` 门控——否则 `--no-default-features --features backend-rustmqtt` 下这些 rumqtt 专有测试无法编译；公共接口测试（`tests/mqtt_integration.rs`，走 `MqttClient` 门面）对两后端都生效。
- **dev-dependencies 门控**：`[dev-dependencies]` 的 `tokio`/`embedded-io-adapters` 等同样按 feature/target 门控（rumqtt 后端原生测试需要；rustmqtt 后端原生需要 `tokio`+`embedded-io-adapters`；均不进入 wasm）。

---

## 文件结构与职责

```
core/notice-mqtt/
├── Cargo.toml            # features: backend-rumqtt=["dep:rumqttc","dep:tokio",...], backend-rustmqtt=["dep:rust-mqtt", ...]; rumqttc/tokio optional; rust-mqtt/embedded-io-* optional; wasm deps 按 target
├── src/backend/
│   ├── mod.rs            # + `#[cfg(feature="backend-rustmqtt")] pub type SelectedBackend = rustmqtt::RustmqttBackend;`
│   └── rustmqtt.rs        # 新建：`RustmqttBackend`(actor) + mpsc Cmd + 原生/wasm transport 适配
└── tests/mqtt_integration.rs  # 不动（行为等价护栏）
```

**注意**：Phase 1 的 `rumqtt.rs` 仍编译（`backend-rumqtt` 默认）；`rustmqtt.rs` 只在 `backend-rustmqtt` 下编译。
## Task P2-1: 依赖/feature 门控（rumqttc/tokio optional + rust-mqtt/wasm 依赖）

**Files:** Modify `core/notice-mqtt/Cargo.toml`。

**Interfaces:** Consumes Phase 1 features. **Also (C5): in P2-1, gate lib.rs `#[cfg(test)]` rumqtt-specific items (Inner/RumqttBackend/dummy_client/publish_options_*, and the `use crate::backend::rumqtt::...` / `use rumqttc::...` in the test module) with `#[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]`**, else cargo test/clippy --all-targets under backend-rustmqtt fails to compile unit tests. Produces: `backend-rumqtt=["dep:rumqttc-v5-next","dep:tokio","dep:embedded-io-adapters"]`；`backend-rustmqtt=["dep:rust-mqtt","dep:embedded-io-async","dep:futures"]`；`rumqttc-v5-next`/`tokio` 转 optional；新增 optional `rust-mqtt`/`embedded-io-async`/`embedded-io-adapters`(feature tokio-1)/`futures`；wasm 关联 `web-sys`/`js-sys`/`wasm-bindgen-futures` 经 `target.'cfg(target_arch="wasm32")'.dependencies` 引入。

- [ ] **Step 1: 改 Cargo.toml**

```toml
[features]
default = ["backend-rumqtt"]
backend-rumqtt = ["dep:rumqttc-v5-next","dep:tokio","dep:embedded-io-adapters"]
backend-rustmqtt = ["dep:rust-mqtt","dep:embedded-io-async","dep:futures","dep:tokio","dep:embedded-io-adapters","dep:web-sys","dep:js-sys","dep:wasm-bindgen","dep:wasm-bindgen-futures"]

[dependencies]
notice-protocol = { path = "../notice-protocol" }
serde_json = { workspace = true }
thiserror = { workspace = true }
rumqttc-v5-next = { workspace = true, optional = true }
tokio = { workspace = true, optional = true }
rust-mqtt = { version = "0.5.1", optional = true }
embedded-io-async = { version = "0.7", optional = true }
embedded-io-adapters = { version = "0.7", features = ["tokio-1"], optional = true }
futures = { version = "0.3", optional = true }

[target.'cfg(target_arch = "wasm32")'.dependencies]
web-sys = { version = "0.3", features = ["WebSocket","BinaryType","MessageEvent","CloseEvent","ErrorEvent","console"], optional = true }
js-sys = { version = "0.3", optional = true }
wasm-bindgen-futures = { version = "0.4", optional = true }
wasm-bindgen = { version = "0.2", optional = true }
```
依赖门控：`tokio`/`embedded-io-adapters` 放 `[target.'cfg(not(target_arch = "wasm32"))'.dependencies]`（仅原生，被 backend-rumqtt 与 backend-rustmqtt 的 dep: 启用）；`web-sys`/`js-sys`/`wasm-bindgen`/`wasm-bindgen-futures` 放 `[target.'cfg(target_arch = "wasm32")'.dependencies]`（仅 wasm，被 backend-rustmqtt 启用）。`rumqtt.rs` 顶部加 `#![cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]`，否则 optional 依赖在后端/目标不匹配时不可见。

- [ ] **Step 2: 门控 lib.rs 的 tokio RUNTIME——在 P2-1 同时改 lib.rs**：给 `static RUNTIME` 与 `fn runtime()` 加 `#[cfg(not(target_arch = "wasm32"))]`（lib.rs:25-29），否则 wasm（及任一不启用 tokio 的组合）下 `tokio::runtime::Runtime` 无法解析（C3）。`rumqtt.rs` 顶部加 `#![cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]`。
```bash
cd core && cargo build -p notice-mqtt                      # default=backend-rumqtt: RumqttBackend 编过，rustmqtt 分支无
cargo build -p notice-mqtt --no-default-features --features backend-rustmqtt   # 需 rustmqtt.rs 存在（P2-2 提供空模块占位，本步骤先允许它编译失败属预期，P2-2 补齐）
```

- [ ] **Step 3: Commit**
```bash
git add core/notice-mqtt/Cargo.toml core/notice-mqtt/src/backend/rumqtt.rs core/notice-mqtt/src/lib.rs
git commit -m "chore(notice-mqtt): rumqttc/tokio 转 optional；新增 backend-rustmqtt 与 rust-mqtt/wasm 依赖"
```

## Task P2-2: RustmqttBackend actor 骨架（Cmd 通道 + 单任务持 Client/buffer）

**Files:** Create `core/notice-mqtt/src/backend/rustmqtt.rs`；Modify `core/notice-mqtt/src/backend/mod.rs`（加 `backend-rustmqtt` 分支的 `SelectedBackend`）。

**Interfaces:** Consumes `MqttBackend`/`MqttConfig`/`MqttError`/`ConnectionState`/`MqttEventListener`/`runtime()`(native)。Produces `pub struct RustmqttBackend { cmd_tx, state, session_present, listener }`（actor handler）；`Cmd` 枚举；`impl MqttBackend for RustmqttBackend`。

- [ ] **Step 1: 定义 Cmd 与 actor 载体**

```rust
// backend/rustmqtt.rs
use std::sync::Arc; use std::sync::atomic::{AtomicBool, Ordering}; use std::sync::Mutex;
use futures::channel::{mpsc, oneshot};
use crate::{ConnectionState, MqttError, MqttEventListener, MqttConfig};
use crate::backend::MqttBackend;

pub enum Cmd {
    Connect { tx: oneshot::Sender<Result<(), MqttError>> },
    Disconnect { tx: oneshot::Sender<Result<(), MqttError>> },
    Publish { topic: String, payload: Vec<u8>, tx: oneshot::Sender<Result<(), MqttError>> },
    Probe { tx: oneshot::Sender<bool> },
    ForceReconnect { tx: oneshot::Sender<Result<(), MqttError>> },
}

#[derive(Clone)]
pub struct RustmqttBackend {
    cmd_tx: mpsc::UnboundedSender<Cmd>,
    state: Arc<Mutex<ConnectionState>>,
    session_present: Arc<AtomicBool>,
    listener: Arc<Mutex<Option<Arc<dyn MqttEventListener>>>>,
}

impl RustmqttBackend {
    pub fn new(cfg: MqttConfig) -> Self {
        let (cmd_tx, cmd_rx) = mpsc::channel(64);   // I6: 有界通道（spec §4.4 需背压；send 失败映射 Err）
        // 原生：crate::runtime().spawn(actor::run(...));   // I8: 用内核进程级 runtime（new() 为同步函数、任意线程可调，tokio::spawn 会因无 runtime 上下文 panic）；wasm: wasm_bindgen_futures::spawn_local(...)。I7: actor 常驻，Disconnect 仅 abort 连接+置 Disconnected+允许同 actor 重连（不销毁 actor，否则 disconnect→connect 集成测试在二次 connect 处 Err/panic）。
        // P2-3 填 actor 主体。此处先返回占位（actor 未启动则 Cmd 直接失败返回 Err）。
        // act 先存起 (详见 P2-3)；本步仅让 RustmqttBackend::new + MqttBackend impl 编译通过。
        unimplemented!("P2-3 实现 actor 启动")
    }
}
```
注：`MqttBackend` 8 方法在 `impl MqttBackend for RustmqttBackend` 中先委托 `cmd_tx.unbounded_send(Cmd::X { tx })` + `oneshot.await`，具体在 P2-3 给出。

- [ ] **Step 2: 在 mod.rs 加 rusmqqtt 分支**

```rust
#[cfg(feature = "backend-rustmqtt")]
pub type SelectedBackend = rustmqtt::RustmqttBackend;
```

- [ ] **Step 3: 编译（占位允许 unimplemented!()，仅编译）**
```bash
cd core && cargo build -p notice-mqtt --no-default-features --features backend-rustmqtt
```
Expected: 编译通过（`unimplemented!()` 在编译期合法，运行期才 panic；P2-3 替换为真实实现）。

- [ ] **Step 4: Commit**
```bash
git add core/notice-mqtt/src/backend/rustmqtt.rs core/notice-mqtt/src/backend/mod.rs
git commit -m "feat(notice-mqtt): RustmqttBackend actor 骨架（Cmd 通道）+ SelectedBackend rustmqtt 分支"
```

## Task P2-4: 重连（abort→重建 transport→connect）+ keepalive + Network(NotConnected) 界定

**Files:** Modify `core/notice-mqtt/src/backend/rustmqtt.rs`。

- [ ] **Step 1: 重连**：`poll()` 返回任何网络错误（**含 `Network(NotConnected)`=EOF**，见 Step 3）时，actor 进入重连：`client.abort().await` → 重建 transport → `client.connect(...)`；复用现有指数退避 + 抖动（参考 rumqtt.rs 的 `Reconnecting{attempt}`）。 `session_present` 取自新 connect 的 `Info`，决定是否重订阅。

- [ ] **Step 2: keepalive**：在 actor 循环按 `cfg.keep_alive` 周期调用 `client.ping().await`（rust-mqtt 是否自动 ping 需实测；若自动则跳过）。

- [ ] **Step 3: 界定 Network(NotConnected)（实测确认 = 真断连）**：rust-mqtt 0.5.1 源码 `Error::Network(ErrorKind::NotConnected)` 仅由 `RxError::UnexpectedEOF`（read 返回 0 字节）映射而来——**NotConnected == EOF == 对端断开连接**，健康连接上 poll() 会阻塞(Pending)，不会吐 NotConnected。故**NotConnected 及任何 Network(IO) 错误都应视为真断连** → `abort()`→重建→`connect()`；spec §6-2 的"空闲信号"假设与 0.5.1 源码不符（recorded as spec correction）。

- [ ] **Step 4: Commit**
```bash
git add core/notice-mqtt/src/backend/rustmqtt.rs
git commit -m "feat(notice-mqtt): RustmqttBackend 重连/keepalive/NotConnected 界定"
```

## Task P2-5: WASM transport（浏览器 WebSocket → embedded_io_async）+ spawn_local

**Files:** Create `core/notice-mqtt/src/backend/ws_transport.rs`；Modify `core/notice-mqtt/src/backend/rustmqtt.rs`。

**Interfaces:** `pub struct WsTransport` 实现 `embedded_io_async::{ErrorType, Read, Write}`（`web_sys::WebSocket`，子协议 `mqtt`，binaryType=ArrayBuffer，`mpsc` 收帧 + `send_with_u8_array` 发帧；参考 spec §5 已实测的 WebSocket 适配方案）。

- [ ] **Step 1: 写 WsTransport**：按 spec §5（已实测）的 `web_sys::WebSocket` → `embedded_io_async` 适配器，`connect(url)` 经 oneshot 等 onopen，`read` 收帧、`write` 发帧，`Error=WsErr`。事件 closure 需持有（`ClosureBundle`），`!Send` 状态留在任务内。

- [ ] **Step 2: actor 在 wasm 用 WsTransport + spawn_local**：`#[cfg(target_arch="wasm32")]` 分支用 `ws_transport::WsTransport::connect(url).await` 作为 transport，`wasm_bindgen_futures::spawn_local(actor::run(...))` 启动；原生用 `FromTokio` + `tokio::spawn`。

- [ ] **Step 3: 编译冒烟（wasm 目标）**
```bash
cd core && cargo build -p notice-mqtt --no-default-features --features backend-rustmqtt --target wasm32-unknown-unknown
```
Expected: 编译通过（不需 `mio`/tokio；连接测试留待 Phase 3/M4）。

- [ ] **Step 4: Commit**
```bash
git add core/notice-mqtt/src/backend/ws_transport.rs core/notice-mqtt/src/backend/rustmqtt.rs
git commit -m "feat(notice-mqtt): WASM WebSocket transport + spawn_local 分支"
```

## Task P2-6: 测试矩阵 + 终验

**Files:** （无新增；仅验证 + 清理）

- [ ] **Step 1: 两条后端各自全绿**
```bash
cd core && cargo test -p notice-mqtt                                  # 默认 backend-rumqtt（行为等价基准）
cargo test -p notice-mqtt --no-default-features --features backend-rustmqtt   # rustmqtt 原生后端
cargo build -p notice-mqtt --no-default-features --features backend-rustmqtt --target wasm32-unknown-unknown   # wasm 编译冒烟
```
Expected: 三条均成功；集成测试在 broker 存在时真连（`cd server && go run .` 先起 broker）。

- [ ] **Step 2: 复核 MqttClient 公开 API 不变 + CI 门禁**
```bash
cd core && cargo clippy -p notice-mqtt --all-targets -- -D warnings                            # 默认后端
cargo clippy -p notice-mqtt --no-default-features --features backend-rustmqtt --all-targets -- -D warnings
```
Expected: 均 exit 0（`async_fn_in_trait` 已在 trait 加 allow）。

- [ ] **Step 3: Commit（若有清理）**
```bash
git add -A core/notice-mqtt; git commit -m "chore(notice-mqtt): Phase2 收尾（两后端矩阵+wasm 冒烟+clippy 门禁）"
```

---

## 实施顺序 / 依赖 & 可测试性

- P2-1 → 2 → 3 → 4 → 5 → 6 顺序（P2-3 依赖 P2-2 actor；P2-5 依赖 P2-3 的 transport 对接）。
- 每步保持 `cargo build/test -p notice-mqtt --no-default-features --features backend-rustmqtt`（原生）或默认后端可编译；P2-6 全矩阵。
- 行为等价以现有 `core` 单测 + `tests/mqtt_integration.rs`（broker 必做）为护栏。

## Task P2-3: actor 主体——transport 构建 + connect/订阅/发布契约 + session_present + poll 分发

**Files:** Modify `core/notice-mqtt/src/backend/rustmqtt.rs`。

**Interfaces:** Consumes `Cmd`/`RustmqttBackend`/`run(...)` 签名(P2-2)。Produces `impl MqttBackend for RustmqttBackend`（8 方法经 cmd_tx+oneshot）；actor `run()`（持 `rust_mqtt::Client`+`buffer`，select cmd_rx 与 client.poll）。

- [ ] **Step 1: 8 个 trait 方法——cmd_tx 委托 + oneshot 回执**

```rust
impl MqttBackend for RustmqttBackend {
    fn set_listener(&self, l: Arc<dyn MqttEventListener>) { *self.listener.lock().unwrap() = Some(l); }
    async fn connect(&self) -> Result<(), MqttError> {
        let (tx, rx) = futures::channel::oneshot::channel();
        self.cmd_tx.unbounded_send(Cmd::Connect { tx }).map_err(|_| MqttError::Connect)?;
        rx.await.map_err(|_| MqttError::Connect)?
    }
    // disconnect / publish(topic:&str,payload:Vec<u8>) / probe_alive() -> bool / force_reconnect 同构：send Cmd + await oneshot
    fn state(&self) -> ConnectionState { *self.state.lock().unwrap() }
    fn session_resumed(&self) -> bool { self.session_present.load(Ordering::SeqCst) }
}
```

- [ ] **Step 2: actor `run()`——transport 构建 + connect + 订阅 + poll 事件分发**

```rust
pub(crate) async fn run(
    cfg: MqttConfig,
    mut cmd_rx: mpsc::UnboundedReceiver<Cmd>,
    state: Arc<Mutex<ConnectionState>>,
    session_present: Arc<AtomicBool>,
    listener: Arc<Mutex<Option<Arc<dyn MqttEventListener>>>>,
) {
    let mut buffer = rust_mqtt::buffer::AllocBuffer;
    let mut client = rust_mqtt::client::Client::<'_, _, _, 1, 1, 1, 1>::new(&mut buffer);
    // ⚠️ rust_mqtt::Client 按 transport 具体类型单态化：原生 N=FromTokio<TcpStream>、wasm N=WsTransport，是【不同 Client 类型】。
    loop {
        //       -> 非恢复会话才 subscribe -> oneshot 回 Ok；poll 收 Event::{Suback,Puback,Publish} 分发/应答契约
        //       -> 非恢复会话才 subscribe -> oneshot 回 Ok；poll 收 Event::{Suback,Puback,Publish} 分发/应答契约
        // I4 design note: 单循环交替——cmd_rx 带超时 + 单次 client.poll() + 按 pid 挂起契约表；契约等待期间仍分发 Event::Publish 到 listener（避免等待契约时饿死入站消息/排队 Cmd）。
        break; // P2-3 Step3 替换为真实 select+connect 流程
    }
}
```
> 说明：本步先把「connect 完整实现（transport→connect→session_present→按需订阅→回 oneshot）+ poll 分发 Publish 到 listener」落地；重连/keepalive 在 P2-4，wasm transport 在 P2-5。

- [ ] **Step 3: connect 完整实现（原生 transport）**

```rust
let stream = tokio::net::TcpStream::connect((cfg.host.as_str(), cfg.port)).await.map_err(|_| MqttError::Connect)?;
let t = embedded_io_adapters::tokio_1::FromTokio::new(stream);
let opts = rust_mqtt::client::options::ConnectOptions::new()
    .session_expiry_interval(rust_mqtt::config::SessionExpiryInterval::Seconds(60))
    .keep_alive(if cfg.keep_alive == 0 { rust_mqtt::config::KeepAlive::Infinite } else { rust_mqtt::config::KeepAlive::Seconds(std::num::NonZero::new(cfg.keep_alive).unwrap()) })
    .user_name(rust_mqtt::types::MqttString::try_from(cfg.token.as_str()).unwrap());
let info = client.connect(t, &opts, Some(rust_mqtt::types::MqttString::try_from(client_id).unwrap())).await
    .map_err(|_| MqttError::Connect)?;
*state.lock().unwrap() = ConnectionState::Connected;
session_present.store(info.session_present, Ordering::SeqCst);
if !info.session_present {
    let filter = rust_mqtt::types::TopicFilter::new(rust_mqtt::types::MqttString::try_from(cfg.subscribe_topic.clone()).unwrap()).unwrap();
    client.subscribe(filter.as_borrowed(), rust_mqtt::client::options::SubscriptionOptions::new().at_least_once()).await;
}
tx.send(Ok(()));
```

- [ ] **Step 4: publish 契约（手动 poll 关联 PubAck）**

```rust
let topic = rust_mqtt::types::TopicName::new(rust_mqtt::types::MqttString::try_from(topic).unwrap()).unwrap();
let pid = client.publish(&rust_mqtt::client::options::PublicationOptions::new(
        rust_mqtt::client::options::TopicReference::Name(topic.as_borrowed())).at_least_once(), rust_mqtt::Bytes::Owned(payload.into_boxed_slice())).await
    .map_err(|_| MqttError::Publish)?;
// 然后 poll 到 Event::PublishAcknowledged { packet_identifier: pid }（rust-mqtt 事件变体为 PublishAcknowledged(Puback{..})），或超时(PROBE_TIMEOUT) -> Ok；pid=None(QoS0) 直接 Ok
```

- [ ] **Step 5: 编译 + 原生后端测试**
```bash
cd core && cargo test -p notice-mqtt --no-default-features --features backend-rustmqtt
```
Expected: 编译过、单测+集成（broker 存在则真连）全绿；行为与 rumqtt 后端等价。

- [ ] **Step 6: Commit**
```bash
git add core/notice-mqtt/src/backend/rustmqtt.rs
git commit -m "feat(notice-mqtt): RustmqttBackend actor connect/订阅/发布/poll 契约（原生 transport）"
```