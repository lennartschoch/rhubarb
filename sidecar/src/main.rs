use std::io::{self, Write};
use std::path::PathBuf;
use std::time::Duration;

use anyhow::Result;
use clap::{Parser, Subcommand};

use rex_sidecar::pi_config::{
    apply_pi_settings_patch, collect_pi_config, pi_agent_dir, settings_patch_response,
};
use rex_sidecar::stream::{
    StreamConfig, configure_tty_if_needed, run_stream, wait_for_ready_signal,
};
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
    /// Inspect Pi's available models, current settings, and active session metadata as one JSON line.
    PiConfig {
        /// Working directory of the target Pi pane (optional, resolves project settings & session).
        #[arg(long)]
        cwd: Option<PathBuf>,
        /// Foreground Pi PID (optional, 0 = unknown).
        #[arg(long)]
        pid: Option<u32>,
        /// Wait for a single newline/CR on stdin before emitting JSON (Rex detached block handshake).
        #[arg(long, default_value_t = false)]
        wait_ready: bool,
    },
    /// Atomically patch allowlisted settings in ~/.pi/agent/settings.json and return updated settings JSON.
    PiSet {
        /// JSON object with settings keys to update (e.g. '{"auto_compact":true,"steering_mode":"all"}').
        #[arg(long)]
        json: String,
        /// Wait for a single newline/CR on stdin before emitting JSON (Rex detached block handshake).
        #[arg(long, default_value_t = false)]
        wait_ready: bool,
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
        Command::PiConfig {
            cwd,
            pid,
            wait_ready,
        } => {
            configure_tty_if_needed();
            if wait_ready {
                wait_for_ready_signal(Duration::from_secs(30)).await?;
            }
            let home_dir = std::env::var_os("HOME")
                .map(PathBuf::from)
                .unwrap_or_else(|| PathBuf::from("/home/agent"));
            let snap = collect_pi_config(&home_dir, cwd.as_deref(), pid.filter(|&p| p > 0), true).await;
            let line = serde_json::to_string(&snap)?;
            let mut out = io::stdout().lock();
            if wait_ready {
                out.write_all(b"\n")?;
            }
            out.write_all(line.as_bytes())?;
            out.write_all(b"\n")?;
            out.flush()?;
            Ok(())
        }
        Command::PiSet { json, wait_ready } => {
            configure_tty_if_needed();
            if wait_ready {
                wait_for_ready_signal(Duration::from_secs(30)).await?;
            }
            let home_dir = std::env::var_os("HOME")
                .map(PathBuf::from)
                .unwrap_or_else(|| PathBuf::from("/home/agent"));
            let agent_dir = pi_agent_dir(&home_dir);
            let parsed = serde_json::from_str::<serde_json::Value>(&json)
                .map_err(|e| anyhow::anyhow!("Invalid JSON patch: {e}"));
            let result = parsed.and_then(|v| apply_pi_settings_patch(&agent_dir, &v));
            let resp = settings_patch_response(result);
            let line = serde_json::to_string(&resp)?;
            let mut out = io::stdout().lock();
            if wait_ready {
                out.write_all(b"\n")?;
            }
            out.write_all(line.as_bytes())?;
            out.write_all(b"\n")?;
            out.flush()?;
            Ok(())
        }
    }
}
