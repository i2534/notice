//! MQTT topic 常量与校验约定(纯函数,零 IO)。

/// 订阅所有通知的通配过滤器。
pub const SUBSCRIBE_ALL: &str = "notice/#";

/// 客户端订阅主题:notice/<client>
pub fn subscribe_topic(client: &str) -> String {
    format!("notice/{client}")
}

/// 客户端发布主题:notice/from-<client>
pub fn publish_topic(client: &str) -> String {
    format!("notice/from-{client}")
}

/// 发布主题校验:非空、≤65535 字节、不含 '#'/'+' 通配符(允许 '$' 前缀,如 Android 探测主题 $notice/ping)。
pub fn is_valid_publish_topic(t: &str) -> bool {
    !t.is_empty() && t.len() <= 65535 && !t.contains('#') && !t.contains('+')
}

/// 订阅过滤器校验:非空、≤65535 字节(允许通配符)。
pub fn is_valid_subscribe_filter(f: &str) -> bool {
    !f.is_empty() && f.len() <= 65535
}

/// 订阅过滤器 → 可发布主题(MQTT 禁止向含 #/+ 主题发布)。语义严格对齐 server webhook.go:topicForPublish。
pub fn topic_for_publish(filter: &str) -> String {
    let mut t = filter.trim().to_string();
    if let Some(i) = t.find('#') {
        // 与 Go strings.TrimSpace(topic[:i]) + strings.TrimSuffix("/") 一致:先 trim,再去【一个】尾斜杠。
        let s = t[..i].trim();
        t = s.strip_suffix('/').unwrap_or(s).to_string();
        if t.is_empty() {
            t = "notice".into();
        }
    }
    if t.contains('+') {
        t = t.split('/').map(|s| if s == "+" { "reply" } else { s }).collect::<Vec<_>>().join("/");
    }
    t
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn topic_builders() {
        assert_eq!(subscribe_topic("xiaoai"), "notice/xiaoai");
        assert_eq!(publish_topic("xiaoai"), "notice/from-xiaoai");
    }

    #[test]
    fn publish_topic_rules() {
        assert!(is_valid_publish_topic("notice/spike"));
        assert!(is_valid_publish_topic("$notice/ping")); // Android 探测主题
        assert!(!is_valid_publish_topic(""));
        assert!(!is_valid_publish_topic("notice/#"));
        assert!(!is_valid_publish_topic("notice/+"));
    }

    #[test]
    fn subscribe_filter_rules() {
        assert!(is_valid_subscribe_filter("notice/#"));
        assert!(is_valid_subscribe_filter("notice/+"));
        assert!(!is_valid_subscribe_filter(""));
    }

    #[test]
    fn publish_topic_65535_byte_boundary() {
        let t = "a".repeat(65535); // 恰好 65535 字节:合法
        assert!(is_valid_publish_topic(&t));
        assert!(!is_valid_publish_topic(&"a".repeat(65536))); // 65536 字节:非法
    }

    #[test]
    fn subscribe_filter_65535_byte_boundary() {
        let t = "a".repeat(65535);
        assert!(is_valid_subscribe_filter(&t));
        assert!(!is_valid_subscribe_filter(&"a".repeat(65536)));
    }
}
