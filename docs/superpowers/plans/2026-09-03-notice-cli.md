# Notice CLI 实施计划 — 内源 Rust 重新实现

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在内源仓库新增 `client/cli/` Rust CLI(send webhook 发送 + listen MQTT 订阅/exec),复用 notice-core 内核,命令面重新设计、协议与内核一致。

**Architecture:** 独立 crate(`client/cli/`,不入 core workspace),`path` 依赖 `../../core/notice-protocol` 与 `../../core/notice-mqtt`;内核扩展 `MqttConfig.{client_id, client_id_prefix}`(固定/前缀可配的客户端 ID,支持离线消息恢复);CLI 提供 lib+bin(core 逻辑可被集成测试复用)。

**Tech Stack:** Rust 2021;clap 4(derive)/tokio 1(rt-multi-thread, macros, signal, process)/reqwest 0.12(rustls-tls, json, default-features=false)/tracing + tracing-subscriber(env-filter)/serde/serde_json/chrono 0.4/assert_cmd + predicates(dev)。

**Spec:** `docs/superpowers/specs/2026-09-03-notice-cli-design.md`(设计定稿;本计划从其论证,执行者需两者同读)。

## Global Constraints

- 独立 crate:不入 core/ workspace;所有外部依赖在 `client/cli/Cargo.toml` 显式声明(无法复用 core workspace.dependencies)
- 路径依赖版本:`notice-protocol = { path = "../../core/notice-protocol" }`、`notice-mqtt = { path = "../../core/notice-mqtt" }`
- 命令行面:clap derive 显式子命令 `listen`/`send`;不接受"无子命令=订阅";`--version` 由 clap 提供
- 协议与内核一致:压缩判据/常量/归一化收包均用内核(不复制 255/256 两套);send 组包 body 只含 `{title, content, client, content_encoding?, topic?}`;`--compress-min-runes 0` = **CLI 旁路**(不调用 encode_content);其余值传给内核 `encode_content(content, n)`
- server 侧主题规则(先验,CLI 复刻为纯函数):非空时 `[a-zA-Z0-9/_-]`、禁 `$`、禁路径穿越/控制字符、≤50 字节(参考 `server/handlers/security.go` ValidateTopic);空 = 默认主题(合法)
- 输出分流:消息走 stdout(文本或 --json 行);日志走 stderr(tracing writer=stderr);exec 子进程 stdout/stderr 捕获写日志,不混流
- exec 语义:NOTICE_RAW 与 stdin = MQTT 收到的**原始 payload(UTF-8 lossy 文本)**——内核回调需携带(本计划 Task 1 扩展 on_message 签名,与 spec §5 一致);NOTICE_TITLE/CONTENT 等为归一化值;不经 shell(拆词执行,引号支持)
- 客户端 ID:`--client-id` 空串等价 None(自动);`--client-id-prefix` 空串 → 回退默认 "notice-mqtt";自动 id 由内核生成 `{prefix}-{pid}-{nanos}`
- 退出码:0 成功(含 listen 信号退出);1 业务校验/运行时错误;2 clap 参数解析错误
- 许可证 `license = "Apache-2.0"`、`publish = false`、edition 2021;commit Conventional Commits + 简体中文
- 本地门禁:`cargo clippy --all-targets -- -D warnings` 零警告(CI 当前不含端构建);集成测试前置:仓库内 `server/` 以 `config.yaml` 启动(webhook 9090、broker 9091;token=config.yaml AUTH_TOKEN,默认 notice123),长文本素材基于仓库 `server/config.yaml` 的 `max_content_length: 0`(不限制)现状(素材可为 5000 runes);若部署配置收紧,需按部署值调整素材

### Task 1: 内核 MqttConfig 扩展(固定 client_id 与可配前缀)

**Files:**
- Modify: `core/notice-mqtt/src/lib.rs`(MqttConfig 字段 + Default + connect 生成逻辑 + 单测)

**Interfaces:**
- Consumes: 现有 MqttConfig/MqttClient::connect/MqttEventListener
- Produces: `MqttConfig { client_id: Option<String>, client_id_prefix: String }`(默认 None/"notice-mqtt");`fn make_client_id(cfg: &MqttConfig) -> String`(内部函数);**`MqttEventListener::on_message(&self, topic: String, message: NoticeMessage, raw_payload: String)`(新增第三参:UTF-8 lossy 原始报文文本——CLI exec 的 NOTICE_RAW/stdin 数据源,spec §5)**

- [ ] **Step 1: 写失败测试(追加到 lib.rs 现有 mod tests)**

```rust
    #[test]
    fn config_default_client_id_fields() {
        let cfg = MqttConfig::default();
        assert_eq!(cfg.client_id, None);
        assert_eq!(cfg.client_id_prefix, "notice-mqtt");
    }

    #[test]
    fn make_client_id_uses_explicit_id() {
        let cfg = MqttConfig { client_id: Some("my-fixed-id".into()), client_id_prefix: "x".into(), ..Default::default() };
        assert_eq!(make_client_id(&cfg), "my-fixed-id");
    }

    #[test]
    fn make_client_id_uses_custom_prefix_when_auto() {
        let cfg = MqttConfig { client_id: None, client_id_prefix: "notice-alert".into(), ..Default::default() };
        let id = make_client_id(&cfg);
        assert!(id.starts_with("notice-alert-"), "实际: {id}");
    }

    #[test]
    fn make_client_id_falls_back_to_default_prefix() {
        let cfg = MqttConfig { client_id: None, client_id_prefix: String::new(), ..Default::default() };
        let id = make_client_id(&cfg);
        assert!(id.starts_with("notice-mqtt-"), "实际: {id}");
    }

    #[test]
    fn make_client_id_empty_string_falls_back_to_auto() {
        let cfg = MqttConfig { client_id: Some(String::new()), client_id_prefix: "p".into(), ..Default::default() };
        let id = make_client_id(&cfg);
        assert!(id.starts_with("p-"), "实际: {id}");
    }
```

- [ ] **Step 2: 运行确认失败**

Run: `cd core && cargo test -p notice-mqtt --lib`
Expected: FAIL(编译错误:`client_id`/`client_id_prefix`/`make_client_id` 未定义)

- [ ] **Step 3: 实现**

1. MqttConfig 增加字段(在 clean_session 之后):

```rust
    /// 固定客户端 ID(None/空串 = 自动生成;固定值配合持久会话可恢复离线消息)。
    pub client_id: Option<String>,
    /// 自动生成客户端 ID 的前缀(空串回退默认 "notice-mqtt");生成格式 {prefix}-{pid}-{nanos}。
    pub client_id_prefix: String,
```

2. Default 补齐:

```rust
            client_id: None,
            client_id_prefix: "notice-mqtt".into(),
```

3. 新增生成函数并在 connect() 中使用(替换现状 `let client_id = format!("notice-mqtt-{}-{}", ...)` 一行):

```rust
/// 生成客户端 ID:显式非空 id 原样返回;否则 {prefix}-{pid}-{nanos}(空前缀回退 notice-mqtt)。
fn make_client_id(cfg: &MqttConfig) -> String {
    if let Some(id) = &cfg.client_id {
        if !id.is_empty() {
            return id.clone();
        }
    }
    let prefix = if cfg.client_id_prefix.is_empty() { "notice-mqtt" } else { &cfg.client_id_prefix };
    format!("{prefix}-{}-{}", std::process::id(),
        std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).expect("clock").as_nanos())
}
```

5. **回调签名扩展**(CLI exec 的 NOTICE_RAW 数据源):`MqttEventListener` 的 `on_message` 增加第三参:

```rust
    fn on_message(&self, topic: String, message: NoticeMessage, raw_payload: String);
```

事件循环分发处(现 `let m = parse_payload(&p.payload);`)改为:

```rust
                        let raw_payload = String::from_utf8_lossy(&p.payload).into_owned();
                        let m = parse_payload(&p.payload); // 已含 decode + unfold(Task 3/4)
                        let l = inner.listener.lock().unwrap().clone();
                        if let Some(l) = l {
                            l.on_message(t, m, raw_payload);
                        }
```

同时适配既有实现者(编译要求):`notice-mqtt` 内嵌测试的 `RecordingListener`/StateRecorder(`_raw_payload: String` 形参)、`notice-ffi` 的 `KernelListener::on_message`(忽略 raw,分发逻辑不变)、`tests/ffi_integration.rs` 的 `L`/`CountingL`、`notice-mqtt/tests/mqtt_integration.rs` 的 `RecordingListener`/StateRecorder——每个实现加形参即可;`spike` 不依赖本 crate 无需改。

- [ ] **Step 4: 运行确认通过 + 回归(实现 1-5 完成后整体执行)**

Run: `cd core && cargo test -p notice-mqtt --lib && cargo test --workspace`
Expected: PASS(新增 5 单测;全量回归通过;集成测试在 broker 运行下正常)

- [ ] **Step 5: Commit**

```bash
git add core/notice-mqtt/
git commit -m "feat(core): MqttConfig 支持固定 client_id 与可配置前缀;on_message 携带原始 payload(离线消息恢复)"
```

---
### Task 2: client/cli crate 骨架与参数定义(args)

**Files:**
- Create: `client/cli/Cargo.toml`、`client/cli/src/lib.rs`、`client/cli/src/args.rs`、`client/cli/src/main.rs`(脚手架,Task 3/5 替换路由)
- Test: `client/cli/src/args.rs`(inline mod tests)
- Modify: 根 `.gitignore`(补 `client/cli/target/`)

**Interfaces:**
- Consumes: 无(Cargo 依赖拉取)
- Produces: `args::{Cli, Command, ListenArgs, SendArgs, normalize_client_id}`(clap derive;字段见下方代码——Task 3/5/6 直接使用;`normalize_client_id(Option<String>) -> Option<String>` 空串→None,Task 5 subscribe::run 复用)

- [ ] **Step 1: 创建 Cargo.toml**

```toml
[package]
name = "notice-cli"
version = "0.1.0"
edition = "2021"
license = "Apache-2.0"
publish = false
description = "Notice 消息推送 CLI(内源):send webhook 发送 / listen MQTT 订阅"

[dependencies]
notice-protocol = { path = "../../core/notice-protocol" }
notice-mqtt = { path = "../../core/notice-mqtt" }
clap = { version = "4", features = ["derive"] }
tokio = { version = "1", features = ["rt-multi-thread", "macros", "signal", "process"] }
reqwest = { version = "0.12", default-features = false, features = ["rustls-tls", "json"] }
tracing = "0.1"
tracing-subscriber = { version = "0.3", features = ["env-filter"] }
serde = { version = "1", features = ["derive"] }
serde_json = "1"
chrono = "0.4"

[dev-dependencies]
assert_cmd = "2"
predicates = "3"

[lib]
path = "src/lib.rs"

[[bin]]
name = "notice-cli"
path = "src/main.rs"
```

- [ ] **Step 2: 写失败测试(args.rs inline)**

```rust
#[cfg(test)]
mod tests {
    use super::*;
    use clap::Parser;

    fn parse_listen(args: &[&str]) -> ListenArgs {
        let mut argv = vec!["notice-cli", "listen"];
        argv.extend_from_slice(args);
        match Cli::try_parse_from(argv).unwrap().command {
            Command::Listen(a) => a,
            other => panic!("预期 Listen, 实际 {other:?}"),
        }
    }

    fn parse_send(args: &[&str]) -> SendArgs {
        let mut argv = vec!["notice-cli", "send"];
        argv.extend_from_slice(args);
        match Cli::try_parse_from(argv).unwrap().command {
            Command::Send(a) => a,
            other => panic!("预期 Send, 实际 {other:?}"),
        }
    }

    #[test]
    fn listen_defaults() {
        let a = parse_listen(&[]);
        assert_eq!(a.broker, "127.0.0.1:9091");
        assert_eq!(a.topic, "notice/#");
        assert_eq!(a.client_id, None);
        assert_eq!(a.client_id_prefix, "notice-mqtt");
        assert_eq!(a.token, None);
        assert_eq!(a.exec, None);
        assert!(!a.json);
    }

    #[test]
    fn send_requires_token_and_content() {
        assert!(Cli::try_parse_from(["notice-cli", "send", "--token=abc"]).is_err(), "缺 content 应报错");
        assert!(Cli::try_parse_from(["notice-cli", "send", "--content=hi"]).is_err(), "缺 token 应报错");
    }

    #[test]
    fn send_defaults() {
        let a = parse_send(&["--token=t", "--content=c"]);
        assert_eq!(a.server, "http://localhost:9090");
        assert_eq!(a.title, "");
        assert_eq!(a.client, "cli");
        assert_eq!(a.topic, None);
        assert_eq!(a.compress_min_runes, notice_protocol::model::DEFAULT_GZIP_MIN_CHARS);
    }

    #[test]
    fn client_id_empty_is_some_empty_then_normalized_later() {
        // clap 原样解析:--client-id= 得 Some("");空串归一(None)在 subscribe::normalize_client_id 处理
        let a = parse_listen(&["--client-id="]);
        assert_eq!(a.client_id, Some(String::new()));
        assert_eq!(normalize_client_id(a.client_id.clone()), None);
    }
}
```

(实现说明:子命令参数经 `Cli::try_parse_from(["notice-cli", <子命令>, ...])` 解析后解构——见下方测试 helper。)

- [ ] **Step 3: 运行确认失败**

Run: `cd client/cli && cargo test`
Expected: FAIL(编译错误:`args` 不存在/`ListenArgs` 未定义)

- [ ] **Step 4: 实现 args.rs / lib.rs / main.rs**

`src/args.rs`(完整):

```rust
//! 命令行定义(clap derive;显式子命令 listen/send)。
use clap::{Args, Parser, Subcommand};

#[derive(Debug, Parser)]
#[command(name = "notice-cli", version, about = "Notice 消息推送 CLI(内源):send 发送 / listen 订阅")]
pub struct Cli {
    #[command(subcommand)]
    pub command: Command,
}

#[derive(Debug, Subcommand)]
pub enum Command {
    /// 订阅并常驻接收消息
    Listen(ListenArgs),
    /// 通过 webhook 发送消息(一次性)
    Send(SendArgs),
}

#[derive(Debug, Args)]
pub struct ListenArgs {
    /// MQTT broker 地址(host:port;IPv4/域名,暂不支持 IPv6 字面量)
    #[arg(long, default_value = "127.0.0.1:9091")]
    pub broker: String,
    /// 订阅主题过滤器
    #[arg(long, default_value = "notice/#")]
    pub topic: String,
    /// 固定客户端 ID(空/缺省 = 自动生成;配合持久会话可恢复离线消息)
    #[arg(long)]
    pub client_id: Option<String>,
    /// 自动生成客户端 ID 的前缀(空 = 回退 notice-mqtt)
    #[arg(long, default_value = "notice-mqtt")]
    pub client_id_prefix: String,
    /// 认证 token(内核 username=token)
    #[arg(long)]
    pub token: Option<String>,
    /// 收到消息时执行的命令(拆词执行,不经 shell)
    #[arg(long)]
    pub exec: Option<String>,
    /// 消息以 JSON 行输出(默认人类可读文本)
    #[arg(long)]
    pub json: bool,
}

#[derive(Debug, Args)]
/// 客户端 ID 归一:空串/None → None(自动生成)。供 subscribe::run 使用。
pub fn normalize_client_id(id: Option<String>) -> Option<String> {
    id.filter(|s| !s.is_empty())
}

pub struct SendArgs {
    /// Notice server 根地址(webhook = {server}/webhook)
    #[arg(long, default_value = "http://localhost:9090")]
    pub server: String,
    /// 认证 token(必填)
    #[arg(long)]
    pub token: String,
    /// 消息内容(必填)
    #[arg(long)]
    pub content: String,
    /// 消息标题
    #[arg(long, default_value = "")]
    pub title: String,
    /// 发送端标识
    #[arg(long, default_value = "cli")]
    pub client: String,
    /// 发布目标主题(服务端转发;规则见 send::validate_webhook_topic)
    #[arg(long)]
    pub topic: Option<String>,
    /// 压缩阈值(runes);0 = 从不压缩(CLI 旁路)
    #[arg(long, default_value_t = notice_protocol::model::DEFAULT_GZIP_MIN_CHARS)]
    pub compress_min_runes: usize,
}
```

`src/lib.rs`:

```rust
//! notice-cli 核心逻辑(供 binary 与集成测试复用)。
pub mod args;
```

`src/main.rs`(脚手架:解析后打印,T3/T5 替换路由):

```rust
use clap::Parser;
use notice_cli::args::{Cli, Command};

fn init_logging() {
    let filter = tracing_subscriber::EnvFilter::try_from_default_env()
        .unwrap_or_else(|_| tracing_subscriber::EnvFilter::new("notice_cli=info"));
    let _ = tracing_subscriber::fmt()
        .with_env_filter(filter)
        .with_writer(std::io::stderr) // spec §3:日志走 stderr
        .try_init();
}

#[tokio::main]
async fn main() -> std::process::ExitCode {
    init_logging();
    let cli = Cli::parse();
    match cli.command {
        Command::Send(a) => { eprintln!("send 子命令: {a:?}"); std::process::ExitCode::from(1) }
        Command::Listen(a) => { eprintln!("listen 子命令: {a:?}"); std::process::ExitCode::from(1) }
    }
}
```

- [ ] **Step 5: 运行确认通过**

Run: `cd client/cli && cargo test && cargo run -- --version`
Expected: PASS(args 单测);`notice-cli 0.1.0`

- [ ] **Step 6: 根 .gitignore 补充并提交**

```bash
echo "client/cli/target/" >> .gitignore
git add .gitignore client/cli/ client/cli/Cargo.lock
git commit -m "feat(cli): notice-cli crate 骨架与参数定义(clap 显式子命令 listen/send)"
**注**:首次构建会生成 client/cli/Cargo.lock(独立于 core 的 lock);提交之,保证端构建可复现。
```

---
### Task 3: send 核心(组包、server 主题校验、压缩旁路、HTTP 发送)+ 单测

**Files:**
- Create: `client/cli/src/send.rs`
- Modify: `client/cli/src/lib.rs`(`pub mod send;`)、`client/cli/src/main.rs`(send 分支替换脚手架)
- Test: `client/cli/src/send.rs`(inline mod tests)

**Interfaces:**
- Consumes: `args::SendArgs`;内核 `notice_protocol::model::{encode_content, NoticeMessage, decode_content, CONTENT_ENCODING_GZIP_B64, DEFAULT_GZIP_MIN_CHARS}`
- Produces: `pub async fn run(args: SendArgs) -> Result<(), String>`;`pub fn validate_webhook_topic(t: &str) -> bool`;`pub fn build_body(content: &str, compress_min_runes: usize) -> (String, Option<String>)`

- [ ] **Step 1: 写失败测试**

```rust
#[cfg(test)]
mod tests {
    use super::*;
    use notice_protocol::model::{decode_content, NoticeMessage, CONTENT_ENCODING_GZIP_B64, DEFAULT_GZIP_MIN_CHARS};

    #[test]
    fn validate_topic_ok_and_rejects() {
        assert!(validate_webhook_topic(""));           // 空 = 默认主题,合法
        assert!(validate_webhook_topic("notice/alert"));
        assert!(validate_webhook_topic("a-b_c/d2"));
        assert!(!validate_webhook_topic("$notice/ping"));  // 禁 $
        assert!(!validate_webhook_topic("notice/#"));      // 禁 #
        assert!(!validate_webhook_topic("notice/.."));     // 路径穿越
        assert!(!validate_webhook_topic(&"a".repeat(51))); // 超 50 字节
    }

    #[test]
    fn build_body_plain_below_threshold() {
        let (c, enc) = build_body("hi", DEFAULT_GZIP_MIN_CHARS);
        assert_eq!(c, "hi");
        assert_eq!(enc, None);
    }

    #[test]
    fn build_body_zero_compression_is_bypass() {
        let (c, enc) = build_body(&"x".repeat(5000), 0);
        assert_eq!(c, "x".repeat(5000));
        assert_eq!(enc, None);
    }

    #[test]
    fn build_body_compresses_long_content() {
        let (c, enc) = build_body(&"x".repeat(5000), DEFAULT_GZIP_MIN_CHARS);
        assert_eq!(enc.as_deref(), Some(CONTENT_ENCODING_GZIP_B64));
        let mut m = NoticeMessage::new(c);
        m.content_encoding = enc;
        assert!(decode_content(&mut m).unwrap());
        assert_eq!(m.content, "x".repeat(5000));
    }
}
```

- [ ] **Step 2: 运行确认失败**

Run: `cd client/cli && cargo test send`
Expected: FAIL(编译错误:`send` 模块/函数未定义)

- [ ] **Step 3: 实现 send.rs**

```rust
//! send 子命令:webhook 发送(组包/校验/压缩/HTTP)。
use notice_protocol::model::encode_content;
use crate::args::SendArgs;

/// server webhook 主题规则(参考 server/handlers/security.go ValidateTopic):
/// 空 = 默认主题(合法);非空需 [a-zA-Z0-9/_-],禁 $/路径穿越/控制字符,≤50 字节。
pub fn validate_webhook_topic(t: &str) -> bool {
    if t.is_empty() { return true; }
    if t.len() > 50 { return false; }
    t.chars().all(|ch| ch == '/' || ch == '-' || ch == '_' || ch.is_ascii_alphanumeric())
        && !t.contains("..")
        && !t.chars().any(|c| c.is_control())
}

/// 组包:compress_min_runes == 0 时旁路(明文,不压缩);否则用内核 encode_content。
pub fn build_body(content: &str, compress_min_runes: usize) -> (String, Option<String>) {
    // 压缩旁路:0 = 不从压缩(明文);否则内核 encode_content
    if compress_min_runes == 0 {
        (content.to_string(), None)
    } else {
        encode_content(content, compress_min_runes)
    }
}

/// webhook 请求体(遵循 server 协议;timestamp/extra 由 server 注入,CLI 不传)。
#[derive(serde::Serialize)]
struct WebhookBody {
    title: String,
    content: String,
    client: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    content_encoding: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    topic: Option<String>,
}

/// 执行 send(组包 → POST {server}/webhook(Bearer)→ 响应处理)。
pub async fn run(args: SendArgs) -> Result<(), String> {
    if let Some(t) = &args.topic {
        if !validate_webhook_topic(t) {
            return Err(format!("非法主题: {t}(server 规则:[a-zA-Z0-9/_-]、≤50 字节、禁 $/路径穿越)"));
        }
    }
    let (content, content_encoding) = build_body(&args.content, args.compress_min_runes);
    let body = WebhookBody {
        title: args.title.clone(),
        content,
        client: args.client.clone(),
        content_encoding,
        topic: args.topic.clone(),
    };
    let url = format!("{}/webhook", args.server.trim_end_matches('/'));
    let resp = reqwest::Client::builder()
        .timeout(std::time::Duration::from_secs(10))
        .build()
        .map_err(|e| format!("HTTP 客户端构建失败: {e}"))?
        .post(&url)
        .header("Authorization", format!("Bearer {}", args.token))
        .json(&body)
        .send()
        .await
        .map_err(|e| format!("请求失败({url}): {e}"))?;
    let status = resp.status();
    let text = resp.text().await.unwrap_or_default();
    if status.is_success() {
        println!("{}", text.trim());
        Ok(())
    } else {
        Err(format!("webhook 返回 {}: {}", status.as_u16(), text.trim()))
    }
}
```

`main.rs` send 分支替换(其余不动):

```rust
        Command::Send(a) => match notice_cli::send::run(a).await {
            Ok(()) => std::process::ExitCode::SUCCESS,
            Err(e) => { eprintln!("send: {e}"); std::process::ExitCode::from(1) }
        },
```

- [ ] **Step 4: 运行确认通过**

Run: `cd client/cli && cargo test send && cargo build`
Expected: PASS(4 单测);build 成功

- [ ] **Step 5: Commit**

```bash
git add client/cli/
git commit -m "feat(cli): send 子命令——webhook 组包/server 主题校验/压缩旁路/HTTP 发送"
```

---
### Task 4: send 集成测试(本地真 server webhook 往返)

**Files:**
- Create: `client/cli/tests/send_integration.rs`

**Interfaces:**
- Consumes: `notice_cli::send::run(SendArgs)`(Task 3)
- Produces: 无(行为验证)

- [ ] **Step 1: 写集成测试(前置:server 已启动;缺 server 则 SKIP)**

```rust
use notice_cli::args::SendArgs;
use notice_cli::send;

fn server_up() -> bool {
    // 同时探测 webhook(9090)与 broker(9091),缺失则 SKIP 而非运行失败
    ["127.0.0.1:9090", "127.0.0.1:9091"].iter().all(|addr| {
        std::net::TcpStream::connect_timeout(&addr.parse().unwrap(), std::time::Duration::from_millis(300)).is_ok()
    })
}

fn args(content: &str, topic: Option<String>, compress: usize) -> SendArgs {
    SendArgs {
        server: "http://127.0.0.1:9090".into(),
        token: "notice123".into(),
        content: content.into(),
        title: "集成".into(),
        client: "cli-test".into(),
        topic,
        compress_min_runes: compress,
    }
}

/// send 长文本(>256 runes 可压缩)端到端:成功,server 返回 200 文本。
#[tokio::test]
async fn send_long_content_roundtrip() {
    if !server_up() { eprintln!("SKIP: server 未运行"); return; }
    let r = send::run(args(&"x".repeat(5000), None, 256)).await;
    assert!(r.is_ok(), "send 应成功: {r:?}");
}

/// compress-min-runes 0(旁路)同样成功。
#[tokio::test]
async fn send_no_compress_ok() {
    if !server_up() { eprintln!("SKIP: server 未运行"); return; }
    let r = send::run(args(&"x".repeat(5000), None, 0)).await;
    assert!(r.is_ok(), "send(0=旁路)应成功: {r:?}");
}

/// 显式阈值(--compress-min-runes 10):成功(压缩是否触发由单测判定)。
#[tokio::test]
async fn send_explicit_threshold_10_ok() {
    if !server_up() { eprintln!("SKIP: server 未运行"); return; }
    let r = send::run(args(&"x".repeat(100), None, 10)).await;
    assert!(r.is_ok(), "阈值 10 应成功: {r:?}");
}

/// 非法 topic(含 $)在 CLI 先验阶段报错(不出网)。
#[tokio::test]
async fn send_rejects_invalid_topic() {
    let r = send::run(args("c", Some("$notice/ping".into()), 256)).await;
    assert!(r.is_err(), "非法主题应先验拒绝");
}
```

- [ ] **Step 2: 运行确认通过**

Run: `cd client/cli && cargo test --test send_integration`(先按前置启动 `server/`)
Expected: 3 tests PASS(真实请求,非 SKIP)

- [ ] **Step 3: 提交**

```bash
git add client/cli/tests/send_integration.rs
git commit -m "test(cli): send 集成——真 server webhook 长文本/旁路/非法主题先验"
```

---
### Task 5: listen 核心(内核接线、输出格式化、信号退出)+ 单测

**Files:**
- Create: `client/cli/src/subscribe.rs`
- Modify: `client/cli/src/lib.rs`(`pub mod subscribe;`)、`client/cli/src/main.rs`(listen 分支替换脚手架)
- Test: `client/cli/src/subscribe.rs`(inline mod tests)

**Interfaces:**
- Consumes: `args::ListenArgs`;内核 `notice_mqtt::{MqttClient, MqttConfig, MqttEventListener, ConnectionState}`;`notice_protocol::model::NoticeMessage`;`notice_protocol::topic::is_valid_subscribe_filter`;Task 6 的 `exec`(Option<String> 命令串)
- Produces: `pub async fn run(args: ListenArgs) -> Result<(), String>`;`pub fn format_text(topic: &str, m: &NoticeMessage) -> String`;`pub fn format_json(topic: &str, m: &NoticeMessage) -> String`;`fn split_host_port(broker: &str) -> Result<(String, u16), String>`(复用 Task 2 的 `args::normalize_client_id`)

- [ ] **Step 1: 写失败测试(subscribe.rs inline)**

```rust
#[cfg(test)]
mod tests {
    use super::*;
    use notice_protocol::model::NoticeMessage;

    #[test]
    fn format_text_normal_and_truncated() {
        let m = NoticeMessage { title: "T".into(), content: "hi".into(), ..Default::default() };
        let s = format_text("notice/a", &m);
        assert_eq!(s, "[notice/a] title= T client= content= hi");
        let m = NoticeMessage { content: "x".repeat(500), ..Default::default() };
        let s = format_text("notice/b", &m);
        assert!(s.contains("…(截断)"), "实际: {s}");
        assert!(s.len() < 500 + 80, "应截断: {} 字节", s.len());
    }

    #[test]
    fn format_json_has_expected_fields() {
        let m = NoticeMessage {
            title: "T".into(), content: "c".into(),
            client: Some("web".into()), id: Some("42".into()),
            timestamp: notice_protocol::model::Timestamp(1700000000000),
            ..Default::default()
        };
        let s = format_json("notice/x", &m);
        let v: serde_json::Value = serde_json::from_str(&s).unwrap();
        assert_eq!(v["topic"], "notice/x");
        assert_eq!(v["timestamp_ms"], 1_700_000_000_000_i64);
        assert_eq!(v["client"], "web");
        assert_eq!(v["id"], "42");
    }

    #[test]
    fn split_host_port_basic_and_invalid() {
        assert_eq!(split_host_port("127.0.0.1:9091").unwrap(), ("127.0.0.1".into(), 9091));
        assert!(split_host_port("no-port").is_err());
        assert!(split_host_port("h:p:x").is_err());
    }
}
```

- [ ] **Step 2: 运行确认失败**

Run: `cd client/cli && cargo test subscribe`
Expected: FAIL(未定义)

- [ ] **Step 3: 实现 subscribe.rs**

```rust
//! listen 子命令:内核 MqttClient 接线与消息输出/状态日志。
use std::sync::Arc;
use notice_mqtt::{ConnectionState, MqttClient, MqttConfig, MqttEventListener};
use notice_protocol::model::NoticeMessage;
use crate::args::ListenArgs;

pub fn split_host_port(broker: &str) -> Result<(String, u16), String> {
    let (h, p) = broker.rsplit_once(':').ok_or_else(|| format!("broker 应为 host:port: {broker}"))?;
    let port = p.parse::<u16>().map_err(|_| format!("非法端口: {p}"))?;
    Ok((h.to_string(), port))
}

const LOG_CONTENT_MAX_RUNES: usize = 400;

pub fn format_text(topic: &str, m: &NoticeMessage) -> String {
    let content = if m.content.chars().count() > LOG_CONTENT_MAX_RUNES {
        // 截断到第 400 个 rune 之后(恰 400 个,避免 off-by-one)
        let mut end = m.content.len();
        let mut n = 0;
        for (i, _) in m.content.char_indices() {
            if n >= LOG_CONTENT_MAX_RUNES { end = i; break; }
            n += 1;
        }
        format!("{}…(截断)", &m.content[..end])
    } else {
        m.content.as_str()
    };
    format!("[{topic}] title= {} client= {} content= {content}",
        m.title, m.client.as_deref().unwrap_or(""))
}

pub fn format_json(topic: &str, m: &NoticeMessage) -> String {
    serde_json::json!({
        "topic": topic,
        "title": m.title,
        "content": m.content,
        "content_encoding": m.content_encoding,
        "extra": m.extra,
        "timestamp_ms": m.timestamp.0,
        "client": m.client,
        "id": m.id,
    }).to_string()
}

struct Listener {
    json: bool,
    exec: Option<String>,
}

impl MqttEventListener for Listener {
    fn on_message(&self, topic: String, m: NoticeMessage, raw_payload: String) {
        if self.json {
            println!("{}", format_json(&topic, &m));
        } else {
            println!("{}", format_text(&topic, &m));
        }
        // Task 6 接入 exec::run;当前保留字段(无未定义符号)
        if self.exec.is_some() {
            let _ = (&topic, &m, &raw_payload);
        }
    }

    fn on_connection_state(&self, s: ConnectionState) {
        let text = match s {
            ConnectionState::Disconnected => "已断开".to_string(),
            ConnectionState::Connecting => "正在连接".to_string(),
            ConnectionState::Connected => "已连接".to_string(),
            ConnectionState::Reconnecting { attempt } => format!("重连(第{attempt}次)"),
        };
        tracing::info!("连接状态: {text}");
    }
}

/// 常驻监听:校验 → 组装配置 → 连接 → 输出 → 等待信号优雅退出。
pub async fn run(args: ListenArgs) -> Result<(), String> {
    if !notice_protocol::topic::is_valid_subscribe_filter(&args.topic) {
        return Err(format!("非法订阅过滤器: {}", args.topic));
    }
    let (host, port) = split_host_port(&args.broker)?;
    let cfg = MqttConfig {
        host,
        port,
        token: args.token.clone().unwrap_or_default(),
        subscribe_topic: args.topic.clone(),
        client_id: crate::args::normalize_client_id(args.client_id.clone()),
        client_id_prefix: args.client_id_prefix.clone(),
        ..Default::default()
    };
    let client = MqttClient::new(cfg);
    client.set_listener(Arc::new(Listener { json: args.json, exec: args.exec.clone() }));
    client.connect().await.map_err(|_| {
        if args.token.is_none() {
            "连接失败: 未提供 token(server 可能要求认证)".to_string()
        } else {
            "连接失败: 请检查 broker 地址与 token".to_string()
        }
    })?;
    tracing::info!("已连接并订阅: {}", args.topic);

    #[cfg(unix)]
    let mut term = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())
        .map_err(|e| format!("信号注册失败: {e}"))?;
    #[cfg(unix)]
    tokio::select! {
        _ = tokio::signal::ctrl_c() => {},
        _ = term.recv() => {},
    }
    #[cfg(not(unix))]
    tokio::signal::ctrl_c().await.map_err(|e| format!("Ctrl+C 等待失败: {e}"))?;

    let _ = client.disconnect().await;
    tracing::info!("已断开");
    Ok(())
}
```

`lib.rs` 增加 `pub mod subscribe;`;main.rs listen 分支:

```rust
        Command::Listen(a) => match notice_cli::subscribe::run(a).await {
            Ok(()) => std::process::ExitCode::SUCCESS,
            Err(e) => { eprintln!("listen: {e}"); std::process::ExitCode::from(1) }
        },
```

- [ ] **Step 4: 运行确认通过**

Run: `cd client/cli && cargo test subscribe && cargo build`
Expected: PASS(3 单测);build 成功

- [ ] **Step 5: Commit**

```bash
git add client/cli/
git commit -m "feat(cli): listen 子命令——内核接线/文本与 JSON 输出/信号优雅退出"
```

---
### Task 6: exec 命令执行器(拆词/环境变量/stdin/捕获)+ 单测

**Files:**
- Create: `client/cli/src/exec.rs`
- Modify: `client/cli/src/lib.rs`(`pub mod exec;`)、`client/cli/src/subscribe.rs`(Task 5 的 exec 占位处替换为真实调用)
- Test: `client/cli/src/exec.rs`(inline mod tests)

**Interfaces:**
- Consumes: `NoticeMessage`、topic;内核时间戳语义
- Produces: `pub fn parse_command(cmd: &str) -> Vec<String>`;`pub fn build_env(topic: &str, m: &NoticeMessage, raw: &str) -> Vec<(String, String)>`;`pub async fn run(cmd: &str, topic: &str, m: &NoticeMessage, raw_payload: &str) -> Result<(), String>`

- [ ] **Step 1: 写失败测试**

```rust
#[cfg(test)]
mod tests {
    use super::*;
    use notice_protocol::model::NoticeMessage;

    #[test]
    fn parse_command_handles_quotes_and_escapes() {
        assert_eq!(parse_command("sh -c /tmp/x.sh"), vec!["sh", "-c", "/tmp/x.sh"]);
        assert_eq!(parse_command("run \"a b\" 'c d'"), vec!["run", "a b", "c d"]);
        assert_eq!(parse_command("a\\ b"), vec!["a b"]);
        assert_eq!(parse_command(""), Vec::<String>::new());
    }

    #[test]
    fn build_env_sets_notice_vars() {
        let m = NoticeMessage {
            title: "T".into(), content: "C".into(),
            client: Some("web".into()), extra: Some(serde_json::json!({"k": "v"})),
            timestamp: notice_protocol::model::Timestamp(1700000000000),
            ..Default::default()
        };
        let env = build_env("notice/a", &m, r#"{"content":"C"}"#);
        let get = |k: &str| env.iter().find(|(x, _)| x == k).map(|(_, v)| v.clone());
        assert_eq!(get("NOTICE_TOPIC").as_deref(), Some("notice/a"));
        assert_eq!(get("NOTICE_TITLE").as_deref(), Some("T"));
        assert_eq!(get("NOTICE_CONTENT").as_deref(), Some("C"));
        assert_eq!(get("NOTICE_TIMESTAMP").as_deref(), Some("2023-11-14T22:13:20+00:00")); // chrono to_rfc3339 默认 +00:00
        assert_eq!(get("NOTICE_EXTRA").as_deref(), Some(r#"{"k":"v"}"#));
        assert_eq!(get("NOTICE_RAW").as_deref(), Some(r#"{"content":"C"}"#));
        assert_eq!(get("NOTICE_CLIENT").as_deref(), Some("web"));
    }
}
```

- [ ] **Step 2: 运行确认失败**

Run: `cd client/cli && cargo test exec`
Expected: FAIL(未定义)

- [ ] **Step 3: 实现 exec.rs**

```rust
//! --exec 命令执行器:拆词(引号/转义)→ 环境变量 → stdin 归一化 JSON;不经 shell。
use notice_protocol::model::NoticeMessage;

/// 拆词:支持单/双引号与反斜杠转义(与开源 parseCommand 语义一致)。
pub fn parse_command(cmd: &str) -> Vec<String> {
    let mut parts = Vec::new();
    let mut current = String::new();
    let mut in_quote = None::<char>;
    let mut escaped = false;
    for ch in cmd.chars() {
        if escaped { current.push(ch); escaped = false; continue; }
        if ch == '\\' { escaped = true; continue; }
        if let Some(q) = in_quote {
            if ch == q { in_quote = None; } else { current.push(ch); }
            continue;
        }
        match ch {
            '"' | '\'' => in_quote = Some(ch),
            ' ' | '\t' => { if !current.is_empty() { parts.push(std::mem::take(&mut current)); } }
            _ => current.push(ch),
        }
    }
    if !current.is_empty() { parts.push(current); }
    parts
}

/// 组装环境变量:NOTICE_TOPIC/TITLE/CONTENT/TIMESTAMP(RFC3339)/EXTRA(JSON)/RAW/CLIENT。
pub fn build_env(topic: &str, m: &NoticeMessage, raw: &str) -> Vec<(String, String)> {
    let mut env = vec![
        ("NOTICE_TOPIC".into(), topic.to_string()),
        ("NOTICE_TITLE".into(), m.title.clone()),
        ("NOTICE_CONTENT".into(), m.content.clone()),
        ("NOTICE_TIMESTAMP".into(),
            chrono::DateTime::<chrono::Utc>::from_timestamp_millis(m.timestamp.0)
                .map(|d| d.to_rfc3339()).unwrap_or_default()),
        ("NOTICE_RAW".into(), raw.to_string()),
    ];
    if let Some(extra) = &m.extra {
        env.push(("NOTICE_EXTRA".into(), extra.to_string()));
    }
    if let Some(c) = &m.client {
        env.push(("NOTICE_CLIENT".into(), c.clone()));
    }
    env
}

/// 执行(异步,子进程输出捕获写日志;stdin 与 NOTICE_RAW = 内核回调携带的原始 payload——spec §5)。
pub async fn run(cmd: &str, topic: &str, m: &NoticeMessage, raw_payload: &str) -> Result<(), String> {
    let parts = parse_command(cmd);
    if parts.is_empty() { return Err("命令为空".into()); }
    let env = build_env(topic, m, raw_payload);
    let mut proc = tokio::process::Command::new(&parts[0]);
    proc.args(&parts[1..]).envs(env);
    proc.stdin(std::process::Stdio::piped());
    proc.stdout(std::process::Stdio::piped());
    proc.stderr(std::process::Stdio::piped());
    let mut child = proc.spawn().map_err(|e| format!("spawn 失败: {e}"))?;
    // stdin 写入与输出收集并发(避免输出量大时管道缓冲死锁)
    let stdin_task = child.stdin.take().map(|mut s| {
        let payload = raw_payload.to_string();
        tokio::spawn(async move {
            use tokio::io::AsyncWriteExt;
            let _ = s.write_all(payload.as_bytes()).await;
            let _ = s.shutdown().await;
        })
    });
    let out = child.wait_with_output().await.map_err(|e| format!("等待失败: {e}"))?;
    if let Some(t) = stdin_task { let _ = t.await; }
    if out.status.success() {
        if !out.stdout.is_empty() {
            tracing::info!("exec 输出: {}", String::from_utf8_lossy(&out.stdout).trim());
        }
        Ok(())
    } else {
        tracing::warn!("exec 退出 {:?}: {}", out.status.code(), String::from_utf8_lossy(&out.stderr).trim());
        Err(format!("exec 退出码: {:?}", out.status.code()))
    }
}
```

`subscribe.rs` 的 on_message 中 exec 占位替换为:

```rust
        if let Some(cmd) = &self.exec {
            let cmd = cmd.clone();
            let topic_c = topic.clone();
            let raw = raw_payload;
            tokio::spawn(async move {
                if let Err(e) = crate::exec::run(&cmd, &topic_c, &m, &raw).await {
                    tracing::warn!("exec 执行失败: {e}");
                }
            });
        }
```

(**注意**:m 在 println 之后仍可用——println 借用,不 move;on_message 中 `m` 保持 move 进 spawn;保持顺序:先输出再 spawn。)

- [ ] **Step 4: 运行确认通过**

Run: `cd client/cli && cargo test exec && cargo build`
Expected: PASS(2 单测);build 成功;subscribe 全测仍过

- [ ] **Step 5: Commit**

```bash
git add client/cli/
git commit -m "feat(cli): exec 命令执行器——拆词/环境变量/stdin/输出捕获"
```

---
### Task 7: 联合集成(进程级 listen + send + exec 全链路)

**Files:**
- Create: `client/cli/tests/cli_flow.rs`

**Interfaces:**
- Consumes: 已完成全部 CLI 功能;`assert_cmd`/`predicates`(dev-deps,Task 2 已加)
- Produces: 无(行为验收)

- [ ] **Step 1: 写集成测试**

```rust
use std::io::{BufRead, BufReader};
use std::process::Stdio;
use assert_cmd::Command;

fn server_up() -> bool {
    // 同时探测 webhook(9090)与 broker(9091),缺失则 SKIP 而非运行失败
    ["127.0.0.1:9090", "127.0.0.1:9091"].iter().all(|addr| {
        std::net::TcpStream::connect_timeout(&addr.parse().unwrap(), std::time::Duration::from_millis(300)).is_ok()
    })
}

/// send 进程级:退出码 0 且 stdout 有返回;缺 token → clap 退出码 2。
#[test]
fn send_cli_exit_codes() {
    // clap 参数错误断言不依赖 server,先执行
    Command::cargo_bin("notice-cli").unwrap()
        .args(["send", "--content=no-token"])
        .assert().code(2); // clap 参数错误
    if !server_up() { eprintln!("SKIP: server 未运行"); return; }
    Command::cargo_bin("notice-cli").unwrap()
        .args(["send", "--token=notice123", "--content=flow-check", "--title=flow"])
        .assert().success().stdout(predicates::str::is_empty().not());
}

/// listen --json:启动 → send 一条 → stdout 读到 JSON 行断言 → kill。
#[test]
fn listen_json_flow() {
    if !server_up() { eprintln!("SKIP: server 未运行"); return; }
    let bin = assert_cmd::cargo::cargo_bin!("notice-cli");
    let mut child = std::process::Command::new(bin)
        .args(["listen", "--broker=127.0.0.1:9091", "--token=notice123",
               "--topic=notice/unit/flow", "--client-id=flow-reader", "--json"])
        .stdout(Stdio::piped()).stderr(Stdio::null()).spawn().unwrap();
    let stdout = child.stdout.take().unwrap();
    // 订阅就绪等待(与 exec 用例一致):避免 SUBACK 前 send 丢消息
    std::thread::sleep(std::time::Duration::from_millis(800));
    Command::cargo_bin("notice-cli").unwrap()
        .args(["send", "--token=notice123", "--content=flow-msg", "--topic=notice/unit/flow", "--client=flow-test", "--title=flow"])
        .assert().success();
    // 读线程 + 5s 超时(避免无消息时阻塞死锁)
    let (tx, rx) = std::sync::mpsc::channel::<String>();
    std::thread::spawn(move || {
        let mut line = String::new();
        let mut reader = BufReader::new(stdout);
        let _ = reader.read_line(&mut line);
        let _ = tx.send(line);
    });
    let line = rx.recv_timeout(std::time::Duration::from_secs(5)).expect("未读到消息(5s 超时)");
    let v: serde_json::Value = serde_json::from_str(line.trim()).expect("应输出 JSON 行");
    assert_eq!(v["topic"], "notice/unit/flow");
    assert_eq!(v["content"], "flow-msg");
    assert_eq!(v["title"], "flow");
    let _ = child.kill();
}

/// listen 文本模式:stdout 含 [topic] 与 content(非 --json 行)。
#[test]
fn listen_text_flow() {
    if !server_up() { eprintln!("SKIP: server 未运行"); return; }
    let bin = assert_cmd::cargo::cargo_bin!("notice-cli");
    let mut child = std::process::Command::new(bin)
        .args(["listen", "--broker=127.0.0.1:9091", "--token=notice123",
               "--topic=notice/unit/text", "--client-id=text-reader"])
        .stdout(Stdio::piped()).stderr(Stdio::null()).spawn().unwrap();
    let stdout = child.stdout.take().unwrap();
    std::thread::sleep(std::time::Duration::from_millis(800));
    Command::cargo_bin("notice-cli").unwrap()
        .args(["send", "--token=notice123", "--content=text-msg", "--topic=notice/unit/text", "--title=文本"])
        .assert().success();
    let (tx, rx) = std::sync::mpsc::channel::<String>();
    std::thread::spawn(move || {
        let mut line = String::new();
        let mut reader = BufReader::new(stdout);
        let _ = reader.read_line(&mut line);
        let _ = tx.send(line);
    });
    let line = rx.recv_timeout(std::time::Duration::from_secs(5)).expect("未读到消息(5s 超时)");
    assert!(line.contains("[notice/unit/text]"), "实际: {line}");
    assert!(line.contains("content= text-msg"), "实际: {line}");
    let _ = child.kill();
}

/// listen --exec:临时脚本捕获环境变量与 stdin,断言后 kill。
/// 依赖 /bin/sh(POSIX);Windows 直接跳过(见函数首行守卫)。
#[test]
fn listen_exec_flow() {
    if cfg!(windows) { eprintln!("SKIP: 依赖 /bin/sh(POSIX)"); return; }
    if !server_up() { eprintln!("SKIP: server 未运行"); return; }
    let dir = std::env::temp_dir().join(format!("notice-exec-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let out = dir.join("out.txt");
    let stdin_txt = dir.join("stdin.txt");
    let script = dir.join("handler.sh");
    std::fs::write(&script, format!(
        "#!/bin/sh\necho \"$NOTICE_TOPIC|$NOTICE_CONTENT\" > {}\ncat > {}\n",
        out.display(), stdin_txt.display())).unwrap();
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&script, std::fs::Permissions::from_mode(0o755)).unwrap();
    }
    let bin = assert_cmd::cargo::cargo_bin!("notice-cli");
    let mut child = std::process::Command::new(bin)
        .args(["listen", "--broker=127.0.0.1:9091", "--token=notice123",
               "--topic=notice/unit/exec", "--client-id=exec-reader",
               "--exec", script.to_str().unwrap()])
        .stdout(Stdio::null()).stderr(Stdio::null()).spawn().unwrap();
    std::thread::sleep(std::time::Duration::from_millis(500));
    Command::cargo_bin("notice-cli").unwrap()
        .args(["send", "--token=notice123", "--content=exec-msg", "--topic=notice/unit/exec"])
        .assert().success();
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(5);
    while !out.exists() {
        assert!(std::time::Instant::now() < deadline, "exec 未触发");
        std::thread::sleep(std::time::Duration::from_millis(50));
    }
    let content = std::fs::read_to_string(&out).unwrap();
    assert!(content.contains("notice/unit/exec|exec-msg"), "实际: {content}");
    let stdin_read = std::fs::read_to_string(&stdin_txt).unwrap();
    assert!(stdin_read.contains("exec-msg"), "stdin 应为归一化 JSON(含 content): {stdin_read}");
    let _ = child.kill();
    let _ = std::fs::remove_dir_all(&dir);
}
```

- [ ] **Step 2: 运行确认通过**

Run: `cd client/cli && cargo test --test cli_flow`(前置:server/broker 运行中)
Expected: 3 tests PASS(真实进程链路);SKIP 仅当 server 未运行

- [ ] **Step 3: Commit**

```bash
git add client/cli/tests/cli_flow.rs
git commit -m "test(cli): 联合集成——send 退出码/listen JSON 行/exec 环境变量与 stdin 全链路"
```

---
### Task 8: 收尾 — Makefile/scripts/README 与零警告门禁

**Files:**
- Create: `client/cli/Makefile`、`client/cli/scripts/start.sh`、`client/cli/scripts/start.bat`、`client/cli/README.md`

**Interfaces:**
- Consumes: 全部
- Produces: 文档与构建入口

- [ ] **Step 1: Makefile**

```makefile
.PHONY: build run test clippy clean
BINARY ?= notice-cli
BROKER ?= 127.0.0.1:9091
TOKEN ?= notice123

build:
	cargo build --release

run: ## 快捷监听(默认参数;token 可覆盖)
	cargo run -- listen --broker=$(BROKER) --token=$(TOKEN)

test:
	cargo test

clippy:
	cargo clippy --all-targets -- -D warnings

clean:
	cargo clean
```

- [ ] **Step 2: scripts/start.sh 与 start.bat**

`start.sh`:

```sh
#!/bin/sh
# 便捷启动(默认:本机 broker + 监听 notice/#);环境变量可覆盖
if [ -z "$BROKER" ]; then BROKER=127.0.0.1:9091; fi
if [ -z "$TOKEN" ]; then TOKEN=notice123; fi
if [ -z "$TOPIC" ]; then TOPIC=notice/#; fi
exec "$(dirname "$0")/../target/release/notice-cli" listen --broker="$BROKER" --token="$TOKEN" --topic="$TOPIC" "$@"
```

`start.bat`(Windows,简化版):

```bat
@echo off
setlocal
if "%BROKER%"=="" set BROKER=127.0.0.1:9091
if "%TOKEN%"=="" set TOKEN=notice123
if "%TOPIC%"=="" set TOPIC=notice/#
..\target\release\notice-cli listen --broker=%BROKER% --token=%TOKEN% --topic=%TOPIC% %*
```

- [ ] **Step 3: README.md(参数表/示例/构建)**

```markdown
# notice-cli(内源)

Notice 消息推送 CLI:`send`(webhook 发送)/ `listen`(MQTT 订阅)。协议与内核(core/)一致,命令面为本仓库设计(不兼容开源 CLI 参数)。

## 构建

`make build`(或 `cd client/cli && cargo build --release`;先 `cd server && go run .` 起本地服务)。

## 子命令

见 `notice-cli --help`;接入示例:

- 发送:`notice-cli send --token=$AUTH_TOKEN --content="hello"`
- 订阅:`notice-cli listen --token=$AUTH_TOKEN`

`--exec` 时环境变量:`NOTICE_TOPIC/TITLE/CONTENT/TIMESTAMP/EXTRA/RAW/CLIENT`;stdin 为归一化消息 JSON;命令不经 shell(引号解析)。
```

- [ ] **Step 4: 零警告门禁与全量回归**

Run:

```bash
cd client/cli && cargo clippy --all-targets -- -D warnings
cd core && cargo test --workspace
cd client/cli && cargo test
```

Expected: 全部通过;如 clippy 提示,最小修复或 `#[allow]` 注明原因(不改变行为)。

- [ ] **Step 5: Commit**

```bash
git add client/cli/
git commit -m "docs(cli): Makefile/启动脚本/README;零警告门禁通过"
```

---

## Self-Review 记录

- **Spec 覆盖**:§1-2(目标/决策)——全局约束与任务 1-8;§3(工程形态/依赖)——任务 2;§4(命令规格/退出码)——任务 2-3/5;§5(行为)——任务 3/5/6(校验/输出/exec/RAW 裁定);§6(内核扩展)——任务 1;§7(一致性)——任务 3/5(全部使用内核符号);§8(测试)——任务 4/7;§9(交付物)——任务 2/3/5/6/8;§10(非目标)——无对应任务(正确:明确不做)。
- **裁定记录**:①NOTICE_RAW/stdin = 内核回调携带的**原始 payload**(Task 1 扩展 on_message 签名;与 spec §5、计划 Global Constraints 一致);②退出码 clap 参数错误 = 2(spec §4 已同步);③exec 不经 shell(拆词解析);④集成测试断言以"成功/拒绝/字段一致性"为主,不锁 server 返回体文本,避免版本耦合。
- **占位符检查**:无 TBD/TODO;Task 5 中 exec 未接入处的"保留字段"注释为任务间依赖说明(实现即可编译),Task 6 替换——非计划占位。
- **类型一致性**:`make_client_id`(T1)→`MqttConfig` 字段(T1)→CLI(T5 组装)一致;`build_body`/`validate_webhook_topic`(T3)→`SendArgs`(T2)字段一致;`format_text`/`format_json`/`split_host_port`(T5)→`exec`(T6)签名一致;subscribe.rs 中 m/topic 流动顺序(T5/T6 步骤说明)一致。







