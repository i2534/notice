//! Web/WASM 协议面纯 Rust 部分(原 `notice-web` crate 合并而来,单一 WASM 产物)。
//!
//! `wasm.rs` 的 `#[wasm_bindgen]` 导出函数(`decodePayloadJson` 等)委托本模块的
//! `decode_payload_dto` / `encode_content_dto` / `default_min_chars` /
//! `is_valid_publish_topic`。本模块不依赖 wasm-bindgen,原生目标也可编译与单测。
//!
//! 导出 JSON 结构与原 `notice-web` 100% 一致:camelCase,`extra` 用
//! `HashMap<String,String>`(归一规则见 `notice_protocol::model::flatten_extra`)。

use std::collections::HashMap;

use notice_protocol::model::{encode_content as proto_encode, flatten_extra, parse_payload as proto_parse};
use notice_protocol::{is_valid_publish_topic as proto_is_valid, DEFAULT_GZIP_MIN_CHARS};

/// 消息 DTO;extra 用 HashMap<String,String>,转换规则见 `flatten_extra`。
#[derive(Clone, Debug, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct NoticeMessageWasm {
    pub title: String,
    pub content: String,
    pub content_encoding: Option<String>,
    pub extra: HashMap<String, String>,
    pub timestamp_ms: i64,
    pub client: Option<String>,
    pub id: Option<String>,
}

/// 发送压缩结果。
#[derive(Clone, Debug, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct EncodeResult {
    pub content: String,
    pub content_encoding: Option<String>,
}

/// 解析 JSON payload → gzip 解码 → 嵌套展开 → 归一化消息。内核 parse_payload 永不失败,故不返回 Result。
pub fn decode_payload_dto(raw: String) -> NoticeMessageWasm {
    let m = proto_parse(raw.as_bytes());
    NoticeMessageWasm {
        title: m.title,
        content: m.content,
        content_encoding: m.content_encoding,
        extra: flatten_extra(m.extra),
        timestamp_ms: m.timestamp.0,
        client: m.client,
        id: m.id,
    }
}

/// 发送压缩:按内核阈值语义(gzip+base64)。
pub fn encode_content_dto(content: String, min_chars: u32) -> EncodeResult {
    let (c, enc) = proto_encode(content, min_chars as usize);
    EncodeResult { content: c, content_encoding: enc }
}

pub fn default_min_chars() -> u32 {
    DEFAULT_GZIP_MIN_CHARS as u32
}

pub fn is_valid_publish_topic(t: String) -> bool {
    proto_is_valid(&t)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_encode_decode() {
        let long = "通知内容 ".repeat(80);
        let enc = encode_content_dto(long.clone(), 256);
        assert_eq!(enc.content_encoding.as_deref(), Some("gzip+base64"));
        let dec = decode_payload_dto(format!(
            r#"{{"title":"t","content":{},"content_encoding":"gzip+base64","timestamp":1700000000000,"client":"web","id":1}}"#,
            serde_json::to_string(&enc.content).unwrap()
        ));
        assert_eq!(dec.content, long);
        assert_eq!(dec.timestamp_ms, 1700000000000);
        assert_eq!(dec.id.as_deref(), Some("1"));
    }

    #[test]
    fn nested_unfold() {
        let nested = decode_payload_dto(r#"{"title":"外层","content":"{\"title\":\"内层\",\"content\":\"深层\"}"}"#.into());
        assert_eq!(nested.title, "内层");
        assert_eq!(nested.content, "深层");
    }

    #[test]
    fn decode_preserves_extra_quotes_verbatim() {
        // 含引号/换行的 extra 值原样保留(经 flatten_extra,不做 trim_matches('"'))
        let dec = decode_payload_dto(r#"{"content":"c","extra":{"q":"a \"quoted\" b\nc"}}"#.into());
        assert_eq!(dec.extra.get("q").map(String::as_str), Some("a \"quoted\" b\nc"));
    }
}
