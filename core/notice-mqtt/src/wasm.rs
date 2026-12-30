//! 浏览器 wasm 薄门面:把 `notice_mqtt::MqttClient` 以 wasm-bindgen 导出为 `WasmMqttClient`。
//!
//! 设计要点:
//! - 仅 `backend-rustmqtt` feature + wasm32 目标编译(与 wasm 后端 rustmqtt.rs 同门控);
//!   协议面(`decodePayloadJson` 等,原 `notice-web`)已合并为本 crate 的单一 WASM 产物,
//!   委托 `crate::protocol_wasm` 的纯 Rust 实现。
//! - `WasmMqttClient` 内部持 `MqttClient`(Arc<SelectedBackend>,克隆共享同一事件循环);
//!   每个 `new(...)` 构造一个独立实例(host/port/token/topic/client_id_prefix → MqttConfig)。
//! - 订阅由 `cfg.subscribe_topic` 在 connect 时自动完成(后端契约),门面**不暴露** subscribe。
//! - async 门面方法(connect/disconnect/publish)返回 Promise<boolean>:wasm-bindgen 0.2.118
//!   内建 async fn 支持(经 wasm-bindgen-futures 转 Promise,无需 async feature);Ok→true,Err→false。
//! - `set_listener` 接收 JS 回调(js_sys::Function):内部 adapter `JsListener` impl
//!   `MqttEventListener`,把 on_message/on_connection_state 分发到 JS;回调在锁外调用
//!   (沿用后端 listener 分发约定),JS 回调抛错仅 console.error,不 panic、不阻塞事件循环。

#![cfg(all(feature = "backend-rustmqtt", target_arch = "wasm32"))]

use std::sync::Arc;

use notice_protocol::model::NoticeMessage;
use wasm_bindgen::prelude::*;

use crate::MqttTransport;
use crate::{ConnectionState, MqttClient, MqttConfig, MqttEventListener};

/// 连接状态 → JS 契约字符串(disconnected/connecting/connected/reconnecting:<n>)。
fn state_string(st: ConnectionState) -> String {
    match st {
        ConnectionState::Disconnected => "disconnected".to_owned(),
        ConnectionState::Connecting => "connecting".to_owned(),
        ConnectionState::Connected => "connected".to_owned(),
        ConnectionState::Reconnecting { attempt } => format!("reconnecting:{attempt}"),
    }
}

/// JS 回调 adapter:impl `MqttEventListener`,持有 js_sys::Function(引用保持 JS 函数存活,
/// 无需 Closure——回调由 JS 侧提供,仅存储并调用)。on_message(topic, messageJson, rawText)、
/// on_state(state);回调抛错仅 console.error,不 panic。
struct JsListener {
    on_message: js_sys::Function,
    on_state: js_sys::Function,
}

impl MqttEventListener for JsListener {
    fn on_message(&self, topic: String, message: NoticeMessage, raw_payload: String) {
        // messageJson:NoticeMessage 已由后端 parse_payload 归一(解压/嵌套展开),再序列化回 JSON 字符串
        let message_json = serde_json::to_string(&message).unwrap_or_else(|_| "{}".to_owned());
        let this = JsValue::UNDEFINED;
        let args = js_sys::Array::new();
        args.push(&JsValue::from_str(&topic));
        args.push(&JsValue::from_str(&message_json));
        args.push(&JsValue::from_str(&raw_payload));
        if let Err(e) = self.on_message.apply(&this, &args) {
            web_sys::console::error_1(&e);
        }
    }

    fn on_connection_state(&self, state: ConnectionState) {
        let this = JsValue::UNDEFINED;
        if let Err(e) = self.on_state.call1(&this, &JsValue::from_str(&state_string(state))) {
            web_sys::console::error_1(&e);
        }
    }
}

/// wasm-bindgen 薄门面:浏览器 JS 侧 MQTT 客户端(接口契约见 M4-2 brief,不得漂移)。
#[wasm_bindgen]
pub struct WasmMqttClient {
    inner: MqttClient,
}

#[wasm_bindgen]
impl WasmMqttClient {
    /// 构造客户端:host/port/token/topic(订阅主题,connect 时自动订阅)/client_id_prefix。
    #[wasm_bindgen(constructor)]
    pub fn new(
        host: String,
        port: u16,
        token: String,
        topic: String,
        client_id_prefix: String,
    ) -> WasmMqttClient {
        let cfg = MqttConfig {
            host,
            port,
            token,
            subscribe_topic: topic,
            keep_alive: 30,
            clean_session: false,
            client_id: None,
            client_id_prefix,
            session_expiry_secs: 86400,
            transport: MqttTransport::Tcp,
            extra_tls_root_pem: None,
        };
        WasmMqttClient { inner: MqttClient::new(cfg) }
    }

    /// 连接:ConnAck + SubAck 契约均确认后 resolve true;失败/超时 resolve false。
    /// 幂等:事件循环已运行时按当前状态返回(Connected→true,否则 false)。
    #[wasm_bindgen]
    pub async fn connect(&self) -> bool {
        self.inner.connect().await.is_ok()
    }

    /// 断开:置 shutdown 停止事件循环、清理连接;resolve true(尽力而为)。
    /// 断开后可再次 connect 全新启动。
    #[wasm_bindgen]
    pub async fn disconnect(&self) -> bool {
        self.inner.disconnect().await.is_ok()
    }

    /// 发布通知:validate topic → encode(短内容不压缩)→ NoticeMessage → JSON → publish;
    /// QoS 由后端自决(K3)。resolve true = PUBACK 契约确认;false = 失败(未连接/校验失败/超时)。
    #[wasm_bindgen]
    pub async fn publish(&self, topic: String, content: String) -> bool {
        self.inner.publish(&topic, content).await.is_ok()
    }

    /// 连接状态字符串:disconnected/connecting/connected/reconnecting:<n>。
    #[wasm_bindgen]
    pub fn state(&self) -> String {
        state_string(self.inner.state())
    }

    /// 本次连接是否 broker 恢复会话(ConnAck.session_present=true)。
    #[wasm_bindgen]
    pub fn session_resumed(&self) -> bool {
        self.inner.session_resumed()
    }

    /// 注册 JS 回调:on_message(topic, messageJson, rawText)、on_state(state);可多次调用替换。
    /// 回调在事件循环锁外分发(沿用后端 listener 约定),JS 回调需轻量(仅投递/入队),不得阻塞。
    #[wasm_bindgen]
    pub fn set_listener(&self, on_message: js_sys::Function, on_state: js_sys::Function) {
        self.inner
            .set_listener(Arc::new(JsListener { on_message, on_state }));
    }
}

/// 协议面导出(原 `notice-web` crate,已合并为单一 WASM 产物;JSON 结构 100% 一致)。
/// 纯 Rust 实现见 `crate::protocol_wasm`(原生亦可单测)。
#[wasm_bindgen(js_name = decodePayloadJson)]
pub fn decode_payload_json(raw: String) -> String {
    serde_json::to_string(&crate::protocol_wasm::decode_payload_dto(raw)).unwrap_or_else(|_| "{}".to_owned())
}

#[wasm_bindgen(js_name = encodeContentJson)]
pub fn encode_content_json(content: String, min_chars: u32) -> String {
    serde_json::to_string(&crate::protocol_wasm::encode_content_dto(content, min_chars))
        .unwrap_or_else(|_| "{}".to_owned())
}

#[wasm_bindgen(js_name = defaultMinChars)]
pub fn wasm_default_min_chars() -> u32 {
    crate::protocol_wasm::default_min_chars()
}

#[wasm_bindgen(js_name = isValidPublishTopic)]
pub fn wasm_is_valid_publish_topic(t: String) -> bool {
    crate::protocol_wasm::is_valid_publish_topic(t)
}
