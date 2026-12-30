# notice-mqtt 后端抽象（Phase 1）实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans. Steps use checkbox (`- [ ]`).

**Goal:** 把 `notice-mqtt` 的 MQTT 传输层抽象为 `trait MqttBackend` + 门面 `MqttClient`（委托），并把现有 rumqttc 逻辑迁入 `RumqttBackend`；**行为等价、对外接口不变、`core` 测试全绿**。

**Architecture:** 新增 `src/backend/mod.rs`（trait + `SelectedBackend` cfg 别名）+ `src/backend/rumqtt.rs`（`RumqttBackend` 包裹现有 `Inner` 状态机，含全部 MQTT 方法体）。`lib.rs` 保留对外类型 + notice 专属逻辑（validate/encode/JSON），`MqttClient` 变薄委托 `Arc<SelectedBackend>`。K2=编译期 feature（`backend-rumqtt` 默认）。**无 `async_trait`、无 `dyn`。**

**Tech Stack:** Rust 1.89+、`rumqttc-v5-next 0.34.0`、`tokio`、`thiserror`、`serde_json`；测试 `cargo test`（含 `tests/mqtt_integration.rs`）。

**Spec:** `docs/superpowers/specs/2026-09-08-notice-mqtt-backend-abstract-design.md`

## Global Constraints

- 本计划只做 **Phase 1**（trait + 门面 + `RumqttBackend` 等价迁移）；Phase 2（`RustmqttBackend` actor）/Phase 3（M4）另立计划。
- **对外接口不变**：`MqttClient`/`MqttConfig`/`MqttEventListener`/`ConnectionState`/`MqttError` 公开签名保持现状；`notice-ffi`、`client/cli` 只依赖公开 API，接口不变即无需改动。
- `MqttClient` 继续 `#[derive(Clone)]`（内部 `Arc<SelectedBackend>`）。
- **无 `async_trait`**、**不 `dyn`**；trait `pub trait MqttBackend: Send + Sync`（与 spec 代码块一致；`Send+Sync` 是 `Arc<SelectedBackend>` 跨线程共享所需）。
- 本阶段 `rumqttc`/`tokio` **保持现有非 optional 依赖**（spec 的 optional 化 + wasm 门控属 Phase 2；原因：Phase 1 仅原生、`backend-rustmqtt` 未启用、rumqttc 本就编不了 wasm，引入 optional 化只增无谓 churn）。
- **`--all-features` 不支持**：`SelectedBackend` 的 rumqtt 分支要求 `not(feature=backend-rustmqtt)`，`--all-features` 会无 `SelectedBackend` 编译失败；只支持互斥单选（默认 `backend-rumqtt`，或 `--no-default-features --features backend-rustmqtt` 留给 Phase 2）。
- 命令在 `core/` 下执行：`cargo build/test -p notice-mqtt`；验证阶段 `cargo test --workspace`。

---

## 文件结构与职责

```
core/notice-mqtt/
├── Cargo.toml            # +[features] default=[backend-rumqtt]; backend-rumqtt=[]; backend-rustmqtt=[]
├── src/
│   ├── lib.rs            # 对外类型(MqttConfig/ConnectionState/MqttError/MqttEventListener/MqttClient)+notice 专属逻辑
│   └── backend/
│       ├── mod.rs        # pub trait MqttBackend + pub mod rumqtt + SelectedBackend(#[cfg] 互斥)
│       └── rumqtt.rs     # Inner(moved)+pub(crate)字段 + publish_options + RumqttBackend{inner:Arc<Inner>}+impl MqttBackend
└── tests/mqtt_integration.rs  # 不动（对外行为断言=等价护栏）
```

- `backend/rumqtt.rs` 需从 `lib.rs` 访问的项**全部提为 `pub(crate)`**：`make_client_id`、`runtime()`、`RUNTIME`、`PROBE_TOPIC`/`PROBE_TIMEOUT`/`DISCONNECT_TIMEOUT`、`Inner` 全部字段、`publish_options`。

**注意：Phase 1 的「移动 Inner + 改门面 + 修测试」是强耦合重构**，无法拆成「各自可单独编译」的多个任务（移走 `Inner` 会立即断 `MqttClient::new` 与测试模块），故**合并为单个原子任务（Task 2）**。
## Task 1: 加 feature + backend 模块骨架（trait + SelectedBackend）

**Files:** Modify `core/notice-mqtt/Cargo.toml`；Create `core/notice-mqtt/src/backend/mod.rs`；Create `core/notice-mqtt/src/backend/rumqtt.rs`（仅`pub struct` 占位，不 impl 任何 trait）；Modify `core/notice-mqtt/src/lib.rs`（顶部 `pub mod backend;`）。

**Interfaces:** Produces `pub trait MqttBackend: Send + Sync`（`set_listener`/`connect`/`disconnect`/`publish(topic:&str,payload:Vec<u8>)`/`probe_alive`/`force_reconnect`/`state`/`session_resumed`）；`SelectedBackend = rumqtt::RumqttBackend`；`pub mod backend`。

- [ ] **Step 1: `core/notice-mqtt/Cargo.toml` 加 feature**

```toml
[features]
default = [backend-rumqtt]
backend-rumqtt = []
backend-rustmqtt = []
```

- [ ] **Step 2: 建 `backend/mod.rs`**

```rust
pub mod rumqtt;
#[cfg(feature = "backend-rustmqtt")]
pub mod rustmqtt;

use std::sync::Arc;
use crate::{ConnectionState, MqttError, MqttEventListener};

pub trait MqttBackend: Send + Sync {
    fn set_listener(&self, l: Arc<dyn MqttEventListener>);
    async fn connect(&self) -> Result<(), MqttError>;
    async fn disconnect(&self) -> Result<(), MqttError>;
    async fn publish(&self, topic: &str, payload: Vec<u8>) -> Result<(), MqttError>;
    async fn probe_alive(&self) -> bool;
    async fn force_reconnect(&self) -> Result<(), MqttError>;
    fn state(&self) -> ConnectionState;
    fn session_resumed(&self) -> bool;
}

// 互斥条件：rumqtt 分支要求 not(feature=backend-rustmqtt)，避免 --all-features 重复定义（该模式不支持）。
#[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32"), not(feature = "backend-rustmqtt")))]
pub type SelectedBackend = rumqtt::RumqttBackend;
```

- [ ] **Step 3: `lib.rs` 加 `pub mod backend;`**（顶部 `use` 之后）。

- [ ] **Step 4: 建 rumqtt.rs 占位**

```rust
//! rumqttc-v5-next 后端。Task 2 迁入 Inner/方法体并实现 MqttBackend。
pub struct RumqttBackend;   // 仅占位（pub，无字段→无 dead_code 告警；Task 2 填充）
```

- [ ] **Step 5: 编译验证**
Run: `cd core && cargo build -p notice-mqtt`
Expected: 通过（`RumqttBackend` 为 pub 空 struct，无 dead_code 告警）。

- [ ] **Step 6: Commit**

```bash
git add core/notice-mqtt/Cargo.toml core/notice-mqtt/src/backend/mod.rs core/notice-mqtt/src/backend/rumqtt.rs core/notice-mqtt/src/lib.rs
git commit -m "feat(notice-mqtt): 后端抽象骨架——MqttBackend trait + SelectedBackend cfg 分支"
```
## Task 2: 原子重构——移动 Inner→RumqttBackend + 门面切 Arc<SelectedBackend> + 修测试

**Files:** Modify `core/notice-mqtt/src/lib.rs`；Create `core/notice-mqtt/src/backend/rumqtt.rs`（填充）。**本任务为一次性原子改动，结束时 `cargo test -p notice-mqtt` 必须全绿**（中间不提交半成品）。

**Interfaces:** Consumes `MqttBackend`（Task 1）、`MqttConfig`/`ConnectionState`/`MqttError`/`MqttEventListener`/`make_client_id`/`runtime`/`PROBE_*`（lib.rs，需提为 `pub(crate)`）。Produces `RumqttBackend { pub(crate) inner: Arc<Inner> }`、`RumqttBackend::new(cfg)`、`impl MqttBackend for RumqttBackend`、`MqttClient { inner: Arc<backend::SelectedBackend> }`（`#[derive(Clone)]`，公开方法薄委托，`publish` 保留 notice 逻辑）。

- [ ] **Step 1: 提权 `pub(crate)`**
lib.rs 中把 `make_client_id`、`fn runtime()`、`static RUNTIME`、`PROBE_TOPIC`/`PROBE_TIMEOUT`/`DISCONNECT_TIMEOUT` 改为 `pub(crate)`；并把 `struct Inner` 的**结构体可见性**与其**全部 8 个字段**（`cfg`/`client`/`state`/`listener`/`spawned`/`shutdown`/`loop_gen`/`session_present`）都改为 `pub(crate)`（`Inner` 被 rumqtt.rs 与 lib.rs 测试模块跨模块引用）。

- [ ] **Step 2: 把 `Inner`/`impl Inner`/`publish_options` 移到 `backend/rumqtt.rs`**
lib.rs 的 `struct Inner{..}`（109-118）`impl Inner`（120-159）`fn publish_options`（163-165）整块移到 `backend/rumqtt.rs`。移后：① 在 rumqtt.rs 为 `Inner` 补 `pub(crate) fn new(cfg: MqttConfig) -> Self`（把原 `MqttClient::new` 里内联的 `Inner{..}` 收进该构造器）；② `publish_options` 与 `Inner` 均 `pub(crate)`；③ 把 rumqtt 相关 `use`（`AsyncClient*/Broker/MqttOptions/Event/Packet/PublishOptions/QoS/SessionMode`）一并移到 rumqtt.rs。

- [ ] **Step 3: 定义 `RumqttBackend` 并实现 `MqttBackend`（迁入原 `impl MqttClient` 的 8 个方法体）**

```rust
pub struct RumqttBackend { pub(crate) inner: Arc<Inner> }
impl RumqttBackend {
    pub fn new(cfg: MqttConfig) -> Self { Self { inner: Arc::new(Inner::new(cfg)) } }
}
impl MqttBackend for RumqttBackend {
    fn set_listener(&self, l: Arc<dyn crate::MqttEventListener>) { /* 迁移：原 impl MqttClient::set_listener（lib.rs 189） */ }
    async fn connect(&self) -> Result<(), MqttError> { /* 迁移：原 impl MqttClient::connect 完整方法体（lib.rs 197） */ }
    async fn disconnect(&self) -> Result<(), MqttError> { /* 迁移：原 impl MqttClient::disconnect 完整方法体（lib.rs 363） */ }
    async fn publish(&self, topic: &str, payload: Vec<u8>) -> Result<(), MqttError> {
        let c = self.inner.client.lock().unwrap().clone().ok_or(MqttError::NotConnected)?;
        let opts = publish_options(self.inner.session_present.load(Ordering::SeqCst));
        c.publish(topic, payload, opts).await.map_err(|_| MqttError::Publish)
    }
    async fn probe_alive(&self) -> bool { /* 迁移：原 impl MqttClient::probe_alive 完整方法体（lib.rs 413） */ }
    async fn force_reconnect(&self) -> Result<(), MqttError> { /* 迁移：原 impl MqttClient::force_reconnect（lib.rs 434） */ }
    fn state(&self) -> ConnectionState { *self.inner.state.lock().unwrap() }
    fn session_resumed(&self) -> bool { self.inner.session_present.load(Ordering::SeqCst) }
}
// rumqtt.rs 内 use crate::{make_client_id, runtime, MqttConfig, ConnectionState, MqttError, MqttEventListener, PROBE_TOPIC, PROBE_TIMEOUT, DISCONNECT_TIMEOUT};
```

- [ ] **Step 4: lib.rs 的 `MqttClient` 改薄委托**

```rust
use crate::backend::MqttBackend;   // 让 self.inner.connect() 等 trait 方法可解析
#[derive(Clone)]
pub struct MqttClient { inner: Arc<backend::SelectedBackend> }
impl MqttClient {
    pub fn new(cfg: MqttConfig) -> Self { Self { inner: Arc::new(backend::SelectedBackend::new(cfg)) } }
    pub fn set_listener(&self, l: Arc<dyn MqttEventListener>) { self.inner.set_listener(l); }
    pub async fn connect(&self) -> Result<(), MqttError> { self.inner.connect().await }
    pub async fn disconnect(&self) -> Result<(), MqttError> { self.inner.disconnect().await }
    pub fn state(&self) -> ConnectionState { self.inner.state() }
    pub fn session_resumed(&self) -> bool { self.inner.session_resumed() }
    pub async fn probe_alive(&self) -> bool { self.inner.probe_alive().await }
    pub async fn force_reconnect(&self) -> Result<(), MqttError> { self.inner.force_reconnect().await }
    pub async fn publish(&self, topic: &str, content: String) -> Result<(), MqttError> {
        validate_publish_topic(topic).map_err(|_| MqttError::Publish)?;
        let (payload, encoding) = encode_content(&content, DEFAULT_GZIP_MIN_CHARS);
        let mut body = NoticeMessage::new(payload); body.content_encoding = encoding;
        let json = serde_json::to_string(&body).map_err(|_| MqttError::Publish)?;
        self.inner.publish(topic, json.into_bytes()).await
    }
}
```
同时**删除** lib.rs 里已移走的 `Inner`/`impl Inner`/`publish_options` 及相关 rumqttc `use`（`SessionMode`/`PublishOptions`/`QoS`/`AsyncClientBuilder` 等一并移除，仅保留 lib.rs 仍用到的——如 `Arc`/`Mutex`/`AtomicBool` 等）。

- [ ] **Step 5: 修测试模块（`#[cfg(test)] mod tests`）**
① 顶部补 `use crate::backend::rumqtt::{Inner, RumqttBackend, publish_options};` 与 `use rumqttc::{AsyncClientBuilder, Broker, MqttOptions};`（`dummy_client` 仍用 `AsyncClientBuilder`）。② `inner_with_gen` 直构 `Inner{ .. }`（字段现已 `pub(crate)`，补齐全部字段）。③ `let c = MqttClient { inner: inner.clone() }` 改为 `MqttClient { inner: Arc::new(RumqttBackend { inner }) }`（三处）。④ `c.inner.spawned` 改为 `c.inner.inner.spawned`（两层 Arc）。⑤ `publish_options_resume_qos0_fresh_qos1` 断言改调 `crate::backend::rumqtt::publish_options`。

- [ ] **Step 6: 测试**
Run: `cd core && cargo test -p notice-mqtt`（含 `tests/mqtt_integration.rs`）
Expected: 全绿（行为等价）。若单测编译报 `use super::*` 缺项，按 Step 5 补导入。

- [ ] **Step 7: Commit**

```bash
git add core/notice-mqtt/src/lib.rs core/notice-mqtt/src/backend/rumqtt.rs
git commit -m "refactor(notice-mqtt): 原子迁移 Inner→RumqttBackend，门面委托 Arc<SelectedBackend>，修复相关单测"
```
## Task 3: 全量验证 + 行为等价（broker 冒烟必做）

**Files:** （无新增；仅验证 + 清理）

**Interfaces:** (核对 Phase 1 交付标准)

- [ ] **Step 1: workspace 全量测试**
Run: `cd core && cargo test --workspace`
Expected: 全绿（`notice-mqtt`/`notice-ffi`/`notice-web` 及依赖方编过；`notice-ffi` 依赖 `notice-mqtt` 对外接口不变，故无需改）。

- [ ] **Step 2: broker 冒烟——必做（不能静默通过）**
集成测试在 broker 缺席时 `eprintln SKIP; return`（静默 PASS，非 ignore），因此**必须显式起 broker 再跑**，避免「全绿」实为跳过。

```bash
cd /home/lan/workspace/rust/simple-notice/server && go run . &   # 起 broker（TCP:9091，config.yaml）
sleep 2
cd /home/lan/workspace/rust/simple-notice/core && cargo test -p notice-mqtt --test mqtt_integration -- --nocapture
```

Expected: 输出含 `connect_subscribe_publish_roundtrip` 通过（且无 `SKIP:` 提示）。若 broker 已是另一路径，可用 `NOTICE_TEST_BROKER=tcp://127.0.0.1:9091` 覆盖。
（注：测试注释里 `go/notice/server` 是旧值；实为本仓库 `simple-notice/server`。跑完 `kill %1` 关 broker。）

- [ ] **Step 3: 复核对外 API 不变**
Run: `cd core && grep -nE "pub (async )?fn |pub struct MqttClient|derive\(Clone\)" notice-mqtt/src/lib.rs`
Expected: 与方法集、`#[derive(Clone)]` 与改动前一致；`notice-ffi` 编译通过即证接口不变。

- [ ] **Step 4: Commit（若有清理或文档改动）**

```bash
git add -A core/notice-mqtt
git commit -m "chore(notice-mqtt): Phase1 行为等价收尾（workspace+broker 冒烟全绿）"
```

---

## 实施顺序 / 依赖

- Task 1 → 2 → 3 严格顺序（Task 2 依赖 Task 1 的 trait/`SelectedBackend`；Task 3 验证 Task 2 的成果）。
- Task 2 是**原子**任务：其内部步骤 Step 1-5 在同一次改动内完成，中间不提交（因为强耦合），最后以 `cargo test` 全绿收尾。

## 可测试性说明

- 本阶段是**行为等价的内部重构**，无新增对外行为，故不新增功能测试；以**现有 `core` 单测 + `tests/mqtt_integration.rs`（连接/订阅/发布/回环）作等价护栏**。
- 护栏局限：集成测试 broker 缺席会静默 SKIP，故 Task 3 的 **broker 冒烟设为必做**并以「无 SKIP 且 roundtrip 通过」为通过标准。
- Phase 2（`RustmqttBackend` actor + 原生/wasm transport）与 Phase 3（M4）另立计划。