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
    sub.connect("127.0.0.1".into(), 9091, "notice123".into(), "notice/unit/ffi-rt".into()).await.unwrap();

    let pubc = NoticeClient::new();
    pubc.connect("127.0.0.1".into(), 9091, "notice123".into(), "notice/dummy".into()).await.unwrap();
    pubc.publish("notice/unit/ffi-rt".into(), "ffi roundtrip".into()).await.unwrap();

    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(5);
    while !l.ok.load(Ordering::SeqCst) {
        assert!(std::time::Instant::now() < deadline);
        tokio::time::sleep(std::time::Duration::from_millis(50)).await;
    }
}

/// K1 回归:重复 connect 必须先停旧实例事件循环(否则新旧两个订阅 → 重复回调)。
#[derive(Default)]
struct CountingL {
    count: std::sync::atomic::AtomicUsize,
}
impl NoticeEventListener for CountingL {
    fn on_message(&self, _topic: String, _m: NoticeMessage) {
        self.count.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
    }
    fn on_connection_state(&self, _s: notice_ffi::ConnectionState) {}
}

#[tokio::test]
async fn ffi_reconnect_stops_old_event_loop() {
    if std::net::TcpStream::connect_timeout(&"127.0.0.1:9091".parse().unwrap(),
        std::time::Duration::from_millis(300)).is_err() {
        eprintln!("SKIP: broker 未运行"); return;
    }
    let sub = NoticeClient::new();
    let l = Arc::new(CountingL::default());
    let _bag = attach_listener(&sub, l.clone());
    sub.connect("127.0.0.1".into(), 9091, "notice123".into(), "notice/unit/ffi-rc".into()).await.unwrap();
    // 重复 connect(同配置):旧实例事件循环应被停止
    sub.connect("127.0.0.1".into(), 9091, "notice123".into(), "notice/unit/ffi-rc".into()).await.unwrap();

    let pubc = NoticeClient::new();
    pubc.connect("127.0.0.1".into(), 9091, "notice123".into(), "notice/dummy".into()).await.unwrap();
    pubc.publish("notice/unit/ffi-rc".into(), "reconnect check".into()).await.unwrap();

    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(5);
    while l.count.load(std::sync::atomic::Ordering::SeqCst) == 0 {
        assert!(std::time::Instant::now() < deadline);
        tokio::time::sleep(std::time::Duration::from_millis(50)).await;
    }
    // 再等一小段:若旧循环未停会收到第 2 条(旧订阅仍在)
    tokio::time::sleep(std::time::Duration::from_millis(800)).await;
    assert_eq!(l.count.load(std::sync::atomic::Ordering::SeqCst), 1,
        "重复 connect 后应只收到 1 条(旧事件循环未停止)");
}

/// Task 6:probe_alive 探活 + force_reconnect 强制重建(broker 支撑;无 broker 则跳过)。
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
