//! WASM 分支:浏览器 WebSocket → `embedded_io_async::{Read, Write}` 传输适配。
//!
//! 供 `rust_mqtt::Client` 作 transport(单态化 N = WsTransport,与原生
//! `FromTokio<TcpStream>` 是不同 Client 类型)。连接留待 M4 真机验证(spec §5 已实测该
//! 模式可行:连 `ws://127.0.0.1:9092/`、订阅、发布、回环)。
//!
//! 设计:
//! - `WebSocket::new_with_str(url, "mqtt")`(子协议 mqtt)+ `set_binary_type(Arraybuffer)`;
//! - onmessage → `js_sys::Uint8Array` → 有界 `futures::mpsc` 收帧(读侧 `read` 从
//!   buffer/通道取帧拷贝;有界通道背压:满则视为传输故障,close 让读侧感知断连);
//! - onopen → oneshot Ok;onerror/onclose → 关通道 + 通知 connect() 失败(不会挂死);
//! - `write` = `ws.send_with_u8_array(buf)`(同步投递,`flush` 为 no-op);
//! - 持有 `ClosureBundle` 防 closure 被回收;Drop 时清 JS 回调 + `close()`。
//! - 全部为单线程 wasm 语义,用 `Rc<RefCell>` 承载闭包共享状态(不要求 Send,
//!   `spawn_local` 驱动,见 rustmqtt.rs wasm 分支)。

#![cfg(all(feature = "backend-rustmqtt", target_arch = "wasm32"))]

use std::cell::RefCell;
use std::rc::Rc;

use embedded_io_async::{ErrorType, Read, Write};
use futures::channel::{mpsc, oneshot};
use futures::StreamExt;
use wasm_bindgen::prelude::*;
use wasm_bindgen::JsCast;

/// 帧通道消息:Ok(帧字节) / Err(连接错误,onerror/onclose 置入)。
type FrameMsg = Result<Vec<u8>, WsErr>;

/// 传输错误(embedded_io::Error,Kind 恒 Other——MQTT 层仅关心成败)。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum WsErr {
    /// `WebSocket::new` 构造失败(非法 URL 等)
    Connect,
    /// 打开失败(onerror;或 open oneshot 被取消)
    Open,
    /// 连接已关闭(onclose)
    Closed,
    /// `send_with_u8_array` 失败
    Send,
    /// onmessage 收到非 ArrayBuffer 帧(mqtt 子协议下不应出现)
    Frame,
}

impl core::fmt::Display for WsErr {
    fn fmt(&self, f: &mut core::fmt::Formatter<'_>) -> core::fmt::Result {
        write!(f, "{self:?}")
    }
}

impl core::error::Error for WsErr {}

impl embedded_io_async::Error for WsErr {
    fn kind(&self) -> embedded_io_async::ErrorKind {
        embedded_io_async::ErrorKind::Other
    }
}

/// 浏览器 WebSocket 适配:把帧流呈现为有序、无丢失的字节流(embedded_io_async 语义)。
pub struct WsTransport {
    ws: web_sys::WebSocket,
    /// 收帧通道(onmessage → try_send;onerror/onclose → 关通道 → read 见 EOF/Err)
    rx: mpsc::Receiver<FrameMsg>,
    /// 当前帧未消费完的字节
    frame: Vec<u8>,
    /// frame 中已消费偏移
    pos: usize,
    /// 持有 JS 回调防回收(Drop 时闭包 Drop 会自动 invalidate,这里再显式清 handler + close)
    _closures: ClosureBundle,
}

/// JS 回调包:必须与 ws 同生命周期,防止闭包被 GC 回收(字段仅持有,永不读取——
/// 存活即目的,故 allow(dead_code))。
#[allow(dead_code)]
struct ClosureBundle {
    onopen: Closure<dyn FnMut()>,
    onmessage: Closure<dyn FnMut(web_sys::MessageEvent)>,
    onerror: Closure<dyn FnMut(web_sys::ErrorEvent)>,
    onclose: Closure<dyn FnMut(web_sys::CloseEvent)>,
}

impl WsTransport {
    /// 打开 WebSocket(子协议 "mqtt")并等待 onopen;onerror/onclose 也会解开 open oneshot,
    /// 故失败路径不会挂死。
    pub async fn connect(url: &str) -> Result<Self, WsErr> {
        let ws = web_sys::WebSocket::new_with_str(url, "mqtt").map_err(|_| WsErr::Connect)?;
        // 二进制帧以 ArrayBuffer 交付(而非 Blob,便于同步转 Uint8Array)
        ws.set_binary_type(web_sys::BinaryType::Arraybuffer);

        // 有界收帧通道(背压:读侧停滞时不再无限积压;满则视为传输故障)
        let (frame_tx, frame_rx) = mpsc::channel::<FrameMsg>(64);
        // open 信号:onopen → Ok;onerror/onclose → Err
        let (open_tx, open_rx) = oneshot::channel::<Result<(), WsErr>>();

        // 闭包共享可变状态(单线程 wasm,Rc/RefCell 即可;不要求 Send)
        let frame_tx = Rc::new(RefCell::new(frame_tx));
        let open_flag = Rc::new(RefCell::new(Some(open_tx)));

        // onopen:通知 connect() 打开成功
        let onopen = {
            let open_flag = open_flag.clone();
            Closure::<dyn FnMut()>::wrap(Box::new(move || {
                if let Some(tx) = open_flag.borrow_mut().take() {
                    let _ = tx.send(Ok(()));
                }
            }))
        };
        // onmessage:ArrayBuffer → Vec<u8> → 帧通道
        let onmessage = {
            let frame_tx = frame_tx.clone();
            let ws2 = ws.clone();
            Closure::<dyn FnMut(web_sys::MessageEvent)>::wrap(Box::new(move |ev: web_sys::MessageEvent| {
                let data = ev.data();
                if !data.is_instance_of::<js_sys::ArrayBuffer>() {
                    // 非二进制帧(mqtt 子协议下不应出现文本帧):忽略
                    return;
                }
                let arr = js_sys::Uint8Array::new(&data);
                let frame: Vec<u8> = arr.to_vec();
                let mut tx = frame_tx.borrow_mut();
                if tx.try_send(Ok(frame)).is_err() {
                    // 通道满(读侧停滞)或已关 → 关闭传输:close 触发 onclose,读侧感知断连
                    tx.close_channel();
                    let _ = ws2.close();
                }
            }))
        };
        // onerror / onclose:通知 open oneshot(Err)+ 帧通道置错并关闭
        let onerror = {
            let open_flag = open_flag.clone();
            let frame_tx = frame_tx.clone();
            Closure::<dyn FnMut(web_sys::ErrorEvent)>::wrap(Box::new(move |_ev: web_sys::ErrorEvent| {
                if let Some(tx) = open_flag.borrow_mut().take() {
                    let _ = tx.send(Err(WsErr::Open));
                }
                let mut tx = frame_tx.borrow_mut();
                if tx.try_send(Err(WsErr::Open)).is_err() {
                    tx.close_channel();
                }
            }))
        };
        let onclose = {
            let open_flag = open_flag.clone();
            let frame_tx = frame_tx.clone();
            Closure::<dyn FnMut(web_sys::CloseEvent)>::wrap(Box::new(move |_ev: web_sys::CloseEvent| {
                if let Some(tx) = open_flag.borrow_mut().take() {
                    let _ = tx.send(Err(WsErr::Closed));
                }
                let mut tx = frame_tx.borrow_mut();
                if tx.try_send(Err(WsErr::Closed)).is_err() {
                    tx.close_channel();
                }
            }))
        };

        // 注册回调(闭包由 WsTransport 持有,防回收)
        ws.set_onopen(Some(onopen.as_js_value().unchecked_ref()));
        ws.set_onmessage(Some(onmessage.as_js_value().unchecked_ref()));
        ws.set_onerror(Some(onerror.as_js_value().unchecked_ref()));
        ws.set_onclose(Some(onclose.as_js_value().unchecked_ref()));

        // 半开连接清理守卫(M4-6):connect future 可能在等待 onopen 时被外部放弃(wasm
        // connect 阶段超时竞速时 select 丢弃本 future)——此时 WebSocket 尚未包装进
        // WsTransport,仅 drop Rust 侧句柄/闭包不会关闭 JS 侧连接,会残留半开连接。
        // 守卫持有 ws 克隆,drop 时清回调 + close(与失败 return 路径共用 clear_handlers,
        // 成为唯一清理路径:失败返回与 future 被 drop 两条路径都由守卫兜底)。
        // 声明在最末 → future 被 drop 时逆序先于闭包释放,清回调后闭包才回收(防
        // 「closure invoked after being dropped」panic,与 sleep_ms 的 TimerGuard 同款
        // 顺序保证)。成功构造 WsTransport 前必须解除(置 None),否则守卫 drop 会立刻
        // 关闭刚建好的连接。
        struct WsOpenGuard(Option<web_sys::WebSocket>);
        impl Drop for WsOpenGuard {
            fn drop(&mut self) {
                if let Some(ws) = self.0.take() {
                    WsTransport::clear_handlers(&ws);
                }
            }
        }
        let mut ws_guard = WsOpenGuard(Some(ws.clone()));

        match open_rx.await {
            Ok(Ok(())) => {
                // 成功:解除守卫,把 ws 与闭包移交 WsTransport(连接生命周期转由
                // WsTransport 持有,其 Drop 负责关闭;守卫置 None 后 drop 为 no-op)
                ws_guard.0 = None;
                Ok(WsTransport {
                    ws,
                    rx: frame_rx,
                    frame: Vec::new(),
                    pos: 0,
                    _closures: ClosureBundle { onopen, onmessage, onerror, onclose },
                })
            }
            Ok(Err(e)) => Err(e),
            Err(_) => Err(WsErr::Open),
        }
    }

    /// 清 JS 回调并尽力关闭 ws(connect 失败/超时放弃路径的 WsOpenGuard 与 WsTransport::Drop
    /// 共用;失败或超时时 WsTransport 未构造,由 connect 内守卫在 drop 时调用,防闭包
    /// 释放后 JS 侧再触发)。
    fn clear_handlers(ws: &web_sys::WebSocket) {
        ws.set_onopen(None);
        ws.set_onmessage(None);
        ws.set_onerror(None);
        ws.set_onclose(None);
        let _ = ws.close();
    }
}

impl ErrorType for WsTransport {
    type Error = WsErr;
}

impl Read for WsTransport {
    /// 先消费当前帧剩余字节,再取下一帧拷贝(空帧跳过)。通道关闭(onerror/onclose)→ 返回
    /// Err;所有 sender 已 drop → Ok(0) EOF。
    async fn read(&mut self, buf: &mut [u8]) -> Result<usize, Self::Error> {
        if buf.is_empty() {
            return Ok(0);
        }
        if self.pos < self.frame.len() {
            let n = buf.len().min(self.frame.len() - self.pos);
            buf[..n].copy_from_slice(&self.frame[self.pos..self.pos + n]);
            self.pos += n;
            return Ok(n);
        }
        loop {
            match self.rx.next().await {
                Some(Ok(frame)) => {
                    if frame.is_empty() {
                        continue;
                    }
                    let n = buf.len().min(frame.len());
                    buf[..n].copy_from_slice(&frame[..n]);
                    self.frame = frame;
                    self.pos = n;
                    return Ok(n);
                }
                Some(Err(e)) => return Err(e),
                None => return Ok(0), // 通道关闭 → EOF
            }
        }
    }
}

impl Write for WsTransport {
    /// WebSocket send 为同步投递(数据被拷贝进 JS 侧),整段成功即返回 buf.len()。
    async fn write(&mut self, buf: &[u8]) -> Result<usize, Self::Error> {
        self.ws.send_with_u8_array(buf).map_err(|_| WsErr::Send)?;
        Ok(buf.len())
    }

    async fn flush(&mut self) -> Result<(), Self::Error> {
        Ok(()) // 无内部缓冲
    }
}

impl Drop for WsTransport {
    fn drop(&mut self) {
        // 清 JS 回调(防 Closure 释放后 ws 仍引用 → 二次调用),再尽力关闭连接
        Self::clear_handlers(&self.ws);
    }
}
