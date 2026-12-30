//! 把发布版本注入二进制:scripts/release.sh 传 NOTICE_CLI_VERSION,未传时回落 Cargo 包版本。
//! 注入结果由 src/args.rs 的 CLI_VERSION 读取(clap 的 --version)。
fn main() {
    let version = std::env::var("NOTICE_CLI_VERSION")
        .or_else(|_| std::env::var("CARGO_PKG_VERSION"))
        .unwrap_or_else(|_| "0.0.0".to_string());
    println!("cargo:rustc-env=NOTICE_CLI_VERSION={version}");
    println!("cargo:rerun-if-env-changed=NOTICE_CLI_VERSION");
}
