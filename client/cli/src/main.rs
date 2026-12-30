use clap::Parser;
use notice_cli::args::{Cli, Command};

fn init_logging() {
    let filter = tracing_subscriber::EnvFilter::try_from_default_env()
        .unwrap_or_else(|_| tracing_subscriber::EnvFilter::new("notice_cli=info"));
    let _ = tracing_subscriber::fmt()
        .with_env_filter(filter)
        .with_writer(std::io::stderr) // spec §3:日志走 stderr
        .try_init();
}

#[tokio::main]
async fn main() -> std::process::ExitCode {
    init_logging();
    let cli = Cli::parse();
    match cli.command {
        Command::Send(a) => match notice_cli::send::run(a).await {
            Ok(()) => std::process::ExitCode::SUCCESS,
            Err(e) => { eprintln!("send: {e}"); std::process::ExitCode::from(1) }
        },
        Command::Listen(a) => match notice_cli::subscribe::run(a).await {
            Ok(()) => std::process::ExitCode::SUCCESS,
            Err(e) => { eprintln!("listen: {e}"); std::process::ExitCode::from(1) }
        },
    }
}
