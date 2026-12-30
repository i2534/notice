# 客户端 TLS/WSS 传输 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 让 Rust 内核 `notice-mqtt` 原生侧支持 TCP/TLS/WS/WSS 四种传输、FFI 暴露传输选择、Android 能填 `wss://` + `https://`，并以真机连上现有公网部署为验收。

**Architecture:** 传输仍只在唯一默认后端 `rust-mqtt` 内实现：新增单一枚举 `NativeIo`(实现 `embedded_io_async::{Read,Write}` 委托，因 `rust_mqtt::Transport` 是 blanket impl 故自动满足)，TLS 走 `rustls(ring)`，WS/WSS 走 `tokio-tungstenite` + 自建驱动任务与有界通道；FFI 加 `connect_with`；Android 宿主层把 `host/port/httpPort` 换成两个 URL 字段并做迁移，HTTP 侧沿用 `HttpURLConnection`(平台 TLS)。

**Tech Stack:** Rust 1.98 / tokio / rustls 0.23(ring) / tokio-rustls 0.26 / tokio-tungstenite 0.24 / uniffi 0.31 / Kotlin(Android, Robolectric 单测) / cargo-ndk 4.1 + NDK 27.1 / Docker(notice-android-rust-builder)。

**Spec:** `docs/superpowers/specs/2026-09-22-notice-client-tls-wss-transport-design.md`(v2；执行时以 spec 为准，本计划是它的任务分解)

## Global Constraints

- **唯一后端**：`rust-mqtt 0.5.1`(`default = ["backend-rustmqtt"]`)；`backend-rumqtt` 不得进任何客户端默认构建。
- **内核边界**：MQTT 只在 `core/notice-mqtt` 内实现；Android 宿主层不得直接依赖任何 MQTT 库。
- **门禁**：新原生依赖放 `[target.'cfg(not(target_arch = "wasm32"))'.dependencies]` 且 optional，并加入 `backend-rustmqtt` 的 dep 列表；新模块统一 `#[cfg(all(feature = "backend-rustmqtt", not(target_arch = "wasm32")))]`。
- **硬门禁**：`cargo tree -i aws-lc-rs` 必须报"不存在"(只用 ring)。
- **测试信任注入**：feature `test-tls-root` 默认关闭；关闭时注入字段与代码路径**不编译**；FFI `ca_pem` 形参始终存在但被忽略。
- **WS/WSS 口径**：自建驱动任务 + 有界通道(满 = 传输故障)；显式 `Connector::Rustls`；发送子协议 `mqtt`；恒连根路径 `/`。
- **FFI**：新增 `connect_with`，`connect` 保留为 TCP 别名；不改既有签名语义。
- **Android 配置**：字段 `brokerUrl` + `httpUrl`；`load()` 迁移**只读不写额外键**；`save()` 恒写新键 + 旧键镜像；旧键永不删除；哨兵 `hasUserConfig() = contains("brokerUrl") || contains("host")`。
- **默认端口**：tcp 1883 / tls 8883 / ws 80 / wss 443；http 80 / https 443；仅对"省略端口"的输入生效。
- **绝对 URL**：当 `httpUrl` 为 https 且 host:port 归一一致时，把资源绝对 URL 的 `http://` 改写为 `https://`；其余原样返回。
- **提交**：简体中文 + conventional 前缀，一任务一提交；**不 push**。

## 文件结构(新建/修改与职责)

```
core/notice-mqtt/
  Cargo.toml                              # 新可选依赖(仅原生 target) + feature 接线 + test-tls-root
  src/lib.rs                              # MqttTransport 枚举;MqttConfig.transport;transport 字符串解析
  src/wasm.rs                             # 同步 MqttConfig 新字段(全字段字面量,必改)
  src/backend/mod.rs                      # 挂载 native_io / ws_native / tls 模块(带门禁)
  src/backend/native_io.rs         (新)   # NativeIo 枚举 + ErrorType/Read/Write 委托(唯一单态化点)
  src/backend/tls.rs               (新)   # rustls ClientConfig 构造(ring + webpki-roots + test-tls-root 注入)
  src/backend/ws_native.rs         (新)   # tungstenite 驱动任务 + 有界通道 → embedded_io_async 字节流
  src/backend/rustmqtt.rs                 # 原生 connect 按 transport 分派;CONNECT_TIMEOUT 与 SUBACK 契约分离
  tests/mqtt_integration.rs               # 补 transport 维度(默认仍 TCP,行为不退化)
  tests/tls_ws_integration.rs      (新)   # #![cfg(feature = "test-tls-root")];mqtts/ws/wss 各一条
core/notice-ffi/src/lib.rs                # NoticeClient::connect_with(transport, host, port, token, topic, ca_pem)
client/cli/Cargo.lock                     # 同步(path 依赖;无 CI 门禁,人工核实)
core/Cargo.lock                           # 同步(CI --locked)
client/android/app/src/main/java/com/notice/android/
  data/BrokerEndpoint.kt           (新)   # URL 解析契约:scheme/host/port/transport、裸 host:port 判别、尾斜杠归一
  data/NoticeConfigStore.kt               # 两字段 + K6 迁移 + 哨兵 + 旧键镜像
  data/NoticeRepository.kt                # connect_with;HTTP base 取 httpUrl
  ui/markdown/ResourceUrlResolver.kt      # base 取 httpUrl + 绝对 http URL 改写
  ui/markdown/NoticeConfigAccess.kt       # 仍只提供 HTTP 侧(改注释与取法)
  MainActivity.kt                         # 设置页两行 URL + 校验/预填/回填/保存;organize 注入
  util/E2eLaunchConfig.kt                 # + notice_e2e_broker/http/ca_pem/organize
client/android/build-all.sh               # + NOTICE_TEST_TLS_ROOT=1 开关(构建 debug .so 带 feature)
client/android/e2e/run-e2e.sh             # 注入新 extras;第 9 步强制单列表
docs/superpowers/notes/2026-09-22-tls-wss-spike-and-worldline.md (新) # 本地证书世界线 + spike 可复跑留证
docs/、core/README.md                      # 传输列表口径同步
```

## 执行前置

- 本地 broker 可用：`cd server && go run .`(9090/9091/9092 空闲)。
- 镜像 `notice-android-rust-builder:latest` 就绪；真机 `adb devices` 可见。
- 一条本地 mqtts/wss 世界线需要 `openssl`、`socat`(或 `alpine/socat` 镜像)、`caddy`(本机已有 `caddy:latest` 镜像)。

---

## Phase A — 内核基础(任务 1–5)

### Task 1: 原生 TLS/WS 依赖接线与编译门禁留证

**Files:**
- Modify: `core/notice-mqtt/Cargo.toml`
- Create: `core/notice-mqtt/src/backend/tls.rs`(本任务只放 ring 可用性断言)
- Modify: `core/notice-mqtt/src/backend/mod.rs`
- Create: `docs/superpowers/notes/2026-09-22-tls-wss-spike-and-worldline.md`

**Interfaces:**
- Produces: `notice-mqtt` 在原生 target 下可用 `rustls / tokio-rustls / tokio-tungstenite / webpki-roots`(由 `backend-rustmqtt` 启用)；feature `test-tls-root` 存在。

- [ ] **Step 1: 写失败测试**

`core/notice-mqtt/src/backend/tls.rs`:

```rust
#![cfg(all(feature = "backend-rustmqtt", not(target_arch = "wasm32")))]

//! rustls ClientConfig 构造(原生 TLS/WSS 共用)。本任务只验证 ring provider 可链接。

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ring_provider_is_available() {
        // 构造一次默认 provider:若 ring 未真正链接进产物,这里会编译或链接失败。
        let provider = rustls::crypto::ring::default_provider();
        assert!(!provider.cipher_suites.is_empty(), "ring provider 应带 cipher suites");
    }
}
```

- [ ] **Step 2: 跑测试确认失败**

Run: `cd core && cargo test -p notice-mqtt --lib -- ring_provider_is_available`
Expected: 编译失败 —— `unresolved import 'rustls'`(依赖尚未接线)

- [ ] **Step 3: 接线依赖与 feature**

`core/notice-mqtt/Cargo.toml` 的 `[features]` 改为(只列新增项,其余保持):

```toml
[features]
default = ["backend-rustmqtt"]
backend-rumqtt = ["dep:rumqttc-v5-next", "dep:tokio"]
backend-rustmqtt = [
  "dep:rust-mqtt", "dep:embedded-io-async", "dep:futures", "dep:tokio",
  "dep:embedded-io-adapters", "dep:web-sys", "dep:js-sys", "dep:wasm-bindgen",
  "dep:wasm-bindgen-futures",
  "dep:rustls", "dep:tokio-rustls", "dep:tokio-tungstenite", "dep:webpki-roots",
]
# 测试专用信任注入:默认关闭;关闭时注入字段与代码路径不参与编译。
test-tls-root = ["backend-rustmqtt"]
```

新增依赖(**仅原生 target**;tokio 的既有写法同此表):

```toml
[target.'cfg(not(target_arch = "wasm32"))'.dependencies]
rustls = { version = "0.23", default-features = false, features = ["ring", "std", "tls12", "logging"], optional = true }
tokio-rustls = { version = "0.26", default-features = false, features = ["ring", "tls12", "logging"], optional = true }
tokio-tungstenite = { version = "0.24", default-features = false, features = ["connect", "handshake", "rustls-tls-webpki-roots"], optional = true }
# 注意:rustls-tls-webpki-roots 会带 handshake,但不含 connect(即 tokio/net 与握手入口),必须显式加上
webpki-roots = { version = "0.26", optional = true }
```

`src/backend/mod.rs` 末尾加模块声明(与他人模块同风格):

```rust
#[cfg(all(feature = "backend-rustmqtt", not(target_arch = "wasm32")))]
pub mod tls;
```

- [ ] **Step 4: 跑测试确认通过**

Run: `cd core && cargo test -p notice-mqtt --lib -- ring_provider_is_available`
Expected: PASS

- [ ] **Step 5: 跑三条门禁(必须全部成立)**

```bash
cd core
cargo tree -i aws-lc-rs                      # 期望:error: package ID specification `aws-lc-rs` did not match(即未引入)
cargo build -p notice-mqtt --no-default-features --features backend-rumqtt --locked   # 期望:成功(新依赖不得被 rumqtt 路径拉起)
rustup target add wasm32-unknown-unknown
cargo build -p notice-mqtt --no-default-features --features backend-rustmqtt --target wasm32-unknown-unknown  # 期望:成功(原生依赖不得进 wasm)
```

- [ ] **Step 6: 落留证 note**

新建 `docs/superpowers/notes/2026-09-22-tls-wss-spike-and-worldline.md`,写入:①本任务 Step 5 的三条命令与原始输出;②spec §5 的 spike 结论(rustc/cargo-ndk/NDK 版本、rustls 0.23.45 / tokio-rustls 0.26.5 / tokio-tungstenite 0.24.0 / webpki-roots 0.26.11、libndk_spike.so 1,882,208 B、ring 符号 601、无 aws-lc-rs);③后续任务要用的本地证书世界线命令(Task 6/8 填充)。

- [ ] **Step 7: 提交**

```bash
git add core/notice-mqtt/Cargo.toml core/notice-mqtt/src/backend/mod.rs core/notice-mqtt/src/backend/tls.rs docs/superpowers/notes/2026-09-22-tls-wss-spike-and-worldline.md
git commit -m "feat(notice-mqtt): 接线原生 TLS/WS 依赖与 test-tls-root 门禁(phase 0 编译留证)"
```

### Task 2: MqttTransport 枚举与 transport 字符串解析

**Files:**
- Modify: `core/notice-mqtt/src/lib.rs`
- Modify: `core/notice-mqtt/src/wasm.rs`(全字段字面量必须补字段)
- Test: `core/notice-mqtt/src/lib.rs`(内联 `#[cfg(test)]`)

**Interfaces:**
- Produces: `pub enum MqttTransport { Tcp, Tls, Ws, Wss }`(Default = Tcp)、`MqttConfig.transport: MqttTransport`、`impl MqttTransport { pub fn parse(s: &str) -> Option<Self> }`、`impl MqttTransport { pub fn as_str(self) -> &'static str }`
- Consumes: 无

- [ ] **Step 1: 写失败测试**

`core/notice-mqtt/src/lib.rs` 末尾:

```rust
#[cfg(test)]
mod transport_tests {
    use super::*;

    #[test]
    fn default_transport_is_tcp() {
        assert_eq!(MqttConfig::default().transport, MqttTransport::Tcp);
    }

    #[test]
    fn parse_accepts_known_schemes_case_insensitively() {
        assert_eq!(MqttTransport::parse("tcp"), Some(MqttTransport::Tcp));
        assert_eq!(MqttTransport::parse(" TLS "), Some(MqttTransport::Tls));
        assert_eq!(MqttTransport::parse("Ws"), Some(MqttTransport::Ws));
        assert_eq!(MqttTransport::parse("WSS"), Some(MqttTransport::Wss));
    }

    #[test]
    fn parse_rejects_unknown_and_empty() {
        assert_eq!(MqttTransport::parse("mqtt"), None);
        assert_eq!(MqttTransport::parse(""), None);
        assert_eq!(MqttTransport::as_str(MqttTransport::Wss), "wss");
    }
}
```

- [ ] **Step 2: 跑测试确认失败**

Run: `cd core && cargo test -p notice-mqtt --lib -- transport_tests`
Expected: 编译失败(`MqttTransport` 不存在)

- [ ] **Step 3: 实现枚举与字段**

`src/lib.rs` 在 `MqttConfig` 前加:

```rust
/// MQTT 传输方式。默认 TCP(与改造前行为一致)。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum MqttTransport {
    #[default]
    Tcp,
    Tls,
    Ws,
    Wss,
}

impl MqttTransport {
    /// 解析 FFI/宿主层传入的字符串;大小写不敏感、允许首尾空白;非法值返回 None。
    pub fn parse(s: &str) -> Option<Self> {
        match s.trim().to_ascii_lowercase().as_str() {
            "tcp" => Some(Self::Tcp),
            "tls" => Some(Self::Tls),
            "ws" => Some(Self::Ws),
            "wss" => Some(Self::Wss),
            _ => None,
        }
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::Tcp => "tcp",
            Self::Tls => "tls",
            Self::Ws => "ws",
            Self::Wss => "wss",
        }
    }
}
```

在 `struct MqttConfig` 加字段(放在 `client_id_prefix` 之后),并在 `Default for MqttConfig` 里加 `transport: MqttTransport::Tcp`:

```rust
    /// 传输方式(tcp/tls/ws/wss)。默认 TCP;rumqtt 后端与 wasm 分支忽略该字段(见 spec K10)。
    pub transport: MqttTransport,

    /// 额外信任根(PEM,测试/调试用)。字段**常驻**(免逐点 cfg);消费侧在 `tls.rs` 做 feature 门禁:
    /// 未启用 `test-tls-root` 时被忽略,生产 .so 不存在注入路径。
    pub extra_tls_root_pem: Option<Vec<u8>>,
```

- [ ] **Step 4: 同步全字段字面量(编译会指出位置)**

Run: `cd core && cargo build -p notice-mqtt 2>&1 | head -20`
Expected: `src/wasm.rs:81` 报 `E0063 missing field transport`(其余构造点都带 `..Default::default()`,不受影响)
修 `src/wasm.rs` 的 `MqttConfig { ... }` 字面量:加 `transport: MqttTransport::Tcp,` 与 `extra_tls_root_pem: None,`,并 `use crate::MqttTransport;`。

> ⚠️ **修正(审核 I1)**:`core/notice-mqtt/src/wasm.rs:15` 是 `#![cfg(all(feature = "backend-rustmqtt", target_arch = "wasm32"))]` —— **native 构建根本不编译该文件**,所以上面"`cargo build` 会报 E0063"**不会发生**,必须**无条件手工补这两个字段**,否则 CI 的 wasm 冒烟(`.gitlab-ci.yml:56`)才炸。复验命令:`cargo build -p notice-mqtt --no-default-features --features backend-rustmqtt --target wasm32-unknown-unknown`。

- [ ] **Step 5: 跑测试与跨端编译**

```bash
cd core
cargo test -p notice-mqtt --lib -- transport_tests          # PASS
cargo build -p notice-ffi --features ffi_uniffi             # FFI 构造点带 ..Default::default(),应通过
cd ../client/cli && cargo build                            # 先无 --locked:Task 1 的新依赖会让 client/cli/Cargo.lock 需要更新
cd ../client/cli && cargo build --locked                    # 再验锁已同步(--locked 才成立)
```

- [ ] **Step 6: 提交**

```bash
git add core/notice-mqtt/src/lib.rs core/notice-mqtt/src/wasm.rs core/Cargo.lock client/cli/Cargo.lock
git commit -m "feat(notice-mqtt): 新增 MqttTransport 与 MqttConfig.transport(默认 TCP,wasm 门面同步字段)"
```

### Task 3: tls.rs — rustls ClientConfig(ring + 内置根 + test-tls-root 注入)

**Files:**
- Modify: `core/notice-mqtt/Cargo.toml`(+ `rustls-pemfile`,仅 `test-tls-root` 启用)
- Modify: `core/notice-mqtt/src/backend/tls.rs`(替换 Task 1 的临时内容)
- Create: `core/notice-mqtt/tests/fixtures/test-ca.pem`(仅**证书**,私钥不落库)

**Interfaces:**
- Produces: `pub(crate) fn root_store(extra_pem: Option<&[u8]>) -> RootCertStore`、`pub(crate) fn client_config(extra_pem: Option<&[u8]>) -> Arc<rustls::ClientConfig>`
- Consumes: Task 1 的 `rustls / webpki-roots / test-tls-root`

- [ ] **Step 1: 生成测试用 CA 证书 fixture(私钥写 /tmp,不入库)**

```bash
mkdir -p core/notice-mqtt/tests/fixtures
openssl req -x509 -newkey rsa:2048 -nodes -days 7300 \
  -keyout /tmp/notice-test-ca.key -out core/notice-mqtt/tests/fixtures/test-ca.pem \
  -subj "/CN=notice-test-ca" -addext "basicConstraints=critical,CA:TRUE"
openssl x509 -in core/notice-mqtt/tests/fixtures/test-ca.pem -noout -subject   # 期望:subject=CN = notice-test-ca
```

- [ ] **Step 2: 写失败测试(替换 Task 1 的临时模块)**

`core/notice-mqtt/src/backend/tls.rs`:

```rust
#![cfg(all(feature = "backend-rustmqtt", not(target_arch = "wasm32")))]

//! 原生 TLS/WSS 共用的 rustls ClientConfig 构造。
//! 生产只信任 webpki-roots 内置根;额外的信任根仅在 feature test-tls-root 下编译(见 spec K8)。

use std::sync::Arc;

use rustls::RootCertStore;

/// 信任根 = 内置 Mozilla 根(+ 测试构建下由环境变量注入的额外根)。
pub(crate) fn root_store(extra_pem: Option<&[u8]>) -> RootCertStore {
    let mut roots = RootCertStore::empty();
    roots.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
    #[cfg(feature = "test-tls-root")]
    {
        if let Some(pem) = extra_pem {
            add_pem_roots(&mut roots, pem);          // FFI/Android debug 注入
        } else if let Some(env_roots) = extra_test_roots() {
            roots.roots.extend(env_roots.roots);      // 内核集成测试用环境变量
        }
    }
    #[cfg(not(feature = "test-tls-root"))]
    let _ = extra_pem;                                 // 生产构建:忽略任何注入
    roots
}

/// 原生 TLS(mqtts)与 WSS 共用;ring provider + 默认协议版本 + 无客户端证书。
pub(crate) fn client_config(extra_pem: Option<&[u8]>) -> Arc<rustls::ClientConfig> {
    Arc::new(
        rustls::ClientConfig::builder_with_provider(rustls::crypto::ring::default_provider().into())
            .with_safe_default_protocol_versions()
            .expect("ring provider 支持默认协议版本")
            .with_root_certificates(root_store(extra_pem))
            .with_no_client_auth(),
    )
}

/// 仅测试构建:从 NOTICE_TEST_TLS_ROOT_PEM 读取额外信任根。生产构建中不存在此代码路径。
#[cfg(feature = "test-tls-root")]
fn add_pem_roots(store: &mut RootCertStore, pem: &[u8]) -> usize {
    let before = store.roots.len();
    // 注入失败必须可见:否则"CA 没生效"与"网络不通"在日志里同形(A 审核 I7)
    for cert in rustls_pemfile::certs(&mut &pem[..]).flatten() {
        let _ = store.add(cert);
    }
    store.roots.len() - before
}

#[cfg(feature = "test-tls-root")]
fn extra_test_roots() -> Option<RootCertStore> {
    let path = std::env::var("NOTICE_TEST_TLS_ROOT_PEM").ok()?;
    let pem = std::fs::read(&path).ok()?;
    let mut store = RootCertStore::empty();
    let added = add_pem_roots(&mut store, &pem);
    if added == 0 {
        eprintln!("WARN: NOTICE_TEST_TLS_ROOT_PEM={path} 未含可用证书(注入 0 个根)");
        return None;
    }
    eprintln!("INFO: 已从 {path} 注入 {added} 个测试信任根");
    Some(store)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bundled_roots_are_present() {
        assert!(root_store(None).roots.len() > 100, "内置 Mozilla 根应为数百条");
    }

    #[cfg(feature = "test-tls-root")]
    #[test]
    fn client_config_accepts_injected_pem() {
        let pem = std::fs::read("tests/fixtures/test-ca.pem").unwrap();
        let root = root_store(Some(&pem));
        assert_eq!(root.roots.len(), root_store(None).roots.len() + 1);
    }

    #[test]
    fn client_config_builds() {
        let _cfg = client_config(None);
    }

    #[cfg(feature = "test-tls-root")]
    #[test]
    fn extra_roots_are_loaded_from_env() {
        std::env::set_var("NOTICE_TEST_TLS_ROOT_PEM", "tests/fixtures/test-ca.pem");
        let store = extra_test_roots().expect("应能从 PEM 加载测试根");
        assert_eq!(store.roots.len(), 1);
        std::env::remove_var("NOTICE_TEST_TLS_ROOT_PEM");
    }

    #[cfg(feature = "test-tls-root")]
    #[test]
    fn missing_env_yields_none() {
        std::env::remove_var("NOTICE_TEST_TLS_ROOT_PEM");
        assert!(extra_test_roots().is_none());
    }
}
```

`Cargo.toml` 补(`rustls-pemfile` 只在测试特性下):

```toml
[target.'cfg(not(target_arch = "wasm32"))'.dependencies]
rustls-pemfile = { version = "2", optional = true }

[features]
test-tls-root = ["backend-rustmqtt", "dep:rustls-pemfile"]
```

- [ ] **Step 3: 跑测试确认失败**

Run: `cd core && cargo test -p notice-mqtt --lib -- tls::tests -- --test-threads=1`
Expected: FAIL —— `root_store` 未定义(Task 1 的临时文件里只有 ring 断言)

- [ ] **Step 4: 实现(上面的代码即实现)+ 跑测试**

```bash
cd core
cargo test -p notice-mqtt --lib -- tls::tests -- --test-threads=1                            # 期望:2 passed
cargo test -p notice-mqtt --features test-tls-root --lib -- tls::tests -- --test-threads=1   # 期望:5 passed(2 基础 + 3 门禁)
```

- [ ] **Step 5: 提交**

```bash
git add core/notice-mqtt/Cargo.toml core/Cargo.lock core/notice-mqtt/src/backend/tls.rs core/notice-mqtt/tests/fixtures/test-ca.pem
git commit -m "feat(notice-mqtt): rustls ClientConfig(ring+内置根)与 test-tls-root 信任注入"
```

### Task 4: native_io.rs — NativeIo 枚举与 trait 委托

**Files:**
- Create: `core/notice-mqtt/src/backend/native_io.rs`
- Modify: `core/notice-mqtt/src/backend/mod.rs`

**Interfaces:**
- Produces: `pub(crate) enum NativeIo { Tcp(FromTokio<TcpStream>), Tls(FromTokio<TlsStream<TcpStream>>) }`(Task 8 再加 `Ws/Wss` 变体)、`pub(crate) enum NativeIoError { Io(std::io::Error) }`

- [ ] **Step 1: 写失败测试**

`core/notice-mqtt/src/backend/native_io.rs`:

```rust
#![cfg(all(feature = "backend-rustmqtt", not(target_arch = "wasm32")))]

//! 原生传输枚举:让 rust_mqtt::Client 只按一个类型单态化(见 spec K2)。
//! rust_mqtt::Transport 是 blanket impl(src/io/net.rs:4-6),故实现
//! embedded_io_async::{Read,Write} 即自动满足 Transport。

use embedded_io_adapters::tokio_1::FromTokio;
use embedded_io_async::{ErrorKind, ErrorType, Read, Write};
use tokio::net::TcpStream;
use tokio_rustls::client::TlsStream;

#[allow(clippy::large_enum_variant)] // TlsStream<TcpStream> 远大于 TcpStream;CI 的 clippy -D warnings 会挑
pub(crate) enum NativeIo {
    Tcp(FromTokio<TcpStream>),
    Tls(FromTokio<TlsStream<TcpStream>>),
}

/// 原生传输统一错误类型(Tcp/Tls 侧是 std::io::Error;Task 8 起 WS 错误也映射到这里)。
#[derive(Debug)]
pub(crate) enum NativeIoError {
    Io(std::io::Error),
}

impl core::fmt::Display for NativeIoError {
    fn fmt(&self, f: &mut core::fmt::Formatter<'_>) -> core::fmt::Result {
        match self {
            Self::Io(e) => write!(f, "io: {e}"),
        }
    }
}

impl std::error::Error for NativeIoError {}
impl embedded_io_async::Error for NativeIoError {
    fn kind(&self) -> ErrorKind {
        ErrorKind::Other
    }
}

impl ErrorType for NativeIo {
    type Error = NativeIoError;
}

impl Read for NativeIo {
    async fn read(&mut self, buf: &mut [u8]) -> Result<usize, Self::Error> {
        match self {
            Self::Tcp(s) => s.read(buf).await.map_err(NativeIoError::Io),
            Self::Tls(s) => s.read(buf).await.map_err(NativeIoError::Io),
        }
    }
}

impl Write for NativeIo {
    async fn write(&mut self, buf: &[u8]) -> Result<usize, Self::Error> {
        match self {
            Self::Tcp(s) => s.write(buf).await.map_err(NativeIoError::Io),
            Self::Tls(s) => s.write(buf).await.map_err(NativeIoError::Io),
        }
    }

    async fn flush(&mut self) -> Result<(), Self::Error> {
        match self {
            Self::Tcp(s) => s.flush().await.map_err(NativeIoError::Io),
            Self::Tls(s) => s.flush().await.map_err(NativeIoError::Io),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn assert_send<T: Send>() {}

    #[test]
    fn native_io_is_send() {
        assert_send::<NativeIo>();
    }

    #[tokio::test]
    async fn tcp_variant_roundtrips_bytes() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let srv = tokio::spawn(async move {
            use tokio::io::{AsyncReadExt, AsyncWriteExt};
            let (mut s, _) = listener.accept().await.unwrap();
            let mut buf = [0u8; 4];
            s.read_exact(&mut buf).await.unwrap();
            assert_eq!(&buf, b"ping");
            s.write_all(b"pong").await.unwrap();
        });

        let stream = TcpStream::connect(addr).await.unwrap();
        let mut io = NativeIo::Tcp(FromTokio::new(stream));
        io.write_all(b"ping").await.unwrap();
        io.flush().await.unwrap();
        let mut buf = [0u8; 4];
        io.read_exact(&mut buf).await.unwrap();
        assert_eq!(&buf, b"pong");
        srv.await.unwrap();
    }
}
```

`mod.rs` 增:

```rust
#[cfg(all(feature = "backend-rustmqtt", not(target_arch = "wasm32")))]
pub mod native_io;
```

- [ ] **Step 2: 跑测试确认失败**

Run: `cd core && cargo test -p notice-mqtt --lib -- native_io::tests`
Expected: FAIL(模块未挂载 / `NativeIo` 未定义)

- [ ] **Step 3: 挂载模块并跑测试**

```bash
cd core && cargo test -p notice-mqtt --lib -- native_io::tests   # 期望:2 passed
```

- [ ] **Step 4: 提交**

```bash
git add core/notice-mqtt/src/backend/mod.rs core/notice-mqtt/src/backend/native_io.rs
git commit -m "feat(notice-mqtt): NativeIo 传输枚举(trait 委托,单一单态化点)"
```

### Task 5: rustmqtt 原生分支接 transport + 连接预算与 SUBACK 契约分离

**Files:**
- Modify: `core/notice-mqtt/src/backend/rustmqtt.rs`(常量区约 :216、类型别名约 :235、`connect_phase_a` 约 :477-500、SUBACK deadline 约 :543-546)
- Test: `core/notice-mqtt/tests/mqtt_integration.rs`(新增 TLS 负例)

**Interfaces:**
- Consumes: `MqttConfig.transport`(Task 2)、`NativeIo`(Task 4)、`tls::client_config`(Task 3)
- Produces: 原生 `connect()` 按 `transport` 建连;新常量 `CONNECT_TIMEOUT`

- [ ] **Step 1: 写失败测试(负例:明文 broker + transport=tls 必须失败)**

在 `tests/mqtt_integration.rs` 末尾追加(复用文件已有的 `broker()` 与 `broker_up()`):

```rust
#[tokio::test]
async fn tls_transport_against_plaintext_broker_fails() {
    let (host, port) = broker();
    if !broker_up(&host, port) {
        eprintln!("SKIP: broker 未运行({host}:{port})");
        return;
    }
    let cfg = MqttConfig {
        host,
        port,
        token: std::env::var("NOTICE_TEST_TOKEN").unwrap_or_default(),
        subscribe_topic: "notice/#".into(),
        transport: notice_mqtt::MqttTransport::Tls, // 明文端口上做 TLS 握手,必失败
        ..Default::default()
    };
    let client = MqttClient::new(cfg);
    let err = client.connect().await.expect_err("明文 broker 上 TLS 握手应失败");
    assert!(matches!(err, notice_mqtt::MqttError::Connect));
}
```

- [ ] **Step 2: 跑测试确认失败**

```bash
cd server && go run . &
cd core && cargo test -p notice-mqtt --test mqtt_integration -- tls_transport_against_plaintext_broker_fails --nocapture
```
Expected: FAIL,`expect_err` 报"连接成功"(当前 transport 被忽略,仍走明文 TCP)

- [ ] **Step 3: 实现分派与超时分离**

在 `rustmqtt.rs` 常量区新增:

```rust
/// 连接阶段预算:含 TCP/TLS(或 WS 升级)+ CONNECT/CONNACK。
/// 与命令契约的 CMD_TIMEOUT(5s)分开:WSS 首连含 DNS+TCP+TLS+HTTP 升级握手,5s 不够。
const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
```

把 `connect_phase_a` 里原有的"建 TcpStream 再 FromTokio"两行替换为:

```rust
        // ⚠️ 必须在 async 块**外**预取(与 :483-489 既有做法一致):块内直接读 self.cfg
        // 会与后面的 &mut self 写入(connected/session_present)冲突,借用检查不过。
        let transport_kind = self.cfg.transport;          // MqttTransport 是 Copy
        let extra_pem = self.cfg.extra_tls_root_pem.clone();

        let transport: NativeIo = match transport_kind {
            MqttTransport::Tcp => {
                let stream = TcpStream::connect((host.as_str(), port))
                    .await
                    .map_err(|_| MqttError::Connect)?;
                NativeIo::Tcp(FromTokio::new(stream))
            }
            MqttTransport::Tls => {
                let tcp = TcpStream::connect((host.as_str(), port))
                    .await
                    .map_err(|_| MqttError::Connect)?;
                // 用预取的 extra_pem(Task 9 的 ca_pem → extra_tls_root_pem);
                // 生产构建下 tls.rs 忽略它(消费侧门禁),测试/Android debug 下生效。
                let connector = tokio_rustls::TlsConnector::from(
                    crate::backend::tls::client_config(extra_pem.as_deref()),
                );
                let server_name = rustls::pki_types::ServerName::try_from(host.clone())
                    .map_err(|_| MqttError::Connect)?;
                let tls = connector.connect(server_name, tcp).await.map_err(|_| MqttError::Connect)?;
                NativeIo::Tls(FromTokio::new(tls))
            }
            // Ws/Wss 在 Task 8 落地;本任务显式失败,Task 8 删除该分支与其负例
            MqttTransport::Ws | MqttTransport::Wss => return Err(MqttError::Connect),
        };
```

配套改动(逐条):
0. 上面两行 `let transport_kind / extra_pem` 放进 `connect_phase_a` 的预取组(`:483-489`,与 host/port/token 同处),不要在 async 块内读 `self.cfg`。
1. `type NativeTransport = FromTokio<TcpStream>;` 与 `NativeClient` 的泛型参数全部换成 `NativeIo`,删除旧别名。
2. `use` 增加 `crate::backend::native_io::NativeIo`、`MqttTransport`、`tokio_rustls`。
3. 连接阶段的 deadline **由调用方传入,共三处**:`:584`(首连)、`:644`(自动重连)、`:657`(force_reconnect)的 `Instant::now() + CMD_TIMEOUT` 全部改为 `CONNECT_TIMEOUT`(只改 :584 会让重连路径仍是 5s)。`:604` 那处是命令 deadline,保持 `CMD_TIMEOUT`。
4. SUBACK 契约(约 :543-546)另起 deadline `Instant::now() + CMD_TIMEOUT`,不再复用连接阶段那一个。

- [ ] **Step 4: 跑测试确认通过 + TCP 不退化**

```bash
cd core
cargo test -p notice-mqtt --test mqtt_integration -- --test-threads=1 --nocapture
cargo test -p notice-mqtt --lib
cargo clippy -p notice-mqtt --all-targets -- -D warnings
```

- [ ] **Step 5: 提交**

```bash
git add core/notice-mqtt/src/backend/rustmqtt.rs core/notice-mqtt/tests/mqtt_integration.rs
git commit -m "feat(notice-mqtt): 原生 connect 按 transport 分派(TCP/TLS)+ 连接预算与 SUBACK 契约分离"
```

### Task 6: 本地 mqtts 世界线 + TLS 集成用例

**Files:**
- Create: `core/notice-mqtt/tests/tls_worldline.sh`
- Create: `core/notice-mqtt/tests/tls_ws_integration.rs`
- Modify: `docs/superpowers/notes/2026-09-22-tls-wss-spike-and-worldline.md`(填世界线用法)

**Interfaces:**
- Produces: 可复跑命令 `bash core/notice-mqtt/tests/tls_worldline.sh up|down`;世界线端点 `tls://127.0.0.1:8883`、CA 路径 `core/notice-mqtt/tests/.worldline/ca.pem`
- Consumes: Task 3 的 `test-tls-root`、Task 5 的分派

- [ ] **Step 1: 写世界线脚本**

`core/notice-mqtt/tests/tls_worldline.sh`:

```bash
#!/usr/bin/env bash
# 本地 mqtts/wss 世界线(mqtts 部分;wss 由 Task 8 追加在 up/down 里)。
# 用法: bash core/notice-mqtt/tests/tls_worldline.sh up|down
# 前置: 本地 mochi broker 已在 9091 监听(server 目录 go run .)。
set -eo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
DIR="$SCRIPT_DIR/.worldline"
ACTION="$1"
HTTP_PORT=9091   # 本地 mochi 明文端口(如需改,直接改这里)
TLS_PORT=8883    # mqtts 对外端口(如需改,直接改这里)
mkdir -p "$DIR"

gen_certs() {
  if [ -f "$DIR/ca.pem" ]; then return 0; fi
  openssl req -x509 -newkey rsa:2048 -nodes -days 3650 -keyout "$DIR/ca.key" -out "$DIR/ca.pem" -subj "/CN=notice-worldline-ca" -addext "basicConstraints=critical,CA:TRUE"
  openssl req -newkey rsa:2048 -nodes -keyout "$DIR/server.key" -out "$DIR/server.csr" -subj "/CN=localhost"
  printf "subjectAltName=DNS:localhost,IP:127.0.0.1\n" > "$DIR/san.cnf"
  openssl x509 -req -in "$DIR/server.csr" -CA "$DIR/ca.pem" -CAkey "$DIR/ca.key" -CAcreateserial -out "$DIR/server.pem" -days 3650 -extfile "$DIR/san.cnf"
}

case "$ACTION" in
  up)
    gen_certs
    # 宿主无 socat(实测 command -v socat = MISSING,只有 alpine/socat 镜像)→ 用容器跑,并校验真的起来了
    docker rm -f notice-worldline-mqtts >/dev/null 2>&1 || true
    docker run -d --name notice-worldline-mqtts --network host -v "$DIR":/certs:ro alpine/socat \
      OPENSSL-LISTEN:"$TLS_PORT",reuseaddr,fork,cert=/certs/server.pem,key=/certs/server.key,verify=0 TCP:127.0.0.1:"$HTTP_PORT" >/dev/null
    sleep 1
    docker ps --filter name=notice-worldline-mqtts --format "{{.Names}}" | grep -q . || { echo "FAIL: mqtts 世界线未起来" >&2; exit 1; }
    echo "mqtts 就绪: tls://127.0.0.1:$TLS_PORT   CA: $DIR/ca.pem"
    ;;
  down)
    if [ -f "$DIR/socat.pid" ]; then kill "$(cat "$DIR/socat.pid")" 2>/dev/null || true; rm -f "$DIR/socat.pid"; fi
    echo "世界线已停"
    ;;
  *)
    echo "用法: $0 up|down" >&2
    exit 2
    ;;
esac
```

- [ ] **Step 2: 写集成测试**

`core/notice-mqtt/tests/tls_ws_integration.rs`:

```rust
#![cfg(feature = "test-tls-root")]

//! 本地 TLS/WSS 集成测试:需先 bash tests/tls_worldline.sh up 且本地 broker 在跑。
//! 未就绪时 SKIP(与 mqtt_integration.rs 同口径)。

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use notice_mqtt::{ConnectionState, MqttClient, MqttConfig, MqttEventListener, MqttTransport};
use notice_protocol::model::NoticeMessage;

#[derive(Default)]
struct Recorder {
    connected: AtomicBool,
    messages: Mutex<Vec<String>>,
}

impl MqttEventListener for Recorder {
    fn on_message(&self, _t: String, m: NoticeMessage, _raw: String) {
        self.messages.lock().unwrap().push(m.content);
    }
    fn on_connection_state(&self, s: ConnectionState) {
        if s == ConnectionState::Connected {
            self.connected.store(true, Ordering::SeqCst);
        }
    }
}

fn worldline_ca() -> Option<String> {
    let p = format!("{}/tests/.worldline/ca.pem", env!("CARGO_MANIFEST_DIR"));
    std::fs::metadata(&p).ok().map(|_| p)
}

async fn wait_connected(r: &Arc<Recorder>, secs: u64) -> bool {
    for _ in 0..(secs * 10) {
        if r.connected.load(Ordering::SeqCst) {
            return true;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    false
}

#[tokio::test]
async fn mqtts_connects_and_receives() {
    let Some(ca) = worldline_ca() else {
        eprintln!("SKIP: 世界线未就绪(先跑 tests/tls_worldline.sh up)");
        return;
    };
    std::env::set_var("NOTICE_TEST_TLS_ROOT_PEM", ca);

    let rec = Arc::new(Recorder::default());
    let client = MqttClient::new(MqttConfig {
        host: "127.0.0.1".into(),
        port: 8883,
        token: "notice123".into(),
        subscribe_topic: "notice/unit/mqtts-rt".into(),   // 唯一精确主题:与 mqtt_integration.rs 同约定,避免交叉收包
        transport: MqttTransport::Tls,
        ..Default::default()
    });
    client.set_listener(rec.clone());
    client.connect().await.expect("mqtts 连接应成功");
    assert!(wait_connected(&rec, 10).await, "应进入 Connected");

    let publisher = MqttClient::new(MqttConfig {
        host: "127.0.0.1".into(),
        port: 9091,
        token: "notice123".into(),
        subscribe_topic: "notice/dummy".into(),   // 发布端不订阅业务主题
        ..Default::default()
    });
    publisher.set_listener(Arc::new(Recorder::default()));
    publisher.connect().await.expect("明文发布端应连上");
    publisher.publish("notice/unit/mqtts-rt", "tls-worldline-hello".into()).await.expect("发布应成功");

    for _ in 0..50 {
        if rec.messages.lock().unwrap().iter().any(|m| m == "tls-worldline-hello") {
            let _ = client.disconnect().await;
            let _ = publisher.disconnect().await;
            return;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    panic!("mqtts 客户端未收到发布的消息");
}
```

- [ ] **Step 3: 跑起来(先 SKIP 再 PASS)**

```bash
cd server && go run . &
bash core/notice-mqtt/tests/tls_worldline.sh up
cd core && cargo test -p notice-mqtt --features test-tls-root --test tls_ws_integration -- --test-threads=1 --nocapture
bash ../core/notice-mqtt/tests/tls_worldline.sh down
```
Expected: 未起世界线时打印 SKIP;`up` 之后 PASS。若 FAIL 且报握手错误,确认 `NOTICE_TEST_TLS_ROOT_PEM` 指向 `ca.pem`(不是服务端证书)。

- [ ] **Step 4: 记录到 note 并提交**

```bash
git add core/notice-mqtt/tests/tls_worldline.sh core/notice-mqtt/tests/tls_ws_integration.rs docs/superpowers/notes/2026-09-22-tls-wss-spike-and-worldline.md
git commit -m "test(notice-mqtt): 本地 mqtts 世界线(socat+自签 CA)与 TLS 集成用例"
```

### Task 7: ws_native.rs — 驱动任务 + 有界通道桥

**Files:**
- Create: `core/notice-mqtt/src/backend/ws_native.rs`
- Modify: `core/notice-mqtt/src/backend/native_io.rs`(`NativeIoError` 加 `Ws(String)` 变体)
- Modify: `core/notice-mqtt/src/backend/mod.rs`

**Interfaces:**
- Produces: `pub(crate) struct WsBridge`(实现 `embedded_io_async::{Read,Write}`)、`pub(crate) async fn connect_ws(url: &str, client_config: Option<Arc<rustls::ClientConfig>>) -> Result<WsBridge, MqttError>`
- Consumes: Task 4 的 `NativeIoError`、Task 3 的 `tls::client_config`

- [ ] **Step 1: 写失败测试(本地 WS 回显服务,不涉及 MQTT)**

`core/notice-mqtt/src/backend/ws_native.rs`:

```rust
#![cfg(all(feature = "backend-rustmqtt", not(target_arch = "wasm32")))]

//! 原生 WS/WSS 传输桥:tungstenite 帧流 <-> embedded_io_async 字节流。
//!
//! 与 wasm 版(backend/ws_transport.rs)的关键差异:wasm 靠浏览器事件回调推帧,原生没有等价物,
//! 故自建**驱动任务**(持 WebSocketStream,select 读写两路),用有界通道把帧送进读侧;
//! 通道满 = 传输故障 —— 驱动任务会 close,读侧立即感知(与 wasm 口径一致)。

use std::sync::Arc;

use embedded_io_async::{ErrorType, Read, Write};
use futures::{SinkExt, StreamExt};
use tokio::sync::mpsc;
use tokio::task::JoinHandle;
use tokio_tungstenite::tungstenite::client::IntoClientRequest;
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::{connect_async_tls_with_config, Connector};

use crate::backend::native_io::NativeIoError;
use crate::MqttError;

const CHANNEL_CAP: usize = 32;

pub(crate) struct WsBridge {
    inbound: mpsc::Receiver<Result<Vec<u8>, NativeIoError>>,
    outbound: mpsc::Sender<Vec<u8>>,
    task: JoinHandle<()>,
    pending: Vec<u8>,
    offset: usize,
}

impl Drop for WsBridge {
    fn drop(&mut self) {
        self.task.abort();
    }
}

/// 连接 WS(client_config=None)或 WSS(client_config=Some)(见 spec K3:显式 Connector,发子协议 mqtt,根路径)。
pub(crate) async fn connect_ws(
    url: &str,
    client_config: Option<Arc<rustls::ClientConfig>>,
) -> Result<WsBridge, MqttError> {
    let mut request = url.into_client_request().map_err(|_| MqttError::Connect)?;
    request
        .headers_mut()
        .insert("Sec-WebSocket-Protocol", "mqtt".parse().expect("静态头合法"));
    let connector = client_config.map(Connector::Rustls);
    let (stream, _resp) = connect_async_tls_with_config(request, None, false, connector)
        .await
        .map_err(|_| MqttError::Connect)?;

    let (in_tx, inbound) = mpsc::channel::<Result<Vec<u8>, NativeIoError>>(CHANNEL_CAP);
    let (outbound, mut out_rx) = mpsc::channel::<Vec<u8>>(CHANNEL_CAP);

    // 在 actor 所在 tokio 运行时里起驱动任务(actor future 自身非 Send,不能 spawn 自己)。
    let task = tokio::spawn(async move {
        let (mut sink, mut source) = stream.split();
        loop {
            tokio::select! {
                frame = source.next() => match frame {
                    Some(Ok(Message::Binary(bytes))) => {
                        if let Err(mpsc::error::TrySendError::Full(_)) = in_tx.try_send(Ok(bytes)) {
                            let _ = sink.send(Message::Close(None)).await; // 读侧通道满 = 传输故障(fail-fast)
                            break;
                        }
                    }
                    Some(Ok(Message::Ping(payload))) => { let _ = sink.send(Message::Pong(payload)).await; }
                    Some(Ok(Message::Close(_))) | None => {
                        let _ = in_tx.send(Err(NativeIoError::Ws("ws closed".into()))).await;
                        break;
                    }
                    Some(Ok(_)) => {}
                    Some(Err(err)) => {
                        let _ = in_tx.send(Err(NativeIoError::Ws(err.to_string()))).await;
                        break;
                    }
                },
                outgoing = out_rx.recv() => match outgoing {
                    Some(bytes) => { if sink.send(Message::Binary(bytes)).await.is_err() { break; } }
                    None => { let _ = sink.send(Message::Close(None)).await; break; }
                },
            }
        }
    });

    Ok(WsBridge { inbound, outbound, task, pending: Vec::new(), offset: 0 })
}

impl ErrorType for WsBridge {
    type Error = NativeIoError;
}

impl Read for WsBridge {
    async fn read(&mut self, buf: &mut [u8]) -> Result<usize, Self::Error> {
        if self.offset >= self.pending.len() {
            let frame = self.inbound.recv().await.ok_or(NativeIoError::Ws("ws closed".into()))??;
            self.pending = frame;
            self.offset = 0;
            if self.pending.is_empty() {
                continue; // 空 Binary 帧必须跳过:rust-mqtt 把 Ok(0) 当 UnexpectedEOF(io/read.rs:28)
            }
        }
        let n = core::cmp::min(buf.len(), self.pending.len() - self.offset);
        buf[..n].copy_from_slice(&self.pending[self.offset..self.offset + n]);
        self.offset += n;
        Ok(n)
    }
}

impl Write for WsBridge {
    async fn write(&mut self, buf: &[u8]) -> Result<usize, Self::Error> {
        self.outbound.try_send(buf.to_vec()).map_err(|e| match e {
            mpsc::error::TrySendError::Full(_) => NativeIoError::Ws("outbound full (传输故障)".into()),
            mpsc::error::TrySendError::Closed(_) => NativeIoError::Ws("ws closed".into()),
        })?;
        Ok(buf.len())
    }

    async fn flush(&mut self) -> Result<(), Self::Error> {
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::net::TcpListener;

    #[tokio::test]
    async fn ws_bridge_roundtrips_bytes_through_local_echo() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let server = tokio::spawn(async move {
            let (tcp, _) = listener.accept().await.unwrap();
            let mut ws = tokio_tungstenite::accept_hdr_async(tcp, |req: &tokio_tungstenite::tungstenite::handshake::server::Request, mut resp: tokio_tungstenite::tungstenite::handshake::server::Response| {
                // 客户端请求了 Sec-WebSocket-Protocol: mqtt;服务端不回填该头 → 客户端报
                // SubProtocolError::NoSubProtocol(tungstenite client.rs:258-261),accept_async 必 panic。
                if let Some(sp) = req.headers().get("Sec-WebSocket-Protocol") {
                    resp.headers_mut().insert("Sec-WebSocket-Protocol", sp.clone());
                }
                Ok(resp)
            }).await.unwrap();
            while let Some(Ok(msg)) = ws.next().await {
                if let Message::Binary(bytes) = msg {
                    ws.send(Message::Binary(bytes)).await.unwrap();
                }
            }
        });

        let mut bridge = connect_ws(&format!("ws://{addr}/"), None).await.expect("ws 连接应成功");
        bridge.write_all(b"hello-bridge").await.unwrap();
        let mut buf = [0u8; 12];
        bridge.read_exact(&mut buf).await.unwrap();
        assert_eq!(&buf, b"hello-bridge");
        drop(bridge);
        server.abort();
    }
}
```

`native_io.rs` 的 `NativeIoError` 扩展(加变体 + Display 分支):

```rust
pub(crate) enum NativeIoError {
    Io(std::io::Error),
    Ws(String), // WS 桥错误(握手/关闭/帧通道故障)
}

impl core::fmt::Display for NativeIoError {
    fn fmt(&self, f: &mut core::fmt::Formatter<'_>) -> core::fmt::Result {
        match self {
            Self::Io(e) => write!(f, "io: {e}"),
            Self::Ws(msg) => write!(f, "ws: {msg}"),
        }
    }
}
```

`mod.rs` 增:

```rust
#[cfg(all(feature = "backend-rustmqtt", not(target_arch = "wasm32")))]
pub mod ws_native;
```

- [ ] **Step 2: 跑测试确认失败**

Run: `cd core && cargo test -p notice-mqtt --lib -- ws_native::tests`
Expected: FAIL(`WsBridge`/`connect_ws` 未定义)

- [ ] **Step 3: 实现(上面的代码即实现)并跑测试**

```bash
cd core && cargo test -p notice-mqtt --lib -- ws_native::tests    # 期望:1 passed
cargo clippy -p notice-mqtt --all-targets -- -D warnings
```

- [ ] **Step 4: 提交**

```bash
git add core/notice-mqtt/src/backend/mod.rs core/notice-mqtt/src/backend/ws_native.rs core/notice-mqtt/src/backend/native_io.rs
git commit -m "feat(notice-mqtt): 原生 WS 桥(驱动任务+有界通道)与单测"
```

### Task 8: WSS 接入 + 世界线扩展 + 端到端 wss 用例

**Files:**
- Modify: `core/notice-mqtt/src/backend/native_io.rs`(加 `Ws/Wss` 变体与委托分支)
- Modify: `core/notice-mqtt/src/backend/rustmqtt.rs`(替换 Task 5 的临时 `Ws | Wss => Err(...)`)
- Modify: `core/notice-mqtt/tests/tls_worldline.sh`(up/down 里加 wss)
- Modify: `core/notice-mqtt/tests/tls_ws_integration.rs`(加 wss 用例)

**Interfaces:**
- Consumes: Task 7 的 `connect_ws`、Task 3 的 `client_config(extra_pem)`
- Produces: `MqttTransport::Ws/Wss` 原生可用;世界线增加 `wss://localhost:8443/`(Caddy 终止 TLS → 9092)

- [ ] **Step 1: 写失败测试(wss 用例)**

在 `tests/tls_ws_integration.rs` 追加(与 mqtts 用例同结构,只换端口与 transport):

```rust
#[tokio::test]
async fn wss_connects_and_receives() {
    let Some(ca) = worldline_ca() else {
        eprintln!("SKIP: 世界线未就绪(先跑 tests/tls_worldline.sh up)");
        return;
    };
    std::env::set_var("NOTICE_TEST_TLS_ROOT_PEM", ca);

    let rec = Arc::new(Recorder::default());
    let client = MqttClient::new(MqttConfig {
        host: "localhost".into(), // 证书 SAN 是 localhost/127.0.0.1,用前者避开 SNI 与 IP 校验差异
        port: 8443,
        token: "notice123".into(),
        subscribe_topic: "notice/unit/wss-rt".into(),     // 唯一精确主题
        transport: MqttTransport::Wss,
        ..Default::default()
    });
    client.set_listener(rec.clone());
    client.connect().await.expect("wss 连接应成功");
    assert!(wait_connected(&rec, 10).await, "应进入 Connected");

    let publisher = MqttClient::new(MqttConfig {
        host: "127.0.0.1".into(),
        port: 9091,
        token: "notice123".into(),
        subscribe_topic: "notice/dummy".into(),   // 发布端不订阅业务主题
        ..Default::default()
    });
    publisher.set_listener(Arc::new(Recorder::default()));
    publisher.connect().await.expect("明文发布端应连上");
    publisher.publish("notice/unit/wss-rt", "wss-worldline-hello".into()).await.expect("发布应成功");

    for _ in 0..50 {
        if rec.messages.lock().unwrap().iter().any(|m| m == "wss-worldline-hello") {
            let _ = client.disconnect().await;
            let _ = publisher.disconnect().await;
            return;
        }
        tokio::time::sleep(Duration::from_millis(100)).await;
    }
    panic!("wss 客户端未收到发布的消息");
}
```

- [ ] **Step 2: 跑测试确认失败**

Run: `cd core && cargo test -p notice-mqtt --features test-tls-root --test tls_ws_integration -- wss_connects_and_receives --nocapture`
Expected: FAIL(`transport=wss` 目前直接返回 Connect —— Task 5 的临时分支)

- [ ] **Step 3: 实现 NativeIo 的 Ws/Wss 与分派**

`native_io.rs`:

```rust
use crate::backend::ws_native::WsBridge;

pub(crate) enum NativeIo {
    Tcp(FromTokio<TcpStream>),
    Tls(FromTokio<TlsStream<TcpStream>>),
    Ws(WsBridge),
    Wss(WsBridge),
}
```
四个 `Read/Write` 委托分支各加 `Self::Ws(s) | Self::Wss(s) => ...`(与既有两分支同形)。

`rustmqtt.rs` 把 Task 5 的临时分支替换为:

```rust
            MqttTransport::Ws => {
                let bridge = crate::backend::ws_native::connect_ws(&format!("ws://{host}:{port}/"), None).await?;
                NativeIo::Ws(bridge)
            }
            MqttTransport::Wss => {
                let bridge = crate::backend::ws_native::connect_ws(
                    &format!("wss://{host}:{port}/"),
                    Some(crate::backend::tls::client_config(extra_pem.as_deref())),   // extra_pem 同 Task 5 预取
                )
                .await?;
                NativeIo::Wss(bridge)
            }
```

- [ ] **Step 4: 世界线加 wss(Caddy 终止 TLS → mochi 的 9092)**

在 `tls_worldline.sh` 里加(`gen_certs` 之后):

```bash
  up)
    gen_certs
    # mqtts(容器 socat,同 Task 6)
    docker rm -f notice-worldline-mqtts >/dev/null 2>&1 || true
    docker run -d --name notice-worldline-mqtts --network host -v "$DIR":/certs:ro alpine/socat \
      OPENSSL-LISTEN:"$TLS_PORT",reuseaddr,fork,cert=/certs/server.pem,key=/certs/server.key,verify=0 TCP:127.0.0.1:"$HTTP_PORT" >/dev/null
    sleep 1
    # wss:Caddy 用同一 CA 签的服务端证书终止 TLS,回源到 mochi 的 WebSocket 监听 9092
    cat > "$DIR/Caddyfile" <<EOF
:8443 {
    tls $DIR/server.pem $DIR/server.key
    reverse_proxy 127.0.0.1:9092
}
EOF
    docker rm -f notice-worldline-wss >/dev/null 2>&1 || true
    docker run -d --name notice-worldline-wss --network host -v "$DIR":/certs:ro -v "$DIR/Caddyfile":/etc/caddy/Caddyfile:ro caddy:latest >/dev/null
    echo "mqtts 就绪: tls://127.0.0.1:$TLS_PORT"
    echo "wss   就绪: wss://localhost:8443/   CA: $DIR/ca.pem"
    ;;
  down)
    docker rm -f notice-worldline-wss >/dev/null 2>&1 || true
    if [ -f "$DIR/socat.pid" ]; then kill "$(cat "$DIR/socat.pid")" 2>/dev/null || true; rm -f "$DIR/socat.pid"; fi
    echo "世界线已停"
    ;;
```
(注:Caddyfile 里的 `$DIR` 由 heredoc 展开,故用不带引号的 `<<EOF`;若想避免展开改用 `<<'EOF'` 并把路径写死为 `/certs`。)

- [ ] **Step 5: 全量跑(世界线 up → 两条用例 → down)**

```bash
cd server && go run . &
bash core/notice-mqtt/tests/tls_worldline.sh up
cd core && cargo test -p notice-mqtt --features test-tls-root --test tls_ws_integration -- --test-threads=1 --nocapture
bash ../core/notice-mqtt/tests/tls_worldline.sh down
```
Expected: `mqtts_connects_and_receives` 与 `wss_connects_and_receives` 均 PASS。

- [ ] **Step 6: 提交**

```bash
git add core/notice-mqtt/src/backend/native_io.rs core/notice-mqtt/src/backend/rustmqtt.rs core/notice-mqtt/tests/tls_worldline.sh core/notice-mqtt/tests/tls_ws_integration.rs
git commit -m "feat(notice-mqtt): WSS 接入(显式 Connector)+ 世界线 wss 段与端到端用例"
```

## Phase B — FFI 与 Android 宿主(任务 9–14)

### Task 9: FFI connect_with + 绑定重生成 + 两处假实现

**Files:**
- Modify: `core/notice-mqtt/src/lib.rs`(加 `extra_tls_root_pem` 字段)、`core/notice-mqtt/src/wasm.rs`(字面量补字段)
- Modify: `core/notice-ffi/src/lib.rs`(`NoticeClient::connect_with`)
- Modify(生成): `client/android/app/src/main/java/com/notice/android/ffi/notice_ffi.kt`(ktgen 重写,勿手改)
- Modify: `client/android/app/src/test/java/com/notice/android/data/NoopKernelClient.kt` 与 `.../androidTest/.../data/NoopKernelClient.kt`

**Interfaces:**
- Produces(Kotlin): `NtNoticeClientInterface.connectWith(transport: String, host: String, port: UShort, token: String, subscribeTopic: String, caPem: String?)`(生成名以 ktgen 实际输出为准)
- Consumes: Task 2 的 `MqttTransport::parse`

> **与 spec §4.4 的差异(需回填 spec)**:`extra_tls_root_pem` 字段**不做 cfg 门禁**(否则 `wasm.rs` 的全字段字面量再次 E0063);门禁落在**消费侧** `tls.rs`(生产构建不编译注入路径),安全等价。

- [ ] **Step 1: 内核加字段(Always,默认 None)**

`src/lib.rs` 的 `MqttConfig` 增字段 + `Default` 补 `None`:

```rust
    /// 额外信任根(PEM,测试用)。仅在 feature test-tls-root 构建下被 tls.rs 消费;生产构建忽略。
    pub extra_tls_root_pem: Option<Vec<u8>>,
```
`src/wasm.rs` 的字面量补 `extra_tls_root_pem: None,`。

- [ ] **Step 2: FFI 新增方法**

`core/notice-ffi/src/lib.rs` 的 `impl NoticeClient` 内新增(`connect` 保留为 TCP 别名):

```rust
    /// 以指定传输连接。transport ∈ "tcp"|"tls"|"ws"|"wss"(大小写不敏感);非法值返回 ConnectFailed。
    /// ca_pem 为可选额外信任根(仅 feature test-tls-root 构建生效;生产构建忽略)。
    pub async fn connect_with(
        &self,
        transport: String,
        host: String,
        port: u16,
        token: String,
        subscribe_topic: String,
        ca_pem: Option<String>,
    ) -> Result<(), NoticeError> {
        let transport = notice_mqtt::MqttTransport::parse(&transport).ok_or(NoticeError::ConnectFailed)?; // 直接用内核公开的 parse,勿自造 helper
        self.connect_inner(Some(transport), host, port, token, subscribe_topic, ca_pem).await
    }
```
实现方式:把现有 `connect` 的方法体抽成私有 `connect_inner(&self, transport: Option<MqttTransport>, ...)`(`None` ⇒ `Tcp`),`connect` 改为 `self.connect_inner(None, host, port, token, subscribe_topic, None).await`;`ca_pem` 写入 `extra_tls_root_pem: ca_pem.map(String::into_bytes)`。transport 解析失败 ⇒ `Err(NoticeError::ConnectFailed)`。

- [ ] **Step 3: 重新生成 Kotlin 绑定并补假实现**

```bash
bash client/android/build-all.sh          # 步骤 1-3;这一步同时验证 .so 交叉编译仍可过
cd client/android && grep -n "connectWith\|connect_with" app/src/main/java/com/notice/android/ffi/notice_ffi.kt | head
```
在**两处** `NoopKernelClient`(test 与 androidTest)加同名方法,signature 与生成接口一致(`caPem: String?`)。

- [ ] **Step 4: 跑测试与门禁**

```bash
cd core && cargo test -p notice-ffi --features ffi_uniffi --locked
cargo clippy -p notice-ffi --all-targets --features ffi_uniffi -- -D warnings   # CI :52 口径
cd ../client/android && ./gradlew :app:compileDebugKotlin :app:testDebugUnitTest
```
Expected: 全绿;`NoticeRepositorySendTest`/`NoticeRepositoryIncomingTest`(用 `NoopKernelClient`)仍通过。

- [ ] **Step 5: 提交**

```bash
git add core/notice-mqtt/src/lib.rs core/notice-mqtt/src/wasm.rs core/notice-ffi/src/lib.rs core/Cargo.lock \
  client/android/app/src/main/java/com/notice/android/ffi/notice_ffi.kt \
  client/android/app/src/test/java/com/notice/android/data/NoopKernelClient.kt \
  client/android/app/src/androidTest/java/com/notice/android/data/NoopKernelClient.kt
git commit -m "feat(notice-ffi): connect_with(transport, ca_pem) + 重生成绑定与两处测试假实现"
```

**两处 NoopKernelClient 的 override 方法体(审核 I9,必须照抄,否则 `connectCalls` 断言静默失真):**

```kotlin
    override suspend fun connectWith(
        transport: String,
        host: String,
        port: UShort,
        token: String,
        subscribeTopic: String,
        caPem: String?,
    ) {
        connectCalls++
        lastTransport = transport
        lastHost = host
    }
```
(test 与 androidTest 两个文件各加一份;test 版沿用其既有 `connectCalls` 计数器。)

> **订正(审核 S8)**:`test-tls-root` 不改变任何 uniffi 导出接口,故 **API checksum 不变**;ktgen 用的是宿主 .so(必须包含新导出方法),与容器的 Android .so 是否带该 feature 无关。

### Phase B(续)— Android 宿主层(任务 10–14)

### Task 10: Android URL 解析契约(BrokerEndpoint)

**Files:**
- Create: `client/android/app/src/main/java/com/notice/android/data/BrokerEndpoint.kt`
- Create: `client/android/app/src/test/java/com/notice/android/data/BrokerEndpointTest.kt`

**Interfaces:**
- Produces: `data class BrokerEndpoint(val transport: String, val host: String, val port: Int)`、`data class HttpEndpoint(val scheme: String, val host: String, val port: Int)`、两者各自的 `parse(raw: String): T?`、`HttpEndpoint.baseUrl(): String`(无尾斜杠)
- 契约(审核 B1 已修):**带 `://` 但 scheme 不在白名单 → 一律 null**(否则 `mqtt://host:1883` 会被当裸 host:port 接受并落盘)

- [ ] **Step 1: 写失败测试**

```kotlin
package com.notice.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BrokerEndpointTest {
    @Test fun parsesFullUrl() {
        val e = BrokerEndpoint.parse("wss://9e6.myds.me:7777")!!
        assertEquals("wss", e.transport); assertEquals("9e6.myds.me", e.host); assertEquals(7777, e.port)
    }

    @Test fun bareHostPortDefaultsToTcp() {
        val e = BrokerEndpoint.parse("192.0.2.7:9091")!!
        assertEquals("tcp", e.transport); assertEquals("192.0.2.7", e.host); assertEquals(9091, e.port)
    }

    @Test fun schemeDefaultsFollowConvention() {
        assertEquals(443, BrokerEndpoint.parse("wss://example.com")!!.port)
        assertEquals(1883, BrokerEndpoint.parse("tcp://example.com")!!.port)
    }

    @Test fun rejectsGarbageAndForeignSchemes() {
        assertNull(BrokerEndpoint.parse(""))
        assertNull(BrokerEndpoint.parse("mqtt://host:1883"))    // 白名单外 scheme(回归:曾被当裸 host:port)
        assertNull(BrokerEndpoint.parse("https://host:443"))    // http(s) 属于 HttpEndpoint,不属于这里
        assertNull(BrokerEndpoint.parse("tcp://host:not-a-port"))
    }

    @Test fun httpEndpointIsStrictAndNormalizesBase() {
        assertEquals("https://9e6.myds.me:7777", HttpEndpoint.parse("https://9e6.myds.me:7777/")!!.baseUrl())
        assertEquals(443, HttpEndpoint.parse("https://example.com")!!.port)
        assertNull(HttpEndpoint.parse("mqtt://h:1"))
        assertNull(HttpEndpoint.parse("example.com:9090"))      // 裸 host:port 对 HTTP 侧一律拒绝(UI 提示补全)
    }
}
```

- [ ] **Step 2: 跑测试确认失败**

Run: `cd client/android && ./gradlew :app:testDebugUnitTest --tests "com.notice.android.data.BrokerEndpointTest"`
Expected: 编译失败(`BrokerEndpoint` 不存在)

- [ ] **Step 3: 实现**

```kotlin
package com.notice.android.data

import java.net.URI

/** MQTT 端点。契约:命中四个白名单 scheme 才按 URL 解析;含 "://" 但 scheme 不合法 → null;否则按裸 host[:port]。 */
data class BrokerEndpoint(val transport: String, val host: String, val port: Int) {
    companion object {
        private val SCHEMES = mapOf("tcp" to 1883, "tls" to 8883, "ws" to 80, "wss" to 443)

        fun parse(raw: String): BrokerEndpoint? {
            val text = raw.trim()
            if (text.isEmpty()) return null
            val known = SCHEMES.keys.firstOrNull { text.startsWith(it + "://", ignoreCase = true) }
            if (known == null) {
                // 关键:带 "://" 但不是白名单 scheme → 拒绝(别退化成裸 host:port,那会把 mqtt://host 当主机名)
                if (text.contains("://")) return null
                val idx = text.lastIndexOf(':')
                if (idx < 0) return text.takeIf { it.isNotBlank() }?.let { BrokerEndpoint("tcp", it, 1883) }
                val host = text.substring(0, idx)
                val port = text.substring(idx + 1).toIntOrNull() ?: return null
                return host.takeIf { it.isNotBlank() }?.let { BrokerEndpoint("tcp", it, port) }
            }
            return runCatching {
                val uri = URI(text)
                val h = uri.host ?: return null
                BrokerEndpoint(known, h, if (uri.port > 0) uri.port else SCHEMES.getValue(known))
            }.getOrNull()
        }
    }
}

/** HTTP 端点:只接受 http/https,默认 80/443;baseUrl() 无尾斜杠。 */
data class HttpEndpoint(val scheme: String, val host: String, val port: Int) {
    fun baseUrl(): String = "$scheme://$host:$port"

    companion object {
        fun parse(raw: String): HttpEndpoint? {
            val text = raw.trim()
            val scheme = when {
                text.startsWith("https://", ignoreCase = true) -> "https"
                text.startsWith("http://", ignoreCase = true) -> "http"
                else -> return null
            }
            return runCatching {
                val uri = URI(text)
                val h = uri.host ?: return null
                HttpEndpoint(scheme, h, if (uri.port > 0) uri.port else if (scheme == "https") 443 else 80)
            }.getOrNull()
        }
    }
}
```

- [ ] **Step 4: 跑测试确认通过**

Run: `cd client/android && ./gradlew :app:testDebugUnitTest --tests "com.notice.android.data.BrokerEndpointTest"`
Expected: PASS(5 条)

- [ ] **Step 5: 提交**

```bash
git add client/android/app/src/main/java/com/notice/android/data/BrokerEndpoint.kt client/android/app/src/test/java/com/notice/android/data/BrokerEndpointTest.kt
git commit -m "feat(android): URL 解析契约(白名单 scheme/裸 host:port/默认端口/尾斜杠)"
```

<!-- PLAN-END -->
### Task 11: NoticeConfigStore 两 URL 字段 + K6 迁移与哨兵

**Files:**
- Modify: `client/android/app/src/main/java/com/notice/android/data/NoticeConfigStore.kt`(含 :6-16 字段 KDoc、:42-45 哨兵 KDoc)
- Modify: `client/android/app/src/test/java/com/notice/android/data/NoticeConfigStoreTest.kt`(`:23/:60/:86` 构造 **+ `:88` 字段访问**)

**Interfaces:**
- Produces: `data class NoticeConfig(val brokerUrl: String, val httpUrl: String, val token: String, val subscribeTopic: String, val autoConnect: Boolean = false)`
- K6:`load()` 只读推导不落盘;`save()` 恒写新键 + 旧键镜像;旧键永不删除;`hasUserConfig() = contains("brokerUrl") || contains("host")`

- [ ] **Step 1: 改测试(先失败;含审核 B2 漏掉的 :88)**

```kotlin
    @Test fun notifyToggleDoesNotTouchConnectionConfig() {          // 原 :88 的 .host 字段访问
        val store = NoticeConfigStore(ctx, FakeConfigCipher())
        store.saveNotifyEnabled(false)
        store.save(NoticeConfig("tcp://10.0.0.1:9091", "http://10.0.0.1:9090", "tok-123", "notice/#", false))
        assertFalse("save(config) 不应重置通知开关", store.loadNotifyEnabled())
        assertEquals("通知开关不应影响连接配置", "tcp://10.0.0.1:9091", store.load().brokerUrl)
    }

    @Test fun freshInstallIsNotConfigured() {
        assertFalse(NoticeConfigStore(ctx, FakeConfigCipher()).hasUserConfig())
    }

    @Test fun legacyKeysMigrateInMemoryAndKeepSentinel() {
        prefs.edit().putString("host", "10.0.0.1").putInt("port", 9091).putInt("httpPort", 9090)
            .putString("token_enc", "enc:legacy").apply()
        val store = NoticeConfigStore(ctx, FakeConfigCipher())
        assertTrue("仅旧键存在也算已配置(否则升级后不拨号)", store.hasUserConfig())
        assertEquals("tcp://10.0.0.1:9091", store.load().brokerUrl)
        assertEquals("http://10.0.0.1:9090", store.load().httpUrl)
        assertFalse("迁移不得落盘新键", prefs.contains("brokerUrl"))
    }

    @Test fun corruptedUrlDegradesToUnconfigured() {
        prefs.edit().putString("brokerUrl", "mqtt://host:1883").putString("httpUrl", "junk").apply()
        assertEquals("非法值在 load() 降级为空串(spec §4.3),不抛", "", NoticeConfigStore(ctx, FakeConfigCipher()).load().brokerUrl)
    }

    @Test fun saveWritesNewKeysPlusLegacyMirror() {
        NoticeConfigStore(ctx, FakeConfigCipher())
            .save(NoticeConfig("wss://9e6.myds.me:7777", "https://9e6.myds.me:7777", "tok", "notice/#", false))
        assertEquals("wss://9e6.myds.me:7777", prefs.getString("brokerUrl", null))
        assertEquals("https://9e6.myds.me:7777", prefs.getString("httpUrl", null))
        assertEquals("9e6.myds.me", prefs.getString("host", null))
        assertEquals(7777, prefs.getInt("port", 0))
        assertEquals(7777, prefs.getInt("httpPort", 0))
    }
```

- [ ] **Step 2: 跑测试确认失败** → `cd client/android && ./gradlew :app:testDebugUnitTest --tests "com.notice.android.data.NoticeConfigStoreTest"` Expected: 编译失败

- [ ] **Step 3: 实现**

```kotlin
fun hasUserConfig(): Boolean = prefs.contains("brokerUrl") || prefs.contains("host")

private fun migratedBrokerUrl(): String {
    val host = prefs.getString("host", null) ?: return ""
    return "tcp://" + host + ":" + prefs.getInt("port", 9091)
}
private fun migratedHttpUrl(): String {
    val host = prefs.getString("host", null) ?: return ""
    return "http://" + host + ":" + prefs.getInt("httpPort", 9090)
}

fun load(): NoticeConfig {
    // spec §4.3:非法/损坏值降级为"未配置"(空串),绝不抛;预填默认值只在 UI 层(Task 13)
    val rawBroker = prefs.getString("brokerUrl", null) ?: migratedBrokerUrl()
    val rawHttp = prefs.getString("httpUrl", null) ?: migratedHttpUrl()
    val broker = if (BrokerEndpoint.parse(rawBroker) != null) rawBroker else ""
    val http = if (HttpEndpoint.parse(rawHttp) != null) rawHttp else ""
    return NoticeConfig(broker, http, loadToken(), prefs.getString("subscribeTopic", "notice/#")!!, prefs.getBoolean("autoConnect", false))
}

fun save(c: NoticeConfig) {
    val b = BrokerEndpoint.parse(c.brokerUrl) ?: throw IllegalArgumentException("Broker 地址非法: " + c.brokerUrl)
    val h = HttpEndpoint.parse(c.httpUrl) ?: throw IllegalArgumentException("HTTP 地址非法: " + c.httpUrl)
    prefs.edit()
        .putString("brokerUrl", c.brokerUrl).putString("httpUrl", c.httpUrl)
        .putString("host", b.host).putInt("port", b.port).putInt("httpPort", h.port)   // 旧键镜像(回滚兼容)
        .putString("token_enc", cipher.encrypt(c.token)).remove("token")
        .putString("subscribeTopic", c.subscribeTopic).putBoolean("autoConnect", c.autoConnect)
        .apply()
}
```
同步改 :6-16 字段 KDoc(host/port/httpPort → brokerUrl/httpUrl)与 :42-45 哨兵 KDoc(「以 save 必写的 host 键为准」已过时)。

- [ ] **Step 4: 跑测试确认通过**
- [ ] **Step 5: 提交**

```bash
git add client/android/app/src/main/java/com/notice/android/data/NoticeConfigStore.kt client/android/app/src/test/java/com/notice/android/data/NoticeConfigStoreTest.kt
git commit -m "feat(android): 配置改为 brokerUrl+httpUrl(旧键只读迁移/哨兵兼容/非法值降级)"
```

### Task 12: 连接与 HTTP 基址接入 httpUrl(+ 绝对 URL scheme 改写)

**Files:**
- Modify: `NoticeRepository.kt`(`:194/:197/:352`)、`ResourceUrlResolver.kt`(`:9-13/:36/:40-47` + **import HttpEndpoint**)、`NoticeConfigAccess.kt`(KDoc)
- Create: `client/android/app/src/main/java/com/notice/android/util/E2eTrustRoot.kt`
- Modify 测试: `ResourceUrlResolverTest.kt`(3 处构造 + 重写 `:40` 用例)、`MessageBodyViewTest.kt`(4 处)

- [ ] **Step 1: 写失败测试**

```kotlin
    @Test fun httpsBaseIsUsedForRelativePaths() { /* installForTest(NoticeConfig("wss://9e6.myds.me:7777","https://9e6.myds.me:7777",...)) → https 前缀 */ }
    @Test fun absoluteHttpUpgradedWhenHttpsAndSameHost() { /* http://9e6.myds.me:7777/x → https://9e6.myds.me:7777/x */ }
    @Test fun absoluteHttpKeptWhenHostDiffers() { /* http://other/x → 原样 */ }
    @Test fun mixedCaseSchemeIsUpgraded() { /* Http://9e6... → https://…(不能只 replacePrefix) */ }
```
(`relativeResourceUrlUsesHttpPortNotMqttPort` 在新模型下无独立 httpPort/mqttPort 之分 → **重写**为 `httpsBaseIsUsedForRelativePaths`。)

- [ ] **Step 2: 跑测试确认失败** → Expected: FAIL
- [ ] **Step 3: 实现**

```kotlin
import com.notice.android.data.HttpEndpoint   // 新增:ResourceUrlResolver 在 ui.markdown 包

class ResourceUrlResolver(private val ctx: Context) {
    @Volatile private var cachedBase: String? = null
    @Volatile private var cachedHttp: HttpEndpoint? = null

    /** 每实例一次解析:base 与解析产物一起缓存(spec §4.3「解析产物随配置缓存」)。 */
    private fun http(): HttpEndpoint? = cachedHttp ?: synchronized(this) {
        cachedHttp ?: NoticeConfigAccess.load(ctx)?.let { HttpEndpoint.parse(it.httpUrl) }
            ?.also { cachedHttp = it; cachedBase = it.baseUrl() }
    }

    fun absolute(destination: String): String {
        val cfg = http() ?: return destination
        val lower = destination.lowercase()
        if (lower.startsWith("https://")) return destination
        if (lower.startsWith("http://")) {
            if (cfg.scheme != "https") return destination
            val target = HttpEndpoint.parse(destination) ?: return destination
            return if (target.host == cfg.host && target.port == cfg.port)
                destination.replaceFirst(Regex("^http://", RegexOption.IGNORE_CASE), "https://")
            else destination
        }
        return cfg.baseUrl() + destination
    }
}
```
`NoticeRepository.kt`:

```kotlin
        val broker = BrokerEndpoint.parse(c.brokerUrl)
        if (broker == null) { NoticeLog.w("MQTT", "Broker 地址非法,不拨号: " + c.brokerUrl); return }  // spec §4.3:降级不抛
        client.connectWith(broker.transport, broker.host, broker.port.toUShort(), c.token, c.subscribeTopic,
            if (BuildConfig.DEBUG) E2eTrustRoot.pem else null)      // 审核 B4:debug 下 CA 的真实通道
```
`:352` → `historySync(baseUrl = HttpEndpoint.parse(c.httpUrl)?.baseUrl() ?: return, token = c.token)`。
`E2eTrustRoot.kt`:`object E2eTrustRoot { @Volatile var pem: String? = null }`(生产路径不写不读;内核在非 test-tls-root 构建下也忽略)。

- [ ] **Step 4: 跑单测** Expected: PASS
- [ ] **Step 5: 提交**

### Task 13: 设置页两个 URL 输入(校验/回填)

**Files:** `MainActivity.kt` — `:34-35` import 加 `BrokerEndpoint/HttpEndpoint`;`:123-124` 字段改 `brokerInput/httpInput`;`:545-552` 输入行;`:669-676`/`:678-694` 两个函数

- [ ] **Step 1: 字段与 import**

```kotlin
    private lateinit var brokerInput: EditText   // 原 hostInput
    private lateinit var httpInput: EditText     // 原 portInput
```

- [ ] **Step 2: 输入行**

```kotlin
            brokerInput = labeledEdit("Broker 地址", configStore.load().brokerUrl.ifEmpty { "tcp://127.0.0.1:9091" })
            addView(connectionRow("🔌", "Broker 地址", brokerInput))   // tcp/tls/ws/wss://
            httpInput = labeledEdit("HTTP 地址", configStore.load().httpUrl.ifEmpty { "http://127.0.0.1:9090" })
            addView(connectionRow("🌐", "HTTP 地址", httpInput))       // http/https://
```
> **范围说明(审核 I5)**:spec K7 的"按 scheme 预填端口"在自由文本 URL 形态下**不做**(无 scheme 选择器);保留静态默认 + `parse` 中"省略端口按惯例取默认"。Task 18 回填说明。

- [ ] **Step 3: 两个函数分别改(不可合并成一段,否则 Unresolved reference)**

```kotlin
    private fun refreshConnectionInputs(c: NoticeConfig) {   // :669-676
        brokerInput.setText(c.brokerUrl); httpInput.setText(c.httpUrl)
    }

    private fun saveConnection() {                            // :678-694
        val broker = BrokerEndpoint.parse(brokerInput.text.toString())
        val http = HttpEndpoint.parse(httpInput.text.toString())
        if (broker == null || http == null) {
            Toast.makeText(this, "地址格式不对:Broker 需 tcp/tls/ws/wss://,HTTP 需 http/https://", Toast.LENGTH_LONG).show(); return
        }
        val token = tokenInput.text.toString().trim().ifEmpty { "notice123" }
        val topic = topicInput.text.toString().trim().ifEmpty { "notice/#" }
        val old = configStore.load()
        val saved = runCatching { configStore.save(NoticeConfig(brokerInput.text.toString().trim(), httpInput.text.toString().trim(), token, topic, old.autoConnect)) }
        if (saved.isFailure) { NoticeLog.e("CFG", "配置保存失败", saved.exceptionOrNull()); Toast.makeText(this, "配置保存失败,请重试", Toast.LENGTH_SHORT).show(); return }
        scope.launch { runCatching { repository.connect(configStore.load()) } }
        Toast.makeText(this, "已保存,正在重连…", Toast.LENGTH_SHORT).show()
    }
```

- [ ] **Step 4: 跑单测 + 真机冒烟**(非法值弹提示不保存;合法 `wss://` 落盘)
- [ ] **Step 5: 提交**

### Task 14: E2E 注入 extras + organize=flat + 第 9 步修复

**Files:** `E2eLaunchConfig.kt`(:9-11 KDoc 同步)、`MainActivity.kt`(注入块 `:168-183`)、`E2eLaunchConfigTest.kt`、`client/android/e2e/run-e2e.sh`(`:82-84`/`:161`)

- [ ] **Step 1: 改测试(先失败)** — extras 断言补 `broker/http/ca_pem_b64/organize`
- [ ] **Step 2: 实现**

```kotlin
data class E2eLaunchConfig(val brokerUrl: String, val httpUrl: String, val token: String, val topic: String,
                           val caPemBase64: String?, val organize: String?)
// from():broker 优先;host/port 走兼容分支;ca_pem_b64 为单行 base64

// MainActivity 注入块(保留失败分支,审核 I4;organize 取 flat,审核 B3)
val saved = runCatching { configStore.save(NoticeConfig(e2e.brokerUrl, e2e.httpUrl, e2e.token, e2e.topic, old.autoConnect)) }
if (saved.isFailure) {
    NoticeLog.e("E2E", "配置注入失败,后续断言必然失败", saved.exceptionOrNull())
} else {
    e2e.organize?.let { configStore.saveOrganize(it) }                 // flat = 单列表
    E2eTrustRoot.pem = e2e.caPemBase64?.let { String(android.util.Base64.decode(it, android.util.Base64.DEFAULT)) }
    NoticeLog.i("E2E", "config injected broker=" + e2e.brokerUrl + " http=" + e2e.httpUrl + " organize=" + e2e.organize)
}
```

- [ ] **Step 3: run-e2e.sh 注入 + 第 9 步前置可判定断言**

```bash
  --ez notice_e2e_enable true \
  --es notice_e2e_broker 'tcp://127.0.0.1:9091' --es notice_e2e_http 'http://127.0.0.1:9090' \
  --es notice_e2e_organize flat --es notice_e2e_token "$TOKEN" --es notice_e2e_topic 'notice/#'

# 第 9 步前:
"$ADB" -s "$SERIAL" shell run-as "$PKG" cat shared_prefs/notice_cfg.xml | grep -q 'name="organize">flat<' \
  || { echo "FAIL: organize 未注入为 flat(否则走会话列表模式假失败)"; exit 1; }
```

- [ ] **Step 4: 跑 harness** → `SKIP_BUILD=1 bash client/android/e2e/run-e2e.sh; echo "exit=$?"` Expected: PASS / exit=0 / 第 9 步 `0 -> 1`
- [ ] **Step 5: 提交**

## Phase C — 验收与口径(任务 15–18)

### Task 15: 内核/FFI/CLI 全量回归(逐条对齐 CI)

- [ ] **Step 1: 内核与 FFI(含审核 I1 补的三条)**

```bash
cd core
cargo test -p notice-protocol -p notice-mqtt --locked -- --test-threads=1
cargo test -p notice-mqtt --no-default-features --features backend-rumqtt --locked -- --test-threads=1   # 失败先查 ninja/clang 环境(审核 M2,与本改动无关)
cargo clippy -p notice-protocol -p notice-mqtt --all-targets -- -D warnings
cargo test -p notice-ffi --features ffi_uniffi --locked
cargo clippy -p notice-ffi --all-targets --features ffi_uniffi -- -D warnings
rustup target add wasm32-unknown-unknown
cargo build -p notice-web --features ffi_uniffi --target wasm32-unknown-unknown
cargo build -p notice-mqtt --no-default-features --features backend-rustmqtt --target wasm32-unknown-unknown
cargo test -p notice-web --features ffi_uniffi --locked
cargo clippy -p notice-web --all-targets --features ffi_uniffi -- -D warnings
cargo tree -i aws-lc-rs
cd ../client/cli && cargo build --locked
```

- [ ] **Step 2: Android 全链** → `bash client/android/build-all.sh`
- [ ] **Step 3: 本机 TCP E2E 回归** → `SKIP_BUILD=1 bash client/android/e2e/run-e2e.sh; echo "exit=$?"`
- [ ] **Step 4: 结果写进 note 并提交**

### Task 16: Android 侧离线 WSS 验证(带 feature 的 debug .so)

**Files:** `client/android/build-all.sh`、**`client/android/docker/build-apk.sh:68`(真正的 `cargo ndk`)**、`client/android/docker/run-build.sh`(`:20` 的 docker run 需 `-e NOTICE_TEST_TLS_ROOT`)、`client/android/e2e/run-e2e.sh`

- [ ] **Step 1: 构建开关(空数组必须用 `"${arr[@]}"`,审核 C-B1)**

```bash
FEATURE_ARGS=()
if [ "${NOTICE_TEST_TLS_ROOT:-}" = "1" ]; then
  FEATURE_ARGS=(--features "notice-mqtt/test-tls-root")
  echo "WARN: 以 test-tls-root 构建(仅本地/E2E,禁止发布)" >&2
fi
(cd "$ROOT/core" && cargo build -p notice-ffi --features ffi_uniffi "${FEATURE_ARGS[@]}" --release)   # 空数组 = 0 个参数
```
`run-build.sh` 加 `-e NOTICE_TEST_TLS_ROOT`;`build-apk.sh:68` 的 `cargo ndk` 按开关追加 `${FEATURE_ARGS[@]}`。

- [ ] **Step 2: 构建 + 安装** → `NOTICE_TEST_TLS_ROOT=1 bash client/android/build-all.sh && adb install -r client/android/app/build/outputs/apk/debug/app-debug.apk`
- [ ] **Step 3: 起世界线 + 注入(CA 用单行 base64,审核 C-B3)**

```bash
bash core/notice-mqtt/tests/tls_worldline.sh up          # 含 wss:8443(Task 8 按路径分流)
adb reverse tcp:8443 tcp:8443
CA_B64="$(base64 -w0 < core/notice-mqtt/tests/.worldline/ca.pem)"
adb shell am start -n com.notice.android/.MainActivity --ez notice_e2e_enable true \
  --es notice_e2e_token notice123 --es notice_e2e_broker 'wss://localhost:8443' \
  --es notice_e2e_http 'https://localhost:8443' --es notice_e2e_ca_pem_b64 "$CA_B64" --es notice_e2e_organize flat
curl -sf -X POST http://127.0.0.1:9090/webhook -H "Authorization: Bearer notice123" -H 'Content-Type: application/json' -d '{"title":"wss-offline","content":"离线 WSS 验证"}'
sleep 6; adb shell uiautomator dump /sdcard/u.xml >/dev/null && adb shell cat /sdcard/u.xml | grep -o 'wss-offline'
```
Expected: 界面出现 `wss-offline`。

- [ ] **Step 4: 证明发布构建无注入路径(审核 S4:验产物)**

```bash
bash client/android/build-all.sh
unzip -o -q client/android/app/build/outputs/apk/debug/app-debug.apk -d /tmp/apk_check
strings /tmp/apk_check/lib/arm64-v8a/libnotice_ffi.so | grep -c NOTICE_TEST_TLS_ROOT    # 期望:0
```

- [ ] **Step 5: 提交**

### Task 17: 真机公网 WSS 验收(四条可判定断言)

- [ ] **Step 1: 装默认构建并注入**

```bash
bash client/android/build-all.sh && adb install -r client/android/app/build/outputs/apk/debug/app-debug.apk
adb logcat -c
adb shell am start -n com.notice.android/.MainActivity --ez notice_e2e_enable true \
  --es notice_e2e_token 'HelloNotice' --es notice_e2e_broker 'wss://9e6.myds.me:7777' \
  --es notice_e2e_http 'https://9e6.myds.me:7777' --es notice_e2e_organize flat
```

- [ ] **Step 2: 四条断言(修正审核 I3)**

```bash
# ① 连上:连接日志 + 窗口内无重连
sleep 5; adb logcat -d | grep -q 'MQTT.*connect wss://9e6.myds.me:7777' || { echo FAIL-1; exit 1; }
if adb logcat -d | grep -q 'state=RECONNECTING'; then echo FAIL-1b; exit 1; fi
# ② 实时:webhook → UI 出现标题
TITLE="WSS-$(date +%s)"
curl -sf -X POST https://9e6.myds.me:7777/webhook -H "Authorization: Bearer HelloNotice" -H 'Content-Type: application/json' -d "{\"title\":\"$TITLE\",\"content\":\"经 wss 实时到达\"}"
sleep 6; adb shell uiautomator dump /sdcard/u.xml >/dev/null && adb shell cat /sdcard/u.xml | grep -q "$TITLE" || { echo FAIL-2; exit 1; }
# ③ 历史补洞
adb logcat -d | grep -q 'history sync done' || { echo FAIL-3; exit 1; }
# ④ 图片真加载:上传 PNG → 正文带图 → metrics 前后对比(照 run-e2e.sh:217-248)
PNG=/tmp/wss-e2e.png; printf '%s' 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABAQMAAAAl21bKAAAABGdBTUEAALGPC/xhBQAAACBjSFJNAAB6JgAAgIQAAPoAAACA6AAAdTAAAOpgAAA6mAAAF3CculE8AAAABlBMVEXP4PX////cCxL2AAAAAWJLR0QB/wIt3gAAAAd0SU1FB+oJEwgyM2gEbJsAAAAKSURBVAjXY2AAAAACAAHiIbwzAAAAJXRFWHRkYXRlOmNyZWF0ZQAyMDI2LTA5LTE5VDA4OjUwOjUxKzAwOjAwPzAezQAAACV0RVh0ZGF0ZTptb2RpZnkAMjAyNi0wOS0xOVQwODo1MDo1MSswMDowME5tpnEAAAAASUVORK5CYII=' | base64 -d > "$PNG"; head -c 16 /dev/urandom >> "$PNG"
MD() { curl -sf -H "Authorization: Bearer HelloNotice" https://9e6.myds.me:7777/metrics | grep 'route="/api/res/"' | grep -o 'status="200"[^}]*' | head -1 | grep -o '[0-9]*$'; }
before="$(MD)"
RES_URL="$(curl -sf -H "Authorization: Bearer HelloNotice" -F "file=@$PNG;type=image/png" https://9e6.myds.me:7777/api/res | grep -o '"url":"[^"]*"' | sed 's/^"url":"//; s/"$//')"
curl -sf -X POST https://9e6.myds.me:7777/webhook -H "Authorization: Bearer HelloNotice" -H 'Content-Type: application/json' -d "{\"title\":\"IMG-$TITLE\",\"content\":\"![]($RES_URL)\"}"
sleep 8; adb shell am start -n com.notice.android/.MainActivity >/dev/null; sleep 6
after="$(MD)"
if [ "${after:-0}" -le "${before:-0}" ]; then echo "FAIL-4: /api/res 200 未增长(before=$before after=$after)"; exit 1; fi
```
Expected: 四条全过;留证 `adb exec-out screencap -p > /tmp/notice-wss.png` + logcat。

- [ ] **Step 3: 证据落 note 并提交**

### Task 18: 文档与 spec 口径同步(收口审核遗留)

- [ ] **Step 1: `core/README.md` 补传输能力一行**(tcp/tls/ws/wss;wasm 恒 WS;rumqtt/wasm 忽略 `transport`)
- [ ] **Step 2: 回填 spec(逐条)**

```markdown
1. K7「按 scheme 预填端口」→ 裁剪为自由文本 URL + parse 省略端口按惯例取默认;UI 不预填。
2. §4.3 load() 非法值降级为未配置 → 与 Task 11 一致(空串,不抛);connect 侧也不再抛(降级 + 日志)。
3. §4.3 解析产物随配置缓存 → ResourceUrlResolver 的 per-instance cachedHttp 落地。
4. §4.4 信任注入 → 字段常驻(默认 None)、消费侧 tls.rs feature 门禁(订正旧表述;审核 M4)。
5. §7 验收 → 补 ws 明文端到端用例(Task 8)、补 WSS 首连时延实测数字。
6. §7「部署 note」与 §8.3「暂不补」矛盾 → 以 §8.3 为准,删 §7 该项。
7. 审核留痕:自审 8 项 + 三审核者 16 阻断/23 重要/19 次要及处置。
```

- [ ] **Step 3: 提交**

## Self-Review(阶段 2 审核后的自检)

**1. Spec 覆盖**:K1/T1-2、K2/T4、K3/T5+7+8、K4/T1+2、K5/T9、K6/T11、K7/T10+13(裁剪已说明)、K8/T3+6+16、K9/T10、K10/T2 注释、§4.3 绝对 URL/T12、§4.5/T14、§7/T15-17、文档/T18。

**2. 三份审核报告处置(16 阻断 / 23 重要 / 19 次要)**:全部采纳;3 条为"部分采纳"并写明理由 − (a) K7 预填 → 裁剪 + 回填 spec(自由文本形态无 scheme 选择器);(b) §4.4 字段 cfg 门禁 → 采用"字段常驻 + 消费侧门禁",理由更正为"免逐点 cfg 且安全等价"(原论证已按审核 M4 更正);(c) §7 部署 note → 依 §8.3 裁决删除。

**3. 类型/命名一致性**:`MqttTransport`(T2)→T5/8/9;`NativeIo/NativeIoError`(T4/T7)→T8;`connect_ws(url, Option<Arc<ClientConfig>>)`(T7)→T8;`tls::client_config(Option<&[u8]>)`(T3)→T5/8/9;`BrokerEndpoint/HttpEndpoint`(T10)→T11/12/13;`NoticeConfig(brokerUrl,httpUrl,...)`(T11)→T12/13/14;`E2eTrustRoot.pem`(T12)→T14/16;extras(T14)→T16/17。

**4. 未验证项(不装作已验)**:WSS 首连时延、真机公网四条断言、容器内 test-tls-root 构建 —— 均需实现期实测留证。

