use std::sync::Arc;
use std::time::Duration;
use notice_mqtt::{MqttClient, MqttConfig, ConnectionState, MqttEventListener, MqttTransport};
use notice_protocol::model::NoticeMessage;

#[derive(Default)]
struct RecordingListener {
    messages: std::sync::Mutex<Vec<(String, String)>>,
    connected: std::sync::atomic::AtomicBool,
}
impl MqttEventListener for RecordingListener {
    fn on_message(&self, topic: String, m: NoticeMessage, _raw_payload: String) {
        self.messages.lock().unwrap().push((topic, m.content));
    }
    fn on_connection_state(&self, s: ConnectionState) {
        if s == ConnectionState::Connected {
            self.connected.store(true, std::sync::atomic::Ordering::SeqCst);
        }
    }
}

/// broker 地址(env 可覆盖;默认本地 mochi notice-server)
/// NOTICE_TEST_BROKER 形如 `tcp://127.0.0.1:9091`(可选 scheme,缺省时按裸 host:port 处理)。
fn broker() -> (String, u16) {
    let url = std::env::var("NOTICE_TEST_BROKER").unwrap_or_else(|_| "127.0.0.1:9091".into());
    let host_port = url.strip_prefix("tcp://").unwrap_or(&url); // 剥离可选 scheme 再解析 host:port
    let (h, p) = host_port.rsplit_once(':').expect("broker url host:port");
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
        subscribe_topic: "notice/unit/mqtt-rt".into(), ..Default::default()
    }); // 唯一精确主题:避免与其他集成测试共用 notice/# 造成交叉收包
    let listener = Arc::new(RecordingListener::default());
    sub.set_listener(listener.clone());
    sub.connect().await.expect("sub connect");   // ConnAck + SUBACK 契约

    let pub_client = MqttClient::new(MqttConfig {
        host: host.clone(), port, token: "notice123".into(),
        subscribe_topic: "notice/dummy".into(), ..Default::default()
    }); // 显式带 token(认证 username=notice123,勿用 default 空 token)
    pub_client.connect().await.expect("pub connect");
    pub_client.publish("notice/unit/mqtt-rt", "unit-test-message".into()).await.expect("publish");

    let deadline = std::time::Instant::now() + Duration::from_secs(5);
    while listener.messages.lock().unwrap().is_empty() {
        assert!(std::time::Instant::now() < deadline, "未收到消息");
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
    let (topic, content) = listener.messages.lock().unwrap()[0].clone();
    assert_eq!(topic, "notice/unit/mqtt-rt");
    assert_eq!(content, "unit-test-message");
}

#[derive(Default)]
struct StateRecorder {
    states: std::sync::Mutex<Vec<ConnectionState>>,
}
impl MqttEventListener for StateRecorder {
    fn on_message(&self, _topic: String, _m: NoticeMessage, _raw_payload: String) {}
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

/// publish QoS 回读:全新会话(session_present=false)发布走 QoS1,长内容触发 gzip+base64,
/// 订阅端应能解码回读原文。轮询 deadline 而非固定 sleep(慢环境不 flaky)。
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

/// 恢复会话降 QoS0 端到端:固定 client-id + 持久会话(clean_session=false)首连订阅后
/// 断开,同 id 重连触发 broker-only 会话恢复(session_present=true,内核跳过重订阅);
/// 恢复会话下 publish 自动降 QoS0,消息不丢失、独立订阅端可回读。
/// 若 broker 不支持会话恢复(session_present=false),本用例走全新会话(QoS1)仍应通过
/// (订阅被重建),仅不覆盖 QoS0 路径——用 session_resumed() 显式断言以确证恢复会话分支。
#[tokio::test]
async fn publish_qos0_on_resumed_session_is_received() {
    let (host, port) = broker();
    if !broker_up(&host, port) { eprintln!("SKIP: broker 未运行"); return; }
    let tag = format!("resume-{}", std::process::id());
    let topic = format!("notice/unit/{tag}");
    let client_id = format!("{tag}-r");
    // 订阅端 A:固定 client-id + clean_session=false(持久会话)
    let a = MqttClient::new(MqttConfig { host: host.clone(), port, token: "notice123".into(),
        subscribe_topic: topic.clone(), client_id: Some(client_id.clone()), ..Default::default() });
    let la = Arc::new(RecordingListener::default());
    a.set_listener(la.clone());
    a.connect().await.expect("A 首连"); // 全新会话:ConnAck+SubAck 契约
    assert!(!a.session_resumed(), "首连应为全新会话(session_present=false)");
    // 独立订阅端 B:验证 A 首连订阅可用 + 恢复会话下 A 的 QoS0 发布可回读
    let b = MqttClient::new(MqttConfig { host: host.clone(), port, token: "notice123".into(),
        subscribe_topic: topic.clone(), ..Default::default() });
    let lb = Arc::new(RecordingListener::default());
    b.set_listener(lb.clone());
    b.connect().await.expect("B 连接");
    // 首连(全新会话):B 发布 → A 应可回读(订阅生效)
    let deadline = std::time::Instant::now() + Duration::from_secs(5);
    let mut got = false;
    while std::time::Instant::now() < deadline {
        if la.messages.lock().unwrap().iter().any(|(_t, c)| c == "resume-qos0") { got = true; break; }
        b.publish(&topic, "resume-qos0".into()).await.expect("B 首连发布");
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
    assert!(got, "首连(全新会话)订阅应可回读");
    // 断开 → 同 id 重连 → broker 恢复会话
    a.disconnect().await.expect("A 断开");
    a.connect().await.expect("A 重连");
    if !a.session_resumed() {
        eprintln!("SKIP: broker 未返回恢复会话(session_present=false),本用例仅验证全新会话 QoS1 路径");
        return;
    }
    // 恢复会话下 A publish(内核降 QoS0):不丢失、独立订阅端 B 可回读
    let deadline = std::time::Instant::now() + Duration::from_secs(5);
    let mut got = false;
    while std::time::Instant::now() < deadline {
        if lb.messages.lock().unwrap().iter().any(|(_t, c)| c == "resumed-publish") { got = true; break; }
        a.publish(&topic, "resumed-publish".into()).await.expect("恢复会话发布");
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
    assert!(got, "恢复会话(session_present=true)下 publish 降 QoS0 应不丢失、可回读");
    a.disconnect().await.ok();
    b.disconnect().await.ok();
}

/// 僵尸/断开连接下 probe 返回 false:连上后断开,`probe_alive()` 应返回 false。
/// 实现方式:`disconnect()` 会清空 client 槽并把 state 置 Disconnected,探活首个守卫
/// (槽空 / state != Connected)即短路返回 false,不依赖 broker 侧探测。断开前先断言
/// probe 为 true,以确证「连接存活 → 断开 → 假活」的状态翻转。
#[tokio::test]
async fn probe_alive_false_after_disconnect() {
    let (host, port) = broker();
    if !broker_up(&host, port) { eprintln!("SKIP: broker 未运行"); return; }
    let c = MqttClient::new(MqttConfig { host, port, token: "notice123".into(),
        subscribe_topic: "notice/dummy".into(), ..Default::default() });
    c.connect().await.expect("connect");
    assert!(c.probe_alive().await, "连接存活时 probe 应为真");
    c.disconnect().await.expect("disconnect");
    assert_eq!(c.state(), ConnectionState::Disconnected, "断开后状态应为 Disconnected");
    assert!(!c.probe_alive().await, "断开(僵尸/非 Connected)后 probe 应为假");
}

/// I-1 修复的集成级回归:真实连接 + 无 tokio 上下文线程调用 probe_alive。
/// 连上 broker 后,在 `std::thread`(非 tokio 线程)上手动 poll 驱动 `probe_alive()`;
/// 修复前 `tokio::time::timeout` 在调用方线程构造会 `Handle::current()` panic
/// (Android/uniffi 外部线程场景),修复后整段探活 IO 在进程级 runtime 任务内执行,返回 true。
#[tokio::test]
async fn probe_alive_connected_true_from_non_tokio_thread() {
    let (host, port) = broker();
    if !broker_up(&host, port) { eprintln!("SKIP: broker 未运行"); return; }
    let c = MqttClient::new(MqttConfig { host, port, token: "notice123".into(),
        subscribe_topic: "notice/dummy".into(), ..Default::default() });
    c.connect().await.expect("connect");
    let alive = std::thread::spawn(move || {
        use std::future::Future;
        use std::task::{Context, Poll, RawWaker, RawWakerVTable, Waker};
        fn noop_raw_waker() -> RawWaker {
            fn noop(_: *const ()) {}
            fn clone(_: *const ()) -> RawWaker { noop_raw_waker() }
            RawWaker::new(std::ptr::null(), &RawWakerVTable::new(clone, noop, noop, noop))
        }
        let waker = unsafe { Waker::from_raw(noop_raw_waker()) };
        let mut cx = Context::from_waker(&waker);
        let mut fut = Box::pin(c.probe_alive());
        for _ in 0..100_000 {
            match fut.as_mut().poll(&mut cx) {
                Poll::Ready(v) => return v,
                Poll::Pending => std::thread::yield_now(),
            }
        }
        panic!("手动 poll 未在预期轮询次数内完成");
    })
    .join()
    .expect("probe_alive 不应在无 tokio 上下文的线程上 panic");
    assert!(alive, "真实连接 + 非 tokio 线程 probe 应为真");
}

// 本用例验证 `MqttConfig.transport` 的分派,只有默认后端 backend-rustmqtt 实现该分派;
// backend-rumqtt 按 core/README.md「忽略该字段」的约定走,故此用例不适用该后端(否则恒红,见 CI rust-kernel job)。
#[cfg(feature = "backend-rustmqtt")]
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
        // 默认 token=notice123(与其余集成测试一致):空 token 会被 broker 拒绝,
        // 会让本负例因认证失败提前变绿(假阳性),无法验证"传输分派"本身。
        token: std::env::var("NOTICE_TEST_TOKEN").unwrap_or_else(|_| "notice123".into()),
        subscribe_topic: "notice/#".into(),
        transport: notice_mqtt::MqttTransport::Tls, // 明文端口上做 TLS 握手,必失败
        ..Default::default()
    };
    let client = MqttClient::new(cfg);
    let err = client.connect().await.expect_err("明文 broker 上 TLS 握手应失败");
    assert!(matches!(err, notice_mqtt::MqttError::Connect));
}

/// 明文 WebSocket(ws://)端到端:mochi 的 WS 监听在 9092,明文 TCP 发布端在 9091。
/// 9092 未监听时 SKIP(复用本文件 broker_up 的 300ms 探活口径)。
// 同 tls_transport_against_plaintext_broker_fails:transport 分派仅默认后端实现。
#[cfg(feature = "backend-rustmqtt")]
#[tokio::test]
async fn ws_transport_connects_and_receives() {
    const WS_PORT: u16 = 9092;
    if !broker_up("127.0.0.1", WS_PORT) {
        eprintln!("SKIP: broker WS 未运行(127.0.0.1:{WS_PORT})");
        return;
    }
    let sub = MqttClient::new(MqttConfig {
        host: "127.0.0.1".into(), port: WS_PORT, token: "notice123".into(),
        subscribe_topic: "notice/unit/ws-rt".into(), transport: MqttTransport::Ws,
        ..Default::default()
    }); // 唯一精确主题:避免与其他集成测试交叉收包
    let listener = Arc::new(RecordingListener::default());
    sub.set_listener(listener.clone());
    sub.connect().await.expect("ws sub connect");

    let (host, port) = broker(); // 发布端走明文 TCP(9091)
    if !broker_up(&host, port) {
        eprintln!("SKIP: 明文 broker 未运行({host}:{port})");
        return;
    }
    let pub_client = MqttClient::new(MqttConfig {
        host: host.clone(), port, token: "notice123".into(),
        subscribe_topic: "notice/dummy".into(), ..Default::default()
    });
    pub_client.connect().await.expect("pub connect");
    pub_client.publish("notice/unit/ws-rt", "ws-unit-message".into()).await.expect("publish");

    let deadline = std::time::Instant::now() + Duration::from_secs(5);
    loop {
        let hit = listener.messages.lock().unwrap().iter()
            .find(|(t, c)| t == "notice/unit/ws-rt" && c == "ws-unit-message").cloned();
        if let Some((topic, content)) = hit {
            assert_eq!(topic, "notice/unit/ws-rt");
            assert_eq!(content, "ws-unit-message");
            let _ = sub.disconnect().await;
            let _ = pub_client.disconnect().await;
            return;
        }
        assert!(std::time::Instant::now() < deadline, "ws 客户端未收到发布的消息");
        tokio::time::sleep(Duration::from_millis(50)).await;
    }
}
