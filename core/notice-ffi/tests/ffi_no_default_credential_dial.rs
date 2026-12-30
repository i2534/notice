//! 回归测试:未配置 / connect 失败的 `NoticeClient` 不得以**默认(空)凭证**拨号。
//!
//! 缺陷(修前):`NoticeClient::new()` 预置 `MqttClient::new(MqttConfig::default())`
//! (host `127.0.0.1` / port `9091` / **token 空**);`connect()` 在
//! `mqtt.connect().await.map_err(...)?` 失败时提前返回,不执行 `*self.mqtt = mqtt`,
//! 于是 `self.mqtt` 仍是该占位实例。此后宿主保活调用 `force_reconnect()` 会把占位实例的
//! `want_connected` 置 true → 以**空 token** 连默认 `127.0.0.1:9091`,失败后持续退避重试
//! → 服务端按 IP 限流(15min,连带 webhook 被拒)。
//!
//! 观测手段:在默认端口 `127.0.0.1:9091` 放一个裸 TCP 监听作为"拨号探针"(修前能观测到连接
//! → 测试 FAIL;修后观测不到 → 测试 PASS)。**不需要真 broker**,也不依赖 9091 上有服务。
//!
//! 两条防线(本文件同时覆盖):
//! 1. **负向**:未配置(从未 connect)/ connect 失败后,都不得出现对默认端口的拨号;
//! 2. **正向**:已配置路径下,客户端**确实**向"用户配置的端口"发起拨号 —— 用临时端口
//!    (`127.0.0.1:0`)监听,证明负向断言不是因为"客户端根本不拨号"而恒真。
//!
//! 关于端口占用:早先的实现会在 `9091` 被占用时 `SKIP`(直接 return)。那等于静默 PASS ——
//! 探针没装上,负向断言便无从观测,回归失效。现在改为**显式失败**并提示先停掉占用 9091 的 broker。
//!
//! 注:两个负向用例都要独占 9091,故用进程内 Mutex 串行;`cargo test` 默认并行,不加锁会互相抢端口。

use std::io::ErrorKind;
use std::io::Result as IoResult;
use std::net::TcpListener;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread::JoinHandle;
use std::time::{Duration, Instant};

/// 串行化"独占 9091 探针"的两个用例(同一 test binary 内用例默认并行)。
/// 用 tokio 的 async-aware Mutex:guard 会跨 `await` 持有,std Mutex 会触发
/// `clippy::await_holding_lock`(CI 口径 `-D warnings`)。
static PROBE_LOCK: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

/// 裸 TCP 拨号探针:监听指定地址,只记录"是否有人来连",立刻关闭连接(不假装成 broker)。
struct DialProbe {
    seen: Arc<AtomicBool>,
    stop: Arc<AtomicBool>,
    handle: Option<JoinHandle<()>>,
}

impl DialProbe {
    /// 在 `addr` 上监听并返回探针与**实际**端口(`127.0.0.1:0` 时由内核分配,避免固定端口冲突)。
    fn bind(addr: &str) -> IoResult<(Self, u16)> {
        let listener = TcpListener::bind(addr)?;
        let port = listener.local_addr()?.port();
        listener.set_nonblocking(true)?;
        let seen = Arc::new(AtomicBool::new(false));
        let stop = Arc::new(AtomicBool::new(false));
        let (seen_t, stop_t) = (seen.clone(), stop.clone());
        let handle = std::thread::spawn(move || {
            while !stop_t.load(Ordering::SeqCst) {
                match listener.accept() {
                    Ok((conn, _)) => {
                        seen_t.store(true, Ordering::SeqCst);
                        drop(conn); // 立刻关闭:让客户端快速失败,避免探针被当成真 broker 挂住
                    }
                    Err(e) if e.kind() == ErrorKind::WouldBlock => {
                        std::thread::sleep(Duration::from_millis(1));
                    }
                    Err(_) => break,
                }
            }
        });
        Ok((DialProbe { seen, stop, handle: Some(handle) }, port))
    }

    /// 在 `127.0.0.1:9091` 监听。**端口被占用时直接 panic(而不是 SKIP)**:
    /// SKIP 会让"未配置不拨号"的负向断言因探针缺失而**静默通过**,回归形同虚设。
    fn bind_default_port() -> Self {
        match Self::bind("127.0.0.1:9091") {
            Ok((probe, _)) => probe,
            Err(e) => panic!(
                "无法在 127.0.0.1:9091 放置拨号探针({e})。\
                 请先停掉占用 9091 的 broker(例如 E2E 的 notice-server)再跑本测试 —— \
                 否则'未配置/connect 失败不得拨号'无法被观测,测试会变成无效 PASS。"
            ),
        }
    }

    /// 在 `budget` 内等待拨号;一旦观测到立即返回 `true`。
    fn saw_dial(&self, budget: Duration) -> bool {
        let deadline = Instant::now() + budget;
        while Instant::now() < deadline {
            if self.seen.load(Ordering::SeqCst) {
                return true;
            }
            std::thread::sleep(Duration::from_millis(5));
        }
        self.seen.load(Ordering::SeqCst)
    }
}

impl Drop for DialProbe {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::SeqCst);
        if let Some(h) = self.handle.take() {
            let _ = h.join();
        }
    }
}

/// 取一个"没人监听"的本机端口(绑定后立即释放 → connect 立即被拒,不会挂到超时)。
fn closed_port() -> u16 {
    let l = TcpListener::bind("127.0.0.1:0").expect("bind ephemeral port");
    let p = l.local_addr().expect("local_addr").port();
    drop(l);
    p
}

/// 未配置(从未 connect)的客户端不得产生任何拨号,且 `force_reconnect` 应直接返回 `NotConnected`。
#[tokio::test]
async fn unconfigured_client_never_dials_default_port() {
    let _guard = PROBE_LOCK.lock().await;
    let probe = DialProbe::bind_default_port();

    let c = notice_ffi::NoticeClient::new();
    assert!(
        matches!(c.state(), notice_ffi::ConnectionState::Disconnected),
        "未配置的客户端 state 应为 Disconnected"
    );
    assert!(!c.probe_alive().await, "未配置的客户端探活应为 false");

    let err = c
        .force_reconnect()
        .await
        .expect_err("未配置时 force_reconnect 应返回 Err(不得拨号)");
    assert!(
        matches!(err, notice_ffi::NoticeError::NotConnected),
        "未配置时 force_reconnect 应返回 NotConnected,实际: {err}"
    );

    assert!(
        !probe.saw_dial(Duration::from_millis(800)),
        "未配置(从未 connect)的 NoticeClient 产生了拨号 —— 修前占位实例会连默认 127.0.0.1:9091(空 token)"
    );
}

/// `connect()` 失败后,`force_reconnect()` 不得回落到默认配置 —— 必须仍用用户真实配置拨号。
#[tokio::test]
async fn connect_failure_must_not_fall_back_to_default_credentials() {
    let _guard = PROBE_LOCK.lock().await;
    let probe = DialProbe::bind_default_port();

    let c = notice_ffi::NoticeClient::new();
    let dead = closed_port();
    let r = c
        .connect(
            "127.0.0.1".into(),
            dead,
            "user-real-token".into(),
            "notice/unit/no-default-dial".into(),
        )
        .await;
    assert!(r.is_err(), "连不通的端口应返回 Err");

    // 复刻保活路径:先看状态,再 force_reconnect
    assert!(
        matches!(
            c.state(),
            notice_ffi::ConnectionState::Disconnected | notice_ffi::ConnectionState::Reconnecting
        ),
        "connect 失败后 state 应为 Disconnected/Reconnecting"
    );
    let _ = c.force_reconnect().await;

    assert!(
        !probe.saw_dial(Duration::from_millis(800)),
        "connect 失败后 force_reconnect 回落到默认 127.0.0.1:9091 空凭证 —— 应只用用户真实配置(host/port/token)"
    );
}

/// **正向**断言:已配置的客户端必须真的向"用户配置的端口"拨号。
/// 没有这条,上面的负向断言可能因为"客户端压根不拨号"而恒真。
///
/// 用临时端口(`127.0.0.1:0`)做监听:既避免与固定端口上的真 broker 冲突,也避免占用 9091。
#[tokio::test]
async fn configured_client_dials_user_configured_port() {
    let (probe, port) = DialProbe::bind("127.0.0.1:0").expect("bind ephemeral dial probe");
    assert_ne!(port, 0, "临时端口应为内核分配的非 0 端口");

    let c = notice_ffi::NoticeClient::new();
    // 探针接受连接后立刻关闭(不是真 broker),故 connect 结果必然是 Err;
    // 这里只关心"是否在用户配置的端口上发起过拨号",并用 timeout 兜住可能的内部重试等待。
    let _ = tokio::time::timeout(
        Duration::from_secs(10),
        c.connect(
            "127.0.0.1".into(),
            port,
            "user-real-token".into(),
            "notice/unit/positive-dial".into(),
        ),
    )
    .await;

    assert!(
        probe.saw_dial(Duration::from_secs(2)),
        "已配置的客户端必须在用户配置的端口 {port} 上发起拨号(探针未观测到任何连接)"
    );
}
