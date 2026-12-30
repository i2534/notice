#![cfg(feature = "test-tls-root")]

//! 本地 TLS/WSS 集成测试:需先 bash tests/tls_worldline.sh up 且本地 broker 在跑。
//! 未就绪时 SKIP(与 mqtt_integration.rs 同口径)。

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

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

/// 世界线 mqtts 端口(tls_worldline.sh 的 TLS_PORT;改端口需同时改脚本)。
const MQTTS_PORT: u16 = 8883;
/// 世界线 wss 端口(Caddy 终止 TLS 后回源 mochi 的 WS 9092;改端口需同时改脚本/Caddyfile)。
const WSS_PORT: u16 = 8443;
/// 探活超时:对齐 mqtt_integration.rs 的 broker_up() 口径。
const WORLDLINE_PROBE_TIMEOUT: Duration = Duration::from_millis(300);

/// 给定端口是否可 TCP 连接(世界线对应端点正在运行)。
fn port_up(port: u16) -> bool {
    std::net::TcpStream::connect_timeout(
        &format!("127.0.0.1:{port}").parse().unwrap(), WORLDLINE_PROBE_TIMEOUT).is_ok()
}

/// 8883 是否可连接(世界线 mqtts 正在运行)。
fn worldline_up() -> bool { port_up(MQTTS_PORT) }

/// 世界线就绪判定:证书存在 **且** mqtts 端口可连接。
/// down 按设计不删 ca.pem(证书复用),故仅凭文件存在会把「已停」误判为「就绪」,
/// 用例随后去连已无监听的 8883 而 panic(FAIL 而非 SKIP)。这里对齐
/// mqtt_integration.rs::broker_up():以 TCP 探活为准。
fn worldline_ca() -> Option<String> {
    let p = format!("{}/tests/.worldline/ca.pem", env!("CARGO_MANIFEST_DIR"));
    if std::fs::metadata(&p).is_err() || !worldline_up() {
        return None;
    }
    Some(p)
}

/// wss 世界线就绪判定:证书存在 **且** 8443(Caddy 终止 TLS)可 TCP 连接。
/// wss 用例自带就绪判定,不依赖 mqtts 的 8883 探活(世界线理论上可只起一半)。
fn wss_worldline_ca() -> Option<String> {
    let p = format!("{}/tests/.worldline/ca.pem", env!("CARGO_MANIFEST_DIR"));
    if std::fs::metadata(&p).is_err() || !port_up(WSS_PORT) {
        return None;
    }
    Some(p)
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
        port: MQTTS_PORT,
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

/// WSS 端到端:Caddy 在 8443 用世界线 CA 签发的证书终止 TLS,回源 mochi 的 WS 监听 9092。
/// 证书 SAN = DNS:localhost,IP:127.0.0.1;客户端用 "localhost" 避开 SNI 与 IP 校验差异。
/// 8443 不可达即 SKIP(自带就绪判定,照 mqtts 的 300ms TCP 探活)。
#[tokio::test]
async fn wss_connects_and_receives() {
    let Some(ca) = wss_worldline_ca() else {
        eprintln!("SKIP: wss 世界线未就绪(先跑 tests/tls_worldline.sh up,且 8443 可连接)");
        return;
    };
    std::env::set_var("NOTICE_TEST_TLS_ROOT_PEM", ca);

    let rec = Arc::new(Recorder::default());
    let client = MqttClient::new(MqttConfig {
        host: "localhost".into(), // 证书 SAN 是 localhost/127.0.0.1,用前者避开 SNI 与 IP 校验差异
        port: WSS_PORT,
        token: "notice123".into(),
        subscribe_topic: "notice/unit/wss-rt".into(),     // 唯一精确主题
        transport: MqttTransport::Wss,
        ..Default::default()
    });
    client.set_listener(rec.clone());
    // spec §6.2:WSS 首连时延留证。从 connect() 调用到收到连接成功(Connected 状态)。
    let connect_started = Instant::now();
    client.connect().await.expect("wss 连接应成功");
    let connect_returned_ms = connect_started.elapsed().as_secs_f64() * 1000.0;
    assert!(wait_connected(&rec, 10).await, "应进入 Connected");
    let connected_ms = connect_started.elapsed().as_secs_f64() * 1000.0;
    eprintln!(
        "WSS 首连时延: connect() 返回 {connect_returned_ms:.1}ms / 进入 Connected {connected_ms:.1}ms (wss://localhost:{WSS_PORT}/)"
    );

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
