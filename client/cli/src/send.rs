//! send 子命令:webhook 发送(组包/校验/压缩/HTTP)。
use notice_protocol::model::encode_content;
use serde_json::{Map, Value};
use crate::args::SendArgs;

/// server webhook 主题规则(参考 server/handlers/security.go ValidateTopic):
/// 空 = 默认主题(合法);非空需 [a-zA-Z0-9/_-],禁 $/路径穿越/控制字符,≤50 字节。
pub fn validate_webhook_topic(t: &str) -> bool {
    if t.is_empty() { return true; }
    if t.len() > 50 { return false; }
    t.chars().all(|ch| ch == '/' || ch == '-' || ch == '_' || ch.is_ascii_alphanumeric())
        && !t.contains("..")
        && !t.chars().any(|c| c.is_control())
}

/// 服务端 webhook 的标题长度上限，本地复刻自服务端校验规则。
///
/// 出处：server/handlers/webhook.go 的 `max_title_length` 校验与 server/config/config.go 的默认值。
/// 服务端按**字符（rune）**计，超长直接 400「title 长度不能超过 N 字符」，不再静默截断——
/// 所以 CLI 在发请求前先拦住，避免白跑一次网络。
///
/// ⚠ 服务端上限可通过 config.yaml 或 MESSAGE_MAX_TITLE_LENGTH 调整；改服务端配置时需同步这里
/// （与 validate_webhook_topic 同一取舍）。
pub const MAX_TITLE_CHARS: usize = 50;

/// 标题是否超过服务端上限。
///
/// 用 `chars()` 计数（Unicode 标量值，与 Go 的 rune 同口径）；**不能**用 `len()`——
/// 那是 UTF-8 字节数，50 个汉字会算成 150。
pub fn title_too_long(title: &str) -> bool {
    title.chars().count() > MAX_TITLE_CHARS
}

/// 组包:compress_min_runes == 0 时旁路(明文,不压缩);否则用内核 encode_content。
pub fn build_body(content: &str, compress_min_runes: usize) -> (String, Option<String>) {
    // 压缩旁路:0 = 不从压缩(明文);否则内核 encode_content
    if compress_min_runes == 0 {
        (content.to_string(), None)
    } else {
        encode_content(content, compress_min_runes)
    }
}

/// `--content -` 的 stdin 正文归一:去掉尾部多余换行/空白(保留行内与前导空白),
/// 空(仅空白)正文报错。
pub fn normalize_stdin_content(raw: &str) -> Result<String, String> {
    let trimmed = raw.trim_end();
    if trimmed.is_empty() {
        return Err("--content - 从 stdin 读取到空正文(请传入非空内容)".to_string());
    }
    Ok(trimmed.to_string())
}

/// 优先级归一化,与 Android `Priority.kt` 的 ALIASES 100% 对齐:
/// `trim().lowercase()` 后 normal/常规→normal、important/重要/high→important、
/// urgent/紧急/加急→urgent;契约外值报错(不像 Android 打点 Unknown 后降级,
/// CLI 在发请求前直接拒绝,避免误发)。
pub fn normalize_priority(raw: &str) -> Result<String, String> {
    match raw.trim().to_lowercase().as_str() {
        "normal" | "常规" => Ok("normal".to_string()),
        "important" | "重要" | "high" => Ok("important".to_string()),
        "urgent" | "紧急" | "加急" => Ok("urgent".to_string()),
        _ => Err(format!(
            "非法优先级: {raw}(支持 normal/important/urgent,别名: 常规/重要/high/紧急/加急)"
        )),
    }
}

/// 解析 `--extra KEY=VALUE`(可多次):按首个 `=` 切分(值可再含 `=`),
/// 键 trim 后不能为空;值原样保留(字符串);重复键后者覆盖前者。
pub fn parse_extra(entries: &[String]) -> Result<Map<String, Value>, String> {
    let mut map = Map::new();
    for entry in entries {
        let Some((key, value)) = entry.split_once('=') else {
            return Err(format!("非法 --extra: {entry}(须为 KEY=VALUE 形式)"));
        };
        let key = key.trim();
        if key.is_empty() {
            return Err(format!("非法 --extra: {entry}(KEY 不能为空)"));
        }
        map.insert(key.to_string(), Value::String(value.to_string()));
    }
    Ok(map)
}

/// 合并 `--priority` 与 `--extra` 为 webhook 的 `extra` 对象:
/// 先解析 extra,再以归一后的 `--priority` 显式覆盖 `extra["priority"]`;
/// 两者皆空返回 `None`(请求不带 extra 字段)。
pub fn resolve_extra(priority: Option<&str>, entries: &[String]) -> Result<Option<Map<String, Value>>, String> {
    let mut map = parse_extra(entries)?;
    if let Some(raw) = priority {
        map.insert("priority".to_string(), Value::String(normalize_priority(raw)?));
    }
    Ok((!map.is_empty()).then_some(map))
}

/// webhook 请求体(遵循 server 协议;timestamp 由 server 注入,CLI 不传)。
/// `extra` 仅在 `--priority`/`--extra` 产生非空对象时出现。
#[derive(serde::Serialize)]
struct WebhookBody {
    title: String,
    content: String,
    client: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    content_encoding: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    topic: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    extra: Option<Map<String, Value>>,
}

/// 组装 webhook 请求体;`extra` 为 `resolve_extra` 的结果(空对象已折叠为 None)。
fn build_webhook_body(
    title: String,
    content: String,
    client: String,
    content_encoding: Option<String>,
    topic: Option<String>,
    extra: Option<Map<String, Value>>,
) -> WebhookBody {
    WebhookBody { title, content, client, content_encoding, topic, extra }
}

/// 执行 send(组包 → POST {server}/webhook(Bearer)→ 响应处理)。
pub async fn run(args: SendArgs) -> Result<(), String> {
    // token 优先级:--token > --token-file > NOTICE_TOKEN(见 args::resolve_token)
    let token = crate::args::resolve_token(args.token.clone(), args.token_file.as_deref())?
        .filter(|t| !t.trim().is_empty())
        .ok_or_else(|| "未提供 token(可用 --token / --token-file / NOTICE_TOKEN)".to_string())?;
    // --priority/--extra 先归一/解析:非法值在发请求前报错,不白跑网络
    let extra = resolve_extra(args.priority.as_deref(), &args.extra)?;
    // --content - 从 stdin 读取正文;其余按原样
    let content = if args.content == "-" {
        let raw = std::io::read_to_string(std::io::stdin())
            .map_err(|e| format!("读取 stdin 正文失败: {e}"))?;
        normalize_stdin_content(&raw)?
    } else {
        args.content.clone()
    };
    if let Some(t) = &args.topic {
        if !validate_webhook_topic(t) {
            return Err(format!("非法主题: {t}(server 规则:[a-zA-Z0-9/_-]、≤50 字节、禁 $/路径穿越)"));
        }
    }
    // 服务端对超长标题直接 400:在发请求前拦住,给出与服务端同义的报错
    if title_too_long(&args.title) {
        return Err(format!(
            "标题长度不能超过 {MAX_TITLE_CHARS} 字符(当前 {} 字符)",
            args.title.chars().count()
        ));
    }
    let (content, content_encoding) = build_body(&content, args.compress_min_runes);
    let body = build_webhook_body(
        args.title.clone(),
        content,
        args.client.clone(),
        content_encoding,
        args.topic.clone(),
        extra,
    );
    let url = format!("{}/webhook", args.server.trim_end_matches('/'));
    let resp = reqwest::Client::builder()
        .timeout(std::time::Duration::from_secs(10))
        .build()
        .map_err(|e| format!("HTTP 客户端构建失败: {e}"))?
        .post(&url)
        .header("Authorization", format!("Bearer {token}"))
        .json(&body)
        .send()
        .await
        .map_err(|e| format!("请求失败({url}): {e}"))?;
    let status = resp.status();
    let text = resp.text().await.unwrap_or_default();
    if status.is_success() {
        println!("{}", text.trim());
        Ok(())
    } else {
        Err(format!("webhook 返回 {}: {}", status.as_u16(), text.trim()))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use notice_protocol::model::{decode_content, NoticeMessage, CONTENT_ENCODING_GZIP_B64, DEFAULT_GZIP_MIN_CHARS};

    #[test]
    fn validate_topic_ok_and_rejects() {
        assert!(validate_webhook_topic(""));           // 空 = 默认主题,合法
        assert!(validate_webhook_topic("notice/alert"));
        assert!(validate_webhook_topic("a-b_c/d2"));
        assert!(!validate_webhook_topic("$notice/ping"));  // 禁 $
        assert!(!validate_webhook_topic("notice/#"));      // 禁 #
        assert!(!validate_webhook_topic("notice/.."));     // 路径穿越
        assert!(!validate_webhook_topic(&"a".repeat(51))); // 超 50 字节
    }

    #[test]
    fn title_guard_counts_chars_not_bytes() {
        assert_eq!(MAX_TITLE_CHARS, 50); // 与服务端默认 max_title_length 一致
        assert!(!title_too_long(""));
        assert!(!title_too_long(&"标".repeat(MAX_TITLE_CHARS))); // 恰好上限放行(服务端是 > 比较)
        assert!(title_too_long(&"标".repeat(MAX_TITLE_CHARS + 1)));
        // 50 个汉字 = 150 字节:按 len() 判会误报超限
        assert_eq!("标".repeat(MAX_TITLE_CHARS).len(), MAX_TITLE_CHARS * 3);
        // 计数按 Unicode 标量值,emoji 不因 UTF-16 代理对而翻倍
        assert!(!title_too_long(&"😀".repeat(MAX_TITLE_CHARS)));
    }

    #[test]
    fn build_body_plain_below_threshold() {
        let (c, enc) = build_body("hi", DEFAULT_GZIP_MIN_CHARS);
        assert_eq!(c, "hi");
        assert_eq!(enc, None);
    }

    #[test]
    fn build_body_zero_compression_is_bypass() {
        let (c, enc) = build_body(&"x".repeat(5000), 0);
        assert_eq!(c, "x".repeat(5000));
        assert_eq!(enc, None);
    }

    #[test]
    fn build_body_compresses_long_content() {
        let (c, enc) = build_body(&"x".repeat(5000), DEFAULT_GZIP_MIN_CHARS);
        assert_eq!(enc.as_deref(), Some(CONTENT_ENCODING_GZIP_B64));
        let mut m = NoticeMessage::new(c);
        m.content_encoding = enc;
        assert!(decode_content(&mut m).unwrap());
        assert_eq!(m.content, "x".repeat(5000));
    }

    #[test]
    fn stdin_content_strips_trailing_newlines_only() {
        assert_eq!(normalize_stdin_content("hello\n").unwrap(), "hello");
        assert_eq!(normalize_stdin_content("hello\n\n\n").unwrap(), "hello");
        assert_eq!(normalize_stdin_content("hello\r\n").unwrap(), "hello");
        // 前导与行内空白保留
        assert_eq!(normalize_stdin_content("  hi there\n").unwrap(), "  hi there");
        assert_eq!(normalize_stdin_content("line1\nline2\n").unwrap(), "line1\nline2");
    }

    #[test]
    fn stdin_content_empty_or_whitespace_errors() {
        assert!(normalize_stdin_content("").is_err());
        assert!(normalize_stdin_content("\n\n").is_err());
        assert!(normalize_stdin_content("  \n\t\n").is_err());
    }

    // ---- 优先级归一化(与 Android Priority.kt ALIASES 对齐) ----

    #[test]
    fn normalize_priority_main_values_case_and_whitespace_insensitive() {
        assert_eq!(normalize_priority("normal").unwrap(), "normal");
        assert_eq!(normalize_priority("NORMAL").unwrap(), "normal");
        assert_eq!(normalize_priority(" important ").unwrap(), "important");
        assert_eq!(normalize_priority("UrGeNt").unwrap(), "urgent");
    }

    #[test]
    fn normalize_priority_chinese_and_high_aliases() {
        assert_eq!(normalize_priority("常规").unwrap(), "normal");
        assert_eq!(normalize_priority("重要").unwrap(), "important");
        assert_eq!(normalize_priority("high").unwrap(), "important");
        assert_eq!(normalize_priority("HIGH").unwrap(), "important");
        assert_eq!(normalize_priority("紧急").unwrap(), "urgent");
        // Android ALIASES 的 urgent 中文别名是「加急」,一并支持
        assert_eq!(normalize_priority("加急").unwrap(), "urgent");
    }

    #[test]
    fn normalize_priority_rejects_unknown_values() {
        for bad in ["", "  ", "info", "warn", "error", "high2", "urgent!", "重要性"] {
            assert!(normalize_priority(bad).is_err(), "非法值 {bad:?} 应报错");
        }
    }

    // ---- --extra 解析 ----

    #[test]
    fn parse_extra_multiple_entries_and_value_with_equals() {
        let entries: Vec<String> = ["k=v", "a=1=2", "empty="].iter().map(|s| s.to_string()).collect();
        let map = parse_extra(&entries).unwrap();
        assert_eq!(map.get("k"), Some(&Value::String("v".to_string())));
        assert_eq!(map.get("a"), Some(&Value::String("1=2".to_string())));
        assert_eq!(map.get("empty"), Some(&Value::String(String::new())));
        assert_eq!(map.len(), 3);
    }

    #[test]
    fn parse_extra_duplicate_key_last_wins_and_empty_input() {
        let entries: Vec<String> = ["k=1", "k=2"].iter().map(|s| s.to_string()).collect();
        let map = parse_extra(&entries).unwrap();
        assert_eq!(map.get("k"), Some(&Value::String("2".to_string())));
        assert!(parse_extra(&[]).unwrap().is_empty());
    }

    #[test]
    fn parse_extra_rejects_missing_equals_and_empty_key() {
        assert!(parse_extra(&["no-equals".to_string()]).is_err());
        assert!(parse_extra(&["=v".to_string()]).is_err());
    }

    // ---- --priority 与 --extra 合并 ----

    #[test]
    fn resolve_extra_priority_overrides_extra_priority() {
        let entries: Vec<String> = ["priority=urgent", "x=1"].iter().map(|s| s.to_string()).collect();
        let map = resolve_extra(Some("重要"), &entries).unwrap().unwrap();
        assert_eq!(map.get("priority"), Some(&Value::String("important".to_string())));
        assert_eq!(map.get("x"), Some(&Value::String("1".to_string())));
    }

    #[test]
    fn resolve_extra_priority_only_extra_only_and_none() {
        let by_priority = resolve_extra(Some("紧急"), &[]).unwrap().unwrap();
        assert_eq!(by_priority.get("priority"), Some(&Value::String("urgent".to_string())));
        let by_extra = resolve_extra(None, &["k=v".to_string()]).unwrap().unwrap();
        assert_eq!(by_extra.get("k"), Some(&Value::String("v".to_string())));
        assert_eq!(resolve_extra(None, &[]), Ok(None));
    }

    #[test]
    fn resolve_extra_rejects_invalid_priority_or_extra() {
        assert!(resolve_extra(Some("info"), &[]).is_err());
        assert!(resolve_extra(None, &["no-equals".to_string()]).is_err());
    }

    // ---- build_webhook_body 的 extra 字段输出 ----

    #[test]
    fn build_webhook_body_writes_nonempty_extra_field() {
        let mut extra = Map::new();
        extra.insert("priority".to_string(), Value::String("urgent".to_string()));
        let body = build_webhook_body("t".into(), "c".into(), "cli".into(), None, None, Some(extra));
        let json = serde_json::to_value(&body).unwrap();
        assert_eq!(json["extra"]["priority"], Value::String("urgent".to_string()));
    }

    #[test]
    fn build_webhook_body_omits_extra_when_none() {
        let body = build_webhook_body("t".into(), "c".into(), "cli".into(), None, None, None);
        let json = serde_json::to_value(&body).unwrap();
        assert!(json.get("extra").is_none(), "无 extra 时请求不应带该字段");
    }
}
