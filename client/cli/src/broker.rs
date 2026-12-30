//! `--broker` 解析与订阅配置组装(可单测,不依赖网络)。

use notice_mqtt::{MqttConfig, MqttTransport};

use crate::args::ListenArgs;

#[derive(Debug, PartialEq, Eq)]
pub struct BrokerAddr {
    pub transport: MqttTransport,
    pub host: String,
    pub port: u16,
}

/// 支持:
/// - 无 scheme:`host:port`(**端口必填**,与历史行为一致;仅 tcp),且 host 不得含 `:@/[]`;
/// - 带 scheme:`tcp|mqtt://`、`tls|mqtts://`、`ws://`、`wss://host[:port]`,
///   省略端口按 scheme 惯例(tcp 1883 / tls 8883 / ws 80 / wss 443),允许结尾一个 `/`。
///
/// 路径、userinfo、IPv6 字面量、端口 0 一律报错。
pub fn parse_broker(s: &str) -> Result<BrokerAddr, String> {
    let raw = s.trim();
    if raw.is_empty() {
        return Err("broker 不能为空".to_string());
    }

    if let Some((scheme, rest)) = raw.split_once("://") {
        let transport = match scheme.to_ascii_lowercase().as_str() {
            "tcp" | "mqtt" => MqttTransport::Tcp,   // mqtt/mqtts 为 CLI 专属别名(内核只认 tcp/tls/ws/wss)
            "tls" | "mqtts" => MqttTransport::Tls,
            "ws" => MqttTransport::Ws,
            "wss" => MqttTransport::Wss,
            other => {
                return Err(format!(
                    "不支持的 broker scheme: {other}(支持 tcp/mqtt/tls/mqtts/ws/wss)"
                ))
            }
        };
        let rest = rest.strip_suffix('/').unwrap_or(rest);
        let (host, port) = split_host_opt_port(rest)?;
        let port = port.unwrap_or(match transport {
            MqttTransport::Tcp => 1883,
            MqttTransport::Tls => 8883,
            MqttTransport::Ws => 80,
            MqttTransport::Wss => 443,
        });
        return Ok(BrokerAddr { transport, host, port });
    }

    // 无 scheme:保持历史严格性 —— 必须是 host:port,且只走 tcp
    let (host, port) = split_host_opt_port(raw)?;
    let port = port.ok_or_else(|| format!("broker 缺少端口(应为 host:port): {raw}"))?;
    Ok(BrokerAddr { transport: MqttTransport::Tcp, host, port })
}

/// `host[:port]` → `(host, Option<port>)`;两分支共用,显式拒绝 IPv6/路径/userinfo/端口 0。
fn split_host_opt_port(s: &str) -> Result<(String, Option<u16>), String> {
    if s.contains('/') {
        return Err(format!("broker 不支持路径: {s}"));
    }
    if s.contains('@') {
        return Err(format!("broker 不支持 userinfo: {s}"));
    }
    let (host, port) = match s.rsplit_once(':') {
        Some((h, p)) => (h, Some(p)),
        None => (s, None),
    };
    let host = host.trim();
    if host.is_empty() {
        return Err(format!("broker 缺少 host: {s}"));
    }
    if host.contains(':') || host.contains('[') || host.contains(']') {
        return Err(format!("broker 不支持 IPv6 字面量: {s}"));
    }
    let port = match port {
        None => None,
        Some(p) => {
            let n = p
                .trim()
                .parse::<u16>()
                .map_err(|_| format!("broker 端口非法: {p}"))?;
            if n == 0 {
                return Err("broker 端口不能为 0".to_string());
            }
            Some(n)
        }
    };
    Ok((host.to_string(), port))
}

/// 由 `ListenArgs` 组装 `MqttConfig`(把「接线」也变成可单测的纯逻辑)。
pub fn build_config(args: &ListenArgs) -> Result<MqttConfig, String> {
    let b = parse_broker(&args.broker)?;
    Ok(MqttConfig {
        host: b.host,
        port: b.port,
        transport: b.transport,
        token: args.token.clone().unwrap_or_default(),
        subscribe_topic: args.topic.clone(),
        client_id: crate::args::resolve_client_id(args.client_id.clone()),
        client_id_prefix: args.client_id_prefix.clone(),
        ..Default::default()
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use clap::Parser;

    fn a(t: MqttTransport, h: &str, p: u16) -> BrokerAddr {
        BrokerAddr { transport: t, host: h.to_string(), port: p }
    }

    #[test]
    fn bare_host_port_is_tcp() {
        assert_eq!(parse_broker("127.0.0.1:9091").unwrap(), a(MqttTransport::Tcp, "127.0.0.1", 9091));
        assert_eq!(parse_broker("broker.example:1900").unwrap(), a(MqttTransport::Tcp, "broker.example", 1900));
    }

    #[test]
    fn schemes_and_cli_aliases() {
        assert_eq!(parse_broker("tcp://h:1900").unwrap(), a(MqttTransport::Tcp, "h", 1900));
        assert_eq!(parse_broker("mqtt://h:1900").unwrap(), a(MqttTransport::Tcp, "h", 1900));
        assert_eq!(parse_broker("tls://h:8883").unwrap(), a(MqttTransport::Tls, "h", 8883));
        assert_eq!(parse_broker("mqtts://h:8883").unwrap(), a(MqttTransport::Tls, "h", 8883));
        assert_eq!(parse_broker("ws://h:9092").unwrap(), a(MqttTransport::Ws, "h", 9092));
        assert_eq!(parse_broker("wss://h:7777").unwrap(), a(MqttTransport::Wss, "h", 7777));
    }

    #[test]
    fn omitted_port_uses_scheme_default() {
        assert_eq!(parse_broker("tcp://h").unwrap(), a(MqttTransport::Tcp, "h", 1883));
        assert_eq!(parse_broker("tls://h").unwrap(), a(MqttTransport::Tls, "h", 8883));
        assert_eq!(parse_broker("ws://h").unwrap(), a(MqttTransport::Ws, "h", 80));
        assert_eq!(parse_broker("wss://h").unwrap(), a(MqttTransport::Wss, "h", 443));
    }

    #[test]
    fn trailing_slash_ok_real_path_rejected() {
        assert_eq!(parse_broker("wss://h:7777/").unwrap(), a(MqttTransport::Wss, "h", 7777));
        assert!(parse_broker("wss://h:7777/mqtt").is_err());
        assert!(parse_broker("host/foo:9091").is_err());
    }

    #[test]
    fn ipv6_userinfo_port0_rejected() {
        assert!(parse_broker("wss://[::1]:7777").is_err());
        assert!(parse_broker("[::1]:9091").is_err());
        assert!(parse_broker("::1").is_err());
        assert!(parse_broker("wss://user@h:7777").is_err());
        assert!(parse_broker("h:0").is_err());
    }

    #[test]
    fn invalid_inputs_error() {
        assert!(parse_broker("").is_err());
        assert!(parse_broker("foo://h").is_err());
        assert!(parse_broker("wss://").is_err());
        assert!(parse_broker("wss://h:not-a-port").is_err());
        assert!(parse_broker("h").is_err());          // 无 scheme 必须带端口(保持历史严格性)
    }

    #[test]
    fn build_config_wires_transport() {
        // 接线回归:仅靠 parse_broker 的单测抓不到「subscribe.rs 忘了传 transport」
        let cli = crate::args::Cli::parse_from([
            "notice-cli", "listen", "--broker", "wss://h:7777", "--token", "tok", "--topic", "notice/#",
        ]);
        let args = match cli.command {
            crate::args::Command::Listen(a) => a,
            _ => unreachable!("仅测试 listen"),
        };
        let cfg = build_config(&args).unwrap();
        assert_eq!(cfg.transport, MqttTransport::Wss);
        assert_eq!(cfg.host, "h");
        assert_eq!(cfg.port, 7777);
        assert_eq!(cfg.token, "tok");
    }
}
