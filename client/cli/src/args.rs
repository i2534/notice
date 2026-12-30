//! 命令行定义(clap derive;显式子命令 listen/send)。
use clap::{Args, Parser, Subcommand};

/// 发布版本:由 build.rs 从 NOTICE_CLI_VERSION 注入(scripts/release.sh 设置);未注入时回落 Cargo 包版本。
const CLI_VERSION: &str = match option_env!("NOTICE_CLI_VERSION") {
    Some(v) => v,
    None => env!("CARGO_PKG_VERSION"),
};

#[derive(Debug, Parser)]
#[command(name = "notice-cli", version = CLI_VERSION, about = "Notice 消息推送 CLI(内源):send 发送 / listen 订阅")]
pub struct Cli {
    #[command(subcommand)]
    pub command: Command,
}

#[derive(Debug, Subcommand)]
pub enum Command {
    /// 订阅并常驻接收消息
    Listen(ListenArgs),
    /// 通过 webhook 发送消息(一次性)
    Send(SendArgs),
}

#[derive(Debug, Args)]
pub struct ListenArgs {
    /// MQTT broker 地址:host:port(= tcp,端口必填)
    /// 或 tcp|mqtt|tls|mqtts|ws|wss://host[:port](省略端口按 scheme 惯例 1883/8883/80/443)
    /// 可用环境变量 NOTICE_BROKER 覆盖
    #[arg(long, env = "NOTICE_BROKER", default_value = "127.0.0.1:9091")]
    pub broker: String,
    /// 订阅主题过滤器
    /// 可用环境变量 NOTICE_TOPIC 覆盖
    #[arg(long, env = "NOTICE_TOPIC", default_value = "notice/#")]
    pub topic: String,
    /// 客户端 ID(缺省固定 "cli";--client-id= 空串 = 自动生成;非空 = 自定,多实例须显式区分)
    #[arg(long)]
    pub client_id: Option<String>,
    /// 自动生成客户端 ID 的前缀(空 = 回退 notice-mqtt)
    #[arg(long, default_value = "notice-mqtt")]
    pub client_id_prefix: String,
    /// 认证 token(内核 username=token);优先级:--token > --token-file > 环境变量 NOTICE_TOKEN
    #[arg(long)]
    pub token: Option<String>,
    /// 从文件读取 token(取首行并 trim);优先级低于 --token、高于 NOTICE_TOKEN
    #[arg(long)]
    pub token_file: Option<std::path::PathBuf>,
    /// 收到消息时执行的命令(拆词执行,不经 shell)
    #[arg(long)]
    pub exec: Option<String>,
    /// --exec 子进程超时(秒);超时 kill 终止
    #[arg(long, default_value_t = 30)]
    pub exec_timeout: u64,
    /// --exec 最大并发执行数(信号量限流)
    #[arg(long, default_value_t = 4)]
    pub exec_concurrency: usize,
    /// 消息以 JSON 行输出(默认人类可读文本)
    #[arg(long)]
    pub json: bool,
}

/// 客户端 ID 解析:缺省(None)→固定 "cli"(持久会话离线恢复有效;pid 自动 id 随进程重启变化,离线消息按 client-id 保留);
/// 空串(Some(""))→None(自动 pid-nanos,仅多实例/测试场景);非空→原样透传(多实例同 broker 须显式区分,否则 id 冲突互踢)。
pub fn resolve_client_id(id: Option<String>) -> Option<String> {
    match id {
        None => Some("cli".to_string()),
        Some(s) if s.is_empty() => None,
        Some(s) => Some(s),
    }
}

/// 解析认证 token,优先级:**显式 --token > --token-file(首行 trim)> 环境变量 NOTICE_TOKEN**。
///
/// 不用 clap 的 `env` 绑定 token:clap 会在解析时把环境变量回填到同一字段,
/// 无法区分「显式 --token」与「NOTICE_TOKEN 回填」,会破坏 --token-file 的优先级。
/// 故 token 字段保持纯命令行来源,环境变量在此统一兜底。
pub fn resolve_token(
    explicit: Option<String>,
    token_file: Option<&std::path::Path>,
) -> Result<Option<String>, String> {
    if let Some(t) = explicit {
        return Ok(Some(t));
    }
    if let Some(path) = token_file {
        let raw = std::fs::read_to_string(path)
            .map_err(|e| format!("读取 token 文件 {} 失败: {e}", path.display()))?;
        let first = raw.lines().next().unwrap_or_default().trim().to_string();
        if first.is_empty() {
            return Err(format!("token 文件 {} 首行为空", path.display()));
        }
        return Ok(Some(first));
    }
    match std::env::var("NOTICE_TOKEN") {
        Ok(v) if !v.trim().is_empty() => Ok(Some(v)),
        _ => Ok(None),
    }
}

#[derive(Debug, Args)]
pub struct SendArgs {
    /// Notice server 根地址(webhook = {server}/webhook)
    /// 可用环境变量 NOTICE_SERVER 覆盖
    #[arg(long, env = "NOTICE_SERVER", default_value = "http://localhost:9090")]
    pub server: String,
    /// 认证 token;优先级:--token > --token-file > 环境变量 NOTICE_TOKEN(三者缺一不可)
    #[arg(long)]
    pub token: Option<String>,
    /// 从文件读取 token(取首行并 trim);优先级低于 --token、高于 NOTICE_TOKEN
    #[arg(long)]
    pub token_file: Option<std::path::PathBuf>,
    /// 消息内容;"-" 表示从标准输入 stdin 读取正文(去掉尾部多余换行,空内容报错)
    #[arg(long)]
    pub content: String,
    /// 消息标题
    #[arg(long, default_value = "")]
    pub title: String,
    /// 发送端标识
    #[arg(long, default_value = "cli")]
    pub client: String,
    /// 发布目标主题(服务端转发;规则见 send::validate_webhook_topic)
    #[arg(long)]
    pub topic: Option<String>,
    /// 压缩阈值(runes);0 = 从不压缩(CLI 旁路)
    #[arg(long, default_value_t = notice_protocol::model::DEFAULT_GZIP_MIN_CHARS)]
    pub compress_min_runes: usize,
    /// 消息优先级:normal / important / urgent(大小写不敏感,归一口径见 send::normalize_priority;
    /// 别名:常规/重要/high/紧急/加急);显式指定时覆盖 --extra 中的 priority
    #[arg(long)]
    pub priority: Option<String>,
    /// 额外字段 KEY=VALUE(可多次指定,写入 webhook 请求的 extra 对象)
    #[arg(long)]
    pub extra: Vec<String>,
}

#[cfg(test)]
mod tests {
    use super::*;
    use clap::Parser;

    fn parse_listen(args: &[&str]) -> ListenArgs {
        let mut argv = vec!["notice-cli", "listen"];
        argv.extend_from_slice(args);
        match Cli::try_parse_from(argv).unwrap().command {
            Command::Listen(a) => a,
            other => panic!("预期 Listen, 实际 {other:?}"),
        }
    }

    fn parse_send(args: &[&str]) -> SendArgs {
        let mut argv = vec!["notice-cli", "send"];
        argv.extend_from_slice(args);
        match Cli::try_parse_from(argv).unwrap().command {
            Command::Send(a) => a,
            other => panic!("预期 Send, 实际 {other:?}"),
        }
    }

    #[test]
    fn listen_defaults() {
        // clap env 在解析时读进程环境:与 env 测试共用锁并先清环境,避免并行污染
        let _guard = env_lock();
        std::env::remove_var("NOTICE_BROKER");
        std::env::remove_var("NOTICE_TOPIC");
        let a = parse_listen(&[]);
        assert_eq!(a.broker, "127.0.0.1:9091");
        assert_eq!(a.topic, "notice/#");
        assert_eq!(a.client_id, None);
        assert_eq!(a.client_id_prefix, "notice-mqtt");
        assert_eq!(a.token, None);
        assert_eq!(a.token_file, None);
        assert_eq!(a.exec, None);
        assert_eq!(a.exec_timeout, 30);
        assert_eq!(a.exec_concurrency, 4);
        assert!(!a.json);
    }

    #[test]
    fn listen_exec_guards_parse() {
        let a = parse_listen(&["--exec-timeout", "10", "--exec-concurrency", "2"]);
        assert_eq!(a.exec_timeout, 10);
        assert_eq!(a.exec_concurrency, 2);
    }

    #[test]
    fn send_requires_token_and_content() {
        assert!(Cli::try_parse_from(["notice-cli", "send", "--token=abc"]).is_err(), "缺 content 应报错");
        // token 不再是 clap 必填:改为 --token > --token-file > NOTICE_TOKEN 统一解析,
        // 三者皆缺时 resolve_token 返回 None,由 send::run 拒绝(见 token_absent_returns_none)
        let _guard = env_lock();
        std::env::remove_var("NOTICE_TOKEN");
        let a = parse_send(&["--content=hi"]);
        assert_eq!(a.token, None);
        assert_eq!(resolve_token(a.token.clone(), a.token_file.as_deref()), Ok(None));
    }

    #[test]
    fn send_defaults() {
        let _guard = env_lock();
        std::env::remove_var("NOTICE_SERVER");
        let a = parse_send(&["--token=t", "--content=c"]);
        assert_eq!(a.server, "http://localhost:9090");
        assert_eq!(a.token.as_deref(), Some("t"));
        assert_eq!(a.token_file, None);
        assert_eq!(a.title, "");
        assert_eq!(a.client, "cli");
        assert_eq!(a.topic, None);
        assert_eq!(a.compress_min_runes, notice_protocol::model::DEFAULT_GZIP_MIN_CHARS);
        assert_eq!(a.priority, None);
        assert!(a.extra.is_empty());
    }

    #[test]
    fn send_parse_priority_and_repeated_extra() {
        let a = parse_send(&[
            "--token=t",
            "--content=c",
            "--priority=重要",
            "--extra=k=v",
            "--extra=priority=urgent",
            "--extra=empty=",
        ]);
        assert_eq!(a.priority.as_deref(), Some("重要"));
        assert_eq!(a.extra, vec!["k=v", "priority=urgent", "empty="]);
    }

    #[test]
    fn send_parse_token_file_and_stdin_content_marker() {
        let a = parse_send(&["--token-file=/tmp/token.txt", "--content=-"]);
        assert_eq!(a.token_file.as_deref(), Some(std::path::Path::new("/tmp/token.txt")));
        assert_eq!(a.content, "-");
    }

    #[test]
    fn listen_parse_token_file() {
        let a = parse_listen(&["--token-file=token.txt"]);
        assert_eq!(a.token_file.as_deref(), Some(std::path::Path::new("token.txt")));
        assert_eq!(a.token, None);
    }

    // ---- 环境变量 / --token-file 解析(触碰进程级 env,须串行) ----

    static ENV_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

    fn env_lock() -> std::sync::MutexGuard<'static, ()> {
        ENV_LOCK.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn temp_token_file(tag: &str, content: &str) -> std::path::PathBuf {
        let p = std::env::temp_dir().join(format!(
            "notice-cli-token-{tag}-{}-{}.txt",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        std::fs::write(&p, content).unwrap();
        p
    }

    #[test]
    fn env_vars_fill_broker_server_topic_defaults() {
        let _guard = env_lock();
        std::env::set_var("NOTICE_BROKER", "broker.example:1900");
        std::env::set_var("NOTICE_TOPIC", "notice/env/#");
        std::env::set_var("NOTICE_SERVER", "http://server.example:8080");
        let listen = parse_listen(&[]);
        assert_eq!(listen.broker, "broker.example:1900");
        assert_eq!(listen.topic, "notice/env/#");
        let send = parse_send(&["--token=t", "--content=c"]);
        assert_eq!(send.server, "http://server.example:8080");
        std::env::remove_var("NOTICE_BROKER");
        std::env::remove_var("NOTICE_TOPIC");
        std::env::remove_var("NOTICE_SERVER");
    }

    #[test]
    fn token_explicit_beats_file_and_env() {
        let _guard = env_lock();
        let path = temp_token_file("explicit", "file-token\n");
        std::env::set_var("NOTICE_TOKEN", "env-token");
        assert_eq!(
            resolve_token(Some("cli-token".to_string()), Some(&path)),
            Ok(Some("cli-token".to_string()))
        );
        let _ = std::fs::remove_file(&path);
        std::env::remove_var("NOTICE_TOKEN");
    }

    #[test]
    fn token_file_beats_env_and_uses_first_line_trimmed() {
        let _guard = env_lock();
        let path = temp_token_file("file", "  file-token  \nsecond-line\n");
        std::env::set_var("NOTICE_TOKEN", "env-token");
        assert_eq!(
            resolve_token(None, Some(&path)),
            Ok(Some("file-token".to_string()))
        );
        let _ = std::fs::remove_file(&path);
        std::env::remove_var("NOTICE_TOKEN");
    }

    #[test]
    fn token_env_fallback_when_no_explicit_or_file() {
        let _guard = env_lock();
        std::env::set_var("NOTICE_TOKEN", "env-token");
        assert_eq!(resolve_token(None, None), Ok(Some("env-token".to_string())));
        std::env::remove_var("NOTICE_TOKEN");
    }

    #[test]
    fn token_absent_returns_none() {
        let _guard = env_lock();
        std::env::remove_var("NOTICE_TOKEN");
        assert_eq!(resolve_token(None, None), Ok(None));
    }

    #[test]
    fn token_file_missing_or_empty_first_line_errors() {
        let _guard = env_lock();
        std::env::remove_var("NOTICE_TOKEN");
        let missing = std::env::temp_dir().join("notice-cli-token-definitely-missing.txt");
        let _ = std::fs::remove_file(&missing);
        assert!(resolve_token(None, Some(&missing)).is_err(), "缺失文件应报错");
        let empty = temp_token_file("empty", "   \nsecond\n");
        assert!(resolve_token(None, Some(&empty)).is_err(), "首行空白应报错");
        let _ = std::fs::remove_file(&empty);
    }

    #[test]
    fn client_id_default_resolves_to_cli() {
        // 参数层面无默认值:缺省 None;resolve 层固定为 "cli"(持久会话离线恢复有效)
        let a = parse_listen(&[]);
        assert_eq!(a.client_id, None);
        assert_eq!(resolve_client_id(a.client_id.clone()), Some("cli".to_string()));
    }

    #[test]
    fn client_id_empty_resolves_to_auto() {
        // clap 原样解析:--client-id= 得 Some("");resolve 层空串 → None(自动 pid-nanos)
        let a = parse_listen(&["--client-id="]);
        assert_eq!(a.client_id, Some(String::new()));
        assert_eq!(resolve_client_id(a.client_id.clone()), None);
    }

    #[test]
    fn client_id_custom_passes_through() {
        // 非空自定 id 原样透传(多实例同 broker 须显式区分)
        let a = parse_listen(&["--client-id=foo"]);
        assert_eq!(a.client_id, Some("foo".to_string()));
        assert_eq!(resolve_client_id(a.client_id.clone()), Some("foo".to_string()));
    }
}
