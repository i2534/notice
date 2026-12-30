/// 纯协议层:wire 模型、编解码、topic 约定(零 IO)。
pub mod model;
pub mod topic;

pub use model::*;
pub use topic::*;

#[derive(Debug, thiserror::Error)]
pub enum ProtocolError {
    #[error("decode failed: {0}")]
    Decode(String),
    #[error("invalid topic: {0}")]
    InvalidTopic(String),
}

/// 发布主题校验:合法返回 Ok,否则 InvalidTopic。
pub fn validate_publish_topic(t: &str) -> Result<(), ProtocolError> {
    if topic::is_valid_publish_topic(t) {
        Ok(())
    } else {
        Err(ProtocolError::InvalidTopic(t.to_string()))
    }
}
