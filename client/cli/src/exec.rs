//! --exec 命令执行器:拆词(引号/转义)→ 环境变量 → stdin 归一化 JSON;不经 shell。
use std::time::Duration;

use notice_protocol::model::NoticeMessage;

/// 拆词:支持单/双引号与反斜杠转义(与开源 parseCommand 语义一致)。
pub fn parse_command(cmd: &str) -> Vec<String> {
    let mut parts = Vec::new();
    let mut current = String::new();
    let mut in_quote = None::<char>;
    let mut escaped = false;
    for ch in cmd.chars() {
        // 单引号内:反斜杠是普通字面字符,不触发转义(POSIX 语义;Windows 路径
        // 'C:\Users\foo\run.bat' 须原样保留)
        if in_quote == Some('\'') {
            if ch == '\'' { in_quote = None; } else { current.push(ch); }
            continue;
        }
        if escaped { current.push(ch); escaped = false; continue; }
        if ch == '\\' { escaped = true; continue; }
        if let Some(q) = in_quote {
            if ch == q { in_quote = None; } else { current.push(ch); }
            continue;
        }
        match ch {
            '"' | '\'' => in_quote = Some(ch),
            ' ' | '\t' => { if !current.is_empty() { parts.push(std::mem::take(&mut current)); } }
            _ => current.push(ch),
        }
    }
    if !current.is_empty() { parts.push(current); }
    parts
}

/// 组装环境变量:NOTICE_TOPIC/TITLE/CONTENT/TIMESTAMP(RFC3339)/EXTRA(JSON)/RAW/CLIENT。
pub fn build_env(topic: &str, m: &NoticeMessage, raw: &str) -> Vec<(String, String)> {
    let mut env = vec![
        ("NOTICE_TOPIC".into(), topic.to_string()),
        ("NOTICE_TITLE".into(), m.title.clone()),
        ("NOTICE_CONTENT".into(), m.content.clone()),
        ("NOTICE_TIMESTAMP".into(),
            chrono::DateTime::<chrono::Utc>::from_timestamp_millis(m.timestamp.0)
                .map(|d| d.to_rfc3339()).unwrap_or_default()),
        ("NOTICE_RAW".into(), raw.to_string()),
    ];
    if let Some(extra) = &m.extra {
        env.push(("NOTICE_EXTRA".into(), extra.to_string()));
    }
    if let Some(c) = &m.client {
        env.push(("NOTICE_CLIENT".into(), c.clone()));
    }
    env.push(("NOTICE_ID".into(), m.id.as_deref().unwrap_or("").to_string()));
    env
}

/// 执行(异步,子进程输出捕获写日志;stdin 与 NOTICE_RAW = 内核回调携带的原始 payload——spec §5)。
/// 超时 `timeout` 内子进程未退出 → kill 并返回 Err(防单个慢命令长期占用并发槽)。
pub async fn run(cmd: &str, topic: &str, m: &NoticeMessage, raw_payload: &str, timeout: Duration) -> Result<(), String> {
    let parts = parse_command(cmd);
    if parts.is_empty() { return Err("命令为空".into()); }
    let env = build_env(topic, m, raw_payload);
    let mut proc = tokio::process::Command::new(&parts[0]);
    proc.args(&parts[1..]).envs(env);
    proc.stdin(std::process::Stdio::piped());
    proc.stdout(std::process::Stdio::piped());
    proc.stderr(std::process::Stdio::piped());
    let mut child = proc.spawn().map_err(|e| format!("spawn 失败: {e}"))?;
    // stdin 写入与输出收集并发(避免输出量大时管道缓冲死锁)。
    // 用 wait()+分管道读取而非 wait_with_output()(后者按值消费 Child,超时后无句柄可 kill)。
    let stdin_task = child.stdin.take().map(|mut s| {
        let payload = raw_payload.to_string();
        tokio::spawn(async move {
            use tokio::io::AsyncWriteExt;
            let _ = s.write_all(payload.as_bytes()).await;
            let _ = s.shutdown().await;
        })
    });
    let stdout_task = child.stdout.take().map(|mut p| tokio::spawn(async move {
        use tokio::io::AsyncReadExt;
        let mut buf = Vec::new();
        let _ = p.read_to_end(&mut buf).await;
        buf
    }));
    let stderr_task = child.stderr.take().map(|mut p| tokio::spawn(async move {
        use tokio::io::AsyncReadExt;
        let mut buf = Vec::new();
        let _ = p.read_to_end(&mut buf).await;
        buf
    }));
    let status = match tokio::time::timeout(timeout, child.wait()).await {
        Ok(Ok(status)) => status,
        Ok(Err(e)) => {
            if let Some(t) = stdin_task { let _ = t.await; }
            return Err(format!("等待失败: {e}"));
        }
        Err(_) => {
            tracing::warn!("exec 超时({timeout:?})未退出,强制终止: {cmd}");
            let _ = child.kill().await;
            let _ = child.wait().await;
            if let Some(t) = stdin_task { let _ = t.await; }
            return Err(format!("exec 超时({timeout:?})已终止"));
        }
    };
    if let Some(t) = stdin_task { let _ = t.await; }
    let stdout = match stdout_task { Some(t) => t.await.unwrap_or_default(), None => Vec::new() };
    let stderr = match stderr_task { Some(t) => t.await.unwrap_or_default(), None => Vec::new() };
    if status.success() {
        if !stdout.is_empty() {
            tracing::info!("exec 输出: {}", String::from_utf8_lossy(&stdout).trim());
        }
        Ok(())
    } else {
        tracing::warn!("exec 退出 {:?}: {}", status.code(), String::from_utf8_lossy(&stderr).trim());
        Err(format!("exec 退出码: {:?}", status.code()))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use notice_protocol::model::NoticeMessage;

    #[test]
    fn parse_command_handles_quotes_and_escapes() {
        assert_eq!(parse_command("sh -c /tmp/x.sh"), vec!["sh", "-c", "/tmp/x.sh"]);
        assert_eq!(parse_command("run \"a b\" 'c d'"), vec!["run", "a b", "c d"]);
        assert_eq!(parse_command("a\\ b"), vec!["a b"]);
        assert_eq!(parse_command(""), Vec::<String>::new());
    }

    #[test]
    fn parse_command_single_quotes_keep_backslashes_literal() {
        // 单引号内反斜杠是字面字符:Windows 路径原样保留
        assert_eq!(
            parse_command(r"run 'C:\Users\foo\run.bat'"),
            vec!["run", r"C:\Users\foo\run.bat"]
        );
        assert_eq!(parse_command(r"'a\b'"), vec![r"a\b"]);
    }

    #[test]
    fn parse_command_double_quotes_keep_escape() {
        // 双引号内反斜杠仍转义:\" 为字面引号,\n 为字面 n
        assert_eq!(parse_command(r#"run "a\"b""#), vec!["run", r#"a"b"#]);
        assert_eq!(parse_command(r#"run "a\nb""#), vec!["run", "anb"]);
    }

    #[tokio::test]
    async fn run_times_out_and_kills_child() {
        // sleep 30s 但超时 100ms:应被 kill 并返回超时错误(不挂起)
        let m = NoticeMessage::new("x");
        let err = run("sleep 30", "notice/a", &m, "raw", Duration::from_millis(100)).await.unwrap_err();
        assert!(err.contains("超时"), "实际: {err}");
    }

    #[tokio::test]
    async fn run_succeeds_within_timeout() {
        let m = NoticeMessage::new("x");
        assert!(run("true", "notice/a", &m, "raw", Duration::from_secs(5)).await.is_ok());
    }

    #[test]
    fn build_env_sets_notice_id() {
        let m = NoticeMessage { id: Some("42".into()), ..Default::default() };
        let env = build_env("notice/a", &m, "raw");
        assert_eq!(env.iter().find(|(k, _)| k == "NOTICE_ID").map(|(_, v)| v.clone()), Some("42".into()));
        let m = NoticeMessage::default();
        let env = build_env("notice/a", &m, "raw");
        assert_eq!(env.iter().find(|(k, _)| k == "NOTICE_ID").map(|(_, v)| v.clone()), Some(String::new()));
    }

    #[test]
    fn build_env_sets_notice_vars() {
        let m = NoticeMessage {
            title: "T".into(), content: "C".into(),
            client: Some("web".into()), extra: Some(serde_json::json!({"k": "v"})),
            timestamp: notice_protocol::model::Timestamp(1700000000000),
            ..Default::default()
        };
        let env = build_env("notice/a", &m, r#"{"content":"C"}"#);
        let get = |k: &str| env.iter().find(|(x, _)| x == k).map(|(_, v)| v.clone());
        assert_eq!(get("NOTICE_TOPIC").as_deref(), Some("notice/a"));
        assert_eq!(get("NOTICE_TITLE").as_deref(), Some("T"));
        assert_eq!(get("NOTICE_CONTENT").as_deref(), Some("C"));
        assert_eq!(get("NOTICE_TIMESTAMP").as_deref(), Some("2023-11-14T22:13:20+00:00")); // chrono to_rfc3339 默认 +00:00
        assert_eq!(get("NOTICE_EXTRA").as_deref(), Some(r#"{"k":"v"}"#));
        assert_eq!(get("NOTICE_RAW").as_deref(), Some(r#"{"content":"C"}"#));
        assert_eq!(get("NOTICE_CLIENT").as_deref(), Some("web"));
    }
}
