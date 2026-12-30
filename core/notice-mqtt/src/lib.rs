//! MQTT 传输层:连接管理、订阅/发布、QoS 与重连(后端可切换)。
//!
//! 设计要点:
//! - 后端可切换:传输实现位于 `backend`——trait `MqttBackend` 抽象后端契约,`SelectedBackend` 按
//!   feature 选定 `RumqttBackend`(backend-rumqtt,rumqttc-v5-next)或 `RustmqttBackend`
//!   (backend-rustmqtt,rust-mqtt 原生 / WASM WebSocket);本文件为薄门面(克隆共享同一后端实例),
//!   notice 专属逻辑(校验/编码/NoticeMessage)保留在门面 publish,后端差异(如 QoS 策略)由各后端自决。
//! - 进程级 tokio Runtime(OnceLock 自持);外部 await 经 `Handle::spawn` 驱动,无死锁(spike 已验证)。
//! - `connect()` 确认 ConnAck + 真 SubAck(独立 runtime 任务,绝不在 poll 循环内等待)。
//! - 事件循环常驻并自动重连(指数退避 + 抖动);重连后自动重订阅(入队,不等待 SubAck)。
//! - 事件循环代次守卫:每次 connect 递增 loop_gen,事件循环/契约收尾仅当仍为最新代时才允许写终态
//!   Disconnected——旧代(disconnect 后重连)退出时不得覆写新连接的存活状态;契约失败也不得把活连接回退。
//! - client 槽与状态联动:ConnAck 到达(连接存活)时事件循环即把 client 写入槽(仅当前代且未请求关闭),
//!   先写槽再置 Connected——契约失败(SubAck 超时)保留连接、或断开后自然重连成功,state()==Connected ⟹ publish()/disconnect() 必可取到 client。
//! - 回调在锁外 clone 后同步分发(fire-and-forget);宿主实现必须轻量(仅投递/入队),不得阻塞或重入锁。

use std::sync::Arc;
#[cfg(not(target_arch = "wasm32"))]
use std::sync::OnceLock;

use notice_protocol::model::{encode_content, NoticeMessage, DEFAULT_GZIP_MIN_CHARS};
use notice_protocol::validate_publish_topic;

pub mod backend;

/// Web/WASM 协议面纯 Rust 部分(原 notice-web 合并而来;wasm 导出见 `wasm` 门面)。
pub mod protocol_wasm;

// 浏览器 wasm 薄门面:wasm-bindgen 导出 WasmMqttClient(仅 rustmqtt 后端 + wasm32 目标)。
#[cfg(all(feature = "backend-rustmqtt", target_arch = "wasm32"))]
pub mod wasm;

use crate::backend::MqttBackend;

// ── 进程级 tokio Runtime(内核自持;spike 已验证 Handle 驱动模式)──
// wasm32 由 RustmqttBackend 自持(async-executor),不依赖 tokio,故整体门控。
#[cfg(not(target_arch = "wasm32"))]
pub(crate) static RUNTIME: OnceLock<tokio::runtime::Runtime> = OnceLock::new();
#[cfg(not(target_arch = "wasm32"))]
pub(crate) fn runtime() -> &'static tokio::runtime::Runtime {
    RUNTIME.get_or_init(|| tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2).enable_all().build().expect("kernel tokio runtime"))
}

/// 探活主题:发布 QoS1 并等 PUBACK,超时视为僵尸连接。
pub(crate) const PROBE_TOPIC: &str = "$notice/ping";
/// PUBACK 等待超时(仅原生路径使用:rumqtt 与 rustmqtt 原生 probe;wasm 契约超时见 rustmqtt.rs wasm 分支常量)。
#[cfg(not(target_arch = "wasm32"))]
pub(crate) const PROBE_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(10);
/// rumqttc 断开请求入队等待超时(尽力而为:超时忽略,状态清理照常执行;仅 backend-rumqtt 使用)。
#[cfg(feature = "backend-rumqtt")]
pub(crate) const DISCONNECT_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(3);

// ── 枚举/配置/事件 trait ──

/// 连接状态机(与 Interfaces 一致)。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum ConnectionState {
    #[default]
    Disconnected,
    Connecting,
    Connected,
    Reconnecting { attempt: u32 },
}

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

/// MQTT 连接配置。
#[derive(Debug, Clone)]
pub struct MqttConfig {
    pub host: String,
    pub port: u16,
    pub token: String,
    pub subscribe_topic: String,
    pub keep_alive: u16,      // 秒(rumqttc-v5-next set_keep_alive 参数为 u16)
    pub clean_session: bool,  // false=持久会话(与 GUI 现状一致)
    /// 固定客户端 ID(None/空串 = 自动生成;固定值配合持久会话可恢复离线消息)。
    pub client_id: Option<String>,
    /// 自动生成客户端 ID 的前缀(空串回退默认 "notice-mqtt");生成格式 {prefix}-{pid}-{nanos}。
    pub client_id_prefix: String,
    /// 持久会话过期秒数(clean_session=false 时生效;broker 保留会话供 session_present 恢复)。
    /// 默认 86400(24 小时);0 表示按 MQTT v5 语义会话随连接断开立即过期。
    pub session_expiry_secs: u32,

    /// 传输方式(tcp/tls/ws/wss)。默认 TCP;rumqtt 后端与 wasm 分支忽略该字段(见 spec K10)。
    pub transport: MqttTransport,

    /// 额外信任根(PEM,测试/调试用)。字段**常驻**(免逐点 cfg);消费侧在 `tls.rs` 做 feature 门禁:
    /// 未启用 `test-tls-root` 时被忽略,生产 .so 不存在注入路径。
    pub extra_tls_root_pem: Option<Vec<u8>>,
}

impl Default for MqttConfig {
    fn default() -> Self {
        Self {
            host: "127.0.0.1".into(),
            port: 9091,
            token: String::new(),
            subscribe_topic: "notice/#".into(),
            keep_alive: 30,
            clean_session: false,
            client_id: None,
            client_id_prefix: "notice-mqtt".into(),
            session_expiry_secs: 86400,
            transport: MqttTransport::Tcp,
            extra_tls_root_pem: None,
        }
    }
}

/// 生成客户端 ID:显式非空 id 原样返回;否则 {prefix}-{pid}-{nanos}(空前缀回退 notice-mqtt)。
/// wasm32 特例(M4):std::process::id() 恒为 0,且 std::time::SystemTime::now() 会 panic
/// ("time not implemented on this platform")——改用 js_sys 的时间+随机源,形状保持一致
/// ({prefix}-{9 位随机}-{毫秒});原生路径行为不变。
pub(crate) fn make_client_id(cfg: &MqttConfig) -> String {
    if let Some(id) = &cfg.client_id {
        if !id.is_empty() {
            return id.clone();
        }
    }
    let prefix = if cfg.client_id_prefix.is_empty() { "notice-mqtt" } else { &cfg.client_id_prefix };
    #[cfg(target_arch = "wasm32")]
    {
        // 随机数替代 pid(9 位);毫秒时间替代 nanos(js_sys::Date::now,自 UNIX 纪元)
        let rand = (js_sys::Math::random() * 1_000_000_000.0) as u64;
        let millis = js_sys::Date::now() as u64;
        format!("{prefix}-{rand}-{millis}")
    }
    #[cfg(not(target_arch = "wasm32"))]
    {
        format!("{prefix}-{}-{}", std::process::id(),
            std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).expect("clock").as_nanos())
    }
}

/// 宿主事件监听器:收到消息 / 连接状态变化。
pub trait MqttEventListener: Send + Sync {
    /// topic/message 之外携带 UTF-8 lossy 原始报文文本(CLI exec 的 NOTICE_RAW/stdin 数据源)。
    fn on_message(&self, topic: String, message: NoticeMessage, raw_payload: String);
    fn on_connection_state(&self, _state: ConnectionState) {} // 默认空实现
}

/// 传输层错误。
#[derive(Debug, thiserror::Error)]
pub enum MqttError {
    #[error("connect failed")]
    Connect,
    #[error("publish failed")]
    Publish,
    #[error("not connected")]
    NotConnected,
}

// ── 客户端门面:薄委托 Arc<SelectedBackend>(克隆共享同一事件循环/状态)──

#[derive(Clone)]
pub struct MqttClient {
    inner: Arc<backend::SelectedBackend>,
}

impl MqttClient {
    pub fn new(cfg: MqttConfig) -> Self {
        Self { inner: Arc::new(backend::SelectedBackend::new(cfg)) }
    }

    /// 注册/替换宿主监听器(可多次调用)。
    pub fn set_listener(&self, l: Arc<dyn MqttEventListener>) {
        self.inner.set_listener(l);
    }

    /// ConnAck + 真 SubAck(wait_completion_async)均确认后返回 Ok。
    /// 幂等:事件循环已运行时,仅按当前状态返回(Connected→Ok,否则 Err)。
    /// 注意:SubAck 超时(契约未确认)时返回 Err,但连接可能已存活(state==Connected);
    /// 后续幂等 connect() 按状态返回 Ok。
    pub async fn connect(&self) -> Result<(), MqttError> {
        self.inner.connect().await
    }

    /// 断开:置 shutdown 停止事件循环,清理连接;允许再次 connect 全新启动。
    ///
    /// 尽力而为:rumqttc 断开请求入队包 3s 超时并忽略结果;状态清理
    /// (shutdown/取槽/置 Disconnected/spawned=false)不受超时影响,必然执行。
    pub async fn disconnect(&self) -> Result<(), MqttError> {
        self.inner.disconnect().await
    }

    /// 发布通知:validate topic → encode(短内容不压缩)→ NoticeMessage → JSON → publish。
    /// QoS 由后端自决(K3):rumqttc 后端在恢复会话(session_present)下降 QoS0,rust-mqtt 后端恒 QoS1;
    /// 差异留在后端,门面不感知。
    pub async fn publish(&self, topic: &str, content: String) -> Result<(), MqttError> {
        validate_publish_topic(topic).map_err(|_| MqttError::Publish)?;
        let (payload, encoding) = encode_content(&content, DEFAULT_GZIP_MIN_CHARS);
        let mut body = NoticeMessage::new(payload);
        body.content_encoding = encoding;
        let json = serde_json::to_string(&body).map_err(|_| MqttError::Publish)?;
        self.inner.publish(topic, json.into_bytes()).await
    }

    pub fn state(&self) -> ConnectionState {
        self.inner.state()
    }

    /// 本次连接是否 broker-only 恢复会话(ConnAck.session_present=true)。
    /// 供宿主/集成测试观察:恢复会话下 QoS/探活行为由后端自决(K3)。
    pub fn session_resumed(&self) -> bool {
        self.inner.session_resumed()
    }

    /// 探活:向 $notice/ping 发布探活消息并等待后端确认(QoS 由后端自决,K3),超时返回 false(僵尸/假活)。
    /// 后端无法完成探活契约的场景(如 rumqttc 后端恢复会话)下跳过,返回 true(连接刚被 ConnAck 确认存活)。
    ///
    /// 探活 IO 在后端内部执行,调用方线程无需处于 tokio 上下文(Android/Kotlin 外部线程亦可安全调用,
    /// 不会因构造 timeout 无运行时上下文而 panic)。
    pub async fn probe_alive(&self) -> bool {
        self.inner.probe_alive().await
    }

    /// 强制重建连接:断开旧事件循环并全新 connect(递增 loop_gen,旧代收尾不覆写新代)。
    pub async fn force_reconnect(&self) -> Result<(), MqttError> {
        self.inner.force_reconnect().await
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]
    use crate::backend::rumqtt::{Inner, RumqttBackend};
    #[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]
    use rumqttc::{AsyncClient, AsyncClientBuilder, Broker, MqttOptions, PublishOptions};
    #[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]
    use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
    #[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]
    use std::sync::Mutex;

    /// 构造带指定 loop_gen 的 Inner(state 默认 Connected)。
    #[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]
    fn inner_with_gen(gen: u64) -> Arc<Inner> {
        Arc::new(Inner {
            cfg: MqttConfig::default(),
            client: Mutex::new(None),
            state: Mutex::new(ConnectionState::Connected),
            listener: Mutex::new(None),
            spawned: AtomicBool::new(true),
            shutdown: AtomicBool::new(false),
            loop_gen: AtomicU64::new(gen),
            session_present: AtomicBool::new(false),
        })
    }

    /// Important-1:旧代事件循环退出不得覆写新连接的存活状态。
    #[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]
    #[test]
    fn stale_loop_exit_does_not_overwrite_new_connection() {
        let inner = inner_with_gen(2); // 新 connect 已使 loop_gen=2
        // 旧循环(my_gen=1)在退避睡眠醒来后退出:状态必须保持新循环写入的值
        inner.finalize_loop_exit(1);
        assert_eq!(*inner.state.lock().unwrap(), ConnectionState::Connected);
    }

    /// 当前代事件循环退出(正常 disconnect 收尾)仍写终态 Disconnected。
    #[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]
    #[test]
    fn current_loop_exit_writes_disconnected() {
        let inner = inner_with_gen(1);
        inner.finalize_loop_exit(1);
        assert_eq!(*inner.state.lock().unwrap(), ConnectionState::Disconnected);
    }

    /// Important-2:契约超时失败时,若 ConnAck 已到达(状态 Connected),不得回退为 Disconnected。
    #[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]
    #[test]
    fn contract_failure_keeps_live_connection_connected() {
        let inner = inner_with_gen(1);
        inner.finalize_contract_failure(1);
        assert_eq!(*inner.state.lock().unwrap(), ConnectionState::Connected);
    }

    /// 契约失败时,连接从未建立(非 Connected)且代次最新 → 写 Disconnected。
    #[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]
    #[test]
    fn contract_failure_writes_disconnected_when_never_connected() {
        let inner = inner_with_gen(1);
        *inner.state.lock().unwrap() = ConnectionState::Reconnecting { attempt: 3 };
        inner.finalize_contract_failure(1);
        assert_eq!(*inner.state.lock().unwrap(), ConnectionState::Disconnected);
    }

    /// 契约失败来自旧代(新 connect 已启动)时不写任何状态。
    #[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]
    #[test]
    fn contract_failure_from_stale_generation_is_noop() {
        let inner = inner_with_gen(3);
        *inner.state.lock().unwrap() = ConnectionState::Reconnecting { attempt: 1 };
        inner.finalize_contract_failure(2);
        assert_eq!(*inner.state.lock().unwrap(), ConnectionState::Reconnecting { attempt: 1 });
    }

    /// 构造一个离线 AsyncClient(仅建通道,不连 broker;build() 只做 config validate)。
    #[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]
    fn dummy_client() -> AsyncClient {
        let opts = MqttOptions::new("unit-test", Broker::tcp("127.0.0.1", 9091));
        let (client, _eventloop) = AsyncClientBuilder::new(opts).build();
        client
    }

    /// round2:ConnAck 已到(连接存活)且当前代、未请求关闭 → client 槽写入。
    #[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]
    #[test]
    fn connack_writes_client_slot_for_current_generation() {
        let inner = inner_with_gen(1);
        inner.record_connack_client(1, dummy_client());
        assert!(inner.client.lock().unwrap().is_some());
    }

    /// round2:旧代(新 connect 已启动)的迟到 ConnAck 不得覆写 client 槽。
    #[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]
    #[test]
    fn stale_connack_does_not_overwrite_client_slot() {
        let inner = inner_with_gen(2); // 新 connect 已使 loop_gen=2
        inner.record_connack_client(1, dummy_client()); // 旧代(my_gen=1)的 ConnAck
        assert!(inner.client.lock().unwrap().is_none());
    }

    /// round2:已请求关闭(disconnect 置位)后的迟到 ConnAck 不得回填 client 槽。
    #[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]
    #[test]
    fn connack_after_shutdown_skips_client_slot() {
        let inner = inner_with_gen(1);
        inner.shutdown.store(true, Ordering::SeqCst);
        inner.record_connack_client(1, dummy_client());
        assert!(inner.client.lock().unwrap().is_none());
    }

    /// final 审查(代次守卫):旧代(新 connect 已启动)的迟到 ConnAck 不被接受 → 事件循环退出,
    /// 不进入置 Connected 处理。
    #[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]
    #[test]
    fn stale_connack_is_not_allowed() {
        let inner = inner_with_gen(2); // 新 connect 已使 loop_gen=2
        assert!(!inner.connack_allowed(1)); // 旧代(my_gen=1)的 ConnAck
    }

    /// final 审查(shutdown 守卫):disconnect 置位后的迟到 ConnAck 不被接受 → 不置 Connected
    /// (与 connack_after_shutdown_skips_client_slot 同模式,守卫即事件循环分支入口条件)。
    #[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]
    #[test]
    fn connack_after_shutdown_is_not_allowed() {
        let inner = inner_with_gen(1);
        inner.shutdown.store(true, Ordering::SeqCst);
        assert!(!inner.connack_allowed(1));
        inner.record_connack_client(1, dummy_client());
        assert!(inner.client.lock().unwrap().is_none());
    }

    /// round2(核心):契约失败但连接存活(ConnAck 已到 → 槽已写 + 状态 Connected),
    /// finalize_contract_failure 保留 Connected,且 client 槽与状态一致(publish/disconnect 可用)。
    #[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]
    #[test]
    fn contract_failure_keeps_live_connection_with_client_slot() {
        let inner = inner_with_gen(1);
        // 事件循环 ConnAck 分支:先写槽,再置 Connected(与实际代码顺序一致)
        inner.record_connack_client(1, dummy_client());
        *inner.state.lock().unwrap() = ConnectionState::Connected;
        // 契约(SubAck)超时失败:连接存活 → 保留 Connected,槽保持非空
        inner.finalize_contract_failure(1);
        assert_eq!(*inner.state.lock().unwrap(), ConnectionState::Connected);
        assert!(inner.client.lock().unwrap().is_some());
    }

    // ── Task 1:固定 client_id / 可配前缀 / make_client_id ──

    #[test]
    fn config_default_client_id_fields() {
        let cfg = MqttConfig::default();
        assert_eq!(cfg.client_id, None);
        assert_eq!(cfg.client_id_prefix, "notice-mqtt");
    }

    #[test]
    fn config_default_session_expiry_is_24_hours() {
        assert_eq!(MqttConfig::default().session_expiry_secs, 86_400);
    }

    #[test]
    fn config_session_expiry_can_be_overridden() {
        let cfg = MqttConfig { session_expiry_secs: 0, ..Default::default() };
        assert_eq!(cfg.session_expiry_secs, 0);
        let cfg = MqttConfig { session_expiry_secs: 3600, ..Default::default() };
        assert_eq!(cfg.session_expiry_secs, 3600);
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

    // ── Task 2:session_present 记录 + publish 按会话选 QoS ──

    #[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]
    #[test]
    fn publish_options_resume_qos0_fresh_qos1() {
        assert_eq!(crate::backend::rumqtt::publish_options(true), PublishOptions::at_most_once());
        assert_eq!(crate::backend::rumqtt::publish_options(false), PublishOptions::at_least_once());
    }

    #[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]
    #[test]
    fn inner_session_present_default_false() {
        let inner = inner_with_gen(1);
        // 用 assert!(!...)而非 assert_eq!(bool,false),避免 clippy::bool_assert_comparison warn(Task 4 的 -D warnings 会挂)
        assert!(!inner.session_present.load(Ordering::SeqCst));
    }

    // ── Task 3:probe_alive ──

    #[tokio::test]
    async fn probe_alive_false_when_not_connected() {
        let c = MqttClient::new(MqttConfig::default());
        assert!(!c.probe_alive().await); // 未连接(state != Connected)→ false
    }

    #[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]
    #[tokio::test]
    async fn probe_alive_true_when_resume_session() {
        // 直接构造 session_present=true 的 Inner,模拟恢复会话:probe 读取即跳过返回 true
        let inner = inner_with_gen(1);
        inner.record_connack_client(1, dummy_client());   // 填 client 槽(否则 probe 先因槽空 return false)
        inner.session_present.store(true, Ordering::SeqCst);
        let c = MqttClient { inner: Arc::new(RumqttBackend { inner }) };
        assert!(c.probe_alive().await);
    }

    // ── final 审查(I-1):probe_alive 在无 tokio 上下文的线程上调用不 panic ──

    /// 极简手动 block_on(无 tokio/futures 依赖):在无 tokio 上下文的线程上驱动 future 到完成。
    /// no-op waker + 自旋轮询,迭代上限防死循环;仅适用于「立即/很快完成」的 future。
    fn block_on_plain<F: std::future::Future>(fut: F) -> F::Output {
        use std::task::{Context, Poll, RawWaker, RawWakerVTable, Waker};

        fn noop_raw_waker() -> RawWaker {
            fn noop(_: *const ()) {}
            fn clone(_: *const ()) -> RawWaker {
                noop_raw_waker()
            }
            // no-op waker:所有方法空实现,仅用于在无执行器时手动轮询同步完成的 future
            RawWaker::new(std::ptr::null(), &RawWakerVTable::new(clone, noop, noop, noop))
        }

        // safety:no-op RawWaker 的 vtable 只包含空操作,不接触 data 指针,构造 Waker 是安全的
        let waker = unsafe { Waker::from_raw(noop_raw_waker()) };
        let mut cx = Context::from_waker(&waker);
        let mut fut = Box::pin(fut);
        for _ in 0..100_000 {
            match fut.as_mut().poll(&mut cx) {
                Poll::Ready(v) => return v,
                Poll::Pending => std::thread::yield_now(),
            }
        }
        panic!("block_on_plain: future 未在预期轮询次数内完成");
    }

    /// final 审查(I-1):probe_alive 在无 tokio 上下文的线程(Android/uniffi 外部线程)上调用不 panic。
    /// 未连接(client 槽空)时直接返回 false,不触网、不触碰 runtime。
    #[test]
    fn probe_alive_no_panic_without_tokio_unconnected() {
        let c = MqttClient::new(MqttConfig::default());
        let alive = std::thread::spawn(move || block_on_plain(c.probe_alive()))
            .join()
            .expect("probe_alive 不应在无 tokio 上下文的线程上 panic");
        assert!(!alive, "未连接 probe 应为 false");
    }

    /// final 审查(I-1):Connected + client 槽非空 + session_present=false 时,探活的发布+超时
    /// 整段在进程级 runtime 任务内执行(修复前 `tokio::time::timeout` 构造期 `Handle::current()`
    /// 在无 tokio 上下文时 panic);非 tokio 线程调用不 panic,dummy client 发布失败 → false。
    #[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]
    #[test]
    fn probe_alive_no_panic_without_tokio_publish_path() {
        let inner = inner_with_gen(1); // state=Connected
        inner.record_connack_client(1, dummy_client()); // 填 client 槽(session_present=false)
        let c = MqttClient { inner: Arc::new(RumqttBackend { inner }) };
        let alive = std::thread::spawn(move || block_on_plain(c.probe_alive()))
            .join()
            .expect("probe_alive 不应在无 tokio 上下文的线程上 panic");
        assert!(!alive, "dummy client 发布失败 probe 应为 false");
    }

    // ── kernel re-connect fix:disconnect 不因 rumqttc 断开请求无响应而挂起 ──

    /// 槽内有 client 时 disconnect 仍完成状态清理:rumqttc `send_async`(有界通道)失败/超时均忽略,
    /// shutdown/state/spawned/槽位照常重置(dummy client 的 eventloop 已 drop → send 立即失败,
    /// 不触发 3s 超时;挂起场景由真机二次 CONNECT 复验兜底)。
    #[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]
    #[tokio::test]
    async fn disconnect_cleans_up_even_with_client_in_slot() {
        let inner = inner_with_gen(1); // state=Connected, spawned=true
        inner.record_connack_client(1, dummy_client()); // 填 client 槽
        let c = MqttClient { inner: Arc::new(RumqttBackend { inner: inner.clone() }) };
        assert!(c.disconnect().await.is_ok());
        assert_eq!(*inner.state.lock().unwrap(), ConnectionState::Disconnected);
        assert!(!inner.spawned.load(Ordering::SeqCst));
        assert!(inner.client.lock().unwrap().is_none());
        assert!(inner.shutdown.load(Ordering::SeqCst));
    }

    /// fresh 实例(无 client 槽)disconnect 直接成功并完成清理(不触网)。
    #[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]
    #[tokio::test]
    async fn disconnect_fresh_client_ok() {
        let c = MqttClient::new(MqttConfig::default());
        assert!(c.disconnect().await.is_ok());
        assert_eq!(c.state(), ConnectionState::Disconnected);
        assert!(!c.inner.inner.spawned.load(Ordering::SeqCst));
    }
}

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
