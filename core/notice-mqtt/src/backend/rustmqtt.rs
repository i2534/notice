//! rust-mqtt(0.5.1)后端:actor 载体(`RustmqttBackend` + mpsc `Cmd` + oneshot 回执)。
//!
//! 设计要点(Phase 2):
//! - 单 actor 任务持有 rust_mqtt::Client 与借用 buffer(同生命周期,置于同一任务内);外部经 mpsc `Cmd` + oneshot 交互,
//!   `MqttBackend` 8 方法均为 cmd_tx 委托 + oneshot.await。
//! - actor 主体(`run`)按 target 分两支:原生(P2-3)transport 构建 + connect/订阅/发布契约 + poll 分发 +
//!   自动重连 + keepalive;wasm(P2-5)用 `WsTransport` + `spawn_local` 驱动(契约 deadline 与
//!   keepalive PING 由 web_sys setTimeout 定时器驱动,M4 补全)。
//! - I4: 单循环事件驱动 `tokio::select!`——Cmd / client.poll_header(可取消,cancel-safe)/poll_body(不可取消,无取消读完) + 定时器(next_retry/next_ping/契约 deadline);发布/探活契约按 packet_identifier 挂起于契约表(HashMap<u16, Contract>),契约等待期间仍分发 Event::Publish 到 listener 并处理排队 Cmd(避免饿死入站消息/排队 Cmd)。
//! - I5: 每个 Cmd 的 oneshot 带超时(connect/publish 5s、probe PROBE_TIMEOUT=10s)——由 actor 侧
//!   契约 deadline 强制(调用方仅 await oneshot,无需 tokio 上下文,规避 I-1 类 panic)。
//! - I6: 有界 mpsc::channel(64)(背压;try_send 失败映射 Err)。
//! - I7: actor 常驻——Disconnect 仅关闭连接 + 置 Disconnected + 允许同 actor 重连(不销毁 actor;
//!   集成测试 disconnect→connect 复用同 MqttClient 必须可用)。
//! - I8: 原生为每个实例一个专属线程,以进程级 runtime 的 `Handle::block_on` 驱动(P2-6 复用
//!   crate::runtime() 消 second runtime;new() 为同步函数、任意线程可调;actor future 因
//!   rust_mqtt 0.5.1 借用 buffer 而非 'static/非 Send,不能 crate::runtime().spawn——见 new() 内注释);
//!   wasm 用 `wasm_bindgen_futures::spawn_local(...)`(P2-5)。
//! - I9: connect/重连/断连路径显式分发 `on_connection_state`(Connecting/Connected/Reconnecting/Disconnected)。
//!
//! 门控:仅 `backend-rustmqtt` feature 时编译(与 backend-rumqtt 互斥,见 backend/mod.rs 的 SelectedBackend)。
//! 单态化:rust_mqtt::Client 按 transport 具体类型单态化——原生 N=`backend::native_io::NativeIo`(Tcp/Tls);
//! wasm 的 `WsTransport`(见 ws_transport.rs)是不同的 Client 类型,故 run() 按 target 分两支,
//! 各自建自己的 Client/buffer。
//!
//! 实现注记:有界 `futures::channel::mpsc::Sender` 的 `try_send/send` 均要求 `&mut self`,与
//! `MqttBackend` 的 `&self` 方法签名冲突,故字段以 `Arc<Mutex<..>>` 包裹后经 `try_send` 委托
//! (每次命令一次短锁,开销可忽略);`try_send` 的 Full(背压满)/Closed(actor 终止)失败均映射 Err。

#![cfg(feature = "backend-rustmqtt")]

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use futures::channel::{mpsc, oneshot};

use crate::backend::MqttBackend;
use crate::{ConnectionState, MqttConfig, MqttError, MqttEventListener};

// ── Cmd:actor 命令(各带 oneshot 回执)──

pub(crate) enum Cmd {
    Connect { tx: oneshot::Sender<Result<(), MqttError>> },
    Disconnect { tx: oneshot::Sender<Result<(), MqttError>> },
    Publish { topic: String, payload: Vec<u8>, tx: oneshot::Sender<Result<(), MqttError>> },
    Probe { tx: oneshot::Sender<bool> },
    ForceReconnect { tx: oneshot::Sender<Result<(), MqttError>> },
}

// ── RustmqttBackend:actor handler(Clone 共享同一 cmd_tx/状态;克隆即多句柄指向同一 actor)──

#[derive(Clone)]
pub struct RustmqttBackend {
    cmd_tx: Arc<Mutex<mpsc::Sender<Cmd>>>,
    state: Arc<Mutex<ConnectionState>>,
    session_present: Arc<AtomicBool>,
    listener: Arc<Mutex<Option<Arc<dyn MqttEventListener>>>>,
}

impl RustmqttBackend {
    /// 构造后端并启动 actor:建有界 Cmd 通道(64,I6 背压);原生分支为每个实例一个
    /// 专属线程,以进程级 runtime 的 Handle::block_on 驱动(P2-6;任意线程可调用,见下方注释);
    /// wasm 分支用 `wasm_bindgen_futures::spawn_local` 驱动(P2-5:run 接收 owned 参数 →
    /// future 'static;buffer 为 run 内部局部变量,Client 借用不外溢)。
    pub fn new(cfg: MqttConfig) -> Self {
        let (cmd_tx, cmd_rx) = mpsc::channel::<Cmd>(64); // I6: 有界通道(背压;send 失败映射 Err)
        let state = Arc::new(Mutex::new(ConnectionState::Disconnected));
        let session_present = Arc::new(AtomicBool::new(false));
        let listener: Arc<Mutex<Option<Arc<dyn MqttEventListener>>>> = Arc::new(Mutex::new(None));
        #[cfg(not(target_arch = "wasm32"))]
        {
            // P2-6:复用进程级 multi_thread runtime(消每实例 second runtime;让 RUNTIME/runtime()
            // 被使用)。Handle::block_on 可在非 runtime 线程上阻塞驱动 future——tokio 文档明示
            // std::thread::spawn(move || handle.block_on(...)) 模式;multi_thread 下 IO/定时器由
            // runtime worker 驱动,block_on 线程内联驱动 future 即可(仅 current_thread runtime 的
            // Handle::block_on 不驱动 IO/定时器)。调用点位于 fresh 专属线程,非已进入的异步上下文,
            // 不触发「异步上下文内 block_on」panic。
            // 仍需专属线程:rust_mqtt 0.5.1 的 Client 借用 buffer → actor future 非 'static 且部分
            // 方法含非 Send 状态(poll_body 的 HRTB Send 泛化限制,见 rust-lang/rust#100013)→ 不能
            // runtime().spawn;block_on 不要求 Send/'static(当前线程内联驱动),actor 结束 →
            // block_on 返回 → 线程退出。
            let handle = crate::runtime().handle().clone();
            // 先 clone 再 move 进闭包(避免 move 后原 Arc 不可用)
            let s_state = state.clone();
            let s_sp = session_present.clone();
            let s_listener = listener.clone();
            std::thread::Builder::new()
                .name("notice-mqtt-rustmqtt".to_string())
                .spawn(move || {
                    handle.block_on(run(cfg, cmd_rx, s_state, s_sp, s_listener));
                })
                .expect("spawn rustmqtt actor thread");
        }
        #[cfg(target_arch = "wasm32")]
        {
            // P2-5: wasm 用 wasm_bindgen_futures::spawn_local 驱动(不要求 Send;run 接收
            // owned 参数 → future 'static,可直接 spawn_local)。WsTransport 分支见下方 wasm 模块。
            let s_state = state.clone();
            let s_sp = session_present.clone();
            let s_listener = listener.clone();
            wasm_bindgen_futures::spawn_local(run(cfg, cmd_rx, s_state, s_sp, s_listener));
        }
        Self { cmd_tx: Arc::new(Mutex::new(cmd_tx)), state, session_present, listener }
    }
}

impl MqttBackend for RustmqttBackend {
    /// 注册/替换宿主监听器(可多次调用);actor 循环经 Arc<Mutex<..>> 读取后锁外分发。
    fn set_listener(&self, l: Arc<dyn MqttEventListener>) {
        *self.listener.lock().unwrap() = Some(l);
    }

    /// 委托 actor:发送 Connect 命令并等待 oneshot 回执(ConnAck + 订阅契约结果由 actor 回复)。
    async fn connect(&self) -> Result<(), MqttError> {
        let (tx, rx) = oneshot::channel();
        self.cmd_tx.lock().unwrap().try_send(Cmd::Connect { tx }).map_err(|_| MqttError::Connect)?;
        rx.await.map_err(|_| MqttError::Connect)?
    }

    /// 委托 actor:发送 Disconnect 命令并等待 oneshot 回执(actor 不可达视为未连接)。
    async fn disconnect(&self) -> Result<(), MqttError> {
        let (tx, rx) = oneshot::channel();
        self.cmd_tx.lock().unwrap().try_send(Cmd::Disconnect { tx }).map_err(|_| MqttError::NotConnected)?;
        rx.await.map_err(|_| MqttError::NotConnected)?
    }

    /// 委托 actor:发送 Publish 命令并等待 oneshot 回执(PUBACK 契约结果由 actor 回复)。
    async fn publish(&self, topic: &str, payload: Vec<u8>) -> Result<(), MqttError> {
        let (tx, rx) = oneshot::channel();
        self.cmd_tx
            .lock()
            .unwrap()
            .try_send(Cmd::Publish { topic: topic.to_string(), payload, tx })
            .map_err(|_| MqttError::Publish)?;
        rx.await.map_err(|_| MqttError::Publish)?
    }

    /// 委托 actor 探活:发布 $notice/ping 并等 PUBACK(超时 false);actor 未启动/不可达时返回 false。
    async fn probe_alive(&self) -> bool {
        let (tx, rx) = oneshot::channel();
        if self.cmd_tx.lock().unwrap().try_send(Cmd::Probe { tx }).is_err() {
            return false;
        }
        rx.await.unwrap_or(false)
    }

    /// 委托 actor 强制重建连接(断开旧连接并全新 connect;结果由 actor 回复)。
    async fn force_reconnect(&self) -> Result<(), MqttError> {
        let (tx, rx) = oneshot::channel();
        self.cmd_tx.lock().unwrap().try_send(Cmd::ForceReconnect { tx }).map_err(|_| MqttError::Connect)?;
        rx.await.map_err(|_| MqttError::Connect)?
    }

    fn state(&self) -> ConnectionState {
        *self.state.lock().unwrap()
    }

    /// 本次连接是否 broker-only 恢复会话(ConnAck.session_present)。
    fn session_resumed(&self) -> bool {
        self.session_present.load(Ordering::SeqCst)
    }
}

/// actor 主体:原生(rust_mqtt + NativeIo)与 wasm(WsTransport)按 target 分两支——
/// 二者是不同 Client 类型,各自建自己的 Client/buffer。
pub(crate) async fn run(
    cfg: MqttConfig,
    cmd_rx: mpsc::Receiver<Cmd>,
    state: Arc<Mutex<ConnectionState>>,
    session_present: Arc<AtomicBool>,
    listener: Arc<Mutex<Option<Arc<dyn MqttEventListener>>>>,
) {
    #[cfg(not(target_arch = "wasm32"))]
    native::run_native(cfg, cmd_rx, state, session_present, listener).await;
    #[cfg(target_arch = "wasm32")]
    wasm::run_wasm(cfg, cmd_rx, state, session_present, listener).await;
}

// ── 原生实现:monomorphize N=NativeIo(Tcp/Tls;wasm 分支见 P2-5)──

#[cfg(not(target_arch = "wasm32"))]
mod native {
    use std::collections::HashMap;
    use std::num::NonZero;
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::{Arc, Mutex};
    use std::time::{Duration, Instant};

    use embedded_io_adapters::tokio_1::FromTokio;
    use futures::channel::{mpsc, oneshot};
    use futures::StreamExt;
    use notice_protocol::model::{parse_payload, NoticeMessage};
    use rust_mqtt::buffer::AllocBuffer;
    use rust_mqtt::client::event::Event;
    use rust_mqtt::client::options::{
        ConnectOptions, DisconnectOptions, PublicationOptions, SubscriptionOptions, TopicReference,
    };
    use rust_mqtt::client::Client;
    use rust_mqtt::config::{KeepAlive, SessionExpiryInterval};
    use rust_mqtt::types::{MqttString, TopicFilter, TopicName};
    use rust_mqtt::Bytes;
    use tokio::net::TcpStream;
    use tokio::time::timeout;
    use tokio_rustls::TlsConnector;

    use super::Cmd;
    use crate::backend::native_io::NativeIo;
    use crate::{
        make_client_id, ConnectionState, MqttConfig, MqttError, MqttEventListener, MqttTransport,
        PROBE_TIMEOUT, PROBE_TOPIC,
    };

    // ── 常量 ──

    /// I5:connect/publish 命令超时(actor 侧契约 deadline)。
    const CMD_TIMEOUT: Duration = Duration::from_secs(5);
    /// 连接阶段预算:含 TCP/TLS(或 WS 升级)+ CONNECT/CONNACK。
    /// 与命令契约的 CMD_TIMEOUT(5s)分开:WSS 首连含 DNS+TCP+TLS+HTTP 升级握手,5s 不够。
    const CONNECT_TIMEOUT: Duration = Duration::from_secs(10);
    /// 半开/活跃连接关闭(DISCONNECT 发送)超时。
    const CLOSE_TIMEOUT: Duration = Duration::from_secs(1);
    /// keepalive PINGREQ 发送超时。
    const PING_TIMEOUT: Duration = Duration::from_secs(1);
    /// 退避上限(秒),与 rumqtt 后端一致。
    const BACKOFF_MAX_SECS: u64 = 30;

    /// 原生 transport 具体类型:NativeIo 统一 Tcp/Tls 两种变体(单态化 N=NativeIo;
    /// Task 8 起 WS/WSS 接入同一枚举,仍是单一单态化点)。
    /// 注意:buffer 生命周期 'c 必须是非 'static 的局部借用——'static 实例化会触发
    /// rust-mqtt 0.5.1 方法签名的 HRTB 泛化限制(见 rust-lang/rust#100013,"not general enough")。
    /// Client 具体类型(MAX_SUBSCRIBES/RECEIVE_MAXIMUM/SEND_MAXIMUM/MAX_SUBSCRIPTION_IDENTIFIERS=16)。
    /// SEND_MAXIMUM=16:允许 publish 与 probe_alive 等并发 QoS1 发布同时 in-flight,
    /// 避免单槽配额(SEND_MAXIMUM=1)下并发发布直接被 SendQuotaExceeded 拒绝。
    type NativeClient<'c> = Client<'c, NativeIo, AllocBuffer, 16, 16, 16, 16>;

    /// 挂起契约:按 packet_identifier 关联等待 ack 的命令回执(I4 契约表)。
    enum Contract {
        /// connect/force_reconnect 的 SubAck 契约(全新会话订阅)
        Suback { tx: oneshot::Sender<Result<(), MqttError>>, deadline: Instant },
        /// Publish 的 PubAck 契约
        PublishAck { tx: oneshot::Sender<Result<(), MqttError>>, deadline: Instant },
        /// Probe 的 PubAck 契约
        ProbeAck { tx: oneshot::Sender<bool>, deadline: Instant },
    }

    impl Contract {
        fn deadline(&self) -> Instant {
            match self {
                Self::Suback { deadline, .. }
                | Self::PublishAck { deadline, .. }
                | Self::ProbeAck { deadline, .. } => *deadline,
            }
        }

        /// 契约失败/超时回执(I5:deadline 到期或断连 → 强制回 Err/false)。
        fn fail(self) {
            match self {
                Self::Suback { tx, .. } => {
                    let _ = tx.send(Err(MqttError::Connect));
                }
                Self::PublishAck { tx, .. } => {
                    let _ = tx.send(Err(MqttError::Publish));
                }
                Self::ProbeAck { tx, .. } => {
                    let _ = tx.send(false);
                }
            }
        }
    }

    /// 指数退避:1,2,4,8,16,30,30…(秒,attempt 自 1 起)+ 0..500ms 抖动(与 rumqtt 后端一致)。
    fn backoff(attempt: u32) -> Duration {
        let base = (1u64 << attempt.min(5)).min(BACKOFF_MAX_SECS);
        let jitter = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .expect("clock")
            .subsec_nanos() as u64
            % 500;
        Duration::from_millis(base * 1000 + jitter)
    }

    /// actor 主体状态(泛型于 buffer 生命周期 'c;buffer 为 run_native 栈上局部变量)。
    struct Actor<'c> {
        cfg: MqttConfig,
        client: NativeClient<'c>,
        state: Arc<Mutex<ConnectionState>>,
        session_present: Arc<AtomicBool>,
        listener: Arc<Mutex<Option<Arc<dyn MqttEventListener>>>>,
        /// 契约表:packet_identifier(u16) → 挂起契约
        contracts: HashMap<u16, Contract>,
        /// 当前是否有 MQTT 层连接(仅 Connected 时 poll)
        connected: bool,
        /// 用户意图是否已连接(自动重连开关:Disconnect 后为 false——I7)
        want_connected: bool,
        /// 连续失败次数(退避用)
        attempt: u32,
        /// 下次 keepalive ping 时刻
        next_ping: Option<Instant>,
        /// 下次自动重连时刻(退避窗口)
        next_retry: Option<Instant>,
    }

    impl<'c> Actor<'c> {
        /// 置状态并分发 on_connection_state(I9)。
        fn set_state(&mut self, st: ConnectionState) {
            *self.state.lock().unwrap() = st;
            let l = self.listener.lock().unwrap().clone(); // 锁外回调(防重入死锁)
            if let Some(l) = l {
                l.on_connection_state(st);
            }
        }

        /// 入站消息分发(锁外回调;宿主实现须轻量,防阻塞事件循环)。
        fn dispatch_message(&self, topic: String, msg: NoticeMessage, raw: String) {
            let l = self.listener.lock().unwrap().clone();
            if let Some(l) = l {
                l.on_message(topic, msg, raw);
            }
        }

        /// 挂起契约统一作废(断连/actor 退出:PubAck/SubAck 不会再到达)。
        fn fail_all_contracts(&mut self) {
            for (_, c) in self.contracts.drain() {
                c.fail();
            }
        }

        /// 契约到期清理(I5):deadline 已过 → 强制回 Err/false(连接本身保持存活,与 rumqtt 契约语义一致)。
        fn sweep_contracts(&mut self) {
            let now = Instant::now();
            let expired: Vec<u16> = self
                .contracts
                .iter()
                .filter(|(_, c)| c.deadline() <= now)
                .map(|(pid, _)| *pid)
                .collect();
            for pid in expired {
                if let Some(c) = self.contracts.remove(&pid) {
                    c.fail();
                }
            }
        }

        /// 关闭连接:尽力优雅 DISCONNECT(带超时),失败(网络已 Faulted/Terminated)则 abort 兜底。
        /// 注意:rust_mqtt `abort()` 在网络 Ok 态下 debug_assert panic——但 disconnect() 要么成功
        /// (→Terminated),要么在发送阶段失败(handle_tx 已置 Terminated);仅 IllegalDisconnect
        /// 协议校验错误会保持 Ok 态,而本实现 ConnectOptions 恒允许默认 DisconnectOptions,故不触发。
        async fn force_close(&mut self) {
            match timeout(CLOSE_TIMEOUT, self.client.disconnect(&DisconnectOptions::new())).await {
                Ok(Ok(())) => {}
                _ => self.client.abort().await,
            }
        }

        /// keepalive:按 cfg.keep_alive 周期发 PINGREQ(长连接防 broker 判超时);失败视为真断连。
        async fn maybe_ping(&mut self) {
            let Some(due) = self.next_ping else { return };
            if Instant::now() < due {
                return;
            }
            match timeout(PING_TIMEOUT, self.client.ping()).await {
                Ok(Ok(())) => {
                    self.next_ping =
                        Some(Instant::now() + Duration::from_secs(self.cfg.keep_alive as u64));
                }
                _ => self.on_connection_lost().await,
            }
        }

        /// 连接丢失收尾(自动重连路径):契约作废 + 关闭连接 + Reconnecting{attempt} + 调度退避重试。
        async fn on_connection_lost(&mut self) {
            self.fail_all_contracts();
            self.force_close().await;
            self.connected = false;
            self.next_ping = None;
            self.attempt = self.attempt.saturating_add(1);
            self.set_state(ConnectionState::Reconnecting { attempt: self.attempt });
            self.next_retry = Some(Instant::now() + backoff(self.attempt));
        }

        /// 下一个定时唤醒时刻:next_retry / next_ping / 最早契约 deadline 三者最小值;
        /// 全无则 `None`(主循环仅等 Cmd 与 poll_header,断开空闲不再轮询唤醒)。
        fn next_deadline(&self) -> Option<Instant> {
            let mut min: Option<Instant> = None;
            if self.want_connected && !self.connected {
                min = self.next_retry;
            }
            if let Some(due) = self.next_ping {
                min = Some(min.map_or(due, |m| m.min(due)));
            }
            for c in self.contracts.values() {
                let d = c.deadline();
                min = Some(min.map_or(d, |m| m.min(d)));
            }
            min
        }

        /// 收到包头后的 body 读取:`poll_body` **不可取消**(rust-mqtt 0.5.1 文档),
        /// 必须无取消地 await 到完成,避免流状态错位。
        async fn poll_body_after_header(&mut self, header: rust_mqtt::header::FixedHeader) {
            match self.client.poll_body(header).await {
                Ok(ev) => self.handle_event(ev),
                Err(_) => self.on_connection_lost().await,
            }
        }

        /// 事件分发:入站 Publish → listener;Suback/PubAck/PubRej → 契约表。
        fn handle_event(&mut self, ev: Event<'c, 16>) {
            match ev {
                Event::Publish(p) => {
                    let topic = p.topic.as_ref().as_str().to_string();
                    let raw = p.message.as_bytes();
                    let raw_str = String::from_utf8_lossy(raw).into_owned();
                    let msg = parse_payload(raw);
                    self.dispatch_message(topic, msg, raw_str);
                }
                Event::Suback(s) => {
                    let pid = s.packet_identifier.get().get();
                    if let Some(Contract::Suback { tx, .. }) = self.contracts.remove(&pid) {
                        let _ = tx.send(if s.reason_code.is_success() {
                            Ok(())
                        } else {
                            Err(MqttError::Connect)
                        });
                    }
                }
                Event::PublishAcknowledged(pa) => {
                    let pid = pa.packet_identifier.get().get();
                    match self.contracts.remove(&pid) {
                        Some(Contract::PublishAck { tx, .. }) => {
                            let _ = tx.send(Ok(()));
                        }
                        Some(Contract::ProbeAck { tx, .. }) => {
                            let _ = tx.send(true);
                        }
                        _ => {}
                    }
                }
                Event::PublishRejected(pr) => {
                    let pid = pr.packet_identifier.get().get();
                    match self.contracts.remove(&pid) {
                        Some(Contract::PublishAck { tx, .. }) => {
                            let _ = tx.send(Err(MqttError::Publish));
                        }
                        Some(Contract::ProbeAck { tx, .. }) => {
                            let _ = tx.send(false);
                        }
                        _ => {}
                    }
                }
                _ => {} // Pingresp/Ignored/Duplicate/Unsuback/QoS2 事件(本实现不产生)
            }
        }

        /// 发布原始字节(恒 QoS1——K3:恢复会话下 rust-mqtt QoS1 可用)。
        /// 返回 packet_identifier(QoS0 时为 0,本实现不会出现,防御)。
        async fn do_publish(&mut self, topic: String, payload: Vec<u8>) -> Result<u16, MqttError> {
            let topic_name = TopicName::new(MqttString::try_from(topic.as_str()).map_err(|_| MqttError::Publish)?)
                .ok_or(MqttError::Publish)?;
            let opts = PublicationOptions::new(TopicReference::Name(topic_name)).at_least_once();
            let pid = self
                .client
                .publish(&opts, Bytes::Owned(payload.into_boxed_slice()))
                .await
                .map_err(|_| MqttError::Publish)?;
            Ok(pid.map(|p| p.get().get()).unwrap_or(0))
        }

        /// 订阅(connect 契约):返回 SUBSCRIBE 的 packet_identifier。
        async fn do_subscribe(&mut self) -> Result<u16, MqttError> {
            let filter = TopicFilter::new(
                MqttString::try_from(self.cfg.subscribe_topic.as_str()).map_err(|_| MqttError::Connect)?,
            )
            .ok_or(MqttError::Connect)?;
            let pid = self
                .client
                .subscribe(filter.as_borrowed(), SubscriptionOptions::new().at_least_once())
                .await
                .map_err(|_| MqttError::Connect)?;
            Ok(pid.get().get())
        }

        /// 连接 Phase A:TCP + CONNECT/CONNACK(带 I5 超时);成功后置 Connected + session_present,
        /// 全新会话则订阅并登记 Suback 契约(契约等待期间主循环仍分发 Publish/处理 Cmd——I4);
        /// 失败/超时 → 关闭半开连接 + 退避调度 + 回 Err。
        /// reply:用户 connect/force_reconnect 的回执(等待 Suback 契约时回复);自动重连传 None。
        async fn connect_phase_a(
            &mut self,
            reply: Option<oneshot::Sender<Result<(), MqttError>>>,
            deadline: Instant,
        ) {
            self.set_state(ConnectionState::Connecting);
            // 预取连接所需配置(避免 async 块跨 await 捕获 &mut self 的整借冲突)
            let host = self.cfg.host.clone();
            let port = self.cfg.port;
            let token = self.cfg.token.clone();
            let keep_alive = self.cfg.keep_alive;
            let clean_session = self.cfg.clean_session;
            let session_expiry_secs = self.cfg.session_expiry_secs;
            let id_string = make_client_id(&self.cfg);
            // ⚠️ 必须在 async 块**外**预取(与上面既有做法一致):块内直接读 self.cfg
            // 会与后面的 &mut self 写入(connected/session_present)冲突,借用检查不过。
            let transport_kind = self.cfg.transport; // MqttTransport 是 Copy
            let extra_pem = self.cfg.extra_tls_root_pem.clone();

            let remaining = deadline.saturating_duration_since(Instant::now());
            let result = timeout(remaining, async {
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
                        let connector =
                            TlsConnector::from(crate::backend::tls::client_config(extra_pem.as_deref()));
                        let server_name = rustls::pki_types::ServerName::try_from(host.clone())
                            .map_err(|_| MqttError::Connect)?;
                        let tls = connector
                            .connect(server_name, tcp)
                            .await
                            .map_err(|_| MqttError::Connect)?;
                        NativeIo::Tls(FromTokio::new(tls))
                    }
                    // ws:// 无 TLS:显式 Connector=None(仍在 WS 握手期发 Sec-WebSocket-Protocol: mqtt)。
                    MqttTransport::Ws => {
                        let bridge = crate::backend::ws_native::connect_ws(
                            &format!("ws://{host}:{port}/"),
                            None,
                        )
                        .await?;
                        NativeIo::Ws(bridge)
                    }
                    // wss://:rustls ClientConfig 用预取的 extra_pem(同 Tls 分支口径),
                    // 由 tungstenite 的 Connector::Rustls 在握手时使用。
                    MqttTransport::Wss => {
                        let bridge = crate::backend::ws_native::connect_ws(
                            &format!("wss://{host}:{port}/"),
                            Some(crate::backend::tls::client_config(extra_pem.as_deref())),
                        )
                        .await?;
                        NativeIo::Wss(bridge)
                    }
                };
                let mut opts = ConnectOptions::new();
                if clean_session {
                    opts = opts.clean_start();
                } else {
                    // 持久会话:clean_start=false + 配置的 session_expiry(默认 24h;0 原样传 0)
                    opts = opts
                        .session_expiry_interval(SessionExpiryInterval::Seconds(session_expiry_secs));
                }
                if keep_alive > 0 {
                    opts = opts
                        .keep_alive(KeepAlive::Seconds(NonZero::new(keep_alive).expect("keep_alive > 0")));
                }
                if !token.is_empty() {
                    // ⚠️ 认证:username = token;绝不设置 password(mochi 拒绝空 password flag)
                    let user = MqttString::try_from(token.as_str()).map_err(|_| MqttError::Connect)?;
                    opts = opts.user_name(user);
                }
                let client_id = MqttString::try_from(id_string.as_str()).map_err(|_| MqttError::Connect)?;
                let info = self
                    .client
                    .connect(transport, &opts, Some(client_id))
                    .await
                    .map_err(|_| MqttError::Connect)?;
                Ok::<bool, MqttError>(info.session_present)
            })
            .await;

            match result {
                Ok(Ok(session_present)) => {
                    self.session_present.store(session_present, Ordering::SeqCst);
                    self.connected = true;
                    self.attempt = 0;
                    self.next_retry = None;
                    self.next_ping = if keep_alive > 0 {
                        Some(Instant::now() + Duration::from_secs(keep_alive as u64))
                    } else {
                        None
                    };
                    self.set_state(ConnectionState::Connected);
                    if session_present {
                        // 恢复会话:订阅已在 broker 侧保留 → 直接回执
                        if let Some(tx) = reply {
                            let _ = tx.send(Ok(()));
                        }
                    } else {
                        // 全新会话:订阅 + Suback 契约
                        match self.do_subscribe().await {
                            Ok(pid) => {
                                if let Some(tx) = reply {
                                    // SUBACK 契约自己的 deadline:不再复用连接阶段预算(命令契约口径)
                                    let suback_deadline = Instant::now() + CMD_TIMEOUT;
                                    self.contracts.insert(pid, Contract::Suback { tx, deadline: suback_deadline });
                                }
                                // 自动重连(无回执):不登记契约,Suback 事件自然被忽略
                            }
                            Err(_) => {
                                if let Some(tx) = reply {
                                    let _ = tx.send(Err(MqttError::Connect));
                                }
                            }
                        }
                    }
                }
                Ok(Err(_)) | Err(_) => {
                    // 连接失败/超时:关闭半开连接,再调度退避重试(自动重连;用户可继续观察状态)
                    self.force_close().await;
                    self.connected = false;
                    self.next_ping = None;
                    self.attempt = self.attempt.saturating_add(1);
                    self.set_state(ConnectionState::Reconnecting { attempt: self.attempt });
                    self.next_retry = Some(Instant::now() + backoff(self.attempt));
                    if let Some(tx) = reply {
                        let _ = tx.send(Err(MqttError::Connect));
                    }
                }
            }
        }

        /// 处理一条 Cmd。
        async fn handle_cmd(&mut self, cmd: Cmd) {
            match cmd {
                Cmd::Connect { tx } => {
                    if self.want_connected {
                        // 幂等:已连接/重连中按当前状态返回(与 rumqtt 后端语义一致)
                        let _ = tx.send(if self.connected { Ok(()) } else { Err(MqttError::Connect) });
                        return;
                    }
                    self.want_connected = true;
                    self.attempt = 0;
                    self.connect_phase_a(Some(tx), Instant::now() + CONNECT_TIMEOUT).await;
                }
                Cmd::Disconnect { tx } => {
                    // I7:仅关闭连接 + 置 Disconnected,不销毁 actor(允许同 actor 重连)
                    self.want_connected = false;
                    self.next_retry = None;
                    if self.connected {
                        self.force_close().await;
                        self.connected = false;
                        self.next_ping = None;
                    }
                    self.fail_all_contracts();
                    self.set_state(ConnectionState::Disconnected);
                    let _ = tx.send(Ok(()));
                }
                Cmd::Publish { topic, payload, tx } => {
                    if !self.connected {
                        let _ = tx.send(Err(MqttError::NotConnected));
                        return;
                    }
                    let deadline = Instant::now() + CMD_TIMEOUT;
                    let remaining = deadline.saturating_duration_since(Instant::now());
                    match timeout(remaining, self.do_publish(topic, payload)).await {
                        Ok(Ok(pid)) if pid != 0 => {
                            self.contracts.insert(pid, Contract::PublishAck { tx, deadline });
                        }
                        Ok(Ok(_)) => {
                            let _ = tx.send(Ok(())); // QoS0(本实现恒 QoS1,防御)
                        }
                        Ok(Err(_)) | Err(_) => {
                            let _ = tx.send(Err(MqttError::Publish));
                        }
                    }
                }
                Cmd::Probe { tx } => {
                    if !self.connected {
                        let _ = tx.send(false);
                        return;
                    }
                    let deadline = Instant::now() + PROBE_TIMEOUT;
                    let remaining = deadline.saturating_duration_since(Instant::now());
                    match timeout(remaining, self.do_publish(PROBE_TOPIC.to_string(), vec![0u8])).await {
                        Ok(Ok(pid)) if pid != 0 => {
                            self.contracts.insert(pid, Contract::ProbeAck { tx, deadline });
                        }
                        _ => {
                            let _ = tx.send(false);
                        }
                    }
                }
                Cmd::ForceReconnect { tx } => {
                    // 断开旧连接并全新 connect(I7:同 actor 内重建)
                    if self.connected {
                        self.force_close().await;
                        self.connected = false;
                        self.next_ping = None;
                    }
                    self.fail_all_contracts();
                    self.want_connected = true;
                    self.attempt = 0;
                    self.connect_phase_a(Some(tx), Instant::now() + CONNECT_TIMEOUT).await;
                }
            }
        }

        /// 主循环(I4):事件驱动 `tokio::select!`——Cmd / `poll_header` / 定时器三路竞速,
        /// 断开空闲时无 deadline 即只等 Cmd(不再每 10ms 忙轮询唤醒)。
        /// `poll_header` 在 rust-mqtt 0.5.1 中文档标注 cancel-safe(底层 `HeaderState`
        /// 按字节保留已读计数,被 `select!` 丢弃后重入可续读);`poll_body` 不可取消,
        /// 故拿到包头后经 `poll_body_after_header` 无取消地读完。
        async fn main_loop(&mut self, mut cmd_rx: mpsc::Receiver<Cmd>) {
            loop {
                // 退避到期 → 自动重连(用户已断开则不重连——I7)
                if self.want_connected && !self.connected {
                    if let Some(rt) = self.next_retry {
                        if Instant::now() >= rt {
                            self.next_retry = None;
                            self.connect_phase_a(None, Instant::now() + CONNECT_TIMEOUT).await;
                        }
                    }
                }
                // 契约到期清理(I5)
                self.sweep_contracts();
                // keepalive ping
                self.maybe_ping().await;
                // 下一个定时唤醒:next_retry / next_ping / 最早契约 deadline 最小值。
                // 无 deadline 时挂 pending()(select! 会急切构造各分支 future,
                // 故不用 `sleep_until(deadline.unwrap())` + guard——None 时会 panic)。
                let mut timer: std::pin::Pin<Box<dyn std::future::Future<Output = ()> + '_>> =
                    match self.next_deadline() {
                        Some(d) => Box::pin(tokio::time::sleep_until(
                            tokio::time::Instant::from_std(d),
                        )),
                        None => Box::pin(futures::future::pending::<>()),
                    };
                let connected = self.connected;
                let client = &mut self.client;
                tokio::select! {
                    biased;
                    cmd = cmd_rx.next() => match cmd {
                        Some(cmd) => self.handle_cmd(cmd).await,
                        None => break, // 所有 sender 已 drop → actor 退出
                    },
                    res = async { client.poll_header().await }, if connected => {
                        match res {
                            Ok(header) => self.poll_body_after_header(header).await,
                            Err(_) => self.on_connection_lost().await,
                        }
                    },
                    _ = &mut timer => {
                        // 定时到期:回到循环顶处理退避重连 / 契约清理 / keepalive
                    }
                }
            }
            // 退出收尾
            if self.connected {
                self.force_close().await;
            }
            self.fail_all_contracts();
            self.set_state(ConnectionState::Disconnected);
        }
    }

    /// 原生 actor 入口(new() 以专属线程 + 进程级 runtime Handle::block_on 驱动——I8;
    /// actor future 借用 buffer 非 'static,且 rust-mqtt 0.5.1 部分方法 future 非 Send)。
    pub(crate) async fn run_native(
        cfg: MqttConfig,
        cmd_rx: mpsc::Receiver<Cmd>,
        state: Arc<Mutex<ConnectionState>>,
        session_present: Arc<AtomicBool>,
        listener: Arc<Mutex<Option<Arc<dyn MqttEventListener>>>>,
    ) {
        // Client 借用 buffer,二者同生命周期、置于同一任务内(spec §4.4);
        // buffer 为栈上局部变量('c 非 'static,避免 #100013 泛化限制)。
        let mut buffer = AllocBuffer;
        let client: NativeClient<'_> = Client::<'_, NativeIo, AllocBuffer, 16, 16, 16, 16>::new(&mut buffer);
        let mut actor = Actor {
            cfg,
            client,
            state,
            session_present,
            listener,
            contracts: HashMap::new(),
            connected: false,
            want_connected: false,
            attempt: 0,
            next_ping: None,
            next_retry: None,
        };
        actor.main_loop(cmd_rx).await;
    }

    #[cfg(test)]
    mod tests {
        use super::*;

        /// 退避序列:2,4,8,16,30,30…(秒)+ 0..500ms 抖动(与 rumqtt 后端一致)。
        #[test]
        fn backoff_sequence_and_jitter() {
            assert_eq!(backoff(1).as_secs(), 2);
            assert_eq!(backoff(2).as_secs(), 4);
            assert_eq!(backoff(3).as_secs(), 8);
            assert_eq!(backoff(4).as_secs(), 16);
            assert_eq!(backoff(5).as_secs(), 30);
            assert_eq!(backoff(10).as_secs(), 30); // 封顶
            assert!(backoff(1).subsec_millis() < 1000); // 抖动 < 1s
        }

        /// 构造未连接的 Actor(不触网;buffer 为局部借用,'c 非 'static)。
        fn disconnected_actor<'c>(buffer: &'c mut AllocBuffer) -> Actor<'c> {
            let client: NativeClient<'c> = Client::new(buffer);
            Actor {
                cfg: MqttConfig::default(),
                client,
                state: Arc::new(Mutex::new(ConnectionState::Disconnected)),
                session_present: Arc::new(AtomicBool::new(false)),
                listener: Arc::new(Mutex::new(None)),
                contracts: HashMap::new(),
                connected: false,
                want_connected: false,
                attempt: 0,
                next_ping: None,
                next_retry: None,
            }
        }

        /// 未连接时 Probe 应短路回 false(与 lib.rs 单测 probe_alive_false_when_not_connected 一致)。
        #[tokio::test]
        async fn probe_false_when_not_connected() {
            let mut buffer = AllocBuffer;
            let mut actor = disconnected_actor(&mut buffer);
            let (tx, rx) = oneshot::channel();
            actor.handle_cmd(Cmd::Probe { tx }).await;
            assert!(!rx.await.unwrap());
        }

        /// 未连接时 Publish 应回 Err(NotConnected)。
        #[tokio::test]
        async fn publish_err_not_connected_when_not_connected() {
            let mut buffer = AllocBuffer;
            let mut actor = disconnected_actor(&mut buffer);
            let (tx, rx) = oneshot::channel();
            actor.handle_cmd(Cmd::Publish { topic: "notice/t".into(), payload: vec![1, 2], tx }).await;
            assert!(matches!(rx.await.unwrap(), Err(MqttError::NotConnected)));
        }
    }
}

// ── WASM 实现:monomorphize N=WsTransport(浏览器 WebSocket;P2-5)──
// wasm 无 tokio(无 rt/net/time 特性):循环用 `futures::future::select`(定时分支为嵌套 select)
// 在 Cmd、入站包与定时器(web_sys setTimeout)间交替(替代原生的小超时轮询);契约 deadline 以
// js_sys::Date::now() 毫秒计,keepalive PING 由主循环定时分支驱动(M4 补全)。

#[cfg(target_arch = "wasm32")]
mod wasm {
    use std::cell::RefCell;
    use std::collections::HashMap;
    use std::num::NonZero;
    use std::rc::Rc;
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::{Arc, Mutex};

    use futures::channel::{mpsc, oneshot};
    use futures::future::{select, Either};
    use futures::StreamExt;
    use notice_protocol::model::{parse_payload, NoticeMessage};
    use rust_mqtt::buffer::AllocBuffer;
    use rust_mqtt::client::event::Event;
    use rust_mqtt::client::options::{
        ConnectOptions, DisconnectOptions, PublicationOptions, SubscriptionOptions, TopicReference,
    };
    use rust_mqtt::client::Client;
    use rust_mqtt::config::{KeepAlive, SessionExpiryInterval};
    use rust_mqtt::types::{MqttString, TopicFilter, TopicName};
    use rust_mqtt::Bytes;
    use wasm_bindgen::prelude::*;
    use wasm_bindgen::JsCast;

    use super::Cmd;
    use crate::backend::ws_transport::WsTransport;
    use crate::{make_client_id, ConnectionState, MqttConfig, MqttError, MqttEventListener, PROBE_TOPIC};

    /// wasm 具体 Client 类型(单态化 N=WsTransport;与原生 NativeIo 是不同
    /// Client 类型,故 run() 顶层按 target 分两支,各自建自己的 Client/buffer)。
    type WasmClient<'c> = Client<'c, WsTransport, AllocBuffer, 16, 16, 16, 16>;

    /// 自动重连退避上限(秒)。
    const BACKOFF_MAX_SECS: u64 = 30;
    /// 契约超时(与原生 CMD_TIMEOUT=5s 一致):connect/suback、publish 契约。
    const CMD_TIMEOUT_MS: f64 = 5_000.0;
    /// probe 契约超时(与原生 PROBE_TIMEOUT=10s 一致)。
    const PROBE_TIMEOUT_MS: f64 = 10_000.0;
    /// M4-6:connect 阶段整体超时(WS 握手 + CONNECT/CONNACK),竞速定时器毫秒数。
    /// 比原生 CMD_TIMEOUT=5s 宽一倍:浏览器建连额外含 DNS/TCP/TLS 与 WS 升级握手,
    /// 首次建连通常明显慢于原生直连(原生 5s 含 TcpStream::connect + CONNECT/CONNACK,
    /// 无 WS 握手)。超时语义与原生一致:超时 = connect 失败 → Reconnecting + 退避 +
    /// 回执 Err(见 connect_ws 下方 Err 分支)。仅用于竞速定时,不进契约 deadline
    /// (Suback 契约仍用 CMD_TIMEOUT_MS,与原生契约 deadline=CMD_TIMEOUT 对齐)。
    /// 不修改原生 CMD_TIMEOUT 的值。
    const CONNECT_TIMEOUT_MS: u32 = 10_000;

    /// 挂起契约:按 packet_identifier 关联等待 ack 的命令回执;deadline 以 now_ms() 毫秒计
    /// (wasm 无 tokio 定时器,M4 补全),到期由主循环 sweep_contracts 强制回执;ack 由
    /// select 驱动的 poll 事件分发解析。
    enum Contract {
        /// connect/force_reconnect 的 SubAck 契约(全新会话订阅)
        Suback { tx: oneshot::Sender<Result<(), MqttError>>, deadline: f64 },
        /// Publish 的 PubAck 契约
        PublishAck { tx: oneshot::Sender<Result<(), MqttError>>, deadline: f64 },
        /// Probe 的 PubAck 契约
        ProbeAck { tx: oneshot::Sender<bool>, deadline: f64 },
    }

    impl Contract {
        fn deadline(&self) -> f64 {
            match self {
                Self::Suback { deadline, .. }
                | Self::PublishAck { deadline, .. }
                | Self::ProbeAck { deadline, .. } => *deadline,
            }
        }

        /// 契约失败/超时回执(deadline 到期或断连 → 强制回 Err/false)。
        fn fail(self) {
            match self {
                Self::Suback { tx, .. } => {
                    let _ = tx.send(Err(MqttError::Connect));
                }
                Self::PublishAck { tx, .. } => {
                    let _ = tx.send(Err(MqttError::Publish));
                }
                Self::ProbeAck { tx, .. } => {
                    let _ = tx.send(false);
                }
            }
        }
    }

    /// 主循环单步结果:owned(不携带 &mut self.client 借用,见 main_loop 内注释)。
    enum Step {
        /// 收到一条 Cmd(None = 所有 sender 已 drop)
        Cmd(Option<Cmd>),
        /// 收到一个可继续 poll_body 的包头
        Header(rust_mqtt::header::FixedHeader),
        /// poll_header 出错(连接丢失)
        Lost,
        /// 定时器到期:由主循环执行 sweep_contracts + maybe_ping
        Timer,
    }

    /// 指数退避(毫秒):1,2,4,8,16,30,30…(attempt 自 1 起;无抖动)。
    fn backoff_ms(attempt: u32) -> u32 {
        let base = (1u64 << attempt.min(5)).min(BACKOFF_MAX_SECS);
        (base * 1000) as u32
    }

    /// 毫秒时间源:js_sys::Date::now()(自 UNIX 纪元;wasm 无 tokio 定时器与单调时钟,
    /// 以墙钟毫秒作契约 deadline / keepalive 依据——粒度秒级,墙钟跳变影响可忽略)。
    fn now_ms() -> f64 {
        js_sys::Date::now()
    }

    /// wasm 定时睡眠(web_sys setTimeout;自动重连退避 / 主循环定时器用;worker 上下文无
    /// window 时立即返回)。
    /// 可取消:保存 set_timeout 返回的 handle,由跨 await 存活的 guard 在 future 被 drop 时
    /// clear_timeout_with_handle 取消定时器并释放闭包——否则 select 丢弃本 future(cmd_rx
    /// 先到)后 JS 定时器仍触发,闭包已被释放 → 「closure invoked after being dropped」panic。
    async fn sleep_ms(ms: u32) {
        let Some(win) = web_sys::window() else { return };
        if ms == 0 {
            return;
        }
        // drop 时取消定时器。声明在 cb 之后 → 逆序 drop 先于闭包释放,保证 clear 后闭包才回收
        struct TimerGuard {
            win: web_sys::Window,
            handle: i32,
        }
        impl Drop for TimerGuard {
            fn drop(&mut self) {
                let _ = self.win.clear_timeout_with_handle(self.handle);
            }
        }
        let (tx, rx) = oneshot::channel::<()>();
        let flag: Rc<RefCell<Option<oneshot::Sender<()>>>> = Rc::new(RefCell::new(Some(tx)));
        let cb_flag = flag.clone();
        let cb = Closure::<dyn FnMut()>::wrap(Box::new(move || {
            if let Some(tx) = cb_flag.borrow_mut().take() {
                let _ = tx.send(());
            }
        }));
        // 注册定时器并立即挂 guard(set_timeout 返回前回调不可能触发:wasm 单线程,JS 回调
        // 只在同步执行让出(await)时运行;注册失败直接返回,无定时器可泄漏)
        let handle = match win.set_timeout_with_callback_and_timeout_and_arguments_0(
            cb.as_js_value().unchecked_ref(),
            ms as i32,
        ) {
            Ok(h) => h,
            Err(_) => return,
        };
        let _guard = TimerGuard { win, handle };
        let _ = rx.await;
        drop(cb); // 回调已触发(oneshot 解开),安全释放闭包(guard 清除已触发的定时器为 no-op)
    }

    /// actor 主体状态(泛型于 buffer 生命周期 'c;buffer 为 run_wasm 栈上局部变量)。
    struct Actor<'c> {
        cfg: MqttConfig,
        client: WasmClient<'c>,
        state: Arc<Mutex<ConnectionState>>,
        session_present: Arc<AtomicBool>,
        listener: Arc<Mutex<Option<Arc<dyn MqttEventListener>>>>,
        contracts: HashMap<u16, Contract>,
        connected: bool,
        want_connected: bool,
        attempt: u32,
        /// 下次 keepalive ping 时刻(now_ms 毫秒;keep_alive=0 或未连接时为 None)
        next_ping: Option<f64>,
    }

    impl<'c> Actor<'c> {
        /// 置状态并分发 on_connection_state(I9)。
        fn set_state(&mut self, st: ConnectionState) {
            *self.state.lock().unwrap() = st;
            let l = self.listener.lock().unwrap().clone(); // 锁外回调(防重入死锁)
            if let Some(l) = l {
                l.on_connection_state(st);
            }
        }

        /// 入站消息分发(锁外回调)。
        fn dispatch_message(&self, topic: String, msg: NoticeMessage, raw: String) {
            let l = self.listener.lock().unwrap().clone();
            if let Some(l) = l {
                l.on_message(topic, msg, raw);
            }
        }

        /// 挂起契约统一作废(断连/actor 退出:PubAck/SubAck 不会再到达)。
        fn fail_all_contracts(&mut self) {
            for (_, c) in self.contracts.drain() {
                c.fail();
            }
        }

        /// 契约到期清理:deadline 已过 → 强制回 Err/false(连接本身保持存活、不回退状态,
        /// 与原生 sweep_contracts 语义一致)。
        fn sweep_contracts(&mut self) {
            let now = now_ms();
            let expired: Vec<u16> = self
                .contracts
                .iter()
                .filter(|(_, c)| c.deadline() <= now)
                .map(|(pid, _)| *pid)
                .collect();
            for pid in expired {
                if let Some(c) = self.contracts.remove(&pid) {
                    c.fail();
                }
            }
        }

        /// keepalive:按 cfg.keep_alive 周期发 PINGREQ(长连接防 broker 判超时);
        /// 失败视为真断连 → on_connection_lost(与原生 maybe_ping 语义一致)。
        async fn maybe_ping(&mut self) {
            let Some(due) = self.next_ping else { return };
            if now_ms() < due {
                return;
            }
            match self.client.ping().await {
                Ok(()) => {
                    self.next_ping = Some(now_ms() + self.cfg.keep_alive as f64 * 1000.0);
                }
                Err(_) => self.on_connection_lost().await,
            }
        }

        /// 距下一个定时事件(next_ping / 最早契约 deadline)的毫秒数;无任何定时需求 → None
        /// (主循环维持 cmd×poll 两分支 select,不挂定时器)。
        fn timer_duration_ms(&self) -> Option<u32> {
            let now = now_ms();
            let mut min: Option<f64> = self.next_ping;
            for (_, c) in self.contracts.iter() {
                let d = c.deadline();
                min = Some(match min {
                    Some(m) => m.min(d),
                    None => d,
                });
            }
            min.map(|t| (t - now).max(0.0) as u32)
        }

        /// 关闭连接:尽力优雅 DISCONNECT,失败(网络已断)则 abort 兜底。
        async fn force_close(&mut self) {
            match self.client.disconnect(&DisconnectOptions::new()).await {
                Ok(()) => {}
                Err(_) => self.client.abort().await,
            }
        }

        /// 发布原始字节(恒 QoS1);返回 packet_identifier(QoS0 时为 0,防御)。
        async fn do_publish(&mut self, topic: String, payload: Vec<u8>) -> Result<u16, MqttError> {
            let topic_name = TopicName::new(MqttString::try_from(topic.as_str()).map_err(|_| MqttError::Publish)?)
                .ok_or(MqttError::Publish)?;
            let opts = PublicationOptions::new(TopicReference::Name(topic_name)).at_least_once();
            let pid = self
                .client
                .publish(&opts, Bytes::Owned(payload.into_boxed_slice()))
                .await
                .map_err(|_| MqttError::Publish)?;
            Ok(pid.map(|p| p.get().get()).unwrap_or(0))
        }

        /// 订阅(connect 契约):返回 SUBSCRIBE 的 packet_identifier。
        async fn do_subscribe(&mut self) -> Result<u16, MqttError> {
            let filter = TopicFilter::new(
                MqttString::try_from(self.cfg.subscribe_topic.as_str()).map_err(|_| MqttError::Connect)?,
            )
            .ok_or(MqttError::Connect)?;
            let pid = self
                .client
                .subscribe(filter.as_borrowed(), SubscriptionOptions::new().at_least_once())
                .await
                .map_err(|_| MqttError::Connect)?;
            Ok(pid.get().get())
        }

        /// 事件分发:入站 Publish → listener;Suback/PubAck/PubRej → 契约表。
        fn handle_event(&mut self, ev: Event<'c, 16>) {
            match ev {
                Event::Publish(p) => {
                    let topic = p.topic.as_ref().as_str().to_string();
                    let raw = p.message.as_bytes();
                    let raw_str = String::from_utf8_lossy(raw).into_owned();
                    let msg = parse_payload(raw);
                    self.dispatch_message(topic, msg, raw_str);
                }
                Event::Suback(s) => {
                    let pid = s.packet_identifier.get().get();
                    if let Some(Contract::Suback { tx, .. }) = self.contracts.remove(&pid) {
                        let _ = tx.send(if s.reason_code.is_success() {
                            Ok(())
                        } else {
                            Err(MqttError::Connect)
                        });
                    }
                }
                Event::PublishAcknowledged(pa) => {
                    let pid = pa.packet_identifier.get().get();
                    match self.contracts.remove(&pid) {
                        Some(Contract::PublishAck { tx, .. }) => {
                            let _ = tx.send(Ok(()));
                        }
                        Some(Contract::ProbeAck { tx, .. }) => {
                            let _ = tx.send(true);
                        }
                        _ => {}
                    }
                }
                Event::PublishRejected(pr) => {
                    let pid = pr.packet_identifier.get().get();
                    match self.contracts.remove(&pid) {
                        Some(Contract::PublishAck { tx, .. }) => {
                            let _ = tx.send(Err(MqttError::Publish));
                        }
                        Some(Contract::ProbeAck { tx, .. }) => {
                            let _ = tx.send(false);
                        }
                        _ => {}
                    }
                }
                _ => {} // Pingresp/Ignored/Duplicate/Unsuback/QoS2 事件(本实现不产生)
            }
        }

        /// 连接丢失收尾:契约作废 + 关闭连接 + Reconnecting{attempt}(退避由主循环调度)。
        async fn on_connection_lost(&mut self) {
            self.fail_all_contracts();
            self.force_close().await;
            self.connected = false;
            self.next_ping = None;
            self.attempt = self.attempt.saturating_add(1);
            self.set_state(ConnectionState::Reconnecting { attempt: self.attempt });
        }

        /// 建立 WsTransport + CONNECT/CONNACK(竞速 CONNECT_TIMEOUT_MS 超时——wasm 无
        /// tokio,复用可取消 sleep_ms 作定时器;超时 = 失败 → Reconnecting + 退避调度,
        /// 与原生 connect_phase_a 的 timeout 语义一致)。
        /// reply:用户 connect/force_reconnect 回执(全新会话等 Suback 契约);自动重连传 None。
        async fn connect_ws(&mut self, reply: Option<oneshot::Sender<Result<(), MqttError>>>) {
            self.set_state(ConnectionState::Connecting);
            // 预取连接所需配置(避免 async 块跨 await 捕获 &mut self 的整借冲突)
            let host = self.cfg.host.clone();
            let port = self.cfg.port;
            let token = self.cfg.token.clone();
            let keep_alive = self.cfg.keep_alive;
            let clean_session = self.cfg.clean_session;
            let session_expiry_secs = self.cfg.session_expiry_secs;
            let id_string = make_client_id(&self.cfg);
            // 浏览器 WebSocket URL(spec §5 实测 ws://host:port/;M4 补 wss):https 页面用 wss,
            // http 用 ws(worker 上下文无 window → 回退 ws)。经 web-sys Location 读
            // window.location.protocol——勿用 js_sys::eval(CSP 禁 unsafe-eval 时抛错)。
            let scheme = match web_sys::window()
                .and_then(|w| w.location().protocol().ok())
                .as_deref()
            {
                Some("https:") => "wss",
                _ => "ws",
            };
            let url = format!("{scheme}://{host}:{port}/");

            // M4-6:整个 connect 阶段(WS 握手 + CONNECT/CONNACK)竞速超时——wasm 无
            // tokio::time,复用可取消 sleep_ms(其 TimerGuard 保证被放弃的定时器在 drop
            // 时 clear,不残留 JS 定时器/闭包;两路均 Box::pin——select 要求 Unpin)。
            // 超时视为 connect 失败(与原生 connect_phase_a 的 timeout 语义一致),由下方
            // Err 分支统一收尾(force_close + Reconnecting + 退避 + 回执)。
            // 被放弃的 connect future 在此 drop:若尚在 WS 握手阶段,WsTransport::connect
            // 内的 WsOpenGuard 会清回调 + close 半开连接(见 ws_transport.rs)。
            let connect_fut = Box::pin(async {
                let transport = WsTransport::connect(&url).await.map_err(|_| MqttError::Connect)?;
                let mut opts = ConnectOptions::new();
                if clean_session {
                    opts = opts.clean_start();
                } else {
                    // 持久会话:clean_start=false + 配置的 session_expiry(默认 24h;0 原样传 0)
                    opts = opts.session_expiry_interval(SessionExpiryInterval::Seconds(session_expiry_secs));
                }
                if keep_alive > 0 {
                    opts = opts.keep_alive(KeepAlive::Seconds(NonZero::new(keep_alive).expect("keep_alive > 0")));
                }
                if !token.is_empty() {
                    // ⚠️ 认证:username = token;绝不设置 password(mochi 拒绝空 password flag)
                    let user = MqttString::try_from(token.as_str()).map_err(|_| MqttError::Connect)?;
                    opts = opts.user_name(user);
                }
                let client_id = MqttString::try_from(id_string.as_str()).map_err(|_| MqttError::Connect)?;
                let info = self
                    .client
                    .connect(transport, &opts, Some(client_id))
                    .await
                    .map_err(|_| MqttError::Connect)?;
                Ok::<bool, MqttError>(info.session_present)
            });
            let result = match select(connect_fut, Box::pin(sleep_ms(CONNECT_TIMEOUT_MS))).await {
                Either::Left((r, _)) => r,
                // 超时:连接未完成 → 视为失败(与原生一致);connect_fut 随 select 丢弃而
                // drop,未完成的 WsTransport::connect 由 WsOpenGuard 清理半开连接
                Either::Right(((), _)) => Err(MqttError::Connect),
            };

            match result {
                Ok(session_present) => {
                    self.session_present.store(session_present, Ordering::SeqCst);
                    self.connected = true;
                    self.attempt = 0;
                    // keepalive 周期(与原生一致:keep_alive=0 不启用 PING)
                    self.next_ping = if keep_alive > 0 {
                        Some(now_ms() + keep_alive as f64 * 1000.0)
                    } else {
                        None
                    };
                    self.set_state(ConnectionState::Connected);
                    if session_present {
                        // 恢复会话:订阅已在 broker 侧保留 → 直接回执
                        if let Some(tx) = reply {
                            let _ = tx.send(Ok(()));
                        }
                    } else {
                        // 全新会话:订阅 + Suback 契约(ack 由 poll 事件分发)
                        match self.do_subscribe().await {
                            Ok(pid) => {
                                if let Some(tx) = reply {
                                    // Suback 契约 deadline:连接阶段超时(与原生 CMD_TIMEOUT 一致)
                                    self.contracts.insert(
                                        pid,
                                        Contract::Suback { tx, deadline: now_ms() + CMD_TIMEOUT_MS },
                                    );
                                }
                                // 自动重连(无回执):不登记契约,Suback 事件自然被忽略
                            }
                            Err(_) => {
                                if let Some(tx) = reply {
                                    let _ = tx.send(Err(MqttError::Connect));
                                }
                            }
                        }
                    }
                }
                Err(_) => {
                    // 连接失败:关闭半开连接(与原生一致),再调度退避重试
                    self.force_close().await;
                    self.connected = false;
                    self.next_ping = None;
                    self.attempt = self.attempt.saturating_add(1);
                    self.set_state(ConnectionState::Reconnecting { attempt: self.attempt });
                    if let Some(tx) = reply {
                        let _ = tx.send(Err(MqttError::Connect));
                    }
                }
            }
        }

        /// 处理一条 Cmd。
        async fn handle_cmd(&mut self, cmd: Cmd) {
            match cmd {
                Cmd::Connect { tx } => {
                    if self.want_connected {
                        // 幂等:已连接/重连中按当前状态返回(与 rumqtt 后端语义一致)
                        let _ = tx.send(if self.connected { Ok(()) } else { Err(MqttError::Connect) });
                        return;
                    }
                    self.want_connected = true;
                    self.attempt = 0;
                    self.connect_ws(Some(tx)).await;
                }
                Cmd::Disconnect { tx } => {
                    // I7:仅关闭连接 + 置 Disconnected,不销毁 actor(允许同 actor 重连)
                    self.want_connected = false;
                    if self.connected {
                        self.force_close().await;
                        self.connected = false;
                        self.next_ping = None;
                    }
                    self.fail_all_contracts();
                    self.set_state(ConnectionState::Disconnected);
                    let _ = tx.send(Ok(()));
                }
                Cmd::Publish { topic, payload, tx } => {
                    if !self.connected {
                        let _ = tx.send(Err(MqttError::NotConnected));
                        return;
                    }
                    match self.do_publish(topic, payload).await {
                        Ok(pid) if pid != 0 => {
                            // PubAck 契约 deadline(与原生 CMD_TIMEOUT 一致),到期由 sweep 强制回 Err
                            self.contracts.insert(pid, Contract::PublishAck {
                                tx,
                                deadline: now_ms() + CMD_TIMEOUT_MS,
                            });
                        }
                        _ => {
                            let _ = tx.send(Err(MqttError::Publish));
                        }
                    }
                }
                Cmd::Probe { tx } => {
                    if !self.connected {
                        let _ = tx.send(false);
                        return;
                    }
                    match self.do_publish(PROBE_TOPIC.to_string(), vec![0u8]).await {
                        Ok(pid) if pid != 0 => {
                            // Probe 契约 deadline(与原生 PROBE_TIMEOUT 一致)
                            self.contracts.insert(pid, Contract::ProbeAck {
                                tx,
                                deadline: now_ms() + PROBE_TIMEOUT_MS,
                            });
                        }
                        _ => {
                            let _ = tx.send(false);
                        }
                    }
                }
                Cmd::ForceReconnect { tx } => {
                    // 断开旧连接并全新 connect(I7:同 actor 内重建)
                    if self.connected {
                        self.force_close().await;
                        self.connected = false;
                        self.next_ping = None;
                    }
                    self.fail_all_contracts();
                    self.want_connected = true;
                    self.attempt = 0;
                    self.connect_ws(Some(tx)).await;
                }
            }
        }

        /// 主循环:无 tokio——自动重连退避(可被 Cmd 打断)+ select(cmd_rx, poll_header)
        /// 交替处理命令与入站包(替代原生的小超时轮询)。
        async fn main_loop(&mut self, mut cmd_rx: mpsc::Receiver<Cmd>) {
            loop {
                // 自动重连:want_connected 且未连接 → 退避后重试(等待期间可处理 Cmd,如 Disconnect)
                if self.want_connected && !self.connected {
                    // sleep_ms 的 future 非 Unpin(内部持 Closure),Box::pin 后再 select
                    match select(cmd_rx.next(), Box::pin(sleep_ms(backoff_ms(self.attempt)))).await {
                        Either::Left((Some(cmd), _)) => self.handle_cmd(cmd).await,
                        Either::Left((None, _)) => break, // 所有 sender 已 drop → actor 退出
                        Either::Right((_, _)) => self.connect_ws(None).await,
                    }
                    continue;
                }
                if self.connected {
                    // Cmd、入站包与定时器三路竞争:定时器睡到 min(next_ping, 最早契约 deadline),
                    // 到期执行 sweep_contracts + maybe_ping(M4)。无定时需求时维持 cmd×poll
                    // 两分支(不挂定时器)。poll_header 可取消(select),poll_body 不可取消(协议
                    // 完整性)。futures 0.3 无 select3,定时分支用嵌套 select(外层第二路即定时器)。
                    // select 结果在闭包块内消费干净(poll future 持有 &mut self.client,块结束即
                    // 释放借用),再以 owned step 返回,避免借用跨 match 存活(E0499)。
                    let timer = self.timer_duration_ms();
                    let step = match timer {
                        Some(ms) => {
                            let outcome = select(
                                select(cmd_rx.next(), Box::pin(self.client.poll_header())),
                                Box::pin(sleep_ms(ms)),
                            )
                            .await;
                            match outcome {
                                Either::Left((inner, _)) => match inner {
                                    Either::Left((cmd, _)) => Step::Cmd(cmd),
                                    Either::Right((header, _)) => match header {
                                        Ok(h) => Step::Header(h),
                                        Err(_) => Step::Lost,
                                    },
                                },
                                Either::Right(((), _)) => Step::Timer,
                            }
                        }
                        None => {
                            let outcome =
                                select(cmd_rx.next(), Box::pin(self.client.poll_header())).await;
                            match outcome {
                                Either::Left((cmd, _)) => Step::Cmd(cmd),
                                Either::Right((header, _)) => match header {
                                    Ok(h) => Step::Header(h),
                                    Err(_) => Step::Lost,
                                },
                            }
                        }
                    };
                    match step {
                        Step::Cmd(Some(cmd)) => self.handle_cmd(cmd).await,
                        Step::Cmd(None) => break,
                        Step::Header(h) => match self.client.poll_body(h).await {
                            Ok(ev) => self.handle_event(ev),
                            Err(_) => self.on_connection_lost().await,
                        },
                        Step::Lost => self.on_connection_lost().await,
                        Step::Timer => {
                            // 定时器到期:先清过期契约(连接保持存活、不回退状态),再发 keepalive
                            self.sweep_contracts();
                            self.maybe_ping().await;
                        }
                    }
                } else {
                    match cmd_rx.next().await {
                        Some(cmd) => self.handle_cmd(cmd).await,
                        None => break,
                    }
                }
            }
            // 退出收尾
            if self.connected {
                self.force_close().await;
            }
            self.fail_all_contracts();
            self.set_state(ConnectionState::Disconnected);
        }
    }

    /// wasm actor 入口(new() 以 spawn_local 驱动;Client 借用 buffer,二者同生命周期同任务内)。
    pub(crate) async fn run_wasm(
        cfg: MqttConfig,
        cmd_rx: mpsc::Receiver<Cmd>,
        state: Arc<Mutex<ConnectionState>>,
        session_present: Arc<AtomicBool>,
        listener: Arc<Mutex<Option<Arc<dyn MqttEventListener>>>>,
    ) {
        let mut buffer = AllocBuffer;
        let client: WasmClient<'_> = Client::new(&mut buffer);
        let mut actor = Actor {
            cfg,
            client,
            state,
            session_present,
            listener,
            contracts: HashMap::new(),
            connected: false,
            want_connected: false,
            attempt: 0,
            next_ping: None,
        };
        actor.main_loop(cmd_rx).await;
    }
}
