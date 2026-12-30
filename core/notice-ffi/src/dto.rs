use notice_protocol::model::{flatten_extra, NoticeMessage as Internal};

use crate::NoticeMessage;

/// 内部模型 → FFI DTO(下行消息)。
///
/// extra 归一规则见 `notice_protocol::model::flatten_extra`。
pub fn from_internal(m: Internal) -> NoticeMessage {
    let extra = flatten_extra(m.extra);
    NoticeMessage {
        title: m.title,
        content: m.content,
        extra,
        timestamp_ms: m.timestamp.0,
        client: m.client,
        id: m.id,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn dto_extra_nested_to_json_string() {
        let internal = notice_protocol::model::NoticeMessage {
            content: "c".into(),
            extra: Some(serde_json::json!({"a": {"b": 1}})),
            ..Default::default()
        };
        let dto = from_internal(internal);
        assert_eq!(dto.extra.get("a").map(String::as_str), Some("{\"b\":1}"));
    }

    #[test]
    fn dto_timestamp_roundtrip() {
        let internal = notice_protocol::model::NoticeMessage {
            content: "c".into(),
            timestamp: notice_protocol::model::Timestamp(1700000000000),
            ..Default::default()
        };
        let dto = from_internal(internal);
        assert_eq!(dto.timestamp_ms, 1_700_000_000_000);
    }
}
