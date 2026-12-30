#![cfg(all(feature = "backend-rustmqtt", not(target_arch = "wasm32")))]

//! 原生传输枚举:让 rust_mqtt::Client 只按一个类型单态化(见 spec K2)。
//! rust_mqtt::Transport 是 blanket impl(src/io/net.rs:4-6),故实现
//! embedded_io_async::{Read,Write} 即自动满足 Transport。

use embedded_io_adapters::tokio_1::FromTokio;
use embedded_io_async::{ErrorKind, ErrorType, Read, Write};
use tokio::net::TcpStream;
use tokio_rustls::client::TlsStream;

use crate::backend::ws_native::WsBridge;

#[allow(clippy::large_enum_variant)] // TlsStream<TcpStream> 远大于 TcpStream;CI 的 clippy -D warnings 会挑
pub(crate) enum NativeIo {
    Tcp(FromTokio<TcpStream>),
    Tls(FromTokio<TlsStream<TcpStream>>),
    /// 明文 WebSocket(ws://,无需 TLS)。
    Ws(WsBridge),
    /// 安全 WebSocket(wss://,rustls ClientConfig 由 rustmqtt 分派处构造)。
    Wss(WsBridge),
}

/// 原生传输统一错误类型(Tcp/Tls 侧是 std::io::Error;Task 8 起 WS 错误也映射到这里)。
#[derive(Debug)]
pub(crate) enum NativeIoError {
    Io(std::io::Error),
    Ws(String), // WS 桥错误(握手/关闭/帧通道故障)
}

impl core::fmt::Display for NativeIoError {
    fn fmt(&self, f: &mut core::fmt::Formatter<'_>) -> core::fmt::Result {
        match self {
            Self::Io(e) => write!(f, "io: {e}"),
            Self::Ws(msg) => write!(f, "ws: {msg}"),
        }
    }
}

impl std::error::Error for NativeIoError {}
impl embedded_io_async::Error for NativeIoError {
    fn kind(&self) -> ErrorKind {
        ErrorKind::Other
    }
}

impl ErrorType for NativeIo {
    type Error = NativeIoError;
}

impl Read for NativeIo {
    async fn read(&mut self, buf: &mut [u8]) -> Result<usize, Self::Error> {
        match self {
            Self::Tcp(s) => s.read(buf).await.map_err(NativeIoError::Io),
            Self::Tls(s) => s.read(buf).await.map_err(NativeIoError::Io),
            Self::Ws(s) | Self::Wss(s) => s.read(buf).await,
        }
    }
}

impl Write for NativeIo {
    async fn write(&mut self, buf: &[u8]) -> Result<usize, Self::Error> {
        match self {
            Self::Tcp(s) => s.write(buf).await.map_err(NativeIoError::Io),
            Self::Tls(s) => s.write(buf).await.map_err(NativeIoError::Io),
            Self::Ws(s) | Self::Wss(s) => s.write(buf).await,
        }
    }

    async fn flush(&mut self) -> Result<(), Self::Error> {
        match self {
            Self::Tcp(s) => s.flush().await.map_err(NativeIoError::Io),
            Self::Tls(s) => s.flush().await.map_err(NativeIoError::Io),
            Self::Ws(s) | Self::Wss(s) => s.flush().await,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn assert_send<T: Send>() {}

    /// 四变体编译期 Send 断言:枚举级断言会因任一载荷非 Send 而编译失败,
    /// 这里再逐个钉住载荷类型(Ws/Wss 共用 WsBridge),让「哪个变体破坏 Send」直接可读。
    #[test]
    fn native_io_is_send() {
        assert_send::<NativeIo>();
        assert_send::<FromTokio<TcpStream>>();
        assert_send::<FromTokio<TlsStream<TcpStream>>>();
        assert_send::<WsBridge>();
    }

    #[tokio::test]
    async fn tcp_variant_roundtrips_bytes() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let srv = tokio::spawn(async move {
            use tokio::io::{AsyncReadExt, AsyncWriteExt};
            let (mut s, _) = listener.accept().await.unwrap();
            let mut buf = [0u8; 4];
            s.read_exact(&mut buf).await.unwrap();
            assert_eq!(&buf, b"ping");
            s.write_all(b"pong").await.unwrap();
        });

        let stream = TcpStream::connect(addr).await.unwrap();
        let mut io = NativeIo::Tcp(FromTokio::new(stream));
        io.write_all(b"ping").await.unwrap();
        io.flush().await.unwrap();
        let mut buf = [0u8; 4];
        io.read_exact(&mut buf).await.unwrap();
        assert_eq!(&buf, b"pong");
        srv.await.unwrap();
    }
}
