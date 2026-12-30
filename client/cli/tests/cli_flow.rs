//! 联合集成:进程级 send + listen + exec 全链路(依赖 server/broker 运行中;缺失则 SKIP)。
//!
//! 说明(与简报差异):
//! 1. listen 文本格式以 Task 5 实现为准(Ruling CLI-8)——实际输出为
//!    `[topic] title= T client=CLIENT content= CONTENT`(client 值紧跟 =,title/content 值前有空格);
//!    故 listen_text_flow 断言写 `content= text-msg`(简报同)。
//! 2. client-id 附 pid 唯一化:broker 对固定 client-id 恢复持久会话(clean_session=false),
//!    残留会话会消费测试消息;唯一 id 保证每次全新会话(真实链路验证)。
//! 3. ChildGuard:断言 panic 时也 kill 子进程,避免残留 listen 进程干扰后续运行。
use std::io::{BufRead, BufReader};
use std::process::Stdio;
use assert_cmd::Command;
use predicates::prelude::PredicateBooleanExt; // predicates 3.x:is_empty().not() 的 trait

/// 子进程守卫:Drop 时 kill,断言失败(panic)也不泄漏 listen 进程。
struct ChildGuard(std::process::Child);
impl Drop for ChildGuard {
    fn drop(&mut self) { let _ = self.0.kill(); }
}

fn server_up() -> bool {
    // 同时探测 webhook(9090)与 broker(9091),缺失则 SKIP 而非运行失败
    ["127.0.0.1:9090", "127.0.0.1:9091"].iter().all(|addr| {
        std::net::TcpStream::connect_timeout(&addr.parse().unwrap(), std::time::Duration::from_millis(300)).is_ok()
    })
}

/// 唯一 client-id:固定名 + pid,避开 broker 持久会话恢复(clean_session=false)。
fn unique_client_id(name: &str) -> String {
    format!("{name}-{}", std::process::id())
}

/// send 进程级:退出码 0 且 stdout 有返回;缺 token(--token/--token-file/NOTICE_TOKEN 皆缺)→ 退出码 1。
#[test]
fn send_cli_exit_codes() {
    // token 不再是 clap 必填(--token > --token-file > NOTICE_TOKEN 统一解析),
    // 缺失时由 send::run 拒绝(退出码 1),不再依赖 server,先执行
    Command::cargo_bin("notice-cli").unwrap()
        .args(["send", "--content=no-token"])
        .assert().code(1);
    if !server_up() { eprintln!("SKIP: server 未运行"); return; }
    Command::cargo_bin("notice-cli").unwrap()
        .args(["send", "--token=notice123", "--content=flow-check", "--title=flow"])
        .assert().success().stdout(predicates::str::is_empty().not());
}

/// listen --json:启动 → send 一条 → stdout 读到 JSON 行断言 → kill。
#[test]
fn listen_json_flow() {
    if !server_up() { eprintln!("SKIP: server 未运行"); return; }
    let bin = assert_cmd::cargo::cargo_bin!("notice-cli");
    let mut child = ChildGuard(std::process::Command::new(bin)
        .args(["listen", "--broker=127.0.0.1:9091", "--token=notice123",
               "--topic=notice/unit/flow", "--client-id", &unique_client_id("flow-reader"), "--json"])
        .stdout(Stdio::piped()).stderr(Stdio::null()).spawn().unwrap());
    let stdout = child.0.stdout.take().unwrap();
    // 订阅就绪等待(与 exec 用例一致):避免 SUBACK 前 send 丢消息
    std::thread::sleep(std::time::Duration::from_millis(800));
    Command::cargo_bin("notice-cli").unwrap()
        .args(["send", "--token=notice123", "--content=flow-msg", "--topic=notice/unit/flow", "--client=flow-test", "--title=flow"])
        .assert().success();
    // 读线程 + 5s 超时(避免无消息时阻塞死锁)
    let (tx, rx) = std::sync::mpsc::channel::<String>();
    std::thread::spawn(move || {
        let mut line = String::new();
        let mut reader = BufReader::new(stdout);
        let _ = reader.read_line(&mut line);
        let _ = tx.send(line);
    });
    let line = rx.recv_timeout(std::time::Duration::from_secs(5)).expect("未读到消息(5s 超时)");
    let v: serde_json::Value = serde_json::from_str(line.trim()).expect("应输出 JSON 行");
    assert_eq!(v["topic"], "notice/unit/flow");
    assert_eq!(v["content"], "flow-msg");
    assert_eq!(v["title"], "flow");
    let _ = child.0.kill();
}

/// listen 文本模式:stdout 含 [topic] 与 content(非 --json 行)。
/// 实际格式:[topic] title= T client=CLIENT content= CONTENT(Ruling CLI-8,Task 5 实现)。
#[test]
fn listen_text_flow() {
    if !server_up() { eprintln!("SKIP: server 未运行"); return; }
    let bin = assert_cmd::cargo::cargo_bin!("notice-cli");
    let mut child = ChildGuard(std::process::Command::new(bin)
        .args(["listen", "--broker=127.0.0.1:9091", "--token=notice123",
               "--topic=notice/unit/text", "--client-id", &unique_client_id("text-reader")])
        .stdout(Stdio::piped()).stderr(Stdio::null()).spawn().unwrap());
    let stdout = child.0.stdout.take().unwrap();
    std::thread::sleep(std::time::Duration::from_millis(800));
    Command::cargo_bin("notice-cli").unwrap()
        .args(["send", "--token=notice123", "--content=text-msg", "--topic=notice/unit/text", "--title=文本"])
        .assert().success();
    let (tx, rx) = std::sync::mpsc::channel::<String>();
    std::thread::spawn(move || {
        let mut line = String::new();
        let mut reader = BufReader::new(stdout);
        let _ = reader.read_line(&mut line);
        let _ = tx.send(line);
    });
    let line = rx.recv_timeout(std::time::Duration::from_secs(5)).expect("未读到消息(5s 超时)");
    assert!(line.contains("[notice/unit/text]"), "实际: {line}");
    assert!(line.contains("content= text-msg"), "实际: {line}");
    let _ = child.0.kill();
}

/// listen --exec:临时脚本捕获环境变量与 stdin,断言后 kill。
/// 依赖 /bin/sh(POSIX);Windows 直接跳过(见函数首行守卫)。
#[test]
fn listen_exec_flow() {
    if cfg!(windows) { eprintln!("SKIP: 依赖 /bin/sh(POSIX)"); return; }
    if !server_up() { eprintln!("SKIP: server 未运行"); return; }
    let dir = std::env::temp_dir().join(format!("notice-exec-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let out = dir.join("out.txt");
    let stdin_txt = dir.join("stdin.txt");
    let script = dir.join("handler.sh");
    std::fs::write(&script, format!(
        "#!/bin/sh\necho \"$NOTICE_TOPIC|$NOTICE_CONTENT\" > {}\ncat > {}\n",
        out.display(), stdin_txt.display())).unwrap();
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&script, std::fs::Permissions::from_mode(0o755)).unwrap();
    }
    let bin = assert_cmd::cargo::cargo_bin!("notice-cli");
    let mut child = ChildGuard(std::process::Command::new(bin)
        .args(["listen", "--broker=127.0.0.1:9091", "--token=notice123",
               "--topic=notice/unit/exec", "--client-id", &unique_client_id("exec-reader"),
               "--exec", script.to_str().unwrap()])
        .stdout(Stdio::null()).stderr(Stdio::null()).spawn().unwrap());
    std::thread::sleep(std::time::Duration::from_millis(500));
    Command::cargo_bin("notice-cli").unwrap()
        .args(["send", "--token=notice123", "--content=exec-msg", "--topic=notice/unit/exec"])
        .assert().success();
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(5);
    while !out.exists() {
        assert!(std::time::Instant::now() < deadline, "exec 未触发");
        std::thread::sleep(std::time::Duration::from_millis(50));
    }
    let content = std::fs::read_to_string(&out).unwrap();
    assert!(content.contains("notice/unit/exec|exec-msg"), "实际: {content}");
    // cat > stdin.txt 与 out.txt 写入存在竞态:轮询等待 stdin.txt 非空
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(5);
    let stdin_read = loop {
        if let Ok(s) = std::fs::read_to_string(&stdin_txt) {
            if !s.trim().is_empty() { break s; }
        }
        assert!(std::time::Instant::now() < deadline, "stdin.txt 未写入(5s 超时)");
        std::thread::sleep(std::time::Duration::from_millis(50));
    };
    assert!(stdin_read.contains("exec-msg"), "stdin 应为原始 payload(JSON 文本,含 content): {stdin_read}");
    let _ = child.0.kill();
    let _ = std::fs::remove_dir_all(&dir);
}
