use base64::Engine;
use chrono::{DateTime, Utc};
use serde::{Deserialize, Deserializer, Serialize, Serializer};
use std::io::{Read, Write};

pub const CONTENT_ENCODING_GZIP_B64: &str = "gzip+base64";
pub const DEFAULT_GZIP_MIN_CHARS: usize = 256;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Timestamp(pub i64);

impl Default for Timestamp {
    fn default() -> Self {
        Self(Self::now_ms())   // 缺失字段 → 当前时间(勿用 0)
    }
}

impl Timestamp {
    pub fn now_ms() -> i64 {
        Utc::now().timestamp_millis()
    }

    /// 三态:RFC3339 字符串 / 毫秒数字 / 秒级数字(闭区间判断;乘法防溢出)
    pub fn parse_raw(v: &serde_json::Value) -> Option<i64> {
        match v {
            serde_json::Value::String(s) => {
                DateTime::parse_from_rfc3339(s).ok().map(|d| d.timestamp_millis())
            }
            serde_json::Value::Number(n) => {
                let n = n.as_i64()?;
                if (1_000_000_000_000..=9_999_999_999_999).contains(&n) {
                    Some(n)
                } else {
                    n.checked_mul(1000)
                }
            }
            _ => None,
        }
    }
}

impl Serialize for Timestamp {
    fn serialize<S: Serializer>(&self, s: S) -> Result<S::Ok, S::Error> {
        s.serialize_i64(self.0)
    }
}

impl<'de> Deserialize<'de> for Timestamp {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        let v = serde_json::Value::deserialize(d)?;
        Ok(Timestamp(Timestamp::parse_raw(&v).unwrap_or_else(Timestamp::now_ms)))
    }
}

pub fn decode_id(raw: &serde_json::Value) -> Option<String> {
    match raw {
        serde_json::Value::String(s) => Some(s.clone()),
        serde_json::Value::Number(n) => Some(n.to_string()),
        _ => None,
    }
}

/// `extra` 归一为 `HashMap<String, String>`(FFI/wasm 桥接面不支持任意 JSON Value)。
///
/// 规则:对象 → 每值 String 原样保留、其他类型用 `to_string()` 序列化(嵌套对象为 JSON 串);
/// 标量/字符串 → 收进 `"value"` 键;`None` → 空表。
/// 注意:字符串值**不做** `trim_matches('"')`——含引号/换行的字符串必须原样保留。
pub fn flatten_extra(extra: Option<serde_json::Value>) -> std::collections::HashMap<String, String> {
    match extra {
        None => Default::default(),
        Some(serde_json::Value::Object(o)) => o
            .into_iter()
            .map(|(k, v)| match v {
                serde_json::Value::String(s) => (k, s),
                other => (k, other.to_string()),
            })
            .collect(),
        Some(serde_json::Value::String(s)) => std::collections::HashMap::from([("value".into(), s)]),
        Some(other) => std::collections::HashMap::from([("value".into(), other.to_string())]),
    }
}

#[derive(Debug, Clone, PartialEq, Default, Serialize, Deserialize)]
pub struct NoticeMessage {
    #[serde(default)]
    pub title: String,
    pub content: String,
    #[serde(default, rename = "content_encoding")]
    pub content_encoding: Option<String>,
    #[serde(default)]
    pub extra: Option<serde_json::Value>,
    #[serde(default)]
    pub timestamp: Timestamp,
    #[serde(default)]
    pub client: Option<String>,
    #[serde(default, deserialize_with = "deserialize_id")]
    pub id: Option<String>,
}

/// id 兼容反序列化:数字(server 注入)→ 字符串;字符串原样。
fn deserialize_id<'de, D: Deserializer<'de>>(d: D) -> Result<Option<String>, D::Error> {
    let v = serde_json::Value::deserialize(d)?;
    Ok(decode_id(&v))
}

impl NoticeMessage {
    pub fn new(content: impl Into<String>) -> Self {
        Self { title: String::new(), content: content.into(), content_encoding: None,
               extra: None, timestamp: Timestamp(Timestamp::now_ms()), client: None, id: None }
    }
}

pub fn parse_payload(raw: &[u8]) -> NoticeMessage {
    let text = String::from_utf8_lossy(raw);
    match serde_json::from_str::<NoticeMessage>(&text) {
        Ok(mut msg) => {
            let _ = decode_content(&mut msg);   // 解压(Ruling 9:自由函数,非方法)
            let _ = unfold_nested(&mut msg);    // 嵌套展开(幂等:已展开则 no-op)
            msg
        }
        Err(_) => NoticeMessage::new(text.into_owned()),
    }
}

/// content 内含 {title,content,...} JSON 信封时展开并归一;返回是否为信封。
pub fn unfold_nested(msg: &mut NoticeMessage) -> bool {
    if msg.content_encoding.is_some() { return false; } // 压缩内容先解码再展开(调用方顺序保证)
    let start = match msg.content.find('{') { Some(i) => i, None => return false };
    let end = match msg.content.rfind('}') { Some(i) => i, None => return false };
    if end <= start { return false; }
    let substr = &msg.content[start..=end];
    if !substr.contains("\"content\"") && !substr.contains("\"title\"") { return false; }
    match serde_json::from_str::<serde_json::Value>(substr) {
        Ok(v) => {
            let has_t = v.get("title").is_some() || v.get("content").is_some();
            if !has_t { return false; }
            if let Some(t) = v.get("title").and_then(|x| x.as_str()) { msg.title = t.to_string(); }
            if let Some(c) = v.get("content").and_then(|x| x.as_str()) {
                msg.content = c.to_string();
            } else if v.get("content").is_some() {
                msg.content = v.get("content").unwrap().to_string();
            }
            if let Some(cl) = v.get("client").and_then(|x| x.as_str()) {
                msg.client = Some(cl.to_string());
            }
            if let Some(ts) = v.get("timestamp") {
                msg.timestamp = Timestamp(Timestamp::parse_raw(ts).unwrap_or_else(Timestamp::now_ms));
            }
            if let Some(id) = v.get("id") {
                msg.id = decode_id(id);
            }
            true
        }
        Err(_) => false,
    }
}

pub fn decode_content(m: &mut NoticeMessage) -> Result<bool, String> {
    if m.content_encoding.as_deref() != Some(CONTENT_ENCODING_GZIP_B64) {
        return Ok(false);
    }
    let raw = match base64::engine::general_purpose::STANDARD
        .decode(m.content.as_bytes()) {
        Ok(b) => b,
        Err(_) => return Ok(false), // 坏 base64:保留原样
    };
    let mut dec = flate2::read::GzDecoder::new(&raw[..]);
    let mut s = String::new();
    if dec.read_to_string(&mut s).is_err() {
        return Ok(false); // 坏 gzip:保留原样
    }
    m.content = s;
    m.content_encoding = None;
    Ok(true)
}

pub fn encode_content(content: impl AsRef<str>, min_chars: usize) -> (String, Option<String>) {
    let content = content.as_ref();
    if content.chars().count() < min_chars {
        return (content.to_string(), None);
    }
    let mut enc = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::default());
    if enc.write_all(content.as_bytes()).is_err() {
        return (content.to_string(), None);
    }
    let compressed = match enc.finish() {
        Ok(c) => c,
        Err(_) => return (content.to_string(), None),
    };
    let b64 = base64::engine::general_purpose::STANDARD.encode(&compressed);
    if b64.len() < content.len() {
        (b64, Some(CONTENT_ENCODING_GZIP_B64.to_string()))
    } else {
        (content.to_string(), None)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn timestamp_accepts_ms_number() {
        let msg: NoticeMessage = serde_json::from_str(
            r#"{"content":"hi","timestamp":1700000000000}"#).unwrap();
        assert_eq!(msg.timestamp.0, 1700000000000);
    }

    #[test]
    fn timestamp_seconds_mul_1000() {
        let msg: NoticeMessage = serde_json::from_str(
            r#"{"content":"hi","timestamp":1700000000}"#).unwrap();
        assert_eq!(msg.timestamp.0, 1700000000000);
    }

    #[test]
    fn timestamp_rfc3339_string() {
        let msg: NoticeMessage = serde_json::from_str(
            r#"{"content":"hi","timestamp":"2023-11-14T22:13:20Z"}"#).unwrap();
        assert_eq!(msg.timestamp.0, 1700000000000);
        assert_eq!(msg.timestamp.0 % 1000, 0);
    }

    #[test]
    fn timestamp_missing_uses_now() {
        let before = Timestamp::now_ms();
        let msg: NoticeMessage = serde_json::from_str(r#"{"content":"hi"}"#).unwrap();
        let after = Timestamp::now_ms();
        assert!((before..=after).contains(&msg.timestamp.0));
    }

    #[test]
    fn id_accepts_number_and_string() {
        let n: NoticeMessage = serde_json::from_str(r#"{"content":"hi","id":42}"#).unwrap();
        assert_eq!(n.id.as_deref(), Some("42"));
        let s: NoticeMessage = serde_json::from_str(r#"{"content":"hi","id":"abc"}"#).unwrap();
        assert_eq!(s.id.as_deref(), Some("abc"));
    }

    #[test]
    fn timestamp_serializes_as_ms() {
        let msg = NoticeMessage {
            content: "hi".into(), timestamp: Timestamp(1700000000000), ..Default::default()
        };
        let s = serde_json::to_string(&msg).unwrap();
        assert!(s.contains("\"timestamp\":1700000000000"));
    }

    #[test]
    fn parse_payload_non_json_falls_back() {
        let m = parse_payload(b"plain text");
        assert_eq!(m.content, "plain text");
        assert!(m.title.is_empty());
    }

    #[test]
    fn decode_content_roundtrip() {
        let (enc, encoding) = encode_content("a".repeat(500), DEFAULT_GZIP_MIN_CHARS);
        assert_eq!(encoding.as_deref(), Some(CONTENT_ENCODING_GZIP_B64));
        let mut m = NoticeMessage::new(enc);
        m.content_encoding = encoding;
        assert!(decode_content(&mut m).unwrap());
        assert_eq!(m.content, "a".repeat(500));
        assert!(m.content_encoding.is_none());
    }

    #[test]
    fn encode_keeps_plain_below_threshold() {
        let (enc, encoding) = encode_content("短文本", DEFAULT_GZIP_MIN_CHARS);
        assert_eq!(encoding, None);
        assert_eq!(enc, "短文本");
    }

    #[test]
    fn encode_skips_when_not_shorter() {
        // 极短内容:gzip 头部开销 > 原文 → 不采用压缩(None 分支)
        let (enc, encoding) = encode_content("a", 1);
        assert_eq!(encoding, None);
        assert_eq!(enc, "a");
    }

    #[test]
    fn decode_corrupt_returns_false() {
        let mut m = NoticeMessage::new("###not-base64###");
        m.content_encoding = Some(CONTENT_ENCODING_GZIP_B64.into());
        assert!(!decode_content(&mut m).unwrap_or(false));
    }

    #[test]
    fn timestamp_ms_closed_interval_bounds() {
        // 闭区间 [1_000_000_000_000, 9_999_999_999_999] 视为毫秒;之外按秒 ×1000(spec §4.1 与 Android 一致)
        let m: NoticeMessage = serde_json::from_str(
            r#"{"content":"hi","timestamp":1000000000000}"#).unwrap(); // 下界
        assert_eq!(m.timestamp.0, 1_000_000_000_000);
        let m: NoticeMessage = serde_json::from_str(
            r#"{"content":"hi","timestamp":9999999999999}"#).unwrap(); // 上界
        assert_eq!(m.timestamp.0, 9_999_999_999_999);
        let m: NoticeMessage = serde_json::from_str(
            r#"{"content":"hi","timestamp":999999999999}"#).unwrap(); // 下界-1 → 秒
        assert_eq!(m.timestamp.0, 999_999_999_999_000);
        let m: NoticeMessage = serde_json::from_str(
            r#"{"content":"hi","timestamp":10000000000000}"#).unwrap(); // 上界+1 → 秒
        assert_eq!(m.timestamp.0, 10_000_000_000_000_000);
    }

    #[test]
    fn parse_payload_gzip_envelope_then_unfold() {
        // 组合路径:外部 JSON 的 content 为 gzip+base64,解码后又是嵌套 JSON 信封 → 接收路径一次归一
        let envelope = format!(r#"{{"title":"n","content":"{}"}}"#, "x".repeat(500));
        let (enc, encoding) = encode_content(&envelope, DEFAULT_GZIP_MIN_CHARS);
        assert_eq!(encoding.as_deref(), Some(CONTENT_ENCODING_GZIP_B64));
        let payload = format!(
            r#"{{"content":"{}","content_encoding":"{}"}}"#,
            enc, CONTENT_ENCODING_GZIP_B64
        );
        let m = parse_payload(payload.as_bytes());
        assert_eq!(m.title, "n");
        assert_eq!(m.content, "x".repeat(500));
        assert!(m.content_encoding.is_none());
    }

    #[test]
    fn parse_payload_already_unfolds_nested() {
        // parse_payload 内部串接 decode + unfold(接收路径一次归一)
        let m = parse_payload(
            br#"{"content":"{\"title\":\"T1\",\"content\":\"C1\"}"}"#);
        assert_eq!(m.title, "T1");
        assert_eq!(m.content, "C1");
    }

    #[test]
    fn unfold_nested_extracts_fields() {
        let mut m = NoticeMessage::new(
            r#"{"title":"T1","content":"C1","client":"web"}"#);
        assert!(unfold_nested(&mut m));
        assert_eq!(m.title, "T1");
        assert_eq!(m.content, "C1");
        assert_eq!(m.client.as_deref(), Some("web"));
    }

    #[test]
    fn unfold_ignores_plain_content() {
        let mut m = NoticeMessage::new("hello world");
        assert!(!unfold_nested(&mut m));
        assert_eq!(m.content, "hello world");
    }

    #[test]
    fn unfold_ignores_json_without_title_content() {
        let mut m = NoticeMessage::new(r#"{"foo":1}"#);
        assert!(!unfold_nested(&mut m));
    }

    #[test]
    fn flatten_extra_none_is_empty() {
        assert!(flatten_extra(None).is_empty());
    }

    #[test]
    fn flatten_extra_preserves_quotes_and_newlines_verbatim() {
        // 含引号与换行的字符串原样保留:不得 trim_matches('"') 误剥引号,不得转义
        let m = flatten_extra(Some(serde_json::json!({
            "quoted": "a \"quoted\" b\nc",
            "wrapped": "\"hi\"",
        })));
        assert_eq!(m.get("quoted").map(String::as_str), Some("a \"quoted\" b\nc"));
        assert_eq!(m.get("wrapped").map(String::as_str), Some("\"hi\""));
    }

    #[test]
    fn flatten_extra_nested_object_serializes_to_json_string() {
        let m = flatten_extra(Some(serde_json::json!({"a": {"b": 1}, "n": 42, "ok": true})));
        assert_eq!(m.get("a").map(String::as_str), Some(r#"{"b":1}"#));
        assert_eq!(m.get("n").map(String::as_str), Some("42"));
        assert_eq!(m.get("ok").map(String::as_str), Some("true"));
    }

    #[test]
    fn flatten_extra_scalar_and_string_go_to_value_key() {
        assert_eq!(
            flatten_extra(Some(serde_json::Value::String("hi".into()))),
            std::collections::HashMap::from([("value".into(), "hi".into())])
        );
        assert_eq!(
            flatten_extra(Some(serde_json::json!(42))),
            std::collections::HashMap::from([("value".into(), "42".into())])
        );
        assert_eq!(
            flatten_extra(Some(serde_json::json!([1, 2]))),
            std::collections::HashMap::from([("value".into(), "[1,2]".into())])
        );
    }
}
