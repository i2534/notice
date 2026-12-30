//! 回归测试:FFI 层二次 connect(已连接状态再次 connect)不挂起。
//!
//! 背景(kernel re-connect fix):已连接状态再次点 CONNECT 时,FFI `NoticeClient::connect()`
//! 先对旧实例 `old.disconnect().await`;旧实现下 `MqttClient::disconnect()` 对 rumqttc
//! `AsyncClient::disconnect()` 无超时 await(有界 flume 请求通道,事件循环不消费则永久等待),
//! 导致二次 connect 永久挂起。修复:断开一步包 3s 超时(尽力而为,状态清理不受影响)。
//!
//! 本测试从**无 tokio 上下文**的普通线程驱动 `NoticeClient::connect()`(等价 Kotlin/uniffi
//! 线程内联轮询),先首次 connect,再二次 connect(内部 old.disconnect().await + 新实例 connect),
//! 断言二次 connect 在预算时间内完成。依赖本机 notice-server(broker_up 探测,未运行则 SKIP)。

use std::time::Duration;

fn broker_up(host: &str, port: u16) -> bool {
    std::net::TcpStream::connect_timeout(
        &format!("{host}:{port}").parse().unwrap(), Duration::from_millis(300)).is_ok()
}

/// 极简 block_on:no-op waker + 1ms 轮询间隔,墙钟预算 20s。
/// 无 tokio 上下文,模拟 Kotlin/uniffi 线程对 FFI future 的内联轮询。
fn drive<F: std::future::Future>(fut: F) -> F::Output {
    use std::task::{Context, Poll, RawWaker, RawWakerVTable, Waker};
    fn noop(_: *const ()) {}
    fn noop_clone(_: *const ()) -> RawWaker {
        RawWaker::new(std::ptr::null(), &RawWakerVTable::new(noop_clone, noop, noop, noop))
    }
    let waker = unsafe { Waker::from_raw(RawWaker::new(std::ptr::null(), &RawWakerVTable::new(noop_clone, noop, noop, noop))) };
    let mut cx = Context::from_waker(&waker);
    let mut fut = Box::pin(fut);
    let deadline = std::time::Instant::now() + Duration::from_secs(20);
    loop {
        if let Poll::Ready(v) = fut.as_mut().poll(&mut cx) {
            return v;
        }
        assert!(std::time::Instant::now() < deadline, "future 20s 内未完成(挂起)");
        std::thread::sleep(Duration::from_millis(1));
    }
}

#[test]
fn second_connect_from_plain_thread_completes() {
    let port: u16 = std::env::var("NOTICE_TEST_PORT").ok().and_then(|p| p.parse().ok()).unwrap_or(9091);
    if !broker_up("127.0.0.1", port) {
        eprintln!("SKIP: broker 未运行(127.0.0.1:{port})");
        return;
    }
    let nc = notice_ffi::NoticeClient::new();
    // 首次 connect(等价 App 启动自动连接)
    drive(nc.connect("127.0.0.1".into(), port, "notice123".into(), "notice/unit/ffi-repro".into()))
        .expect("首次 connect");
    assert_eq!(notice_ffi::ConnectionState::from(notice_mqtt::ConnectionState::Connected),
        nc.state(), "首次 connect 后应为 Connected");

    // 二次 connect(等价已连接状态再次点 CONNECT;修复前此处挂起:old.disconnect().await 无超时)
    drive(nc.connect("127.0.0.1".into(), port, "notice123".into(), "notice/unit/ffi-repro".into()))
        .expect("二次 connect 不应挂起/失败");
    assert_eq!(notice_ffi::ConnectionState::from(notice_mqtt::ConnectionState::Connected),
        nc.state(), "二次 connect 后应为 Connected");
}
