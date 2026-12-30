use notice_protocol::model::{parse_payload, encode_content, CONTENT_ENCODING_GZIP_B64};
use notice_protocol::{ProtocolError, topic_for_publish, validate_publish_topic};

/// 各端现状 → 内核统一行为(见 spec §4.4)。样例为自构造报文,仅参照开源行为。
#[test]
fn contract_invalid_topic_rejected() {
    assert!(matches!(validate_publish_topic("notice/#"), Err(ProtocolError::InvalidTopic(_))));
    assert!(validate_publish_topic("$notice/ping").is_ok());
}

#[test]
fn contract_json_without_content_falls_back_to_raw() {
    // 缺 content 的 JSON:serde 必填失败 → 兜底为整段原文(与 hermes/Web 一致)
    let m = parse_payload(br#"{"title":"only-title"}"#);
    assert_eq!(m.content, r#"{"title":"only-title"}"#);
}

#[test]
fn contract_server_id_numeric() {
    // server InjectStoreIDIntoPayload 注入数字 id
    let m = parse_payload(br#"{"id":42,"title":"t","content":"c","timestamp":"2023-11-14T22:13:20Z"}"#);
    assert_eq!(m.id.as_deref(), Some("42"));
    assert_eq!(m.timestamp.0, 1_700_000_000_000);
}

#[test]
fn contract_client_timestamp_ms() {
    let m = parse_payload(br#"{"content":"c","timestamp":1700000000000}"#);
    assert_eq!(m.timestamp.0, 1_700_000_000_000);
}

#[test]
fn contract_android_second_heuristic() {
    let m = parse_payload(br#"{"content":"c","timestamp":1700000000}"#);
    assert_eq!(m.timestamp.0, 1_700_000_000_000);
}

#[test]
fn contract_nested_envelope() {
    // parse_payload 已串接 unfold(Task 4):一步展开
    let m = parse_payload(br#"{"content":"{\"title\":\"n\",\"content\":\"inner\"}"}"#);
    assert_eq!((m.title.as_str(), m.content.as_str()), ("n", "inner"));
}

#[test]
fn contract_gzip_min_chars_256() {
    let (_, enc) = encode_content("x".repeat(255), 256);
    assert!(enc.is_none());
    let (_, enc) = encode_content("x".repeat(256), 256);
    assert_eq!(enc.as_deref(), Some(CONTENT_ENCODING_GZIP_B64));
}

#[test]
fn contract_server_id_string() {
    // id 双形态(契约表):数字已由 contract_server_id_numeric 覆盖,字符串原样
    let m = parse_payload(br#"{"id":"abc","title":"t","content":"c"}"#);
    assert_eq!(m.id.as_deref(), Some("abc"));
}

#[test]
fn contract_topic_for_publish_golden() {
    assert_eq!(topic_for_publish("notice/#"), "notice");
    assert_eq!(topic_for_publish("notice/+"), "notice/reply");
    assert_eq!(topic_for_publish("notice/alert"), "notice/alert");
    assert_eq!(topic_for_publish("notice/foo/#"), "notice/foo");
    assert_eq!(topic_for_publish("notice/foo/+"), "notice/foo/reply");
    assert_eq!(topic_for_publish("notice/alert/sub"), "notice/alert/sub"); // 无通配原样
    assert_eq!(topic_for_publish("#"), "notice");
    assert_eq!(topic_for_publish("notice//#"), "notice/"); // 只去一个尾斜杠,对齐 Go TrimSuffix
    assert_eq!(topic_for_publish("notice/foo//#"), "notice/foo/"); // 多斜杠边界
    assert_eq!(topic_for_publish("  notice/#  "), "notice");
    assert_eq!(topic_for_publish("$notice/ping"), "$notice/ping");
    assert!(validate_publish_topic(&topic_for_publish("notice/#")).is_ok());
    assert!(validate_publish_topic(&topic_for_publish("notice/+")).is_ok());
}
