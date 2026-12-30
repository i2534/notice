#![cfg(all(feature = "backend-rustmqtt", not(target_arch = "wasm32")))]

//! 原生 TLS/WSS 共用的 rustls ClientConfig 构造。
//! 生产只信任 webpki-roots 内置根;额外的信任根仅在 feature test-tls-root 下编译(见 spec K8)。

use std::sync::Arc;

use rustls::RootCertStore;

/// 信任根 = 内置 Mozilla 根(+ 测试构建下由环境变量注入的额外根)。
pub(crate) fn root_store(extra_pem: Option<&[u8]>) -> RootCertStore {
    let mut roots = RootCertStore::empty();
    roots.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
    #[cfg(feature = "test-tls-root")]
    {
        if let Some(pem) = extra_pem {
            add_pem_roots(&mut roots, pem);          // FFI/Android debug 注入
        } else if let Some(env_roots) = extra_test_roots() {
            roots.roots.extend(env_roots.roots);      // 内核集成测试用环境变量
        }
    }
    #[cfg(not(feature = "test-tls-root"))]
    let _ = extra_pem;                                 // 生产构建:忽略任何注入
    roots
}

/// 原生 TLS(mqtts)与 WSS 共用;ring provider + 默认协议版本 + 无客户端证书。
pub(crate) fn client_config(extra_pem: Option<&[u8]>) -> Arc<rustls::ClientConfig> {
    Arc::new(
        rustls::ClientConfig::builder_with_provider(rustls::crypto::ring::default_provider().into())
            .with_safe_default_protocol_versions()
            .expect("ring provider 支持默认协议版本")
            .with_root_certificates(root_store(extra_pem))
            .with_no_client_auth(),
    )
}

/// 仅测试构建:从 NOTICE_TEST_TLS_ROOT_PEM 读取额外信任根。生产构建中不存在此代码路径。
#[cfg(feature = "test-tls-root")]
fn add_pem_roots(store: &mut RootCertStore, pem: &[u8]) -> usize {
    let before = store.roots.len();
    // 注入失败必须可见:否则"CA 没生效"与"网络不通"在日志里同形(A 审核 I7)
    for cert in rustls_pemfile::certs(&mut &pem[..]).flatten() {
        let _ = store.add(cert);
    }
    store.roots.len() - before
}

#[cfg(feature = "test-tls-root")]
fn extra_test_roots() -> Option<RootCertStore> {
    let path = std::env::var("NOTICE_TEST_TLS_ROOT_PEM").ok()?;
    let pem = std::fs::read(&path).ok()?;
    let mut store = RootCertStore::empty();
    let added = add_pem_roots(&mut store, &pem);
    if added == 0 {
        eprintln!("WARN: NOTICE_TEST_TLS_ROOT_PEM={path} 未含可用证书(注入 0 个根)");
        return None;
    }
    eprintln!("INFO: 已从 {path} 注入 {added} 个测试信任根");
    Some(store)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bundled_roots_are_present() {
        assert!(root_store(None).roots.len() > 100, "内置 Mozilla 根应为数百条");
    }

    #[cfg(feature = "test-tls-root")]
    #[test]
    fn client_config_accepts_injected_pem() {
        let pem = std::fs::read("tests/fixtures/test-ca.pem").unwrap();
        let root = root_store(Some(&pem));
        assert_eq!(root.roots.len(), root_store(None).roots.len() + 1);
    }

    #[test]
    fn client_config_builds() {
        let _cfg = client_config(None);
    }

    #[cfg(feature = "test-tls-root")]
    #[test]
    fn extra_roots_are_loaded_from_env() {
        std::env::set_var("NOTICE_TEST_TLS_ROOT_PEM", "tests/fixtures/test-ca.pem");
        let store = extra_test_roots().expect("应能从 PEM 加载测试根");
        assert_eq!(store.roots.len(), 1);
        std::env::remove_var("NOTICE_TEST_TLS_ROOT_PEM");
    }

    #[cfg(feature = "test-tls-root")]
    #[test]
    fn missing_env_yields_none() {
        std::env::remove_var("NOTICE_TEST_TLS_ROOT_PEM");
        assert!(extra_test_roots().is_none());
    }
}
