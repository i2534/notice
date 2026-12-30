//! FFI 边界:uniffi 导出 NoticeClient 与 MQTT 能力(供外部语言调用)。
//!
//! 导出面包含 NoticeMessage、NoticeError、ConnectionState、
//! NoticeEventListener(with_foreign)、NoticeClient(object)、DisposeBag
//! 与 attach_listener。内部以 notice-mqtt(MqttClient)为内核,事件经
//! KernelListener 分发到自实现的 ListenerRegistry 中的宿主监听器。
//!
//! `ffi_uniffi` feature 关闭时,全部类型与方法仍是普通 Rust API
//! (供集成测试直接调用),uniffi 宏一律以 cfg_attr 门控。

mod dto;

use std::collections::HashMap;
use std::fmt;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

use notice_mqtt::{MqttClient, MqttConfig, MqttTransport};

#[cfg(feature = "ffi_uniffi")]
uniffi::setup_scaffolding!();

/// 协议纯函数:订阅过滤器→可发布主题(供 Kotlin 复用,封装 notice_protocol::topic::topic_for_publish)。
#[cfg_attr(feature = "ffi_uniffi", uniffi::export)]
pub fn topic_for_publish(filter: String) -> String {
    notice_protocol::topic::topic_for_publish(&filter)
}

/// 发布主题校验。
#[cfg_attr(feature = "ffi_uniffi", uniffi::export)]
pub fn is_valid_publish_topic(t: String) -> bool {
    notice_protocol::topic::is_valid_publish_topic(&t)
}

/// 订阅过滤器校验。
#[cfg_attr(feature = "ffi_uniffi", uniffi::export)]
pub fn is_valid_subscribe_filter(f: String) -> bool {
    notice_protocol::topic::is_valid_subscribe_filter(&f)
}

/// 消息(FFI DTO;下行)。
#[cfg_attr(feature = "ffi_uniffi", derive(uniffi::Record))]
#[derive(Clone, Debug)]
pub struct NoticeMessage {
    pub title: String,
    pub content: String,
    pub extra: HashMap<String, String>,
    pub timestamp_ms: i64,
    pub client: Option<String>,
    pub id: Option<String>,
}

/// 错误枚举(无字段变体;FFI 面约束)。
#[cfg_attr(feature = "ffi_uniffi", derive(uniffi::Error))]
#[derive(Debug)]
pub enum NoticeError {
    NotConnected,
    ConnectFailed,
    PublishFailed,
    Decode,
    InvalidTopic,
}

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

/// 连接状态(与内核 notice_mqtt::ConnectionState 同构)。
#[cfg_attr(feature = "ffi_uniffi", derive(uniffi::Enum))]
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum ConnectionState {
    Disconnected,
    Connecting,
    Connected,
    Reconnecting,
}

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

/// 宿主监听器:收到消息 / 连接状态变化。
#[cfg_attr(feature = "ffi_uniffi", uniffi::export(with_foreign))]
pub trait NoticeEventListener: Send + Sync {
    fn on_message(&self, topic: String, message: NoticeMessage);
    fn on_connection_state(&self, state: ConnectionState);
}

/// 订阅句柄:dispose 即注销对应监听器;幂等,Drop 时自动注销。
#[cfg_attr(feature = "ffi_uniffi", derive(uniffi::Object))]
pub struct DisposeBag {
    cleanup: Mutex<Option<Box<dyn FnOnce() + Send + Sync>>>,
}

impl DisposeBag {
    fn new(cleanup: Box<dyn FnOnce() + Send + Sync>) -> Self {
        Self {
            cleanup: Mutex::new(Some(cleanup)),
        }
    }
}

#[cfg_attr(feature = "ffi_uniffi", uniffi::export)]
impl DisposeBag {
    /// 锁内 take 出闭包、释放锁后再调用:保证幂等且无锁重入死锁。
    pub fn dispose(&self) {
        let cleanup = self.cleanup.lock().unwrap_or_else(|e| e.into_inner()).take();
        if let Some(cleanup) = cleanup {
            cleanup();
        }
    }
}

impl Drop for DisposeBag {
    fn drop(&mut self) {
        self.dispose();
    }
}

/// 宿主监听器注册表:自实现(不再依赖外部 FFI 底座)。
pub struct ListenerRegistry {
    next_id: AtomicU64,
    listeners: Mutex<HashMap<u64, Arc<dyn NoticeEventListener>>>,
}

impl ListenerRegistry {
    pub fn new() -> Self {
        Self {
            next_id: AtomicU64::new(1),
            listeners: Mutex::new(HashMap::new()),
        }
    }

    /// 注册监听器,返回 DisposeBag(dispose/Drop 即按 id 注销)。
    pub fn register(self: &Arc<Self>, handler: Arc<dyn NoticeEventListener>) -> Arc<DisposeBag> {
        let id = self.next_id.fetch_add(1, Ordering::SeqCst);
        self.listeners.lock().unwrap_or_else(|e| e.into_inner()).insert(id, handler);
        let registry = Arc::clone(self);
        Arc::new(DisposeBag::new(Box::new(move || {
            registry.listeners.lock().unwrap_or_else(|e| e.into_inner()).remove(&id);
        })))
    }

    /// 清空全部监听器。
    pub fn unregister_all(&self) {
        self.listeners.lock().unwrap_or_else(|e| e.into_inner()).clear();
    }

    /// 锁内 clone 快照、锁外分发事件。
    pub fn collect(&self) -> Vec<Arc<dyn NoticeEventListener>> {
        self.listeners.lock().unwrap_or_else(|e| e.into_inner()).values().cloned().collect()
    }
}

impl Default for ListenerRegistry {
    fn default() -> Self {
        Self::new()
    }
}

/// 内核监听器:notice-mqtt 事件 → registry.collect 分发到宿主监听器。
pub struct KernelListener {
    registry: Arc<ListenerRegistry>,
}

impl notice_mqtt::MqttEventListener for KernelListener {
    fn on_message(&self, topic: String, m: notice_protocol::model::NoticeMessage, _raw_payload: String) {
        for l in self.registry.collect() {
            l.on_message(topic.clone(), dto::from_internal(m.clone()));
        }
    }

    fn on_connection_state(&self, s: notice_mqtt::ConnectionState) {
        let mapped = ConnectionState::from(s);
        for l in self.registry.collect() {
            l.on_connection_state(mapped);
        }
    }
}

/// 客户端对象(对象导出面)。
#[cfg_attr(feature = "ffi_uniffi", derive(uniffi::Object))]
pub struct NoticeClient {
    /// 已配置的内核实例:**仅 `connect(cfg)` 之后**才存在(那次连接成功与否都会保留)。
    /// 未配置时为 `None` —— 保证"从未配置"的客户端不可能以默认/空凭证拨号。
    /// (修前此处预置 `MqttClient::new(MqttConfig::default())` 占位实例:host 127.0.0.1 /
    /// port 9091 / token 空,`connect()` 失败时不会被替换掉,再被 `force_reconnect()` 驱动
    /// 就会以空 token 连默认 9091 并无限退避重试 → 服务端按 IP 限流。)
    mqtt: Mutex<Option<MqttClient>>,
    registry: Arc<ListenerRegistry>,
    /// connect/connect_with 串行化锁:并发连接调用按序执行,避免同时取走旧实例(含 None)
    /// 各自建连后旧事件循环未停止(重复回调)或后写覆盖前写(泄漏仍在收消息的事件循环)。
    connect_lock: tokio::sync::Mutex<()>,
}

// async FFI 方法必须跑在 tokio runtime 上,故在导出 impl 上标注 async_runtime。
#[cfg_attr(feature = "ffi_uniffi", uniffi::export(async_runtime = "tokio"))]
impl NoticeClient {
    #[cfg_attr(feature = "ffi_uniffi", uniffi::constructor)]
    pub fn new() -> Self {
        // 不预置任何内核实例:未配置 = 不可能拨号(占位实例的默认配置是 127.0.0.1:9091/空 token)。
        Self {
            mqtt: Mutex::new(None),
            registry: Arc::new(ListenerRegistry::new()),
            connect_lock: tokio::sync::Mutex::new(()),
        }
    }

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
        // 传输解析直接复用内核公开 API(不另造 helper);非法字符串 ⇒ ConnectFailed。
        let transport = notice_mqtt::MqttTransport::parse(&transport).ok_or(NoticeError::ConnectFailed)?;
        self.connect_inner(Some(transport), host, port, token, subscribe_topic, ca_pem)
            .await
    }

    // 注意(修后语义):连接**失败也保留**这个带真实配置的新实例 —— 失败时内核 actor 的
    // want_connected 已置 true,会按退避自动重试用户配置的 host/port/token;后续 force_reconnect()
    // 也作用于该实例。旧实现失败时提前返回、不替换 self.mqtt,把默认 127.0.0.1:9091/空 token 的
    // 占位实例留在原地,才是缺陷根因。(实现见下方 connect_inner。)
    // 导出方法的 /// 文档参与 uniffi API checksum,故上述说明用非文档注释(避免重新生成 Kotlin 绑定)。
    /// 以给定配置连接内核 MqttClient。
    /// 重复调用 connect 时,先停止旧实例(占位或旧连接)的事件循环,再以新配置重建替换——
    /// 避免旧循环继续收消息造成重复回调;停止旧实例为尽力而为(错误忽略)。
    pub async fn connect(
        &self,
        host: String,
        port: u16,
        token: String,
        subscribe_topic: String,
    ) -> Result<(), NoticeError> {
        self.connect_inner(None, host, port, token, subscribe_topic, None)
            .await
    }

    // 未配置(从未 connect)时直接返回 NotConnected,不触网。
    /// 发布通知。锁内取句柄并 clone,guard 先释放再 await(防锁跨 await)。
    pub async fn publish(&self, topic: String, content: String) -> Result<(), NoticeError> {
        let Some(client) = self.mqtt.lock().unwrap_or_else(|e| e.into_inner()).clone() else {
            return Err(NoticeError::NotConnected);
        };
        client.publish(&topic, content).await.map_err(|_| NoticeError::PublishFailed)
    }

    // 未配置时为幂等 no-op(无可断开),不触网。
    pub async fn disconnect(&self) -> Result<(), NoticeError> {
        let Some(client) = self.mqtt.lock().unwrap_or_else(|e| e.into_inner()).clone() else {
            return Ok(());
        };
        client.disconnect().await.map_err(|_| NoticeError::NotConnected)
    }

    // 未配置时恒为 Disconnected,不触网。
    pub fn state(&self) -> ConnectionState {
        let mqtt = self.mqtt.lock().unwrap_or_else(|e| e.into_inner());
        match &*mqtt {
            Some(m) => ConnectionState::from(m.state()),
            None => ConnectionState::Disconnected,
        }
    }

    // 未配置时返回 false,不触网。
    /// 探活:经 runtime 驱动内核 probe_alive。恢复会话(Kotlin 侧)跳过返回 true。
    pub async fn probe_alive(&self) -> bool {
        let Some(client) = self.mqtt.lock().unwrap_or_else(|e| e.into_inner()).clone() else {
            return false;
        };
        client.probe_alive().await
    }

    // 未配置时直接返回 NotConnected,绝不拨号(默认/空凭证不得成为回落路径)。
    /// 强制重连:驱动内核 force_reconnect(disconnect+connect 重建);失败映射 ConnectFailed。
    /// 约定:宿主应先查 state()==Connected 且 probe_alive()==false 再调用,避免真活时误触发重建。
    pub async fn force_reconnect(&self) -> Result<(), NoticeError> {
        let Some(client) = self.mqtt.lock().unwrap_or_else(|e| e.into_inner()).clone() else {
            return Err(NoticeError::NotConnected);
        };
        client.force_reconnect().await.map_err(|_| NoticeError::ConnectFailed)
    }

    /// 注册宿主监听器,返回 DisposeBag(dispose/Drop 即注销)。
    pub fn register_notice_listener(&self, handler: Arc<dyn NoticeEventListener>) -> Arc<DisposeBag> {
        self.registry.register(handler)
    }

    /// 注销全部宿主监听器。
    pub fn unregister_all_notice_listener(&self) {
        self.registry.unregister_all();
    }
}

impl NoticeClient {
    // connect / connect_with 的共用实现(非导出:nilable transport 缺省为 Tcp)。
    // 语义要点(勿改):连接**失败也替换** self.mqtt —— 失败时内核 actor 的 want_connected
    // 已置 true,会按退避自动重试用户配置;旧实现失败时提前返回、把默认 127.0.0.1:9091/空 token
    // 的占位实例留在原地,才是缺陷根因。set_listener 与 KernelListener 的接线保持不变。
    async fn connect_inner(
        &self,
        transport: Option<MqttTransport>,
        host: String,
        port: u16,
        token: String,
        subscribe_topic: String,
        ca_pem: Option<String>,
    ) -> Result<(), NoticeError> {
        // 串行化并发 connect/connect_with:后到者等待前一次连接流程(含旧实例断开)完成,
        // 保证不会有两个调用同时持有/替换 self.mqtt 而泄漏仍在收消息的旧事件循环。
        let _guard = self.connect_lock.lock().await;
        // 先取走旧实例(guard 在 await 前释放,防锁跨 await);未配置时为 None。
        let old = self.mqtt.lock().unwrap_or_else(|e| e.into_inner()).take();
        if let Some(old) = old {
            let _ = old.disconnect().await;
        }
        let cfg = MqttConfig {
            host,
            port,
            token,
            subscribe_topic,
            transport: transport.unwrap_or(MqttTransport::Tcp),
            extra_tls_root_pem: ca_pem.map(String::into_bytes),
            ..Default::default()
        };
        // 以真实配置重建内核实例,并保留注册表上的监听器:
        let registry = self.registry.clone();
        let mqtt = MqttClient::new(cfg);
        mqtt.set_listener(Arc::new(KernelListener { registry }));
        let result = mqtt.connect().await.map_err(|_| NoticeError::ConnectFailed);
        // 失败也替换:绝不留默认配置实例可被 force_reconnect 驱动
        *self.mqtt.lock().unwrap_or_else(|e| e.into_inner()) = Some(mqtt);
        result
    }
}

impl Default for NoticeClient {
    fn default() -> Self {
        Self::new()
    }
}

/// 注册 helper:宿主拿到 DisposeBag,dispose 即注销。
pub fn attach_listener(
    client: &NoticeClient,
    listener: Arc<dyn NoticeEventListener>,
) -> Arc<DisposeBag> {
    client.register_notice_listener(listener)
}

#[cfg(test)]
mod tests {
    use super::*;
    use notice_mqtt::MqttEventListener;
    use std::sync::atomic::{AtomicUsize, Ordering};

    #[derive(Default)]
    struct RecordingListener {
        messages: AtomicUsize,
        states: AtomicUsize,
    }

    impl NoticeEventListener for RecordingListener {
        fn on_message(&self, _topic: String, _message: NoticeMessage) {
            self.messages.fetch_add(1, Ordering::SeqCst);
        }
        fn on_connection_state(&self, _state: ConnectionState) {
            self.states.fetch_add(1, Ordering::SeqCst);
        }
    }

    fn emit_message(client: &NoticeClient) {
        let listener = KernelListener {
            registry: client.registry.clone(),
        };
        let internal = notice_protocol::model::NoticeMessage {
            content: "hello".into(),
            ..Default::default()
        };
        listener.on_message("notice/unit/test".into(), internal, String::new());
    }

    #[test]
    fn dispose_unregisters_listener() {
        let client = NoticeClient::new();
        let listener = Arc::new(RecordingListener::default());
        let bag = attach_listener(&client, listener.clone());
        emit_message(&client);
        assert_eq!(listener.messages.load(Ordering::SeqCst), 1);
        bag.dispose();
        emit_message(&client);
        assert_eq!(listener.messages.load(Ordering::SeqCst), 1, "dispose 后不应再回调");
    }

    #[test]
    fn dispose_is_idempotent() {
        let client = NoticeClient::new();
        let a = Arc::new(RecordingListener::default());
        let b = Arc::new(RecordingListener::default());
        let bag_a = attach_listener(&client, a.clone());
        let _bag_b = attach_listener(&client, b.clone());
        bag_a.dispose();
        bag_a.dispose(); // 重复 dispose 不 panic
        emit_message(&client);
        assert_eq!(a.messages.load(Ordering::SeqCst), 0);
        assert_eq!(b.messages.load(Ordering::SeqCst), 1, "dispose A 不影响 B");
    }

    #[test]
    fn drop_auto_unregisters() {
        let client = NoticeClient::new();
        let listener = Arc::new(RecordingListener::default());
        {
            let _bag = attach_listener(&client, listener.clone());
            emit_message(&client);
            assert_eq!(listener.messages.load(Ordering::SeqCst), 1);
        } // DisposeBag 离开作用域被 Drop
        emit_message(&client);
        assert_eq!(listener.messages.load(Ordering::SeqCst), 1, "Drop 后不应再回调");
    }

    #[test]
    fn unregister_all_clears_all_listeners() {
        let client = NoticeClient::new();
        let a = Arc::new(RecordingListener::default());
        let b = Arc::new(RecordingListener::default());
        let _bag_a = attach_listener(&client, a.clone());
        let _bag_b = attach_listener(&client, b.clone());
        client.unregister_all_notice_listener();
        emit_message(&client);
        assert_eq!(a.messages.load(Ordering::SeqCst), 0);
        assert_eq!(b.messages.load(Ordering::SeqCst), 0);
    }

    #[test]
    fn multiple_listeners_independent_dispose() {
        let client = NoticeClient::new();
        let a = Arc::new(RecordingListener::default());
        let b = Arc::new(RecordingListener::default());
        let bag_a = attach_listener(&client, a.clone());
        let _bag_b = attach_listener(&client, b.clone());
        bag_a.dispose();
        emit_message(&client);
        assert_eq!(a.messages.load(Ordering::SeqCst), 0, "A 已 dispose,不应收到");
        assert_eq!(b.messages.load(Ordering::SeqCst), 1, "B 应仍收到");
    }

    /// 毒化 mqtt 锁后,FFI 边界上的所有方法都不得 panic(必须经 into_inner 恢复)。
    #[tokio::test]
    async fn poisoned_mqtt_lock_is_recovered_at_ffi_boundary() {
        let client = Arc::new(NoticeClient::new());
        let c2 = Arc::clone(&client);
        let _ = std::thread::spawn(move || {
            let _guard = c2.mqtt.lock().unwrap_or_else(|e| e.into_inner());
            panic!("intentional poison: mqtt lock");
        })
        .join();
        assert!(client.mqtt.is_poisoned(), "mqtt 锁应处于毒化状态");

        // 恢复内部数据后继续工作:未配置 → Disconnected / NotConnected,不 panic。
        assert_eq!(client.state(), ConnectionState::Disconnected);
        assert!(!client.probe_alive().await);
        assert!(matches!(
            client.publish("notice/unit/poison".into(), "x".into()).await,
            Err(NoticeError::NotConnected)
        ));
        assert!(client.disconnect().await.is_ok());
        assert!(matches!(client.force_reconnect().await, Err(NoticeError::NotConnected)));
    }

    /// 毒化 registry 与 DisposeBag 的锁后仍可注册/分发/注销/释放,不 panic。
    #[tokio::test]
    async fn poisoned_registry_and_dispose_bag_locks_are_recovered() {
        let client = Arc::new(NoticeClient::new());
        let c2 = Arc::clone(&client);
        let _ = std::thread::spawn(move || {
            let _guard = c2.registry.listeners.lock().unwrap_or_else(|e| e.into_inner());
            panic!("intentional poison: listeners lock");
        })
        .join();
        assert!(client.registry.listeners.is_poisoned(), "registry 锁应处于毒化状态");

        let bag = Arc::new(DisposeBag::new(Box::new(|| {})));
        let b2 = Arc::clone(&bag);
        let _ = std::thread::spawn(move || {
            let _guard = b2.cleanup.lock().unwrap_or_else(|e| e.into_inner());
            panic!("intentional poison: cleanup lock");
        })
        .join();
        assert!(bag.cleanup.is_poisoned(), "DisposeBag cleanup 锁应处于毒化状态");

        let listener = Arc::new(RecordingListener::default());
        let subscriber = attach_listener(&client, listener.clone());
        emit_message(&client);
        assert_eq!(listener.messages.load(Ordering::SeqCst), 1, "毒化后注册的监听器应收到消息");
        subscriber.dispose();
        emit_message(&client);
        assert_eq!(listener.messages.load(Ordering::SeqCst), 1, "毒化后 dispose 应仍能注销");
        bag.dispose(); // cleanup 锁被毒化也不得 panic
        assert!(bag.cleanup.lock().unwrap_or_else(|e| e.into_inner()).is_none());
    }

    /// 取一个本机空闲端口(绑定后立即释放):连接立即被拒,便于测试快速结束 connect。
    fn closed_port() -> u16 {
        let l = std::net::TcpListener::bind("127.0.0.1:0").expect("bind ephemeral");
        let p = l.local_addr().expect("local_addr").port();
        drop(l);
        p
    }

    /// connect/connect_with 必须经 connect_lock 串行化:持锁期间新 connect 挂起等待,
    /// 释放后才继续;失败后锁必须释放(后续 connect 不卡死)。
    #[tokio::test]
    async fn connect_waits_for_connect_lock_before_dialing() {
        let client = Arc::new(NoticeClient::new());
        let guard = client.connect_lock.lock().await;
        let c2 = Arc::clone(&client);
        let port = closed_port();
        let mut fut = Box::pin(async move {
            c2.connect("127.0.0.1".into(), port, "token".into(), "notice/unit/serial".into()).await
        });

        let pending = tokio::time::timeout(std::time::Duration::from_millis(200), &mut fut).await;
        assert!(pending.is_err(), "持 connect_lock 期间 connect 不应完成(未串行化)");

        drop(guard);
        let result = tokio::time::timeout(std::time::Duration::from_secs(15), &mut fut)
            .await
            .expect("释放 connect_lock 后 connect 应能继续完成");
        assert!(result.is_err(), "closed 端口应返回 ConnectFailed");

        let again = tokio::time::timeout(
            std::time::Duration::from_secs(15),
            client.connect("127.0.0.1".into(), closed_port(), "token".into(), "notice/unit/serial".into()),
        )
        .await
        .expect("connect_lock 应已释放,后续 connect 不应挂起");
        assert!(again.is_err());
    }
}
