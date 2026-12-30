#![cfg(all(feature = "backend-rustmqtt", not(target_arch = "wasm32")))]

//! 原生 WS/WSS 传输桥:tungstenite 帧流 <-> embedded_io_async 字节流。
//!
//! 与 wasm 版(backend/ws_transport.rs)的关键差异:wasm 靠浏览器事件回调推帧,原生没有等价物,
//! 故自建**驱动任务**(持 WebSocketStream,select 读写两路),用有界通道把帧送进读侧;
//! 通道满 = 传输故障 —— 驱动任务会 close,读侧立即感知(与 wasm 口径一致)。

use std::sync::Arc;
use std::time::Duration;

use embedded_io_async::{ErrorType, Read, Write};
use futures::{SinkExt, StreamExt};
use tokio::sync::mpsc;
use tokio::task::JoinHandle;
use tokio_tungstenite::tungstenite::client::IntoClientRequest;
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::{connect_async_tls_with_config, Connector};

use crate::backend::native_io::NativeIoError;
use crate::MqttError;

const CHANNEL_CAP: usize = 32;

/// 入站通道满(传输故障)时向对端发 Close 的等待上限。对端不读/TCP 写缓冲满时,
/// 无界 `send(Close).await` 会永久挂起 → `in_tx` 不被 drop → 读侧 drain 完 CHANNEL_CAP
/// 帧后 `recv()` 永远 pending(静默挂起),违背 spec K3「通道满 = 传输故障,读侧立即感知」。
/// 300ms 足够正常对端收下 Close;超时无条件 break,保证有界停顿。
const CLOSE_TIMEOUT: Duration = Duration::from_millis(300);

/// 出站数据帧发送的等待上限。该 await 位于 select! 分支体内,无界阻塞会停止轮询
/// `source.next()`,单向 WS 上可致双向停滞。5s 量级覆盖正常网络抖动;超时/出错一律
/// 把错误送达读侧并有界退出。
const WRITE_TIMEOUT: Duration = Duration::from_secs(5);

pub(crate) struct WsBridge {
    inbound: mpsc::Receiver<Result<Vec<u8>, NativeIoError>>,
    outbound: mpsc::Sender<Vec<u8>>,
    task: JoinHandle<()>,
    pending: Vec<u8>,
    offset: usize,
}

impl Drop for WsBridge {
    fn drop(&mut self) {
        self.task.abort();
    }
}

/// 连接 WS(client_config=None)或 WSS(client_config=Some)(见 spec K3:显式 Connector,发子协议 mqtt,根路径)。
pub(crate) async fn connect_ws(
    url: &str,
    client_config: Option<Arc<rustls::ClientConfig>>,
) -> Result<WsBridge, MqttError> {
    let mut request = url.into_client_request().map_err(|_| MqttError::Connect)?;
    request
        .headers_mut()
        .insert("Sec-WebSocket-Protocol", "mqtt".parse().expect("静态头合法"));
    let connector = client_config.map(Connector::Rustls);
    let (stream, _resp) = connect_async_tls_with_config(request, None, false, connector)
        .await
        .map_err(|_| MqttError::Connect)?;

    let (in_tx, inbound) = mpsc::channel::<Result<Vec<u8>, NativeIoError>>(CHANNEL_CAP);
    let (outbound, mut out_rx) = mpsc::channel::<Vec<u8>>(CHANNEL_CAP);

    // 在 actor 所在 tokio 运行时里起驱动任务(actor future 自身非 Send,不能 spawn 自己)。
    let task = tokio::spawn(async move {
        let (mut sink, mut source) = stream.split();
        loop {
            tokio::select! {
                frame = source.next() => match frame {
                    Some(Ok(Message::Binary(bytes))) => {
                        // tungstenite 0.25+ 帧载荷是 Bytes,读侧通道仍是 Vec<u8>(内核 IO 口径)。
                        if let Err(mpsc::error::TrySendError::Full(_)) = in_tx.try_send(Ok(bytes.to_vec())) {
                            // 读侧通道满 = 传输故障(fail-fast)。Close 必须**有界**发送:
                            // 对端不读/TCP 写缓冲满时无界 await 会永久挂起,in_tx 不被 drop,
                            // 读侧 drain 完 CHANNEL_CAP 帧后 recv() 永远 pending(静默挂起)。
                            let _ = tokio::time::timeout(CLOSE_TIMEOUT, sink.send(Message::Close(None))).await;
                            break;
                        }
                    }
                    Some(Ok(Message::Ping(payload))) => {
                        // Pong 是出站写,与数据帧同口径:必须在 select! 分支内有界发送 ——
                        // 无界 await 会停止轮询 source.next(),单向 WS 上可致双向停滞;
                        // 超时/出错一律把错误送达读侧并有界退出(K3"有界停顿后必有错误")。
                        match tokio::time::timeout(WRITE_TIMEOUT, sink.send(Message::Pong(payload))).await {
                            Ok(Ok(())) => {}
                            _ => {
                                let _ = in_tx.send(Err(NativeIoError::Ws("write timeout".into()))).await;
                                break;
                            }
                        }
                    }
                    Some(Ok(Message::Close(_))) | None => {
                        let _ = in_tx.send(Err(NativeIoError::Ws("ws closed".into()))).await;
                        break;
                    }
                    Some(Ok(_)) => {}
                    Some(Err(err)) => {
                        let _ = in_tx.send(Err(NativeIoError::Ws(err.to_string()))).await;
                        break;
                    }
                },
                outgoing = out_rx.recv() => match outgoing {
                    Some(bytes) => {
                        // 出站写必须有界:该 await 在 select! 分支体内,无界阻塞会停止轮询
                        // source.next(),单向 WS 上可致双向停滞。超时/出错一律把错误送达读侧。
                        // 出站通道是 Vec<u8>,tungstenite 0.25+ 需要 Bytes(From<Vec<u8>> 零拷贝)。
                        match tokio::time::timeout(WRITE_TIMEOUT, sink.send(Message::Binary(bytes.into()))).await {
                            Ok(Ok(())) => {}
                            _ => {
                                let _ = in_tx.send(Err(NativeIoError::Ws("write timeout".into()))).await;
                                break;
                            }
                        }
                    }
                    None => { let _ = sink.send(Message::Close(None)).await; break; }
                },
            }
        }
    });

    Ok(WsBridge { inbound, outbound, task, pending: Vec::new(), offset: 0 })
}

impl ErrorType for WsBridge {
    type Error = NativeIoError;
}

impl Read for WsBridge {
    async fn read(&mut self, buf: &mut [u8]) -> Result<usize, Self::Error> {
        // brief 原文此处直接 `continue`,但那不是循环体,无法编译;包一层 loop 保持"跳过空帧"语义不变。
        loop {
            if self.offset >= self.pending.len() {
                let frame = self.inbound.recv().await.ok_or(NativeIoError::Ws("ws closed".into()))??;
                self.pending = frame;
                self.offset = 0;
                if self.pending.is_empty() {
                    continue; // 空 Binary 帧必须跳过:rust-mqtt 把 Ok(0) 当 UnexpectedEOF(io/read.rs:28)
                }
            }
            let n = core::cmp::min(buf.len(), self.pending.len() - self.offset);
            buf[..n].copy_from_slice(&self.pending[self.offset..self.offset + n]);
            self.offset += n;
            return Ok(n);
        }
    }
}

impl Write for WsBridge {
    async fn write(&mut self, buf: &[u8]) -> Result<usize, Self::Error> {
        self.outbound.try_send(buf.to_vec()).map_err(|e| match e {
            mpsc::error::TrySendError::Full(_) => NativeIoError::Ws("outbound full (传输故障)".into()),
            mpsc::error::TrySendError::Closed(_) => NativeIoError::Ws("ws closed".into()),
        })?;
        Ok(buf.len())
    }

    async fn flush(&mut self) -> Result<(), Self::Error> {
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::net::TcpListener;

    #[tokio::test]
    // accept_hdr_async 回调必须返回 tungstenite 固定的 ErrorResponse(http::Response,体积 >128B),
    // 无法缩窄,故按 lint 建议就地豁免(clippy --all-targets -D warnings 硬门禁)。
    #[allow(clippy::result_large_err)]
    async fn ws_bridge_roundtrips_bytes_through_local_echo() {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        // 正向断言的载体:回调把请求里的 Sec-WebSocket-Protocol 值传回测试主体做 assert_eq。
        let (subproto_tx, subproto_rx) = tokio::sync::oneshot::channel::<String>();
        let server = tokio::spawn(async move {
            let (tcp, _) = listener.accept().await.unwrap();
            let mut ws = tokio_tungstenite::accept_hdr_async(tcp, move |req: &tokio_tungstenite::tungstenite::handshake::server::Request, mut resp: tokio_tungstenite::tungstenite::handshake::server::Response| {
                // 正向断言:客户端**必须**带 Sec-WebSocket-Protocol: mqtt。缺头即 panic,
                // 服务端因此不回填、客户端 connect_ws 失败 → 测试必 FAIL(守卫有牙齿)。
                // 同时服务端必须回填该头(原样写回),否则客户端报
                // SubProtocolError::NoSubProtocol(tungstenite client.rs:258-261)。
                let sp = req
                    .headers()
                    .get("Sec-WebSocket-Protocol")
                    .expect("客户端请求必须带 Sec-WebSocket-Protocol 头")
                    .to_str()
                    .expect("Sec-WebSocket-Protocol 必须是合法 ASCII");
                let _ = subproto_tx.send(sp.to_owned());
                resp.headers_mut().insert(
                    "Sec-WebSocket-Protocol",
                    sp.parse().expect("Sec-WebSocket-Protocol 必须是合法头值"),
                );
                Ok(resp)
            }).await.unwrap();
            while let Some(Ok(msg)) = ws.next().await {
                if let Message::Binary(bytes) = msg {
                    ws.send(Message::Binary(bytes)).await.unwrap();
                }
            }
        });

        let mut bridge = connect_ws(&format!("ws://{addr}/"), None).await.expect("ws 连接应成功");
        let got_subproto = subproto_rx.await.expect("服务端握手回调应已捕获子协议头");
        assert_eq!(got_subproto, "mqtt", "客户端必须请求子协议 mqtt");
        bridge.write_all(b"hello-bridge").await.unwrap();
        let mut buf = [0u8; 12];
        bridge.read_exact(&mut buf).await.unwrap();
        assert_eq!(&buf, b"hello-bridge");
        drop(bridge);
        server.abort();
    }
}
