# Notice 内核 Android 接入支撑 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 为共享内核 `core/` 补上 Android 接入所需的能力：`topic_for_publish` 纯函数、`publish` 按会话选 QoS（默认 QoS1、broker-only 恢复会话降 QoS0）、`probe_alive`、`force_reconnect`，并经 `notice-ffi` 导出给 Kotlin/各端复用。

**Architecture:** 改动落在三个 crate（`notice-protocol`/`notice-mqtt`/`notice-ffi`）。`notice-protocol` 加一个零 IO 纯函数；`notice-mqtt` 在 `Inner` 增 `session_present`（由事件循环 ConnAck 写入），`publish` 据此选 QoS，并新增 `probe_alive`（`publish_tracked` + `wait_completion_async` 等 PUBACK）与 `force_reconnect`（disconnect+connect）；`notice-ffi` 在对象上加 `probe_alive`/`force_reconnect`，并导出 3 个协议纯函数 free-fn。

**Tech Stack:** Rust 1.98、rumqttc-v5-next 0.34.0（`AllowBrokerOnly`）、tokio（进程级 Runtime，`Handle::spawn` 驱动）、ntp-ffi/uniffi（`#[final_export]`）、thiserror。

**Spec:** `docs/superpowers/specs/2026-09-04-notice-core-android-support-design.md`

## Global Constraints

- 依赖 pin：`ntp-ffi-protocol = { git=ssh://git@ksogitlab.kso.net/.../ntp-ffi.git, tag=v0.0.5 }`；`rumqttc-v5-next = "=0.34.0"`；`uniffi = "=0.31.0"`（均已在 `core/Cargo.toml`，不改）。
- `notice-protocol` 无新依赖；`notice-mqtt` 不新增依赖（用现有 tokio/rumqttc）；`notice-ffi` 不新增依赖；`CARGO_LOCK` 不变。
- FFI 宏约束：`#[final_export]` 函数参数一律 `String`（不用 `&str`）；统一经进程级 runtime 驱动（`Handle::spawn` + oneshot/timeout），**禁**在 poll 循环内 `tokio::spawn`。
- QoS：默认 `at_least_once`（QoS1）；`session_present==true` 时 `at_most_once`（QoS0）——**自动判定，非用户可配置**。
- 认证：`username = token`、不设 password（mochi 拒空 password flag）。
- 契约测试样例为**自构造报文**（参照开源行为，不复制它仓库代码）。

---

### Task 1: `notice-protocol::topic_for_publish` 纯函数 + 契约单测

**Files:**
- Modify: `core/notice-protocol/src/topic.rs`（加函数）
- Test: `core/notice-protocol/tests/contract.rs`（加契约测试）

**Interfaces:**
- Consumes: 无。
- Produces: `pub fn topic_for_publish(filter: &str) -> String`（`notice_protocol::topic_for_publish` / `notice_protocol::topic::topic_for_publish`）。语义严格对齐 Go `webhook.go:topicForPublish`：trim → 若含 `#` 取 `#` 前部分 trim、**去一个**尾斜杠、空则回退 `notice` → 若含 `+` 按 `/` 分段把 `+` 换成 `reply` 重组。

- [ ] **Step 1: 写失败契约测试**

在 `core/notice-protocol/tests/contract.rs` 顶部加 `use notice_protocol::topic_for_publish;`（若原有 `use` 块已存在则并入），文件尾部追加：

```rust
#[test]
fn contract_topic_for_publish_golden() {
    assert_eq!(topic_for_publish("notice/#"), "notice");
    assert_eq!(topic_for_publish("notice/+"), "notice/reply");
    assert_eq!(topic_for_publish("notice/alert"), "notice/alert");
    assert_eq!(topic_for_publish("notice/foo/#"), "notice/foo");
    assert_eq!(topic_for_publish("notice/foo/+"), "notice/foo/reply");
    assert_eq!(topic_for_publish("notice/alert/sub"), "notice/alert/sub"); // 无通配原样
    assert_eq!(topic_for_publish("#"), "notice");
    assert_eq!(topic_for_publish("notice//#"), "notice/"); // 只去一个尾斜杠,对齐 Go TrimSuffix
    assert_eq!(topic_for_publish("notice/foo//#"), "notice/foo/"); // 多斜杠边界
    assert_eq!(topic_for_publish("  notice/#  "), "notice");
    assert_eq!(topic_for_publish("$notice/ping"), "$notice/ping");
    assert!(validate_publish_topic(&topic_for_publish("notice/#")).is_ok());
    assert!(validate_publish_topic(&topic_for_publish("notice/+")).is_ok());
}
```

> 说明：契约测试放 `tests/contract.rs`（与其它契约用例同文件）。`notice_protocol::topic_for_publish` 与 `notice_protocol::topic::topic_for_publish` 均可（`lib.rs` 有 `pub use topic::*;`）。

- [ ] **Step 2: 运行确认失败**

Run: `cd core && cargo test -p notice-protocol --test contract contract_topic_for_publish_golden`
Expected: FAIL — `cannot find function topic_for_publish`（函数未定义）。

- [ ] **Step 3: 实现 `topic_for_publish`**

在 `core/notice-protocol/src/topic.rs`（`pub fn is_valid_subscribe_filter` 之后、`#[cfg(test)]` 之前）加：

```rust
/// 订阅过滤器 → 可发布主题(MQTT 禁止向含 #/+ 主题发布)。语义严格对齐 server webhook.go:topicForPublish。
pub fn topic_for_publish(filter: &str) -> String {
    let mut t = filter.trim().to_string();
    if let Some(i) = t.find('#') {
        // 与 Go strings.TrimSpace(topic[:i]) + strings.TrimSuffix("/") 一致:先 trim,再去【一个】尾斜杠。
        let s = t[..i].trim();
        t = s.strip_suffix('/').unwrap_or(s).to_string();
        if t.is_empty() {
            t = "notice".into();
        }
    }
    if t.contains('+') {
        t = t.split('/').map(|s| if s == "+" { "reply" } else { s }).collect::<Vec<_>>().join("/");
    }
    t
}
```

- [ ] **Step 4: 运行确认通过**

Run: `cd core && cargo test -p notice-protocol --test contract contract_topic_for_publish_golden`
Expected: PASS

- [ ] **Step 5: 全量 + clippy + commit**

```bash
cd core && cargo test -p notice-protocol && cargo clippy -p notice-protocol --all-targets -- -D warnings
git add core/notice-protocol/src/topic.rs core/notice-protocol/tests/contract.rs
git commit -m "feat(core): notice-protocol 新增 topic_for_publish 纯函数(对齐 server topicForPublish)"
```

---

### Task 2: `notice-mqtt` 记录 `session_present` + `publish` 按会话选 QoS

**Files:**
- Modify: `core/notice-mqtt/src/lib.rs`（`Inner` 增字段、`new()`、事件循环 ConnAck 分支、`publish`、`mod tests` 的 `inner_with_gen`）
- Test: `core/notice-mqtt/src/lib.rs`（`mod tests` 内加单测）

**Interfaces:**
- Consumes: Task 1 无依赖。
- Produces: `Inner.session_present: AtomicBool`；`fn publish_options(session_present: bool) -> PublishOptions`（`true→at_most_once`，`false→at_least_once`）；`publish()` 内部据此选 QoS。

- [ ] **Step 1: 写失败单测（QoS 选择 helper + session_present 默认）**

在 `core/notice-mqtt/src/lib.rs` 顶层（`impl MqttClient` 前）加：

```rust
/// 选发布 QoS:broker-only 恢复会话(session_present=true)用 QoS0(rumqttc 会拒绝 QoS1 publish),
/// 否则用 QoS1(至少一次)。
fn publish_options(session_present: bool) -> PublishOptions {
    if session_present { PublishOptions::at_most_once() } else { PublishOptions::at_least_once() }
}
```

在 `mod tests` 内加：

```rust
#[test]
fn publish_options_resume_qos0_fresh_qos1() {
    assert_eq!(publish_options(true), PublishOptions::at_most_once());
    assert_eq!(publish_options(false), PublishOptions::at_least_once());
}

#[test]
fn inner_session_present_default_false() {
    let inner = inner_with_gen(1);
    // 用 assert!(!...)而非 assert_eq!(bool,false),避免 clippy::bool_assert_comparison warn(Task 4 的 -D warnings 会挂)
    assert!(!inner.session_present.load(Ordering::SeqCst));
}
```

- [ ] **Step 2: 运行确认失败**

Run: `cd core && cargo test -p notice-mqtt --lib publish_options_resume_qos0_fresh_qos1 inner_session_present_default_false`
Expected: FAIL — `publish_options` 未定义 / `session_present` 字段不存在。

- [ ] **Step 3: 实现**

在 `core/notice-mqtt/src/lib.rs`：

(3a) `struct Inner { … }` 增字段：
```rust
struct Inner {
    cfg: MqttConfig,
    client: Mutex<Option<AsyncClient>>,
    state: Mutex<ConnectionState>,
    listener: Mutex<Option<Arc<dyn MqttEventListener>>>,
    spawned: AtomicBool,
    shutdown: AtomicBool,
    loop_gen: AtomicU64,
    session_present: AtomicBool, // 本连接是否 broker-only 会话恢复(ConnAck.session_present)
}
```

(3b) `MqttClient::new` 的 `Inner { … }` 增 `session_present: AtomicBool::new(false),`。

(3c) `Inner` 事件循环 ConnAck 分支：在 `inner.record_connack_client(my_gen, sub_client.clone());` 之后、`connack_tx.take()` 之前加：
```rust
inner.session_present.store(connack.session_present, Ordering::SeqCst);
```

(3d) `publish()` 改选 QoS（替换现 `PublishOptions::at_most_once()` 那行，第 358 行附近；**同时把 `publish` 的 doc 注释从「publish(QoS0)」更新为「默认 QoS1、broker-only 恢复会话降 QoS0」**）：
```rust
    let opts = publish_options(self.inner.session_present.load(Ordering::SeqCst));
    client.publish(topic, json, opts).await.map_err(|_| MqttError::Publish)
```

(3e) `mod tests` 的 `inner_with_gen` 增 `session_present: AtomicBool::new(false),` 字段。

- [ ] **Step 4: 运行确认通过**

Run: `cd core && cargo test -p notice-mqtt --lib`
Expected: PASS（含新增两个单测 + 既有代次守卫单测）。

- [ ] **Step 5: commit**

```bash
git add core/notice-mqtt/src/lib.rs
git commit -m "feat(core): notice-mqtt 记录 session_present, publish 在 broker-only 恢复会话降 QoS0"
```

---

### Task 3: `notice-mqtt` 新增 `probe_alive`

**Files:**
- Modify: `core/notice-mqtt/src/lib.rs`（加常量 + 方法）

**Interfaces:**
- Consumes: Task 2 的 `Inner.session_present`。
- Produces: `pub async fn probe_alive(&self) -> bool`；常量 `PROBE_TOPIC: &str = "$notice/ping"`、`PROBE_TIMEOUT: Duration = Duration::from_secs(10)`。

- [ ] **Step 1: 写失败单测(不需 broker)**

在 `core/notice-mqtt/src/lib.rs` `mod tests` 加：

```rust
#[tokio::test]
async fn probe_alive_false_when_not_connected() {
    let c = MqttClient::new(MqttConfig::default());
    assert!(!c.probe_alive().await); // 未连接(state != Connected)→ false
}

#[tokio::test]
async fn probe_alive_true_when_resume_session() {
    // 直接构造 session_present=true 的 Inner,模拟恢复会话:probe 读取即跳过返回 true
    let inner = inner_with_gen(1);
    inner.record_connack_client(1, dummy_client());   // 填 client 槽(否则 probe 先因槽空 return false)
    inner.session_present.store(true, Ordering::SeqCst);
    let c = MqttClient { inner: inner.clone() };
    assert!(c.probe_alive().await);
}
```

- [ ] **Step 2: 运行确认失败**

Run: `cd core && cargo test -p notice-mqtt --lib probe_alive_`
Expected: FAIL — `probe_alive` 不存在 / `PROBE_TOPIC` 未定义。

- [ ] **Step 3: 实现**

在 `core/notice-mqtt/src/lib.rs` 顶层常量区（`runtime()` 之后）加：
```rust
/// 探活主题:发布 QoS1 并等 PUBACK,超时视为僵尸连接。
pub(crate) const PROBE_TOPIC: &str = "$notice/ping";
/// PUBACK 等待超时。
pub(crate) const PROBE_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(10);
```

在 `impl MqttClient`（`state()` 之后）加：
```rust
    /// 探活:向 $notice/ping 发 QoS1 并等 PUBACK,超时返回 false(僵尸/假活)。
    /// broker-only 恢复会话(QoS1 publish 被 rumqttc 拒绝)时跳过,返回 true(连接刚被 ConnAck 确认存活)。
    pub async fn probe_alive(&self) -> bool {
        let Some(client) = self.inner.client.lock().unwrap().clone() else { return false; };
        if *self.inner.state.lock().unwrap() != ConnectionState::Connected { return false; }
        if self.inner.session_present.load(Ordering::SeqCst) { return true; }
        let notice = match client.publish_tracked(PROBE_TOPIC, b"\0".to_vec(), PublishOptions::at_least_once()) {
            Ok(n) => n,
            Err(_) => return false,
        };
        matches!(
            tokio::time::timeout(PROBE_TIMEOUT, notice.wait_completion_async()).await,
            Ok(Ok(()))
        )
    }
```

> 说明:`publish_tracked` 返回 `Result<PublishNotice, ClientError>`;`PublishNotice::wait_completion_async` 在 QoS1 下等 `PublishResult::Qos1(PubAck)`。`AsyncClientBuilder::build()` 默认 `RequestSender::WithNotice`,故 tracked 路径可用(无需额外配置)。

- [ ] **Step 4: 运行确认通过**

Run: `cd core && cargo test -p notice-mqtt --lib probe_alive_`
Expected: PASS。

- [ ] **Step 5: commit**

```bash
git add core/notice-mqtt/src/lib.rs
git commit -m "feat(core): notice-mqtt 新增 probe_alive(发布 \$notice/ping 等 PUBACK,恢复会话跳过)"
```

---

### Task 4: `notice-mqtt` 新增 `force_reconnect`

**Files:**
- Modify: `core/notice-mqtt/src/lib.rs`

**Interfaces:**
- Consumes: 现 `disconnect()` / `connect()`。
- Produces: `pub async fn force_reconnect(&self) -> Result<(), MqttError>`。

- [ ] **Step 1: 实现(含事件循环 Err 分支代次守卫)**

在 `impl MqttClient`（`state()` 之后）加：
```rust
    /// 强制重建连接:断开旧事件循环并全新 connect(递增 loop_gen,旧代收尾不覆写新代)。
    pub async fn force_reconnect(&self) -> Result<(), MqttError> {
        let _ = self.disconnect().await;
        self.connect().await
    }
```

**同时修一个真实竞态(M1)**：现有事件循环 `Err` 分支(lib.rs 269-289,写 `Reconnecting` 状态)只查 `shutdown`,**无 `is_current(my_gen)` 守卫**。`force_reconnect`=disconnect()+connect() 会先把 `shutdown` 置 false,旧循环从退避醒来后不 break、继续 poll 已关闭连接 → 周期性把 state 写成 `Reconnecting`,与新连接互相覆写。在 `connect()` 事件循环的 `Err(e)` 分支里,`if inner.shutdown.load(...) { break; }` 之后加:
```rust
                    if !inner.is_current(my_gen) { break; }   // 旧代(已发生 force_reconnect)退出,不覆写新代状态
```

- [ ] **Step 2: 编译 + clippy**

Run: `cd core && cargo build -p notice-mqtt && cargo clippy -p notice-mqtt --all-targets -- -D warnings`
Expected: 零告警、编译通过。集成行为验证在 Task 5(`force_reconnect_integration`+延时断言,见 M1/L2)。

- [ ] **Step 3: commit**

```bash
git add core/notice-mqtt/src/lib.rs
git commit -m "feat(core): notice-mqtt 新增 force_reconnect(disconnect+connect)并补事件循环 Err 分支代次守卫"
```

---

### Task 5: `notice-mqtt` 集成测试(连 broker)

**Files:**
- Test: `core/notice-mqtt/tests/mqtt_integration.rs`

**Interfaces:**
- Consumes: `MqttClient::probe_alive`/`force_reconnect`/`publish`(`session_present` 选 QoS)。
- Produces: 集成测试守卫(无 broker 自动 SKIP)。

- [ ] **Step 1: 追加集成测试**

在 `core/notice-mqtt/tests/mqtt_integration.rs` 尾部追加(`RecordingListener`/`broker`/`broker_up` 已存在):

```rust
#[tokio::test]
async fn publish_qos_roundtrip_fresh_is_received() {
    let (host, port) = broker();
    if !broker_up(&host, port) { eprintln!("SKIP: broker 未运行"); return; }
    let sub = MqttClient::new(MqttConfig { host: host.clone(), port, token: "notice123".into(),
        subscribe_topic: "notice/unit/qos-rt".into(), ..Default::default() });
    let listener = Arc::new(RecordingListener::default());
    sub.set_listener(listener.clone());
    sub.connect().await.expect("sub connect");

    let pubc = MqttClient::new(MqttConfig { host: host.clone(), port, token: "notice123".into(),
        subscribe_topic: "notice/dummy".into(), ..Default::default() });
    pubc.connect().await.expect("pub connect");
    let long = "x".repeat(300); // >256 阈值 → 触发 gzip+base64
    pubc.publish("notice/unit/qos-rt", long.clone()).await.expect("publish"); // 全新会话 → QoS1
    // 用轮询 deadline 而非固定 sleep(慢环境不 flaky)
    let deadline = std::time::Instant::now() + Duration::from_secs(5);
    let mut got = false;
    while std::time::Instant::now() < deadline {
        let msgs = listener.messages.lock().unwrap().clone();
        if msgs.iter().any(|(_t, c)| *c == long) { got = true; break; }
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
    assert!(got, "未收到 QoS1 发布内容");
}

#[tokio::test]
async fn probe_alive_fresh_connected_true() {
    let (host, port) = broker();
    if !broker_up(&host, port) { eprintln!("SKIP: broker 未运行"); return; }
    let c = MqttClient::new(MqttConfig { host, port, token: "notice123".into(),
        subscribe_topic: "notice/dummy".into(), ..Default::default() });
    c.connect().await.expect("connect");
    assert!(c.probe_alive().await, "全新会话 probe 应为真");
}

#[tokio::test]
async fn force_reconnect_integration() {
    let (host, port) = broker();
    if !broker_up(&host, port) { eprintln!("SKIP: broker 未运行"); return; }
    let c = MqttClient::new(MqttConfig { host, port, token: "notice123".into(),
        subscribe_topic: "notice/dummy".into(), ..Default::default() });
    c.connect().await.expect("connect");
    c.force_reconnect().await.expect("force_reconnect");
    // M1/L2:观察一段延时,状态不应被旧事件循环写回 Reconnecting
    tokio::time::sleep(Duration::from_secs(3)).await;
    assert_eq!(c.state(), ConnectionState::Connected, "force_reconnect 后状态应维持 Connected");
}
```

- [ ] **Step 2: 运行**

Run(需本地 broker;无 broker 自动 SKIP): `cd core && cargo test -p notice-mqtt --test mqtt_integration -- --nocapture`
Expected: 新增三项 PASS(or SKIP if broker down);既有 `connect_subscribe_publish_roundtrip` 仍 PASS(现走 QoS1)。

- [ ] **Step 3: commit**

```bash
git add core/notice-mqtt/tests/mqtt_integration.rs
git commit -m "test(core): notice-mqtt 补 publish(qos 回读)/probe_alive/force_reconnect 集成用例"
```

---

### Task 6: `notice-ffi` 对象方法 `probe_alive` / `force_reconnect`

**Files:**
- Modify: `core/notice-ffi/src/lib.rs`

**Interfaces:**
- Consumes: `notice_mqtt::MqttClient::{probe_alive, force_reconnect}`。
- Produces: `NoticeClient::probe_alive(&self) -> bool`、`NoticeClient::force_reconnect(&self) -> Result<(), NoticeError>`（FFI async 方法，Kotlin 侧 `probeAlive(): Boolean`/`forceReconnect()`，失败映射 `ConnectFailed`）。

- [ ] **Step 1: 写失败 FFI 行为测试(需 broker)**

`core/notice-ffi/tests/ffi_integration.rs` 追加(沿用现 `sub.connect("127.0.0.1".into(), 9091, "notice123".into(), ...)` 写法与 SKIP 模式):

```rust
#[tokio::test]
async fn ffi_probe_alive_and_force_reconnect() {
    if std::net::TcpStream::connect_timeout(&"127.0.0.1:9091".parse().unwrap(),
        std::time::Duration::from_millis(300)).is_err() {
        eprintln!("SKIP: broker 未运行"); return;
    }
    let c = NoticeClient::new();
    let l = Arc::new(L::default());
    let _bag = attach_listener(&c, l.clone());
    c.connect("127.0.0.1".into(), 9091, "notice123".into(), "notice/dummy".into()).await.unwrap();
    assert!(c.probe_alive().await, "全新会话 probe 应为真");
    c.force_reconnect().await.unwrap();
    assert!(matches!(c.state(), notice_ffi::ConnectionState::Connected));
}
```

- [ ] **Step 2: 运行确认失败**

Run: `cd core && cargo test -p notice-ffi --features ffi_uniffi --test ffi_integration ffi_probe_alive_and_force_reconnect`
Expected: FAIL — `probe_alive`/`force_reconnect` 方法未定义(`NoticeClient` 无限方法)。

- [ ] **Step 3: 实现**

在 `core/notice-ffi/src/lib.rs` 的 `#[final_export] impl NoticeClient`（`state()` 之后）加:

```rust
    /// 探活:经 runtime 驱动内核 probe_alive。恢复会话(Kotlin 侧)跳过返回 true。
    pub async fn probe_alive(&self) -> bool {
        let client = self.mqtt.lock().unwrap().clone();
        client.probe_alive().await
    }

    /// 强制重连:驱动内核 force_reconnect(disconnect+connect 重建);失败映射 ConnectFailed。
    /// 约定:宿主应先查 state()==Connected 且 probe_alive()==false 再调用,避免真活时误触发重建。
    pub async fn force_reconnect(&self) -> Result<(), NoticeError> {
        let client = self.mqtt.lock().unwrap().clone();
        client.force_reconnect().await.map_err(|_| NoticeError::ConnectFailed)
    }
```

（与 `connect`/`publish` 同款 MqttClient 克隆-释放锁-await 模式。`self.mqtt` 为 `Mutex<MqttClient>`,`lock().clone()` 即得 `MqttClient`。）

- [ ] **Step 4: 运行确认通过**

Run: `cd core && cargo test -p notice-ffi --features ffi_uniffi`
Expected: PASS(含既有用例 + `ffi_probe_alive_and_force_reconnect`,无 broker 时该用例 SKIP);`cargo clippy -p notice-ffi --all-targets --features ffi_uniffi -- -D warnings` 零告警。

- [ ] **Step 5: commit**

```bash
git add core/notice-ffi/src/lib.rs core/notice-ffi/tests/ffi_integration.rs
git commit -m "feat(core): notice-ffi 导出 probe_alive/force_reconnect 对象方法(含 broker 行为用例)"
```

---

### Task 7: `notice-ffi` free-fn 协议纯函数导出

**Files:**
- Modify: `core/notice-ffi/src/lib.rs`
- Test: `core/notice-ffi/tests/ffi_integration.rs`

**Interfaces:**
- Consumes: `notice_protocol::topic::{topic_for_publish, is_valid_publish_topic, is_valid_subscribe_filter}`。
- Produces: FFI free-fn `NtTopicForPublish(filter: String) -> String`、`NtIsValidPublishTopic(t: String) -> bool`、`NtIsValidSubscribeFilter(f: String) -> bool`(导出名以生成器既定命名为准)。

- [ ] **Step 1: 基线核查(现有 ffi 测试通过)**

Run: `cd core && cargo test -p notice-ffi --features ffi_uniffi`
Expected: 现有用例 PASS(未含 free-fn 的语义测试;`topic_for_publish` 语义已由 Task 1 覆盖,本 Task 聚焦「导出」,真正确认在 Step 4 Kotlin bindings 冒烟)。

- [ ] **Step 2: 实现 free-fn**

在 `core/notice-ffi/src/lib.rs`（模块层,`ffi_setup!` 之后）加:

```rust
/// 协议纯函数:订阅过滤器→可发布主题(供 Kotlin 复用,封装 notice_protocol::topic_for_publish)。
#[final_export]
pub fn topic_for_publish(filter: String) -> String {
    notice_protocol::topic::topic_for_publish(&filter)
}

/// 发布主题校验。
#[final_export]
pub fn is_valid_publish_topic(t: String) -> bool {
    notice_protocol::topic::is_valid_publish_topic(&t)
}

/// 订阅过滤器校验。
#[final_export]
pub fn is_valid_subscribe_filter(f: String) -> bool {
    notice_protocol::topic::is_valid_subscribe_filter(&f)
}
```

> 若 `#[final_export]` 不接受 free-fn(报宏错),参照 `core/notice-web/src/lib.rs` 的 free-fn 写法;若仍不行,改为在惰性单例/对象上暴露,并回写 spec §5.2。

- [ ] **Step 3: 运行确认通过**

Run: `cd core && cargo test -p notice-ffi --features ffi_uniffi`
Expected: PASS;clippy 零告警。

- [ ] **Step 4: FFI 冒烟(生成 Kotlin bindings + 断言导出名)**

用新 host cdylib 重新生成 Kotlin bindings,确认产物含 3 个 free-fn 导出名(以生成器既定命名为准,勿臆测 camelCase)且与 `notice-web` 的 `Ntw*` 前缀不冲突:

```bash
cd core && cargo build -p notice-ffi --features ffi_uniffi --release
cd ../client/android/ktgen && cargo run --quiet -- \
  ../../core/target/release/libnotice_ffi.so \
  ../app/src/main/java \
  ../uniffi-core.toml ../uniffi.toml
# 清理跨包重复文件(AGENTS §10):删 app/src/main/java/com/notice/android/ntp/notice_ffi.kt 与 ffi/ntp_ffi_core.kt
ls ../app/src/main/java/com/notice/android/ffi/*.kt   # 核对 free-fn 名(Nt*)
```

Expected: `notice_ffi.kt` 中生成 `NtTopicForPublish`/`NtIsValidPublishTopic`/`NtIsValidSubscribeFilter`(以实际产物命名规则为准);与 `Ntw*` 前缀共存无重名。

- [ ] **Step 5: commit**

```bash
git add core/notice-ffi/src/lib.rs core/notice-ffi/tests/ffi_integration.rs
git commit -m "feat(core): notice-ffi 导出 topic_for_publish/is_valid_* 协议纯函数(free-fn)"
```

---

## Self-Review

**1. Spec coverage**: 
- §3 `topic_for_publish` → Task 1 ✅;§4.1 publish 选 QoS → Task 2 ✅;§4.2 `probe_alive` → Task 3;§4.3 `force_reconnect` → Task 4(集成验证归 Task 5);§4.4 `session_present` 记录 → Task 2 ✅;§5.1 对象方法 → Task 6;§5.2 free-fn → Task 7;§8 测试 → Tasks 1/3/5/6/7 ✅。无遗漏。
- **2. Placeholder scan**: 无 TBD/TODO;每步含实际代码/命令与预期。Task 1/4/7 均已清理为干净步骤。
- **3. Type consistency**: `topic_for_publish(filter: &str) -> String`(Rust 内部)与 FFI `topic_for_publish(filter: String) -> String` 一致;`publish_options(bool) -> PublishOptions` 全篇统一;`probe_alive()->bool`、`force_reconnect()->Result<(),MqttError>`→FFI `Result<(),NoticeError>` 一致;`session_present: AtomicBool` 统一。
- **4. 边界**: 依赖 broker 的集成验证统一放在 **Task 5**(`core/notice-mqtt/tests/mqtt_integration.rs`,复用其 `broker`/`broker_up`/`RecordingListener`);lib 内 `mod tests` 只放不需 broker 的单测(Task 2/3)。**Task 6/7** 的 broker 行为测试在 `core/notice-ffi/tests/ffi_integration.rs`(复用其 `NoticeClient`/`attach_listener`/SKIP 模式)。Task 4 只实现方法,行为验证归 Task 5。
