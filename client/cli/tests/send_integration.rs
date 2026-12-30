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
        token: Some("notice123".into()),
        token_file: None,
        content: content.into(),
        title: "集成".into(),
        client: "cli-test".into(),
        topic,
        compress_min_runes: compress,
        priority: None,
        extra: Vec::new(),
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
