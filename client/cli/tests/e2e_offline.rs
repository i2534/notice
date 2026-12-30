//! 端到端:固定 client-id → 进程被杀(崩溃)→ 离线消息 → 同 id 重连恢复(持久会话队列)。
use std::io::BufRead;
use std::process::{Child, Command as StdCommand, Stdio};
use std::sync::mpsc;
use std::time::Duration;
use assert_cmd::Command;

fn server_up() -> bool {
    ["127.0.0.1:9090", "127.0.0.1:9091"].iter().all(|a| {
        std::net::TcpStream::connect_timeout(&a.parse().unwrap(), Duration::from_millis(300)).is_ok()
    })
}

fn spawn_listen(id: &str, topic: &str) -> Child {
    let bin = assert_cmd::cargo::cargo_bin!("notice-cli");
    StdCommand::new(bin)
        .args(["listen", "--broker=127.0.0.1:9091", "--token=notice123",
               &format!("--topic={topic}"), &format!("--client-id={id}")])
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
        .expect("spawn listen")
}

fn read_line_until(child: &mut Child, needle: &str, timeout: Duration) -> String {
    let stdout = child.stdout.take().expect("stdout");
    let (tx, rx) = mpsc::channel::<String>();
    std::thread::spawn(move || {
        let mut buf = std::io::BufReader::new(stdout);
        loop {
            let mut line = String::new();
            if buf.read_line(&mut line).unwrap_or(0) == 0 { return; }
            if tx.send(line).is_err() { return; }
        }
    });
    let deadline = std::time::Instant::now() + timeout;
    loop {
        let remaining = deadline.saturating_duration_since(std::time::Instant::now());
        if remaining.is_zero() { panic!("超时未收到: {needle}"); }
        let line = rx.recv_timeout(remaining).expect("读行失败");
        if line.contains(needle) { return line; }
    }
}

/// 离线恢复端到端:A(固定 id)连接并订阅 → kill -9(异常断开,broker 保留会话)
/// → 离线期间 send 一条 → B(同 id)重启 → 恢复会话收到离线消息。
#[test]
fn offline_recovery_across_restart() {
    if !server_up() { eprintln!("SKIP: server/broker 未运行"); return; }
    let tag = format!("e2e-{}", std::process::id());
    let topic = format!("notice/unit/{tag}");
    let id = format!("{tag}-reader");

    // A:上线订阅
    let mut a = spawn_listen(&id, &topic);
    std::thread::sleep(Duration::from_millis(800)); // 订阅就绪(与既有用例同法)
    // 异常断开(等价崩溃):不优雅 disconnect,会话在 broker 保留
    a.kill().unwrap();
    let _ = a.wait();
    std::thread::sleep(Duration::from_millis(1500)); // 确保 broker 认定离线

    // 离线期间发送(webhook → server → MQTT QoS1 → 排队)
    Command::cargo_bin("notice-cli").unwrap()
        .args(["send", "--token=notice123", "--content=offline-msg",
               &format!("--topic={topic}"), "--client=e2e"])
        .assert().success();

    // B:同 id 重启 → 会话恢复 → 收到排队离线消息
    let mut b = spawn_listen(&id, &topic);
    let line = read_line_until(&mut b, "offline-msg", Duration::from_secs(10));
    assert!(line.contains("offline-msg"), "应收到离线消息: {line}");
    // F2 存活断言:收到消息后 B 应保持常驻(捕获"收到即崩"——修复前契约失败会令 listen 退出)
    std::thread::sleep(Duration::from_millis(300));
    assert!(b.try_wait().expect("try_wait").is_none(),
        "B 收到离线消息后应保持运行(会话恢复契约失败会令 listen 退出)");
    let _ = b.kill();
}
