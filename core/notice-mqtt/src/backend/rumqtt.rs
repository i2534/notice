//! rumqttc-v5-next 后端:承载 `Inner`(共享状态 + 事件循环守卫)与全部连接管理,
//! 通过 `MqttBackend` trait 提供给 `MqttClient` 门面(Task 2 自 lib.rs 原子迁入)。
//!
//! 门控:仅 `backend-rumqtt` feature 且非 wasm32 时编译(rumqttc/tokio 依赖随 feature 启用;
//! wasm32 目标由 `backend-rustmqtt` + wasm transport 覆盖)。

#![cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32")))]

use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use notice_protocol::model::parse_payload;
use rumqttc::{AsyncClient, AsyncClientBuilder, Broker, BrokerSessionResumePolicy, Event, MqttOptions, Packet, PublishOptions, QoS, SessionMode};

use crate::backend::MqttBackend;
use crate::{make_client_id, runtime, ConnectionState, DISCONNECT_TIMEOUT, MqttConfig, MqttError, MqttEventListener, PROBE_TIMEOUT, PROBE_TOPIC};

// ── Inner:共享状态与事件循环守卫(自 lib.rs 迁入)──

pub(crate) struct Inner {
    pub(crate) cfg: MqttConfig,
    pub(crate) client: Mutex<Option<AsyncClient>>,
    pub(crate) state: Mutex<ConnectionState>,
    pub(crate) listener: Mutex<Option<Arc<dyn MqttEventListener>>>,
    pub(crate) spawned: AtomicBool,      // 事件循环是否已启动(每实例单次)
    pub(crate) shutdown: AtomicBool,     // disconnect 置位 → 事件循环退出
    pub(crate) loop_gen: AtomicU64,      // 事件循环代次:每次 connect 递增;仅最新代可写终态(防旧循环覆写)
    pub(crate) session_present: AtomicBool, // 本连接是否 broker-only 会话恢复(ConnAck.session_present)
}

impl Inner {
    pub(crate) fn new(cfg: MqttConfig) -> Self {
        Self {
            cfg,
            client: Mutex::new(None),
            state: Mutex::new(ConnectionState::Disconnected),
            listener: Mutex::new(None),
            spawned: AtomicBool::new(false),
            shutdown: AtomicBool::new(false),
            loop_gen: AtomicU64::new(0),
            session_present: AtomicBool::new(false),
        }
    }

    /// 本代是否仍是最新(仅最新代允许写终态 Disconnected)。
    fn is_current(&self, my_gen: u64) -> bool {
        self.loop_gen.load(Ordering::SeqCst) == my_gen
    }

    /// 事件循环退出收尾:仅最新代才把状态写为 Disconnected。
    /// 旧代(已发生新 connect,loop_gen 已前进)退出时不得覆写新连接的存活状态。
    pub(crate) fn finalize_loop_exit(&self, my_gen: u64) {
        if self.is_current(my_gen) {
            *self.state.lock().unwrap() = ConnectionState::Disconnected;
        }
    }

    /// 契约(ConnAck + SubAck)失败收尾:仅最新代且连接未存活(状态非 Connected)时才回退为
    /// Disconnected;若 ConnAck 已到达(事件循环已置 Connected),连接实际存活,保留循环现状。
    pub(crate) fn finalize_contract_failure(&self, my_gen: u64) {
        if self.is_current(my_gen) {
            let mut st = self.state.lock().unwrap();
            if *st != ConnectionState::Connected {
                *st = ConnectionState::Disconnected;
            }
        }
    }

    /// ConnAck 是否可被接受(当前代且未请求关闭):事件循环 ConnAck 分支入口守卫,
    /// 与 record_connack_client 写槽条件同一(保证「state()==Connected ⟹ client 槽非空」不变量)。
    pub(crate) fn connack_allowed(&self, my_gen: u64) -> bool {
        self.is_current(my_gen) && !self.shutdown.load(Ordering::SeqCst)
    }

    /// ConnAck 已到(连接存活)收尾:仅当前代且未请求关闭时写入 client 槽。
    /// 事件循环在置 Connected 前先写槽,保证「state()==Connected ⟹ publish()/disconnect() 可取到 client」:
    /// 契约失败(SubAck 超时)保留连接、或连接断开后自然重连成功,槽位均与状态一致,无需 disconnect+connect 自愈。
    pub(crate) fn record_connack_client(&self, my_gen: u64, client: AsyncClient) {
        if self.connack_allowed(my_gen) {
            *self.client.lock().unwrap() = Some(client);
        }
    }
}

/// 选发布 QoS:broker-only 恢复会话(session_present=true)用 QoS0(rumqttc 会拒绝 QoS1 publish),
/// 否则用 QoS1(至少一次)。
pub(crate) fn publish_options(session_present: bool) -> PublishOptions {
    if session_present { PublishOptions::at_most_once() } else { PublishOptions::at_least_once() }
}

// ── RumqttBackend:实现 MqttBackend(方法体自原 impl MqttClient 迁入)──

pub struct RumqttBackend {
    pub(crate) inner: Arc<Inner>,
}

impl RumqttBackend {
    pub fn new(cfg: MqttConfig) -> Self {
        Self { inner: Arc::new(Inner::new(cfg)) }
    }
}

impl MqttBackend for RumqttBackend {
    /// 注册/替换宿主监听器(可多次调用)。
    fn set_listener(&self, l: Arc<dyn MqttEventListener>) {
        *self.inner.listener.lock().unwrap() = Some(l);
    }

    /// ConnAck + 真 SubAck(wait_completion_async)均确认后返回 Ok。
    /// 幂等:事件循环已运行时,仅按当前状态返回(Connected→Ok,否则 Err)。
    /// 注意:SubAck 超时(契约未确认)时返回 Err,但连接可能已存活(state==Connected);
    /// 后续幂等 connect() 按状态返回 Ok。
    async fn connect(&self) -> Result<(), MqttError> {
        // 幂等:事件循环已启动 → 按当前状态返回(后台自动重连;SUBACK 契约仅首次)
        if self.inner.spawned.load(Ordering::SeqCst) {
            return if *self.inner.state.lock().unwrap() == ConnectionState::Connected {
                Ok(())
            } else {
                Err(MqttError::Connect)
            };
        }
        self.inner.spawned.store(true, Ordering::SeqCst);
        self.inner.shutdown.store(false, Ordering::SeqCst);
        // 代次:每次 connect 递增;事件循环与契约收尾均持有 my_gen,只有仍为最新代才允许写终态
        let my_gen = self.inner.loop_gen.fetch_add(1, Ordering::SeqCst) + 1;
        *self.inner.state.lock().unwrap() = ConnectionState::Connecting;

        let cfg = self.inner.cfg.clone();
        let client_id = make_client_id(&cfg);
        let mut opts = MqttOptions::new(client_id, Broker::tcp(cfg.host.clone(), cfg.port));
        opts.set_keep_alive(cfg.keep_alive); // u16 秒(源码签名)
        opts.set_session_mode(if cfg.clean_session {
            SessionMode::Clean
        } else {
            SessionMode::Persistent
        });
        // 允许 broker 会话恢复(AllowBrokerOnly):无本地 SessionStore;稳定 ClientID + broker 队列优先
        // (CLI 离线恢复语义)。代价:恢复模式下 rumqttc 拒绝需 client packet-id 的出站请求(含 SUBSCRIBE);
        // 规避:session_present=true 时跳过重订阅与 SubAck 契约(订阅已在 broker 侧保留,见 ConnAck/契约分支);
        // publish 为 QoS0(无 client packet-id),不受影响。
        opts.set_broker_session_resume_policy(BrokerSessionResumePolicy::AllowBrokerOnly);
        // ⚠️ 认证:username = token;绝不设置 password(mochi 拒绝空 password flag)
        opts.set_username(cfg.token.clone());

        let (client, mut eventloop) = AsyncClientBuilder::new(opts).build();
        let (connack_tx, connack_rx) = tokio::sync::oneshot::channel::<bool>();
        let mut connack_tx = Some(connack_tx);

        let topic = cfg.subscribe_topic.clone();
        let sub_client = client.clone();
        let inner = self.inner.clone(); // 任务内经 Arc<Inner> 访问共享状态(等价于克隆句柄)

        // ── 事件循环任务(常驻,自动重连;重连后自动重订阅[入队,不等待 SubAck])──
        runtime().spawn(async move {
            let mut attempt: u32 = 0;
            loop {
                if inner.shutdown.load(Ordering::SeqCst) {
                    break;
                }
                match eventloop.poll().await {
                    Ok(Event::Incoming(Packet::ConnAck(connack))) => {
                        // 守卫(final 审查):旧代(新 connect 已启动)或已请求关闭(disconnect 置位)的
                        // 迟到 ConnAck 不得置 Connected/写 client 槽(否则违反「state()==Connected ⟹
                        // client 槽非空」不变量)→ 退出循环(stale 必伴随 shutdown;正常 disconnect 收尾
                        // 仍由 finalize_loop_exit 写 Disconnected,行为不变)
                        if !inner.connack_allowed(my_gen) {
                            break;
                        }
                        // round2:ConnAck 已到(连接存活)→ 先写 client 槽再置 Connected(当前代且未请求关闭):
                        // 契约失败(SubAck 超时)保留连接、或断开后自然重连成功,槽位均与状态一致
                        // (state()==Connected ⟹ publish()/disconnect() 可取到 client,无需 disconnect+connect 自愈)
                        inner.record_connack_client(my_gen, sub_client.clone());
                        inner.session_present.store(connack.session_present, Ordering::SeqCst);
                        *inner.state.lock().unwrap() = ConnectionState::Connected;
                        let l = inner.listener.lock().unwrap().clone(); // 锁外回调(防重入死锁)
                        if let Some(l) = l {
                            l.on_connection_state(ConnectionState::Connected);
                        }
                        if let Some(tx) = connack_tx.take() {
                            let _ = tx.send(connack.session_present);
                        }
                        // 订阅入队:仅非恢复会话(session_present=false)时重订阅;AllowBrokerOnly 恢复会话
                        // 已有 broker 侧订阅,重订阅(需 client packet-id)会被 rumqttc 拒绝
                        if !connack.session_present {
                            if let Err(e) = sub_client.subscribe(topic.clone(), QoS::AtLeastOnce).await {
                                eprintln!("[mqtt] subscribe enqueue failed: {e}");
                            }
                        }
                        attempt = 0;
                    }
                    Ok(Event::Incoming(Packet::Publish(p))) => {
                        let raw_payload = String::from_utf8_lossy(&p.payload).into_owned();
                        let t = String::from_utf8_lossy(&p.topic).into_owned();
                        let m = parse_payload(&p.payload); // 已含 decode + unfold(Task 3/4)
                        let l = inner.listener.lock().unwrap().clone();
                        if let Some(l) = l {
                            l.on_message(t, m, raw_payload); // 同步分发;宿主实现须轻量(仅投递),防阻塞事件循环
                        }
                    }
                    Ok(_) => {}
                    Err(e) => {
                        if inner.shutdown.load(Ordering::SeqCst) {
                            break;
                        }
                        if !inner.is_current(my_gen) { break; }   // 旧代(已发生 force_reconnect)退出,不覆写新代状态
                        eprintln!("[mqtt] eventloop error: {e}");
                        attempt = attempt.saturating_add(1);
                        let st = ConnectionState::Reconnecting { attempt };
                        *inner.state.lock().unwrap() = st;
                        let l = inner.listener.lock().unwrap().clone();
                        if let Some(l) = l {
                            l.on_connection_state(st);
                        }
                        // 退避:1,2,4,8,16,30,30…(attempt 自增后 1u64<<min(5),上限 30s)+ 0..500ms 抖动
                        let base = (1u64 << attempt.min(5)).min(30);
                        let jitter = std::time::SystemTime::now()
                            .duration_since(std::time::UNIX_EPOCH)
                            .expect("clock")
                            .subsec_nanos() as u64
                            % 500; // 0..500ms 抖动
                        tokio::time::sleep(Duration::from_millis(base * 1000 + jitter)).await;
                    }
                }
            }
            // 退出收尾:仅最新代才允许写 Disconnected(防旧循环在退避睡眠醒来后覆写新连接状态)
            inner.finalize_loop_exit(my_gen);
        });

        // ── 契约任务:等待 ConnAck → subscribe_tracked → 等真 SubAck(在 runtime 上执行)──
        let sub_topic = cfg.subscribe_topic.clone();
        let sub_client2 = client.clone();
        let ok = runtime()
            .handle()
            .spawn(async move {
                tokio::time::timeout(Duration::from_secs(5), async move {
                    match connack_rx.await {
                        // 会话恢复(session_present=true):订阅已在 broker 侧保留,契约直接通过——
                        // 跳过 subscribe_tracked(恢复模式下 rumqttc 拒绝需 client packet-id 的请求)
                        Ok(true) => true,
                        // 全新会话(session_present=false):走原 subscribe_tracked 真 SubAck 契约
                        Ok(false) => {
                            match sub_client2.subscribe_tracked(sub_topic, QoS::AtLeastOnce).await {
                                Ok(notice) => notice.wait_completion_async().await.is_ok(),
                                Err(_) => false,
                            }
                        }
                        // ConnAck 未到(oneshot 关闭)
                        Err(_) => false,
                    }
                })
                .await
            })
            .await
            .ok()
            .and_then(|r| r.ok())
            .unwrap_or(false);

        if ok {
            *self.inner.client.lock().unwrap() = Some(client);
            Ok(())
        } else {
            // 契约(ConnAck+SubAck)超时失败:仅当仍是最新一代且连接并未存活(未达 Connected)时才回退为
            // Disconnected;若 ConnAck 已到达(事件循环已置 Connected),连接实际存活,保留循环现状
            // (循环按自身状态机继续),本次 connect() 返回 Err;事件循环仍在后台自动重连(后续 connect 按状态返回)。
            self.inner.finalize_contract_failure(my_gen);
            Err(MqttError::Connect)
        }
    }

    /// 断开:置 shutdown 停止事件循环,清理连接;允许再次 connect 全新启动。
    ///
    /// 尽力而为:rumqttc `AsyncClient::disconnect()` 仅把 DISCONNECT 请求投递到有界 flume 请求通道
    /// (默认容量 10;源码 `send_request_async` → `send_async`),并不等待 DISCONNECT 完成/ack。
    /// 事件循环未消费(卡网络 IO/退避睡眠/僵尸 socket)或通道已满时,该 `send_async` 会**无超时等待**,
    /// 使已连接状态再次 connect(FFI `old.disconnect().await`)永久挂起(真机复现:二次点 CONNECT 卡「连接中…」)。
    /// 故将 rumqttc 断开一步包 3s 超时并忽略结果;等待/超时在进程级 runtime 内执行,调用方
    /// (Kotlin/uniffi 线程)无需 tokio 上下文(同 probe_alive 模式)。状态清理
    /// (shutdown/取槽/置 Disconnected/spawned=false)不受超时影响,必然执行。
    async fn disconnect(&self) -> Result<(), MqttError> {
        self.inner.shutdown.store(true, Ordering::SeqCst);
        let client = self.inner.client.lock().unwrap().take(); // 先取出,释放锁后再 await(防锁跨 await)
        if let Some(c) = client {
            // 尽力而为:3s 内完成 rumqttc 断开请求入队;超时忽略,不因超时抛错/跳过状态清理。
            let _ = runtime()
                .handle()
                .spawn(async move {
                    tokio::time::timeout(DISCONNECT_TIMEOUT, c.disconnect()).await
                })
                .await;
        }
        *self.inner.state.lock().unwrap() = ConnectionState::Disconnected;
        self.inner.spawned.store(false, Ordering::SeqCst); // 允许再次 connect 全新启动
        Ok(())
    }

    /// 发布原始载荷:取槽内 client,QoS 按会话恢复状态选择(见 publish_options)。
    async fn publish(&self, topic: &str, payload: Vec<u8>) -> Result<(), MqttError> {
        let c = self.inner.client.lock().unwrap().clone().ok_or(MqttError::NotConnected)?;
        let opts = publish_options(self.inner.session_present.load(Ordering::SeqCst));
        c.publish(topic, payload, opts).await.map_err(|_| MqttError::Publish)
    }

    fn state(&self) -> ConnectionState {
        *self.inner.state.lock().unwrap()
    }

    /// 本次连接是否 broker-only 恢复会话(ConnAck.session_present=true)。
    fn session_resumed(&self) -> bool {
        self.inner.session_present.load(Ordering::SeqCst)
    }

    /// 探活:向 $notice/ping 发 QoS1 并等 PUBACK,超时返回 false(僵尸/假活)。
    /// broker-only 恢复会话(QoS1 publish 被 rumqttc 拒绝)时跳过,返回 true(连接刚被 ConnAck 确认存活)。
    ///
    /// 探活 IO(发布 + 等 PUBACK + 超时)整段在进程级 runtime 的 spawn 任务内执行,
    /// 调用方线程无需处于 tokio 上下文——Android/Kotlin 外部线程(uniffi 0.31 async)亦可
    /// 安全调用,不会因 `tokio::time::timeout` 构造期 `Handle::current()` 无运行时上下文而 panic。
    async fn probe_alive(&self) -> bool {
        let Some(client) = self.inner.client.lock().unwrap().clone() else { return false; };
        if *self.inner.state.lock().unwrap() != ConnectionState::Connected { return false; }
        if self.inner.session_present.load(Ordering::SeqCst) { return true; }
        runtime()
            .handle()
            .spawn(async move {
                let notice = match client.publish_tracked(PROBE_TOPIC, b"\0".to_vec(), PublishOptions::at_least_once()).await {
                    Ok(n) => n,
                    Err(_) => return false,
                };
                matches!(
                    tokio::time::timeout(PROBE_TIMEOUT, notice.wait_completion_async()).await,
                    Ok(Ok(()))
                )
            })
            .await
            .unwrap_or(false)
    }

    /// 强制重建连接:断开旧事件循环并全新 connect(递增 loop_gen,旧代收尾不覆写新代)。
    async fn force_reconnect(&self) -> Result<(), MqttError> {
        let _ = self.disconnect().await;
        self.connect().await
    }
}
