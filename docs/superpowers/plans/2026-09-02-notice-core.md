# Notice 内核(notice-core)实施计划 — M1+M2

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在 `simple-notice`(内源仓库)落地 `core/` Rust workspace:`notice-protocol`(协议层,契约测试通过)+ `notice-mqtt`(MQTT 客户端,真 broker 集成测试)+ `notice-ffi`(ntp-ffi 导出面,编译冒烟),为后续 GUI/CLI/Web/Android 接入提供内核。

**Architecture:** 分层单仓三 crate:纯协议(零 IO)→ MQTT 封装(rumqttc-v5-next + 自持 tokio Runtime)→ ntp-ffi facade(`#[final_export]` 导出)。协议层负责 wire 兼容(8 处重复实现的收敛点),MQTT 层负责连接状态机与重连,FFI 层只做声明与类型映射。

**Tech Stack:** Rust 1.98(≥1.89)、`rumqttc-v5-next =0.34.0`(lib 名 `rumqttc`)、`tokio =1`、`uniffi =0.31.0`、`ntp-ffi-protocol`(path 依赖 `/home/lan/workspace/rust/ntp-ffi/crates/protocol/facade`)、`serde`/`serde_json`/`flate2`/`base64`/`chrono`/`thiserror`。

**Spec:** `docs/superpowers/specs/2026-09-01-notice-ntp-ffi-internal-design.md`(§4.1 协议、§4.2 MQTT、§4.3 FFI、§4.4 对照表、§8 测试)。spike 参照:`spike/`(已通过 4 检查点,本计划是它的升华)。

## Global Constraints

- Rust 工具链 ≥ 1.89(本机 1.98.0);workspace crate 统一 `edition = "2021"`(仅依赖侧 rumqttc-v5-next 为 2024)。
- 版本钉死:`rumqttc-v5-next = "=0.34.0"`、`uniffi = { version = "=0.31.0" }`;ntp-ffi 依赖用 **path**(`/home/lan/workspace/rust/ntp-ffi/crates/protocol/facade`),发布前切换为 git tag(在 Cargo.toml 注释标注)。
- 认证:MQTT 连接 `username = token`,**不设置 password**(mochi 2.7.9 拒绝空 password flag,见 spec §4.2)。
- wire 兼容性(与 server/现有客户端一致):timestamp 接受 RFC3339 字符串 / 毫秒数字 / 秒级数字(∈ `1_000_000_000_000..=9_999_999_999_999` 为毫秒,否则 ×1000,闭区间同 Android);`id` 接受数字与字符串;`extra` 内部 `serde_json::Value`;JSON 兜底为 content 原样 + 当前时间;嵌套 JSON 信封展开。
- 压缩:默认阈值 **256**(Unicode rune 计数,压缩后字节更短才采用),`content_encoding = "gzip+base64"` 常量。
- FFI 约束:错误枚举无字段;不出现 `u64`/元组/带字段枚举/`Duration`/UUID;`HashMap` key 必须 String;`i64→bigint` 由 bindings 处理。
- 回调:fire-and-forget,不阻塞内核事件循环;Rust 侧禁止裸 `tokio::spawn`,统一经 `Handle::spawn`/`Runtime::spawn`。
- 会话参数(与 GUI 现状一致):keep-alive 30s、clean_session=false;重连退避 1s→2s→4s→…→上限 30s(加 0..500ms 抖动)。
- **范围外(本计划不做,承接后置计划)**:transport 仅 TCP(mochi 9091);TLS/WSS → Plan 2(GUI 迁移);`force_reconnect`、`on_network_changed` → Plan 4(M5 Android)。
- 所有仓库级代码在 `~/workspace/rust/simple-notice` 下;commit 使用 Conventional Commits(`feat(core):`/`test(core):`/`docs(core):`),简体中文。
- 测试中需要真实 broker 时:环境变量 `NOTICE_TEST_BROKER=tcp://127.0.0.1:9091`(默认 `tcp://127.0.0.1:9091`),启动命令:`cd /home/lan/workspace/go/notice/server && go run .`(mochi-mqtt v5,认证 token = `notice123`)。

---

## Task 1: 建 `core/` workspace 骨架

**Files:**
- Create: `core/Cargo.toml`(workspace),`core/notice-protocol/Cargo.toml`、`core/notice-mqtt/Cargo.toml`、`core/notice-ffi/Cargo.toml`
- Create: `core/notice-protocol/src/lib.rs`、`core/notice-mqtt/src/lib.rs`、`core/notice-ffi/src/lib.rs`(均为最小占位,仅 `pub fn placeholder()` + `#![allow(dead_code)]` 不必须)
- Create: `core/README.md`(三行说明:crate 职责 + 指向 spec)
- Modify: `~/workspace/rust/simple-notice/core/.gitignore`(创建:`target/`;若根 `.gitignore` 已覆盖则说明即可)

**Interfaces:**
- Consumes: 无
- Produces: `core/` 三 crate 可 `cargo check`;后续所有任务在各自 crate 内开发。

- [ ] **Step 1: 创建 workspace 根**

`core/Cargo.toml`:
```toml
[workspace]
resolver = "2"
members = ["notice-protocol", "notice-mqtt", "notice-ffi"]

[workspace.dependencies]
serde = { version = "1", features = ["derive"] }
serde_json = "1"
base64 = "0.22"
flate2 = "1"
chrono = { version = "0.4", features = ["serde"] }
thiserror = "2"
tokio = { version = "1", features = ["rt-multi-thread", "macros", "sync", "time", "net"] }
rumqttc-v5-next = "=0.34.0"
ntp-ffi-protocol = { path = "/home/lan/workspace/rust/ntp-ffi/crates/protocol/facade" }
uniffi = { version = "=0.31.0" }
```

- [ ] **Step 2: 创建三个 crate 清单**

`core/notice-protocol/Cargo.toml`:
```toml
[package]
name = "notice-protocol"
version = "0.1.0"
edition = "2021"
license = "Apache-2.0"
publish = false

[dependencies]
serde = { workspace = true }
serde_json = { workspace = true }
base64 = { workspace = true }
flate2 = { workspace = true }
chrono = { workspace = true }
thiserror = { workspace = true }
```

`core/notice-mqtt/Cargo.toml`:
```toml
[package]
name = "notice-mqtt"
version = "0.1.0"
edition = "2021"
license = "Apache-2.0"
publish = false

[dependencies]
notice-protocol = { path = "../notice-protocol" }
tokio = { workspace = true }
rumqttc-v5-next = { workspace = true }

[dev-dependencies]
tokio = { workspace = true, features = ["rt-multi-thread", "macros", "time"] }
```

`core/notice-ffi/Cargo.toml`:
```toml
[package]
name = "notice-ffi"
version = "0.1.0"
edition = "2021"
license = "Apache-2.0"
publish = false

[lib]
crate-type = ["cdylib", "staticlib", "rlib"]

[features]
default = []
ffi_uniffi = ["ntp-ffi-protocol/ffi_uniffi", "dep:uniffi"]

[dependencies]
notice-protocol = { path = "../notice-protocol" }
notice-mqtt = { path = "../notice-mqtt" }
ntp-ffi-protocol = { workspace = true }
uniffi = { workspace = true, optional = true }
```

三个 `src/lib.rs` 最小内容(示例 protocol):
```rust
/// 纯协议层:wire 模型、编解码、topic 约定(零 IO)。
pub fn placeholder() {}
```
其余两个 crate 同理(备注一行职责)。

- [ ] **Step 3: 验证编译**

Run: `cd ~/workspace/rust/simple-notice/core && cargo check --workspace`
Expected: `Finished`(三个 crate 均通过)

- [ ] **Step 4: Commit**

```bash
git add core/
git commit -m "feat(core): 建 notice-core workspace 骨架(protocol/mqtt/ffi 三 crate)"
```

---

## Task 2: notice-protocol — wire 模型与 timestamp/id 兼容反序列化

**Files:**
- Create: `core/notice-protocol/src/model.rs`
- Modify: `core/notice-protocol/src/lib.rs`(`pub mod model;`)
- Test: `core/notice-protocol/src/model.rs`(inline `#[cfg(test)] mod tests`)

**Interfaces:**
- Consumes: `serde`、`serde_json`、`chrono`
- Produces:
```rust
pub const CONTENT_ENCODING_GZIP_B64: &str = "gzip+base64";
pub const DEFAULT_GZIP_MIN_CHARS: usize = 256;

#[derive(Debug, Clone, PartialEq, Default)]
pub struct Timestamp(pub i64);            // 毫秒

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct NoticeMessage {
    #[serde(default)] pub title: String,
    pub content: String,
    #[serde(default, rename = "content_encoding")]
    pub content_encoding: Option<String>,
    #[serde(default)] pub extra: Option<serde_json::Value>,
    #[serde(default)] pub timestamp: Timestamp,   // 自定义(反)序列化
    #[serde(default)] pub client: Option<String>,
    #[serde(default)] pub id: Option<String>,     // 自定义反序列化:数字→字符串
}

impl Timestamp {
    pub fn parse_raw(v: &serde_json::Value) -> Option<i64>;  // 三态
    pub fn now_ms() -> i64;
}
pub fn decode_id(raw: &serde_json::Value) -> Option<String>; // 数字/字符串→String
```

- [ ] **Step 1: 写失败测试**

`core/notice-protocol/src/model.rs` 尾部:
```rust
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn timestamp_accepts_ms_number() {
        let msg: NoticeMessage = serde_json::from_str(
            r#"{"content":"hi","timestamp":1700000000000}"#).unwrap();
        assert_eq!(msg.timestamp.0, 1700000000000);
    }

    #[test]
    fn timestamp_seconds_mul_1000() {
        let msg: NoticeMessage = serde_json::from_str(
            r#"{"content":"hi","timestamp":1700000000}"#).unwrap();
        assert_eq!(msg.timestamp.0, 1700000000000);
    }

    #[test]
    fn timestamp_rfc3339_string() {
        let msg: NoticeMessage = serde_json::from_str(
            r#"{"content":"hi","timestamp":"2023-11-14T22:13:20Z"}"#).unwrap();
        assert_eq!(msg.timestamp.0, 1700000000000);
        assert_eq!(msg.timestamp.0 % 1000, 0);
    }

    #[test]
    fn timestamp_missing_uses_now() {
        let before = Timestamp::now_ms();
        let msg: NoticeMessage = serde_json::from_str(r#"{"content":"hi"}"#).unwrap();
        let after = Timestamp::now_ms();
        assert!((before..=after).contains(&msg.timestamp.0));
    }

    #[test]
    fn id_accepts_number_and_string() {
        let n: NoticeMessage = serde_json::from_str(r#"{"content":"hi","id":42}"#).unwrap();
        assert_eq!(n.id.as_deref(), Some("42"));
        let s: NoticeMessage = serde_json::from_str(r#"{"content":"hi","id":"abc"}"#).unwrap();
        assert_eq!(s.id.as_deref(), Some("abc"));
    }

    #[test]
    fn timestamp_serializes_as_ms() {
        let msg = NoticeMessage {
            content: "hi".into(), timestamp: Timestamp(1700000000000), ..Default::default()
        };
        let s = serde_json::to_string(&msg).unwrap();
        assert!(s.contains("\"timestamp\":1700000000000"));
    }
}
```

- [ ] **Step 2: 运行确认失败**

Run: `cd core && cargo test -p notice-protocol`
Expected: FAIL(编译错误:`Timestamp`/`NoticeMessage` 未定义)

- [ ] **Step 3: 实现**

`core/notice-protocol/src/model.rs`:
```rust
use chrono::{DateTime, Utc};
use serde::{Deserialize, Deserializer, Serialize, Serializer};

pub const CONTENT_ENCODING_GZIP_B64: &str = "gzip+base64";
pub const DEFAULT_GZIP_MIN_CHARS: usize = 256;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Timestamp(pub i64);

impl Default for Timestamp {
    fn default() -> Self {
        Self(Self::now_ms())   // 缺失字段 → 当前时间(勿用 0)
    }
}

impl Timestamp {
    pub fn now_ms() -> i64 {
        Utc::now().timestamp_millis()
    }

    /// 三态:RFC3339 字符串 / 毫秒数字 / 秒级数字(闭区间判断;乘法防溢出)
    pub fn parse_raw(v: &serde_json::Value) -> Option<i64> {
        match v {
            serde_json::Value::String(s) => {
                DateTime::parse_from_rfc3339(s).ok().map(|d| d.timestamp_millis())
            }
            serde_json::Value::Number(n) => {
                let n = n.as_i64()?;
                if (1_000_000_000_000..=9_999_999_999_999).contains(&n) {
                    Some(n)
                } else {
                    n.checked_mul(1000)
                }
            }
            _ => None,
        }
    }
}

impl Serialize for Timestamp {
    fn serialize<S: Serializer>(&self, s: S) -> Result<S::Ok, S::Error> {
        s.serialize_i64(self.0)
    }
}

impl<'de> Deserialize<'de> for Timestamp {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        let v = serde_json::Value::deserialize(d)?;
        Ok(Timestamp(Timestamp::parse_raw(&v).unwrap_or_else(Timestamp::now_ms)))
    }
}

pub fn decode_id(raw: &serde_json::Value) -> Option<String> {
    match raw {
        serde_json::Value::String(s) => Some(s.clone()),
        serde_json::Value::Number(n) => Some(n.to_string()),
        _ => None,
    }
}

#[derive(Debug, Clone, PartialEq, Default, Serialize, Deserialize)]
pub struct NoticeMessage {
    #[serde(default)]
    pub title: String,
    pub content: String,
    #[serde(default, rename = "content_encoding")]
    pub content_encoding: Option<String>,
    #[serde(default)]
    pub extra: Option<serde_json::Value>,
    #[serde(default)]
    pub timestamp: Timestamp,
    #[serde(default)]
    pub client: Option<String>,
    #[serde(default, deserialize_with = "deserialize_id")]
    pub id: Option<String>,
}

/// id 兼容反序列化:数字(server 注入)→ 字符串;字符串原样。
fn deserialize_id<'de, D: Deserializer<'de>>(d: D) -> Result<Option<String>, D::Error> {
    let v = serde_json::Value::deserialize(d)?;
    Ok(decode_id(&v))
}

impl NoticeMessage {
    pub fn new(content: impl Into<String>) -> Self {
        Self { title: String::new(), content: content.into(), content_encoding: None,
               extra: None, timestamp: Timestamp(Timestamp::now_ms()), client: None, id: None }
    }
}
```
`lib.rs` 增加 `pub mod model;`。

- [ ] **Step 4: 运行确认通过**

Run: `cargo test -p notice-protocol`
Expected: PASS(6 tests)

- [ ] **Step 5: Commit**

```bash
git add core/notice-protocol/
git commit -m "feat(core): wire 模型 NoticeMessage——timestamp 三态/id 双形态兼容(契约测试)"
```

---

## Task 3: notice-protocol — 解析与 gzip+base64 编解码

**Files:**
- Modify: `core/notice-protocol/src/model.rs`(加解析函数)
- Test: 同文件 tests

**Interfaces:**
- Consumes: `Timestamp`、`NoticeMessage`、`CONTENT_ENCODING_GZIP_B64`、`DEFAULT_GZIP_MIN_CHARS`
- Produces:
```rust
/// 解析 MQTT 载荷为 NoticeMessage;非 JSON 兜底为 content 原样 + 当前时间。
pub fn parse_payload(raw: &[u8]) -> NoticeMessage;

/// 解压 content(content_encoding = gzip+base64),返回是否修改。
pub fn decode_content(&mut self) -> Result<bool, String>;

/// 组包:content 为 rune ≥ min_chars 且 gzip+base64 字节更短时压缩。
/// 返回 (content, Option<content_encoding>)。
pub fn encode_content(content: &str, min_chars: usize) -> (String, Option<String>);
```

- [ ] **Step 1: 写失败测试**

追加到 model.rs tests:
```rust
    #[test]
    fn parse_payload_non_json_falls_back() {
        let m = parse_payload(b"plain text");
        assert_eq!(m.content, "plain text");
        assert!(m.title.is_empty());
    }

    #[test]
    fn decode_content_roundtrip() {
        let (enc, encoding) = encode_content("a".repeat(500), DEFAULT_GZIP_MIN_CHARS);
        assert_eq!(encoding.as_deref(), Some(CONTENT_ENCODING_GZIP_B64));
        let mut m = NoticeMessage::new(enc);
        m.content_encoding = encoding;
        assert!(decode_content(&mut m).unwrap());
        assert_eq!(m.content, "a".repeat(500));
        assert!(m.content_encoding.is_none());
    }

    #[test]
    fn encode_keeps_plain_below_threshold() {
        let (enc, encoding) = encode_content("短文本", DEFAULT_GZIP_MIN_CHARS);
        assert_eq!(encoding, None);
        assert_eq!(enc, "短文本");
    }

    #[test]
    fn encode_skips_when_not_shorter() {
        // 极短内容:gzip 头部开销 > 原文 → 不采用压缩(None 分支)
        let (enc, encoding) = encode_content("a", 1);
        assert_eq!(encoding, None);
        assert_eq!(enc, "a");
    }

    #[test]
    fn decode_corrupt_returns_false() {
        let mut m = NoticeMessage::new("###not-base64###");
        m.content_encoding = Some(CONTENT_ENCODING_GZIP_B64.into());
        assert!(decode_content(&mut m).unwrap_or(false) == false);
    }
```
注意:最后一个测试实现为 `decode_content` 失败时返回 `Ok(false)` 且不改内容(设计选择:坏数据保留原样,与现有 hermes/Web 一致——hermes 是 catch 后保留原文)。

- [ ] **Step 2: 运行确认失败**

Run: `cargo test -p notice-protocol`
Expected: FAIL(函数未定义)

- [ ] **Step 3: 实现**

model.rs 追加:
```rust
use base64::Engine;
use std::io::{Read, Write};

pub fn parse_payload(raw: &[u8]) -> NoticeMessage {
    let text = String::from_utf8_lossy(raw);
    match serde_json::from_str::<NoticeMessage>(&text) {
        Ok(mut msg) => { let _ = decode_content(&mut msg); msg }
        Err(_) => NoticeMessage::new(text.into_owned()),
    }
}

impl NoticeMessage {
    pub fn decode_content(&mut self) -> Result<bool, String> {
        if self.content_encoding.as_deref() != Some(CONTENT_ENCODING_GZIP_B64) {
            return Ok(false);
        }
        let raw = match base64::engine::general_purpose::STANDARD
            .decode(self.content.as_bytes()) {
            Ok(b) => b,
            Err(_) => return Ok(false), // 坏 base64:保留原样
        };
        let mut dec = flate2::read::GzDecoder::new(&raw[..]);
        let mut s = String::new();
        if dec.read_to_string(&mut s).is_err() {
            return Ok(false); // 坏 gzip:保留原样
        }
        self.content = s;
        self.content_encoding = None;
        Ok(true)
    }
}

pub fn encode_content(content: &str, min_chars: usize) -> (String, Option<String>) {
    if content.chars().count() < min_chars {
        return (content.to_string(), None);
    }
    let mut enc = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::default());
    if enc.write_all(content.as_bytes()).is_err() {
        return (content.to_string(), None);
    }
    let compressed = match enc.finish() {
        Ok(c) => c,
        Err(_) => return (content.to_string(), None),
    };
    let b64 = base64::engine::general_purpose::STANDARD.encode(&compressed);
    if b64.len() < content.len() {
        (b64, Some(CONTENT_ENCODING_GZIP_B64.to_string()))
    } else {
        (content.to_string(), None)
    }
}
```
(`enc.finish()` 一次即完成流并返回压缩字节;`into_inner()` 不用于成品路径,避免双重完成。)

- [ ] **Step 4: 运行确认通过**

Run: `cargo test -p notice-protocol`
Expected: PASS(11 tests)

- [ ] **Step 5: Commit**

```bash
git add core/notice-protocol/
git commit -m "feat(core): JSON 兜底解析与 gzip+base64 编解码(256 阈值+更短判据)"
```

---

## Task 4: notice-protocol — 嵌套 JSON 信封展开

**Files:**
- Modify: `core/notice-protocol/src/model.rs`
- Test: 同文件 tests

**Interfaces:**
- Consumes: `NoticeMessage`
- Produces:
```rust
/// content 内含 {title,content,...} JSON 信封时展开并归一;返回是否为信封。
pub fn unfold_nested(msg: &mut NoticeMessage) -> bool;
```

- [ ] **Step 1: 写失败测试**

```rust
    #[test]
    fn parse_payload_already_unfolds_nested() {
        // parse_payload 内部串接 decode + unfold(接收路径一次归一)
        let m = parse_payload(
            br#"{"content":"{\"title\":\"T1\",\"content\":\"C1\"}"}"#);
        assert_eq!(m.title, "T1");
        assert_eq!(m.content, "C1");
    }

    #[test]
    fn unfold_nested_extracts_fields() {
        let mut m = NoticeMessage::new(
            r#"{"title":"T1","content":"C1","client":"web"}"#);
        assert!(unfold_nested(&mut m));
        assert_eq!(m.title, "T1");
        assert_eq!(m.content, "C1");
        assert_eq!(m.client.as_deref(), Some("web"));
    }
```

    #[test]
    fn unfold_ignores_plain_content() {
        let mut m = NoticeMessage::new("hello world");
        assert!(!unfold_nested(&mut m));
        assert_eq!(m.content, "hello world");
    }

    #[test]
    fn unfold_ignores_json_without_title_content() {
        let mut m = NoticeMessage::new(r#"{"foo":1}"#);
        assert!(!unfold_nested(&mut m));
    }
```

- [ ] **Step 2: 运行确认失败** `cargo test -p notice-protocol` → FAIL

- [ ] **Step 3: 实现**

先修改 Task 3 的 `parse_payload`,内部串接 decode + unfold(接收路径一次归一,避免各调用点遗漏):
```rust
pub fn parse_payload(raw: &[u8]) -> NoticeMessage {
    let text = String::from_utf8_lossy(raw);
    match serde_json::from_str::<NoticeMessage>(&text) {
        Ok(mut msg) => {
            let _ = msg.decode_content();   // 解压
            let _ = unfold_nested(&mut msg); // 嵌套展开(幂等:已展开则 no-op)
            msg
        }
        Err(_) => NoticeMessage::new(text.into_owned()),
    }
}
```
随后实现本任务核心:
```rust
pub fn unfold_nested(msg: &mut NoticeMessage) -> bool {
    if msg.content_encoding.is_some() { return false; } // 压缩内容先解码再展开(调用方顺序保证)
    let start = match msg.content.find('{') { Some(i) => i, None => return false };
    let end = match msg.content.rfind('}') { Some(i) => i, None => return false };
    if end <= start { return false; }
    let substr = &msg.content[start..=end];
    if !substr.contains("\"content\"") && !substr.contains("\"title\"") { return false; }
    match serde_json::from_str::<serde_json::Value>(substr) {
        Ok(v) => {
            let has_t = v.get("title").is_some() || v.get("content").is_some();
            if !has_t { return false; }
            if let Some(t) = v.get("title").and_then(|x| x.as_str()) { msg.title = t.to_string(); }
            if let Some(c) = v.get("content").and_then(|x| x.as_str()) {
                msg.content = c.to_string();
            } else if v.get("content").is_some() {
                msg.content = v.get("content").unwrap().to_string();
            }
            if let Some(cl) = v.get("client").and_then(|x| x.as_str()) {
                msg.client = Some(cl.to_string());
            }
            if let Some(ts) = v.get("timestamp") {
                msg.timestamp = Timestamp(Timestamp::parse_raw(ts).unwrap_or_else(Timestamp::now_ms));
            }
            if let Some(id) = v.get("id") {
                msg.id = decode_id(id);
            }
            true
        }
        Err(_) => false,
    }
}
```

- [ ] **Step 4: 运行确认通过** → PASS(14 tests)

- [ ] **Step 5: Commit**

```bash
git add core/notice-protocol/
git commit -m "feat(core): 嵌套 JSON 信封展开(与 Android/Web 归一行为一致)"
```

---

## Task 5: notice-protocol — topic 常量与校验

**Files:**
- Create: `core/notice-protocol/src/topic.rs`
- Modify: `core/notice-protocol/src/lib.rs`(`pub mod topic;`)
- Test: `core/notice-protocol/src/topic.rs` inline tests

**Interfaces:**
- Produces:
```rust
pub const SUBSCRIBE_ALL: &str = "notice/#";
pub fn subscribe_topic(client: &str) -> String;      // "notice/<client>"
pub fn publish_topic(client: &str) -> String;        // "notice/from-<client>"
pub fn is_valid_publish_topic(t: &str) -> bool;      // 非空、无通配符、≤65535 字节;允许 '$' 前缀
pub fn is_valid_subscribe_filter(f: &str) -> bool;   // 非空、≤65535 字节
```

- [ ] **Step 1: 写失败测试**

```rust
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn topic_builders() {
        assert_eq!(subscribe_topic("xiaoai"), "notice/xiaoai");
        assert_eq!(publish_topic("xiaoai"), "notice/from-xiaoai");
    }

    #[test]
    fn publish_topic_rules() {
        assert!(is_valid_publish_topic("notice/spike"));
        assert!(is_valid_publish_topic("$notice/ping")); // Android 探测主题
        assert!(!is_valid_publish_topic(""));
        assert!(!is_valid_publish_topic("notice/#"));
        assert!(!is_valid_publish_topic("notice/+"));
    }

    #[test]
    fn subscribe_filter_rules() {
        assert!(is_valid_subscribe_filter("notice/#"));
        assert!(is_valid_subscribe_filter("notice/+"));
        assert!(!is_valid_subscribe_filter(""));
    }
}
```

- [ ] **Step 2: 运行确认失败** → FAIL

- [ ] **Step 3: 实现**

```rust
pub const SUBSCRIBE_ALL: &str = "notice/#";

pub fn subscribe_topic(client: &str) -> String { format!("notice/{client}") }
pub fn publish_topic(client: &str) -> String { format!("notice/from-{client}") }

pub fn is_valid_publish_topic(t: &str) -> bool {
    !t.is_empty() && t.len() <= 65535 && !t.contains('#') && !t.contains('+')
}

pub fn is_valid_subscribe_filter(f: &str) -> bool {
    !f.is_empty() && f.len() <= 65535
}
```

- [ ] **Step 4: 运行确认通过** → PASS(17 tests)

- [ ] **Step 5: Commit**

```bash
git add core/notice-protocol/
git commit -m "feat(core): topic 常量与校验(notice/<client>、notice/from-<client>、\$ 前缀允许)"
```

---

## Task 6: notice-protocol — 错误枚举与契约测试(§4.4 对照表)

**Files:**
- Create: `core/notice-protocol/tests/contract.rs`(crate 级契约测试,表驱动)
- Modify: `core/notice-protocol/src/lib.rs`(导出 `ProtocolError`)

**Interfaces:**
- Consumes: 前面所有公开项
- Produces:
```rust
#[derive(Debug, thiserror::Error)]
pub enum ProtocolError {
    #[error("decode failed: {0}")] Decode(String),
    #[error("invalid topic: {0}")] InvalidTopic(String),
}

/// 发布主题校验(供 FFI/mqtt 层复用):合法返回 Ok,否则 InvalidTopic。
pub fn validate_publish_topic(t: &str) -> Result<(), ProtocolError>;
```
以及契约测试将「各端现状 → 内核统一行为」(spec §4.4)固化为表驱动断言。

- [ ] **Step 1: 写失败测试(契约样例,来自 spec §4.4)**

`core/notice-protocol/tests/contract.rs`:
```rust
use notice_protocol::model::{parse_payload, unfold_nested, encode_content, CONTENT_ENCODING_GZIP_B64};
use notice_protocol::{ProtocolError, validate_publish_topic};

/// 各端现状 → 内核统一行为(见 spec §4.4)。样例为自构造报文,仅参照开源行为。
#[test]
fn contract_invalid_topic_rejected() {
    assert!(matches!(validate_publish_topic("notice/#"), Err(ProtocolError::InvalidTopic(_))));
    assert!(validate_publish_topic("$notice/ping").is_ok());
}

#[test]
fn contract_json_without_content_falls_back_to_raw() {
    // 缺 content 的 JSON:serde 必填失败 → 兜底为整段原文(与 hermes/Web 一致)
    let m = parse_payload(br#"{"title":"only-title"}"#);
    assert_eq!(m.content, r#"{"title":"only-title"}"#);
}

#[test]
fn contract_server_id_numeric() {
    // server InjectStoreIDIntoPayload 注入数字 id
    let m = parse_payload(br#"{"id":42,"title":"t","content":"c","timestamp":"2023-11-14T22:13:20Z"}"#);
    assert_eq!(m.id.as_deref(), Some("42"));
    assert_eq!(m.timestamp.0, 1_700_000_000_000);
}

#[test]
fn contract_client_timestamp_ms() {
    let m = parse_payload(br#"{"content":"c","timestamp":1700000000000}"#);
    assert_eq!(m.timestamp.0, 1_700_000_000_000);
}

#[test]
fn contract_android_second_heuristic() {
    let m = parse_payload(br#"{"content":"c","timestamp":1700000000}"#);
    assert_eq!(m.timestamp.0, 1_700_000_000_000);
}

#[test]
fn contract_nested_envelope() {
    // parse_payload 已串接 unfold(Task 4):一步展开
    let m = parse_payload(br#"{"content":"{\"title\":\"n\",\"content\":\"inner\"}"}"#);
    assert_eq!((m.title.as_str(), m.content.as_str()), ("n", "inner"));
}

#[test]
fn contract_gzip_min_chars_256() {
    let (_, enc) = encode_content("x".repeat(255), 256);
    assert!(enc.is_none());
    let (_, enc) = encode_content("x".repeat(256), 256);
    assert_eq!(enc.as_deref(), Some(CONTENT_ENCODING_GZIP_B64));
}
```

- [ ] **Step 2: 运行确认失败** `cargo test -p notice-protocol --test contract` → FAIL(编译错误:`ProtocolError`/`validate_publish_topic` 未定义)

- [ ] **Step 3: 实现**

lib.rs 末尾(并 `pub use model::*; pub use topic::*;`):
```rust
#[derive(Debug, thiserror::Error)]
pub enum ProtocolError {
    #[error("decode failed: {0}")]
    Decode(String),
    #[error("invalid topic: {0}")]
    InvalidTopic(String),
}

/// 发布主题校验:合法返回 Ok,否则 InvalidTopic。
pub fn validate_publish_topic(t: &str) -> Result<(), ProtocolError> {
    if topic::is_valid_publish_topic(t) {
        Ok(())
    } else {
        Err(ProtocolError::InvalidTopic(t.to_string()))
    }
}
```

- [ ] **Step 4: 运行确认通过** → PASS(contract 8 用例 + 全部单测)

- [ ] **Step 5: Commit**

```bash
git add core/notice-protocol/
git commit -m "test(core): §4.4 对照表契约测试(id/timestamp/嵌套/阈值)"
```

---

## Task 7: notice-mqtt — 连接/订阅/发布(真 broker 集成)

> **范围注(consominate spec §4.2)**:本计划仅实现 TCP transport;TLS/WSS 在 Plan 2(GUI 迁移)补入,`force_reconnect` 为 M5(Android)扩展点——两者在"Global Constraints"与本条注明,避免误以为已完成。

**Files:**
- Create: `core/notice-mqtt/src/lib.rs`(核心实现)
- Create: `core/notice-mqtt/tests/mqtt_integration.rs`
- Modify: `core/notice-mqtt/Cargo.toml`(dependencies 增加 `serde_json = { workspace = true }`;dev-dependencies 无需外部 broker)

**Interfaces:**
- Consumes: `notice_protocol::{model::parse_payload, model::NoticeMessage, model::encode_content, model::DEFAULT_GZIP_MIN_CHARS, validate_publish_topic}`
- Produces:
```rust
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum ConnectionState { #[default] Disconnected, Connecting, Connected, Reconnecting { attempt: u32 } }

#[derive(Debug, Clone)]
pub struct MqttConfig {
    pub host: String, pub port: u16, pub token: String, pub subscribe_topic: String,
    pub keep_alive: u16,      // 秒(rumqttc-v5-next set_keep_alive 参数为 u16)
    pub clean_session: bool,  // false=持久会话(与 GUI 现状一致)
}
impl Default for MqttConfig; // host=127.0.0.1, port=9091, token="", subscribe_topic="notice/#", keep_alive=30, clean_session=false

pub trait MqttEventListener: Send + Sync {
    fn on_message(&self, topic: String, message: NoticeMessage);
    fn on_connection_state(&self, state: ConnectionState) {} // 默认空实现
}

#[derive(Clone)] // Arc<Inner>,克隆共享同一事件循环/状态(FFI 层锁外持有句柄用)
pub struct MqttClient { /* 内部:`Arc<Inner>`(cfg + client + state + listener + spawned + shutdown) */ }

impl MqttClient {
    pub fn new(cfg: MqttConfig) -> Self;
    pub fn set_listener(&self, listener: Arc<dyn MqttEventListener>); // 可多次替换
    /// ConnAck + 真 SubAck(wait_completion_async)均确认后返回 Ok。
    /// 幂等:事件循环已运行时,仅按当前状态返回(Connected→Ok,否则 Err)。
    pub async fn connect(&self) -> Result<(), MqttError>;
    pub async fn disconnect(&self) -> Result<(), MqttError>;
    pub async fn publish(&self, topic: &str, content: String) -> Result<(), MqttError>;
    pub fn state(&self) -> ConnectionState;
}

#[derive(Debug, thiserror::Error)]
pub enum MqttError { #[error("connect failed")] Connect, #[error("publish failed")] Publish, #[error("not connected")] NotConnected }
```

- [ ] **Step 1: 写失败测试(集成)**

`core/notice-mqtt/tests/mqtt_integration.rs`:
```rust
use std::sync::Arc;
use std::time::Duration;
use notice_mqtt::{MqttClient, MqttConfig, ConnectionState, MqttEventListener};
use notice_protocol::model::NoticeMessage;

#[derive(Default)]
struct RecordingListener {
    messages: std::sync::Mutex<Vec<(String, String)>>,
    connected: std::sync::atomic::AtomicBool,
}
impl MqttEventListener for RecordingListener {
    fn on_message(&self, topic: String, m: NoticeMessage) {
        self.messages.lock().unwrap().push((topic, m.content));
    }
    fn on_connection_state(&self, s: ConnectionState) {
        if s == ConnectionState::Connected {
            self.connected.store(true, std::sync::atomic::Ordering::SeqCst);
        }
    }
}

/// broker 地址(env 可覆盖;默认本地 mochi notice-server)
fn broker() -> (String, u16) {
    let url = std::env::var("NOTICE_TEST_BROKER").unwrap_or_else(|_| "127.0.0.1:9091".into());
    let (h, p) = url.rsplit_once(':').expect("broker url host:port");
    (h.to_string(), p.parse().expect("broker port"))
}

fn broker_up(host: &str, port: u16) -> bool {
    std::net::TcpStream::connect_timeout(
        &format!("{host}:{port}").parse().unwrap(), Duration::from_millis(300)).is_ok()
}

#[tokio::test]
async fn connect_subscribe_publish_roundtrip() {
    let (host, port) = broker();
    if !broker_up(&host, port) {
        eprintln!("SKIP: broker 未运行({host}:{port})");
        return;
    }
    let sub = MqttClient::new(MqttConfig {
        host: host.clone(), port, token: "notice123".into(),
        subscribe_topic: "notice/#".into(), ..Default::default()
    });
    let listener = Arc::new(RecordingListener::default());
    sub.set_listener(listener.clone());
    sub.connect().await.expect("sub connect");   // ConnAck + SUBACK 契约

    let pub_client = MqttClient::new(MqttConfig {
        host: host.clone(), port, token: "notice123".into(),
        subscribe_topic: "notice/dummy".into(), ..Default::default()
    }); // 显式带 token(认证 username=notice123,勿用 default 空 token)
    pub_client.connect().await.expect("pub connect");
    pub_client.publish("notice/spike", "unit-test-message".into()).await.expect("publish");

    let deadline = std::time::Instant::now() + Duration::from_secs(5);
    while listener.messages.lock().unwrap().is_empty() {
        assert!(std::time::Instant::now() < deadline, "未收到消息");
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
    let (topic, content) = listener.messages.lock().unwrap()[0].clone();
    assert_eq!(topic, "notice/spike");
    assert_eq!(content, "unit-test-message");
}
```

- [ ] **Step 2: 运行确认失败**

Run: `cargo test -p notice-mqtt --test mqtt_integration`(先起 broker:`cd /home/lan/workspace/go/notice/server && go run . &`)
Expected: FAIL(编译错误:`MqttClient` 未定义)

- [ ] **Step 3: 实现**

`core/notice-mqtt/src/lib.rs`(完整设计;参考 spike/ffi/src/lib.rs 的 Runtime/oneshot 模式):
```rust
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;
use notice_protocol::model::NoticeMessage;
use note_protocol_pub_use_placeholder(); // (见下方注:实际为 crate 导入)
use rumqttc::{AsyncClient, AsyncClientBuilder, Broker, Event, MqttOptions, Packet, PublishOptions, QoS, SessionMode};

// ── 进程级 tokio Runtime(内核自持;spike 已验证 Handle 驱动模式)──
static RUNTIME: OnceLock<tokio::runtime::Runtime> = OnceLock::new();
fn runtime() -> &'static tokio::runtime::Runtime {
    RUNTIME.get_or_init(|| tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2).enable_all().build().expect("kernel tokio runtime"))
}

// ── 枚举/配置/事件 trait(与 Interfaces 一致;此处不重复全码)──

struct Inner {
    cfg: MqttConfig,
    client: Mutex<Option<AsyncClient>>,
    state: Mutex<ConnectionState>,
    listener: Mutex<Option<Arc<dyn MqttEventListener>>>,
    spawned: AtomicBool,      // 事件循环是否已启动(每实例单次)
    shutdown: AtomicBool,     // disconnect 置位 → 事件循环退出
}
pub struct MqttClient { inner: Arc<Inner> }

impl MqttClient {
    pub fn new(cfg: MqttConfig) -> Self {
        Self { inner: Arc::new(Inner { cfg,
            client: Mutex::new(None),
            state: Mutex::new(ConnectionState::Disconnected),
            listener: Mutex::new(None),
            spawned: AtomicBool::new(false),
            shutdown: AtomicBool::new(false) }) }
    }

    pub fn set_listener(&self, l: Arc<dyn MqttEventListener>) {
        *self.inner.listener.lock().unwrap() = Some(l);
    }

    pub async fn connect(&self) -> Result<(), MqttError> {
        // 幂等:事件循环已启动 → 按当前状态返回(后台自动重连;SUBACK 契约仅首次)
        if self.inner.spawned.load(Ordering::SeqCst) {
            return if *self.inner.state.lock().unwrap() == ConnectionState::Connected {
                Ok(())
            } else { Err(MqttError::Connect) };
        }
        self.inner.spawned.store(true, Ordering::SeqCst);
        self.inner.shutdown.store(false, Ordering::SeqCst);
        *self.inner.state.lock().unwrap() = ConnectionState::Connecting;

        let client_id = format!("notice-mqtt-{}-{}", std::process::id(),
            std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH)
                .expect("clock").as_nanos());
        let cfg = self.inner.cfg.clone();
        let mut opts = MqttOptions::new(client_id, Broker::tcp(cfg.host.clone(), cfg.port));
        opts.set_keep_alive(cfg.keep_alive);                       // u16 秒(源码签名)
        opts.set_session_mode(if cfg.clean_session { SessionMode::Clean } else { SessionMode::Persistent });
        opts.set_username(cfg.token.clone());                      // ⚠️ 不设 password

        let (client, eventloop) = AsyncClientBuilder::new(opts).build();
        let (connack_tx, connack_rx) = tokio::sync::oneshot::channel::<bool>();
        let mut connack_tx = Some(connack_tx);

        let state = self.inner.state.clone();
        let listener = self.inner.listener.clone();
        let shutdown = self.inner.shutdown.clone();
        let topic = cfg.subscribe_topic.clone();
        let sub_client = client.clone();

        // ── 事件循环任务(常驻,自动重连;重连后自动重订阅[入队,不等待 SubAck])──
        runtime().spawn(async move {
            let mut attempt: u32 = 0;
            loop {
                if shutdown.load(Ordering::SeqCst) { break; }
                match eventloop.poll().await {
                    Ok(Event::Incoming(Packet::ConnAck(_))) => {
                        *state.lock().unwrap() = ConnectionState::Connected;
                        let l = listener.lock().unwrap().clone();   // 锁外回调(防重入死锁)
                        if let Some(l) = l { l.on_connection_state(ConnectionState::Connected); }
                        if let Some(tx) = connack_tx.take() { let _ = tx.send(true); }
                        // 订阅入队(首次由下方契约任务做真 SubAck 等待;重连时也重订阅)
                        if let Err(e) = sub_client.subscribe(topic.clone(), QoS::AtLeastOnce).await {
                            eprintln!("[mqtt] subscribe enqueue failed: {e}");
                        }
                        attempt = 0;
                    }
                    Ok(Event::Incoming(Packet::Publish(p))) => {
                        let t = String::from_utf8_lossy(&p.topic).into_owned();
                        let m = parse_payload(&p.payload);          // 已含 decode + unfold(Task 3/4)
                        let l = listener.lock().unwrap().clone();
                        if let Some(l) = l { l.on_message(t, m); }  // 同步分发;宿主实现须轻量(仅投递),防阻塞事件循环
                    }
                    Ok(_) => {}
                    Err(e) => {
                        if shutdown.load(Ordering::SeqCst) { break; }
                        eprintln!("[mqtt] eventloop error: {e}");
                        attempt = attempt.saturating_add(1);
                        let s = ConnectionState::Reconnecting { attempt };
                        *state.lock().unwrap() = s;
                        let l = listener.lock().unwrap().clone();
                        if let Some(l) = l { l.on_connection_state(s); }
                        let base = (1u64 << attempt.min(5)).min(30);           // 1,2,4,8,16,30,30…
                        let jitter = std::time::SystemTime::now()
                            .duration_since(std::time::UNIX_EPOCH).expect("clock")
                            .subsec_nanos() as u64 % 500;                       // 0..500ms 抖动
                        tokio::time::sleep(Duration::from_millis(base * 1000 + jitter)).await;
                    }
                }
            }
            *state.lock().unwrap() = ConnectionState::Disconnected;
        });

        // ── 契约任务:等待 ConnAck → subscribe_tracked → 等真 SubAck(在 runtime 上执行)──
        let sub_topic = cfg.subscribe_topic.clone();
        let sub_client2 = client.clone();
        let ok = runtime().handle().spawn(async move {
            tokio::time::timeout(Duration::from_secs(5), async move {
                if !connack_rx.await.unwrap_or(false) { return false; }
                let notice = sub_client2.subscribe_tracked(sub_topic, QoS::AtLeastOnce)
                    .await.ok()?;
                notice.wait_completion_async().await.is_ok()
            }).await
        }).await.ok().and_then(|r| r.ok()).unwrap_or(false);

        if ok {
            *self.inner.client.lock().unwrap() = Some(client);
            Ok(())
        } else {
            *self.inner.state.lock().unwrap() = ConnectionState::Disconnected;
            Err(MqttError::Connect)   // 事件循环仍在后台自动重连(后续 connect 按状态返回)
        }
    }

    pub async fn disconnect(&self) -> Result<(), MqttError> {
        self.inner.shutdown.store(true, Ordering::SeqCst);
        if let Some(c) = self.inner.client.lock().unwrap().take() {
            let _ = c.disconnect().await;
        }
        *self.inner.state.lock().unwrap() = ConnectionState::Disconnected;
        self.inner.spawned.store(false, Ordering::SeqCst);  // 允许再次 connect 全新启动
        Ok(())
    }

    pub async fn publish(&self, topic: &str, content: String) -> Result<(), MqttError> {
        validate_publish_topic(topic).map_err(|_| MqttError::Publish)?;
        let client = self.inner.client.lock().unwrap().clone().ok_or(MqttError::NotConnected)?;
        let (payload, encoding) = encode_content(&content, DEFAULT_GZIP_MIN_CHARS);
        let mut body = NoticeMessage::new(payload);
        body.content_encoding = encoding;
        let json = serde_json::to_string(&body).map_err(|_| MqttError::Publish)?;
        client.publish(topic, json, PublishOptions::at_most_once()).await
            .map_err(|_| MqttError::Publish)
    }

    pub fn state(&self) -> ConnectionState { *self.inner.state.lock().unwrap() }
}
```
> **实现注**:
> 1. 顶部 import 为示意:`use notice_protocol::{model::{parse_payload, encode_content, DEFAULT_GZIP_MIN_CHARS, NoticeMessage}, validate_publish_topic};`(`serde_json` 需在 Cargo.toml 依赖中)。
> 2. **真 SubAck 契约**:`subscribe_tracked(...).await`(仅入队)→ `wait_completion_async().await` 等服务端 SubAck;该等待在独立 runtime 任务中执行,事件循环任务持续 `poll` 处理 SUBSCRIBE/SubAck,二者协作无死锁(spike 教训:不得在 poll 循环内等 SubAck)。
> 3. **回调同步分发**:事件循环内直接调用宿主回调(无返回值 fire-and-forget)。宿主实现须轻量(仅投递/入队),不得阻塞或重入锁——此风险已写入 spec §4.3 与 §11。
> 4. **事件循环生命周期**:`shutdown` 标志 + `spawned` 一次性守卫;connect 失败后事件循环仍自动重连(后续 connect 按状态返回);`disconnect()` 清理并允许重连。
> 5. **回调内容已归一**:`parse_payload` 内部已串接 decode+unfold(Task 4),这里不再重复调用。

- [ ] **Step 4: 运行确认通过**

Run: `cd core && cargo test -p notice-mqtt --test mqtt_integration`
Expected: PASS(需 broker 运行中;若 broker 未运行输出 SKIP)

- [ ] **Step 5: Commit**

```bash
git add core/notice-mqtt/
git commit -m "feat(core): notice-mqtt 连接/订阅/发布(ConnAck+真 SubAck 契约、重连退避+抖动、进程级 Runtime)"
```

---

## Task 8: notice-mqtt — 断线重连与状态机验收

**Files:**
- Modify: `core/notice-mqtt/tests/mqtt_integration.rs`(追加验收测试)

**Interfaces:**
- Consumes: `MqttClient::connect/disconnect/state/set_listener`、`ConnectionState`、`MqttEventListener`
- Produces: 无新公开项(行为保证:断线 → Reconnecting(退避+抖动) → 重连成功 → Connected)

- [ ] **Step 1: 写验收测试(完整代码,含 listener 注册与安全断言)**

```rust
use notice_mqtt::{ConnectionState, MqttEventListener};

#[derive(Default)]
struct StateRecorder {
    states: std::sync::Mutex<Vec<ConnectionState>>,
}
impl MqttEventListener for StateRecorder {
    fn on_message(&self, _topic: String, _m: NoticeMessage) {}
    fn on_connection_state(&self, s: ConnectionState) {
        // 只记录非重复值(重连可能连发多次同状态)
        let mut v = self.states.lock().unwrap();
        if v.last() != Some(&s) { v.push(s); }
    }
}

/// ⚠️ 半自动验收:需人工在 sleep 窗口内重启 broker。
/// 运行:NOTICE_TEST_RECONNECT=1 cargo test -p notice-mqtt --test mqtt_integration \
///   reconnect_after_broker_restart -- --ignored --nocapture
/// 步骤:运行后看到 "[ignored test] 5 秒后请重启 broker",kill 并重启
/// `cd /home/lan/workspace/go/notice/server && go run .`,35 秒内应观察到
/// Reconnecting → Connected。
#[tokio::test]
#[ignore = "半自动:需人工重启 broker"]
async fn reconnect_after_broker_restart() {
    if std::env::var("NOTICE_TEST_RECONNECT").as_deref() != Ok("1") {
        return;
    }
    let (host, port) = broker();
    if !broker_up(&host, port) {
        eprintln!("SKIP: broker 未运行"); return;
    }
    let c = MqttClient::new(MqttConfig { host, port, token: "notice123".into(),
        subscribe_topic: "notice/#".into(), ..Default::default() });
    let recorder = Arc::new(StateRecorder::default());
    c.set_listener(recorder.clone());
    c.connect().await.expect("connect");

    eprintln!("[ignored test] 5 秒后请重启 broker(kill + go run)…");
    tokio::time::sleep(std::time::Duration::from_secs(35)).await;

    let states = recorder.states.lock().unwrap();
    assert!(states.iter().any(|s| matches!(s, ConnectionState::Reconnecting { .. })),
        "应观察到 Reconnecting: {states:?}");
    assert_eq!(states.last(), Some(&ConnectionState::Connected),
        "最终应回到 Connected: {states:?}");
}
```

- [ ] **Step 2: 验证测试可编译且默认跳过**

Run: `cargo test -p notice-mqtt --test mqtt_integration`
Expected: PASS(新测试 `#[ignore]` 默认跳过,不阻塞 CI;其余用例照常)

- [ ] **Step 3: 实现(如状态机缺陷则修复)**

复查 Task 7 实现:重连退避 = `base(1,2,4,8,16,30…) + jitter(0..500ms)`;ConnAck 后 `attempt = 0`;shutdown 中断。一般无需改动;若验收失败,回到 Task 7 修状态机。

- [ ] **Step 4: 人工验收**

按 Step 1 注释编排 broker 重启,确认 Reconnecting→Connected 序列。

- [ ] **Step 5: Commit**

```bash
git add core/notice-mqtt/
git commit -m "test(core): 断线重连验收测试(半自动,#[ignore],broker 重启编排)"
```

---

## Task 9: notice-ffi — facade 导出面(编译冒烟 + 类型映射单测)

**Files:**
- Create: `core/notice-ffi/src/lib.rs`(完整)
- Create: `core/notice-ffi/src/dto.rs`(内部模型 ↔ FFI DTO 映射)
- Test: dto 映射单测 + crate 级冒烟(`cargo check --features ffi_uniffi`)

**Interfaces:**
- Consumes: `notice-protocol`(model/topic)、`notice-mqtt`(MqttClient/MqttConfig/ConnectionState/MqttEventListener)、`ntp-ffi-protocol`(ffi_setup/final_export/foreign_trait_register/DisposeBag/ForeignTraitRegistry)
- Produces(FFI 导出面,prefix = "Nt"):
```rust
#[final_export] pub struct NoticeMessage { pub title: String, pub content: String,
    pub extra: HashMap<String, String>, pub timestamp_ms: i64,
    pub client: Option<String>, pub id: Option<String> }

#[final_export(error)] pub enum NoticeError { NotConnected, ConnectFailed, PublishFailed, Decode, InvalidTopic }

#[final_export] pub enum ConnectionState { Disconnected, Connecting, Connected, Reconnecting }

#[final_export(with_foreign)] pub trait NoticeEventListener: Send + Sync {
    fn on_message(&self, topic: String, message: NoticeMessage);
    fn on_connection_state(&self, state: ConnectionState);
}

#[final_export(object)] pub struct NoticeClient { /* 内部:`std::sync::Mutex<MqttClient>`(connect 时重建/替换) + registry */ }
#[final_export] impl NoticeClient {
    #[final_export(constructor)] pub fn new() -> Self;
    pub async fn connect(&self, host: String, port: u16, token: String, subscribe_topic: String) -> Result<(), NoticeError>;
    pub async fn publish(&self, topic: String, content: String) -> Result<(), NoticeError>;
    pub fn state(&self) -> ConnectionState;
}
pub fn attach_listener(client: &NoticeClient, listener: Arc<dyn NoticeEventListener>) -> Arc<DisposeBag>;
```

- [ ] **Step 1: 写失败测试(映射 + 回调节点)— dto.rs 单测**

```rust
#[test]
fn dto_extra_nested_to_json_string() {
    let internal = notice_protocol::model::NoticeMessage {
        content: "c".into(),
        extra: Some(serde_json::json!({"a": {"b": 1}})),
        ..Default::default()
    };
    let dto = dto::from_internal(internal);
    assert_eq!(dto.extra.get("a").map(String::as_str), Some("{\"b\":1}"));
}

#[test]
fn dto_timestamp_roundtrip() {
    let internal = notice_protocol::model::NoticeMessage {
        content: "c".into(), timestamp: notice_protocol::model::Timestamp(1700000000000),
        ..Default::default()
    };
    let dto = dto::from_internal(internal);
    assert_eq!(dto.timestamp_ms, 1_700_000_000_000);
}
```

- [ ] **Step 2: 运行确认失败** `cargo test -p notice-ffi` → FAIL(未定义)

- [ ] **Step 3: 实现**

`dto.rs`:
```rust
use std::collections::HashMap;
use notice_protocol::model::{NoticeMessage as Internal, Timestamp};
use crate::NoticeMessage;

pub fn from_internal(m: Internal) -> NoticeMessage {
    let extra = m.extra.map(|v| match v {
        serde_json::Value::Object(o) => o.into_iter()
            .map(|(k, v)| (k, v.to_string().trim_matches('"').to_string()))
            .collect::<HashMap<_, _>>(),
        serde_json::Value::String(s) => HashMap::from([("value".into(), s)]),
        other => HashMap::from([("value".into(), other.to_string())]),
    }).unwrap_or_default();
    NoticeMessage { title: m.title, content: m.content, extra,
        timestamp_ms: m.timestamp.0, client: m.client, id: m.id }
}

> 注:dto 只需 `from_internal`(下行消息转 FFI DTO);上行 publish 以 `String` 直传内核,
> 无需 `to_internal`,避免 dead_code 与 HashMap→Value 保真问题。
```

`lib.rs`(参照 spike/ffi/src/lib.rs,微调为 notice-mqtt 包裹):
```rust
mod dto;
use std::collections::HashMap;
use std::fmt;
use std::sync::Arc;

use ntp_ffi_protocol::{ffi_setup, final_export, foreign_trait_register, DisposeBag, ForeignTraitRegistry};
use notice_mqtt::{MqttClient, MqttConfig};

ffi_setup!(prefix = "Nt", extern_types {});

#[final_export] #[derive(Clone, Debug)] pub struct NoticeMessage { /* 见 Interfaces */ }
#[final_export(error)] pub enum NoticeError { NotConnected, ConnectFailed, PublishFailed, Decode, InvalidTopic }
impl fmt::Display for NoticeError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            NoticeError::NotConnected => write!(f, "not connected"),
            NoticeError::ConnectFailed => write!(f, "connect failed"),
            NoticeError::PublishFailed => write!(f, "publish failed"),
            NoticeError::Decode => write!(f, "decode failed"),
            NoticeError::InvalidTopic => write!(f, "invalid topic"),
        }
    }
}
impl std::error::Error for NoticeError {}
#[final_export] #[derive(Clone, Copy, Debug, PartialEq)] pub enum ConnectionState { Disconnected, Connecting, Connected, Reconnecting }
impl From<notice_mqtt::ConnectionState> for ConnectionState {
    fn from(s: notice_mqtt::ConnectionState) -> Self {
        match s {
            notice_mqtt::ConnectionState::Disconnected => ConnectionState::Disconnected,
            notice_mqtt::ConnectionState::Connecting => ConnectionState::Connecting,
            notice_mqtt::ConnectionState::Connected => ConnectionState::Connected,
            notice_mqtt::ConnectionState::Reconnecting { .. } => ConnectionState::Reconnecting,
        }
    }
}

#[final_export(with_foreign)]
pub trait NoticeEventListener: Send + Sync {
    fn on_message(&self, topic: String, message: NoticeMessage);
    fn on_connection_state(&self, state: ConnectionState);
}

pub struct KernelListener {
    registry: Arc<ForeignTraitRegistry>,
}
impl notice_mqtt::MqttEventListener for KernelListener {
    fn on_message(&self, topic: String, m: notice_protocol::model::NoticeMessage) {
        for l in self.registry.collect::<dyn NoticeEventListener>() {
            l.on_message(topic.clone(), dto::from_internal(m.clone()));
        }
    }
    fn on_connection_state(&self, s: notice_mqtt::ConnectionState) {
        let mapped = ConnectionState::from(s);
        for l in self.registry.collect::<dyn NoticeEventListener>() {
            l.on_connection_state(mapped);
        }
    }
}

#[final_export(object)]
pub struct NoticeClient {
    mqtt: std::sync::Mutex<MqttClient>,   // connect 时重建并替换(Task 10)
    registry: Arc<ForeignTraitRegistry>,
}

#[final_export]
impl NoticeClient {
    #[final_export(constructor)]
    pub fn new() -> Self {
        let registry = Arc::new(ForeignTraitRegistry::new());
        // 占位实例(未连接);Task 10 的 connect 会以真实配置重建替换。
        let mqtt = MqttClient::new(MqttConfig::default());
        mqtt.set_listener(Arc::new(KernelListener { registry: registry.clone() }));
        Self { mqtt: std::sync::Mutex::new(mqtt), registry }
    }
    pub async fn connect(&self, host: String, port: u16, token: String, subscribe_topic: String) -> Result<(), NoticeError> {
        // 生产实现:MqttConfig 全字段由调用方提供(见 §4.2/§5);此处覆写关键字段。
        // 注意:无参 MqttConfig 仅用于宿主提供了其余参数(扩展点:M2 增 config 结构导出,
        // 目前以 connect(host,port,token,topic) 最简面实现,与 spike 一致)
        todo!("Task 10 接通:改用 config DTO")
    }
    // ↓ 占位实现(本 Task 仅保证导出面编译与映射单测)
    pub async fn publish(&self, _topic: String, _content: String) -> Result<(), NoticeError> { Err(NoticeError::NotConnected) }
    pub fn state(&self) -> ConnectionState { ConnectionState::Disconnected }
}
impl NoticeClient { pub fn foreign_trait_registry(&self) -> &Arc<ForeignTraitRegistry> { &self.registry } }
impl Default for NoticeClient { fn default() -> Self { Self::new() } }
foreign_trait_register!(NoticeClient, notice_listener, NoticeEventListener);
pub fn attach_listener(c: &NoticeClient, l: Arc<dyn NoticeEventListener>) -> Arc<DisposeBag> { c.register_notice_listener(l) }
```
(Task 9 的 connect 以占位 `todo!` 交付——**仅保证**导出面与映射正确;真实接通在 Task 10 完成并移除 todo!。)

- [ ] **Step 4: 运行确认通过**

Run: `cargo test -p notice-ffi` 且 `cargo check -p notice-ffi --features ffi_uniffi`
Expected: 单测 PASS;`--features ffi_uniffi` 编译 Finished(导出面宏门禁通过;注意 `todo!` 不阻止编译)
> **宏支持验证点**:本次 check 同时确认 `#[final_export]` 对 `HashMap<String,String>` 字段与无字段枚举的支持(spike 的 NoticeMessage 无这些类型,为本计划新增;若宏不支持会在此步暴露并需调整 DTO)。

- [ ] **Step 5: Commit**

```bash
git add core/notice-ffi/
git commit -m "feat(core): notice-ffi 导出面骨架(prefix=Nt,DTO 映射单测,ffi_uniffi 编译冒烟)"
```

---

## Task 10: notice-ffi — connect/publish/state 接通内核(移除 todo!)

**Files:**
- Modify: `core/notice-ffi/src/lib.rs`
- Modify: `core/notice-ffi/src/dto.rs`(如需)
- Modify: `core/notice-ffi/Cargo.toml`(**必须**:`[dev-dependencies]` 添加 `tokio = { workspace = true }`,供 `#[tokio::test]`)
- Test: `core/notice-ffi/tests/ffi_integration.rs`(真 broker 冒烟,经 Rust 侧直接调用导出方法)

**Interfaces:**
- Consumes: Task 7 的 `MqttClient` 全 API
- Produces: Task 9 Interfaces 中声明的 connect/publish/state 完整行为。

- [ ] **Step 1: 写失败测试**

`core/notice-ffi/tests/ffi_integration.rs`:
```rust
use std::sync::Arc;
use notice_ffi::{NoticeClient, NoticeEventListener, NoticeMessage, attach_listener};
use std::sync::atomic::{AtomicBool, Ordering};

#[derive(Default)]
struct L { ok: AtomicBool }
impl NoticeEventListener for L {
    fn on_message(&self, _topic: String, _m: NoticeMessage) { self.ok.store(true, Ordering::SeqCst); }
    fn on_connection_state(&self, _s: notice_ffi::ConnectionState) {}
}

#[tokio::test] // dev-dep tokio(Task 10 依赖声明);broker 未运行则跳过
async fn ffi_connect_publish_receive() {
    if std::net::TcpStream::connect_timeout(&"127.0.0.1:9091".parse().unwrap(),
        std::time::Duration::from_millis(300)).is_err() {
        eprintln!("SKIP: broker 未运行"); return;
    }
    let sub = NoticeClient::new();
    let l = Arc::new(L::default());
    let _bag = attach_listener(&sub, l.clone());
    sub.connect("127.0.0.1".into(), 9091, "notice123".into(), "notice/#".into()).await.unwrap();

    let pubc = NoticeClient::new();
    pubc.connect("127.0.0.1".into(), 9091, "notice123".into(), "notice/dummy".into()).await.unwrap();
    pubc.publish("notice/spike".into(), "ffi roundtrip".into()).await.unwrap();

    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(5);
    while !l.ok.load(Ordering::SeqCst) {
        assert!(std::time::Instant::now() < deadline);
        tokio::time::sleep(std::time::Duration::from_millis(50)).await;
    }
}
```
(测试统一使用 `#[tokio::test]`(dev-dep tokio),与 Task 7 集成测试一致。)

- [ ] **Step 2: 运行确认失败** `cargo test -p notice-ffi --test ffi_integration` → FAIL(todo! panic 或 connect 未接通)

- [ ] **Step 3: 实现(接通)**

connect 实现(Task 9 的 `todo!` 在此被移除;internal `MqttClient` 重建后替换):
```rust
pub async fn connect(&self, host: String, port: u16, token: String, subscribe_topic: String) -> Result<(), NoticeError> {
    let cfg = MqttConfig { host, port, token, subscribe_topic, ..Default::default() };
    // 以真实配置重建内核实例,并保留注册表上的监听器:
    let registry = self.registry.clone();
    let mut mqtt = MqttClient::new(cfg);
    mqtt.set_listener(Arc::new(KernelListener { registry }));
    mqtt.connect().await.map_err(|_| NoticeError::ConnectFailed)?;
    *self.mqtt.lock().unwrap() = mqtt;   // 替换(Mutex 字段,Task 9 已统一)
    Ok(())
}

pub async fn publish(&self, topic: String, content: String) -> Result<(), NoticeError> {
    // MqttClient 为 Arc<Inner>,derive(Clone)(Task 7);锁内取句柄,guard 先释放再 await
    let client = self.mqtt.lock().unwrap().clone();
    client.publish(&topic, content).await.map_err(|_| NoticeError::PublishFailed)
}

pub async fn disconnect(&self) -> Result<(), NoticeError> {
    let client = self.mqtt.lock().unwrap().clone();
    client.disconnect().await.map_err(|_| NoticeError::NotConnected)
}

pub fn state(&self) -> ConnectionState {
    let mqtt = self.mqtt.lock().unwrap();
    ConnectionState::from(mqtt.state())
}
```
(注意:`NoticeClient.mqtt` 字段类型为 `Mutex<MqttClient>`;`MqttClient::new` 在构造时不连接,`connect` 幂等重连。`MqttClient` 需 `#[derive]`?不需要。)

- [ ] **Step 4: 运行确认通过**

Run: `cargo test -p notice-ffi`(含 ffi_integration,broker 运行中)+ `cargo check --workspace --features notice-ffi/ffi_uniffi`
Expected: PASS + Finished(无 todo! 残留警告:移除 Task 9 占位)

- [ ] **Step 5: Commit**

```bash
git add core/notice-ffi/
git commit -m "feat(core): notice-ffi connect/publish/state 接通内核(FFI 集成冒烟通过)"
```

---

## Task 11: 收尾 — workspace 全量验证与 core README

**Files:**
- Modify: `core/README.md`(完整版:crate 职责、接入指引、构建/测试命令)
- Create(如需): `core/notice-mqtt/README.md`?——否,统一 core/README.md 即可(YAGNI)。

**Interfaces:**
- Consumes: 全部
- Produces: 文档(crate 关系图与命令)

- [ ] **Step 1: 全量验证**

Run:
```bash
cd ~/workspace/rust/simple-notice/core
cargo test --workspace                    # 需 broker 运行(先 go run 开源 server)
cargo check --workspace
cargo check -p notice-ffi --features ffi_uniffi
cargo clippy --workspace -- -D warnings  # 若有 clippy 警告按提示修复(允许 #[allow] 注明原因)
```
Expected: 全部通过;clippy 无 error。

- [ ] **Step 2: 写 core/README.md**

内容要点(给出骨架):
```markdown
# notice-core

`simple-notice` 的 Rust 内核 workspace,三个 crate:

| crate | 职责 |
|---|---|
| `notice-protocol` | wire 模型、gzip+base64 编解码、嵌套展开、topic 常量/校验(零 IO) |
| `notice-mqtt` | rumqttc-v5-next 封装:连接/重连/发布/订阅/状态机(进程级 tokio Runtime) |
| `notice-ffi` | ntp-ffi facade(prefix=`Nt`):Kotlin/TS/Web bindings 导出面 |

设计见 `../docs/superpowers/specs/2026-09-01-notice-ntp-ffi-internal-design.md`。

## 测试
```bash
cd /home/lan/workspace/go/notice/server && go run . &   # 本地 broker(mochi-mqtt)
cd ../core && cargo test --workspace
```
契约测试见 `notice-protocol/tests/contract.rs`;认证:username=token,不设 password。
```

- [ ] **Step 3: 最终提交**

```bash
git add core/README.md
git commit -m "docs(core): 内核 readme(职责/命令/认证注意)"
```

---

## Self-Review 记录

- **Spec 覆盖**:§4.1(模型/编解码/嵌套/topic/FFI 约束)→ Task 2–6;§4.2(MQTT 库/版本/认证/回调/重连/Web 排除)→ Task 7–8;§4.3(导出面/按目标裁剪/回调/网络状态)→ Task 9–10(注意"on_network_changed/force_reconnect"属 M5 Android 联调时补,计划中记为扩展点,见 Task 9 注);§4.4 对照表 → Task 6 契约;§8 测试 → 各 Task。**已知范围外**:bindings 生成 smoke(Kotlin/TS/Web)依赖 `ntp-ffi` 端 bridge,属 Plan 3/4;wasm32 目标编译验证纳入 Plan 3。
- **占位符检查**:无 TBD/TODO;Task 9 的 `todo!` 为**有意中间态**,Task 10 明确移除(步骤内写明),不构成计划占位。
- **复审修复记录(2026-09-02 两阶段审核后)**:①`id` 补 `deserialize_with`(数字/字符串兼容真正落地);②`Timestamp` 手写 `Default`=now_ms(缺字段勿取 0);③`parse_raw` 用 `checked_mul`;④`parse_payload` 内部串接 decode+unfold(接收路径一次归一,契约测试同步);⑤`keep_alive` 改 u16 秒(API 签名)、`set_session_mode` 替代 clean_start(语义修正);⑥**真 SubAck 契约**:`subscribe_tracked + wait_completion_async` 在独立 runtime 任务执行(事件循环任务持续 poll,无死锁),注释明示;⑦事件循环生命周期:shutdown/spawned 守卫、disconnect 清理、connect 幂等;⑧回调锁外 clone 再分发(防重入死锁);⑨`encode_content` 的 flate2 `finish()` 修正、补 `Write` 导入;⑩测试修复:broker() helper 复用(删死代码)、pub client 显式 token、重连测试补完整 listener+`#[ignore]`+安全断言、`encode_skips_when_not_shorter` 改真 None 分支;⑪`NoticeClient` 字段统一 `Mutex<MqttClient>`(Task 9/10 一致)、删除未用 `to_internal`;⑫`MqttClient` derive Clone(锁不跨 await);⑬范围外显式声明(transport/force_reconnect/on_network_changed)。
- **类型一致性**:`NoticeMessage`/`Timestamp`/`encode_content`/`parse_payload`/`unfold_nested`/`MqttClient::connect->Result<(), MqttError>`/`ConnectionState`/`attach_listener` 在各任务间签名一致;`MqttConfig.clean_session` → `set_session_mode(SessionMode::{Clean,Persistent})` 映射已在 Task 7 定稿(源码 API 核实),无歧义。
