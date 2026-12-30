pub mod rumqtt;
#[cfg(feature = "backend-rustmqtt")]
pub mod rustmqtt;
// WASM 专用:浏览器 WebSocket → embedded_io_async 传输(供 rust_mqtt::Client 作 transport)。
#[cfg(all(feature = "backend-rustmqtt", target_arch = "wasm32"))]
pub mod ws_transport;
// 原生 WS/WSS:驱动任务 + 有界通道桥(tungstenite 帧流 -> embedded_io_async 字节流)。
#[cfg(all(feature = "backend-rustmqtt", not(target_arch = "wasm32")))]
pub mod ws_native;

use std::sync::Arc;
use crate::{ConnectionState, MqttError, MqttEventListener};

#[allow(async_fn_in_trait)]
pub trait MqttBackend: Send + Sync {
    fn set_listener(&self, l: Arc<dyn MqttEventListener>);
    async fn connect(&self) -> Result<(), MqttError>;
    async fn disconnect(&self) -> Result<(), MqttError>;
    async fn publish(&self, topic: &str, payload: Vec<u8>) -> Result<(), MqttError>;
    async fn probe_alive(&self) -> bool;
    async fn force_reconnect(&self) -> Result<(), MqttError>;
    fn state(&self) -> ConnectionState;
    fn session_resumed(&self) -> bool;
}

// 互斥条件：rumqtt 分支要求 not(feature=backend-rustmqtt)，避免 --all-features 重复定义（该模式不支持）。
#[cfg(all(feature = "backend-rumqtt", not(target_arch = "wasm32"), not(feature = "backend-rustmqtt")))]
pub type SelectedBackend = rumqtt::RumqttBackend;
// rustmqtt 分支：feature 启用即选定 RustmqttBackend（与 rumqtt 分支互斥）。
#[cfg(feature = "backend-rustmqtt")]
pub type SelectedBackend = rustmqtt::RustmqttBackend;

#[cfg(all(feature = "backend-rustmqtt", not(target_arch = "wasm32")))]
pub mod tls;
#[cfg(all(feature = "backend-rustmqtt", not(target_arch = "wasm32")))]
pub mod native_io;
