use std::path::PathBuf;

use anyhow::Result;
use clap::{Parser, Subcommand};

use rex_sidecar::stream::{StreamConfig, run_stream};
use rex_sidecar::watch_ntfy::{WatchNtfyConfig, run_watch_ntfy};

#[derive(Debug, Parser)]
#[command(name = "rex-sidecar", version, about = "Rex mobile Chat View sidecar and UnifiedPush notifier")]
struct Cli {
    #[command(subcommand)]
    command: Command,
}

#[derive(Debug, Subcommand)]
enum Command {
    /// Resolve and tail an agent transcript, emitting normalized NDJSON v1 events to stdout.
    Stream {
        /// Working directory of the target Rex terminal pane.
        #[arg(long)]
        cwd: PathBuf,
        /// Foreground process PID in the target Rex pane (optional, 0 = unknown).
        #[arg(long)]
        pid: Option<u32>,
        /// Agent adapter: auto | claude_code | antigravity | pi.
        #[arg(long, default_value = "auto")]
        agent: String,
        /// Wait for a single newline/CR on stdin before emitting backlog (Rex detached block handshake).
        #[arg(long, default_value_t = false)]
        wait_ready: bool,
        /// Self-terminate after this many seconds (0 = unlimited).
        #[arg(long, default_value_t = 7200)]
        max_lifetime: u64,
        /// Maximum tail bytes to replay from the end of large transcripts on initial attach.
        #[arg(long, default_value_t = 2 * 1024 * 1024)]
        tail_bytes: u64,
        /// Emit backlog and exit immediately instead of tailing live updates.
        #[arg(long, default_value_t = false)]
        once: bool,
        /// Fallback poll interval in milliseconds alongside inotify.
        #[arg(long, default_value_t = 250)]
        poll_interval_ms: u64,
    },
    /// Watch Rex over its local Unix socket and send debounced UnifiedPush alerts.
    WatchNtfy {
        /// Path to the Rex Unix socket (strips optional unix:// prefix).
        #[arg(
            long,
            env = "REX_SERVER",
            default_value = "/home/agent/.local/state/rex/run/server.sock"
        )]
        rex_socket: String,
        /// UnifiedPush endpoint URL (e.g. https://ntfy.lennart.codes/up...?up=1 or https://ntfy.sh/up...?up=1).
        #[arg(long, env = "REX_UP_ENDPOINT")]
        endpoint: String,
        /// Optional Bearer token (for ntfy auth-default-access: deny-all).
        #[arg(long, env = "REX_NTFY_TOKEN")]
        token: Option<String>,
        /// Path to a file containing the Bearer token (trimmed).
        #[arg(long, env = "REX_NTFY_TOKEN_FILE")]
        token_file: Option<PathBuf>,
        /// Host identifier included in push payloads so Android deep-links open the right server.
        #[arg(long, env = "REX_HOST_ID", default_value = "rex.lennart.codes:2297")]
        host_id: String,
        /// Debounce window (ms) for blocked transitions.
        #[arg(long, default_value_t = 1000)]
        blocked_debounce_ms: u64,
        /// Debounce window (ms) for working -> done transitions.
        #[arg(long, default_value_t = 3000)]
        done_debounce_ms: u64,
        /// Debounce window (ms) for error transitions.
        #[arg(long, default_value_t = 2000)]
        error_debounce_ms: u64,
        /// Disable "finished" notifications on working -> done.
        #[arg(long, default_value_t = false)]
        no_done: bool,
        /// Disable OSC 9/777 desktop_notification forwarding.
        #[arg(long, default_value_t = false)]
        no_program: bool,
    },
}

#[tokio::main]
async fn main() -> Result<()> {
    let cli = Cli::parse();
    match cli.command {
        Command::Stream {
            cwd,
            pid,
            agent,
            wait_ready,
            max_lifetime,
            tail_bytes,
            once,
            poll_interval_ms,
        } => {
            run_stream(StreamConfig {
                cwd,
                pid: pid.filter(|&p| p > 0),
                agent,
                wait_ready,
                max_lifetime_secs: max_lifetime,
                tail_bytes,
                follow: !once,
                poll_interval_ms,
            })
            .await
        }
        Command::WatchNtfy {
            rex_socket,
            endpoint,
            token,
            token_file,
            host_id,
            blocked_debounce_ms,
            done_debounce_ms,
            error_debounce_ms,
            no_done,
            no_program,
        } => {
            let sock = PathBuf::from(rex_socket.strip_prefix("unix://").unwrap_or(&rex_socket));
            let bearer_token = match (token, token_file) {
                (Some(t), _) if !t.trim().is_empty() => Some(t.trim().to_string()),
                (_, Some(path)) => Some(std::fs::read_to_string(path)?.trim().to_string()),
                _ => None,
            };
            run_watch_ntfy(WatchNtfyConfig {
                rex_socket: sock,
                endpoint,
                bearer_token,
                host_id,
                blocked_debounce_ms,
                done_debounce_ms,
                error_debounce_ms,
                notify_done: !no_done,
                notify_program: !no_program,
            })
            .await
        }
    }
}
