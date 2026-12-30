//! listen 子命令:内核 MqttClient 接线与消息输出/状态日志。
use std::sync::Arc;
use std::time::Duration;

use notice_mqtt::{ConnectionState, MqttClient, MqttEventListener};
use notice_protocol::model::NoticeMessage;
use tokio::sync::{mpsc, Semaphore};

use crate::args::ListenArgs;

const LOG_CONTENT_MAX_RUNES: usize = 400;

pub fn format_text(topic: &str, m: &NoticeMessage) -> String {
    let content = if m.content.chars().count() > LOG_CONTENT_MAX_RUNES {
        // 截断到第 400 个 rune 之后(恰 400 个,避免 off-by-one)
        let mut end = m.content.len();
        for (n, (i, _)) in m.content.char_indices().enumerate() {
            if n >= LOG_CONTENT_MAX_RUNES { end = i; break; }
        }
        format!("{}…(截断)", &m.content[..end])
    } else {
        m.content.clone()
    };
    // client 空值时取空位(单空格分隔),避免 "client=  content=" 双空格
    format!("[{topic}] title= {} client={} content= {content}",
        m.title, m.client.as_deref().unwrap_or(""))
}

pub fn format_json(topic: &str, m: &NoticeMessage) -> String {
    serde_json::json!({
        "topic": topic,
        "title": m.title,
        "content": m.content,
        "content_encoding": m.content_encoding,
        "extra": m.extra,
        "timestamp_ms": m.timestamp.0,
        "client": m.client,
        "id": m.id,
    }).to_string()
}

/// --exec 待执行任务:经有界 channel 投递到 main 的 tokio runtime 消费任务,
/// 不在后端 actor 的 runtime 里 `tokio::spawn`(那会落到 notice-mqtt 私有 runtime)。
struct ExecJob {
    cmd: String,
    topic: String,
    msg: NoticeMessage,
    raw: String,
    timeout: Duration,
}

struct Listener {
    json: bool,
    exec_cmd: Option<String>,
    exec_timeout: Duration,
    exec_tx: Option<mpsc::Sender<ExecJob>>,
}

impl MqttEventListener for Listener {
    fn on_message(&self, topic: String, m: NoticeMessage, raw_payload: String) {
        if self.json {
            println!("{}", format_json(&topic, &m));
        } else {
            println!("{}", format_text(&topic, &m));
        }
        // exec 投递:有界 try_send,队列满时打 warn 丢弃,不阻塞回调/actor
        if let (Some(cmd), Some(tx)) = (&self.exec_cmd, &self.exec_tx) {
            if let Err(e) = tx.try_send(ExecJob {
                cmd: cmd.clone(),
                topic,
                msg: m,
                raw: raw_payload,
                timeout: self.exec_timeout,
            }) {
                tracing::warn!("exec 队列已满,丢弃任务: {e}");
            }
        }
    }

    fn on_connection_state(&self, s: ConnectionState) {
        let text = match s {
            ConnectionState::Disconnected => "已断开".to_string(),
            ConnectionState::Connecting => "正在连接".to_string(),
            ConnectionState::Connected => "已连接".to_string(),
            ConnectionState::Reconnecting { attempt } => format!("重连(第{attempt}次)"),
        };
        tracing::info!("连接状态: {text}");
    }
}

/// 常驻监听:校验 → 组装配置 → 连接 → 输出 → 等待信号优雅退出。
pub async fn run(mut args: ListenArgs) -> Result<(), String> {
    // token 优先级:--token > --token-file > NOTICE_TOKEN(见 args::resolve_token)
    args.token = crate::args::resolve_token(args.token.take(), args.token_file.as_deref())?;
    if !notice_protocol::topic::is_valid_subscribe_filter(&args.topic) {
        return Err(format!("非法订阅过滤器: {}", args.topic));
    }
    let cfg = crate::broker::build_config(&args)?;
    let client = MqttClient::new(cfg);
    // --exec 护栏:有界 channel(256) + 信号量限流消费任务(跑在 main 的 tokio::main runtime,
    // 不是 notice-mqtt 私有 runtime);Listener 只 try_send,满则丢弃不阻塞 actor
    let exec_timeout = Duration::from_secs(args.exec_timeout);
    let (exec_tx, exec_consumer) = if args.exec.is_some() {
        let (tx, mut rx) = mpsc::channel::<ExecJob>(256);
        let sem = Arc::new(Semaphore::new(args.exec_concurrency.max(1)));
        let consumer = tokio::spawn(async move {
            while let Some(job) = rx.recv().await {
                let permit = sem.clone().acquire_owned().await.expect("信号量未关闭");
                tokio::spawn(async move {
                    let _permit = permit; // 持有至执行结束,限流并发
                    if let Err(e) = crate::exec::run(&job.cmd, &job.topic, &job.msg, &job.raw, job.timeout).await {
                        tracing::warn!("exec 执行失败: {e}");
                    }
                });
            }
        });
        (Some(tx), Some(consumer))
    } else {
        (None, None)
    };
    client.set_listener(Arc::new(Listener {
        json: args.json,
        exec_cmd: args.exec.clone(),
        exec_timeout,
        exec_tx,
    }));
    if let Err(_e) = client.connect().await {
        drop(client); // 释放 Listener → exec 消费任务随之退出
        return Err(if args.token.is_none() {
            "连接失败: 未提供 token(server 可能要求认证)".to_string()
        } else {
            "连接失败: 请检查 broker 地址与 token;若连公网部署,请用 `--broker wss://<host>:<port>`".to_string()
        });
    }
    tracing::info!("已连接并订阅: {}", args.topic);

    #[cfg(unix)]
    let mut term = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate())
        .map_err(|e| format!("信号注册失败: {e}"))?;
    #[cfg(unix)]
    tokio::select! {
        _ = tokio::signal::ctrl_c() => {},
        _ = term.recv() => {},
    }
    #[cfg(not(unix))]
    tokio::signal::ctrl_c().await.map_err(|e| format!("Ctrl+C 等待失败: {e}"))?;

    let _ = client.disconnect().await;
    tracing::info!("已断开");
    drop(client); // 释放 Listener → exec 消费任务收到 channel 关闭后退出
    if let Some(consumer) = exec_consumer {
        let _ = consumer.await;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use clap::Parser;

    /// 接线回归:run() 必须经 build_config;非法 broker 应在建连前被拒(不触网)。
    #[tokio::test]
    async fn run_rejects_invalid_broker_before_connect() {
        let cli = crate::args::Cli::parse_from([
            "notice-cli", "listen", "--broker", "no-port", "--token", "t", "--topic", "notice/#",
        ]);
        let args = match cli.command {
            crate::args::Command::Listen(a) => a,
            other => panic!("预期 Listen, 实际 {other:?}"),
        };
        let err = run(args).await.unwrap_err();
        // 必须断言 build_config 独有的错误串:旧 split_host_port 报 "broker 应为 host:port: ..."
        // 也含 "host:port",只断言该子串无法守住「run() 退回旧实现」这一回退。
        assert_eq!(err, "broker 缺少端口(应为 host:port): no-port");
    }

    #[test]
    fn format_text_normal_and_truncated() {
        let m = NoticeMessage { title: "T".into(), content: "hi".into(), ..Default::default() };
        let s = format_text("notice/a", &m);
        assert_eq!(s, "[notice/a] title= T client= content= hi");
        let m = NoticeMessage { content: "x".repeat(500), ..Default::default() };
        let s = format_text("notice/b", &m);
        assert!(s.contains("…(截断)"), "实际: {s}");
        assert!(s.len() < 500 + 80, "应截断: {} 字节", s.len());
    }

    #[test]
    fn format_json_has_expected_fields() {
        let m = NoticeMessage {
            title: "T".into(), content: "c".into(),
            client: Some("web".into()), id: Some("42".into()),
            timestamp: notice_protocol::model::Timestamp(1700000000000),
            ..Default::default()
        };
        let s = format_json("notice/x", &m);
        let v: serde_json::Value = serde_json::from_str(&s).unwrap();
        assert_eq!(v["topic"], "notice/x");
        assert_eq!(v["timestamp_ms"], 1_700_000_000_000_i64);
        assert_eq!(v["client"], "web");
        assert_eq!(v["id"], "42");
    }
}
