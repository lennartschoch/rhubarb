use std::io::{self, Write};
use std::os::unix::io::AsRawFd;
use std::path::PathBuf;
use std::time::{Duration, Instant};

use anyhow::Result;
use notify::{Event, RecommendedWatcher, RecursiveMode, Watcher};
use tokio::sync::mpsc;

use crate::adapters::{ResolveContext, ResolvedSession, TranscriptParser, file_mtime, resolve_session};
use crate::pi_config::{collect_pi_config, pi_agent_dir};
use crate::protocol::{
    AgentState, EmittedEvent, Envelope, EventPayload, PROTOCOL_VERSION, ResetReason,
};
use crate::tailer::JsonlTailer;

#[derive(Debug, Clone)]
pub struct StreamConfig {
    pub cwd: PathBuf,
    pub pid: Option<u32>,
    pub agent: String,
    pub wait_ready: bool,
    pub max_lifetime_secs: u64,
    pub tail_bytes: u64,
    pub follow: bool,
    pub poll_interval_ms: u64,
}

struct NdjsonWriter {
    seq: u64,
    stdout: io::Stdout,
}

impl NdjsonWriter {
    fn new() -> Self {
        Self {
            seq: 0,
            stdout: io::stdout(),
        }
    }

    fn emit(&mut self, ev: EmittedEvent) -> Result<()> {
        self.seq += 1;
        let env = Envelope {
            v: PROTOCOL_VERSION,
            seq: self.seq,
            ts: ev.ts,
            payload: ev.payload,
        };
        let mut line = serde_json::to_string(&env)?;
        line.push('\n');
        let mut handle = self.stdout.lock();
        handle.write_all(line.as_bytes())?;
        handle.flush()?;
        Ok(())
    }

    fn emit_all(&mut self, events: Vec<EmittedEvent>) -> Result<()> {
        if events.is_empty() {
            return Ok(());
        }
        let mut handle = self.stdout.lock();
        for ev in events {
            self.seq += 1;
            let env = Envelope {
                v: PROTOCOL_VERSION,
                seq: self.seq,
                ts: ev.ts,
                payload: ev.payload,
            };
            let mut line = serde_json::to_string(&env)?;
            line.push('\n');
            handle.write_all(line.as_bytes())?;
        }
        handle.flush()?;
        Ok(())
    }
}

/// Disable ECHO and ONLCR when running inside a Rex PTY so stdout carries pure LF-delimited JSON
/// and the `--wait-ready` newline isn't echoed back into the stream.
pub fn configure_tty_if_needed() {
    unsafe {
        for fd in [io::stdin().as_raw_fd(), io::stdout().as_raw_fd()] {
            if libc::isatty(fd) == 1 {
                let mut tio: libc::termios = std::mem::zeroed();
                if libc::tcgetattr(fd, &mut tio) == 0 {
                    tio.c_lflag &= !(libc::ECHO | libc::ECHONL | libc::ICANON);
                    tio.c_oflag &= !(libc::OPOST | libc::ONLCR);
                    tio.c_cc[libc::VMIN] = 1;
                    tio.c_cc[libc::VTIME] = 0;
                    let _ = libc::tcsetattr(fd, libc::TCSANOW, &tio);
                }
            }
        }
    }
}

/// Wait for a single `\r` or `\n` on stdin (used inside detached Rex blocks after TerminalStream
/// finishes its initial Resize seed).
pub async fn wait_for_ready_signal(timeout: Duration) -> Result<()> {
    let wait_task = tokio::task::spawn_blocking(|| {
        let mut byte = [0u8; 1];
        let mut count = 0usize;
        while count < 256 {
            let n = unsafe { libc::read(0, byte.as_mut_ptr() as *mut libc::c_void, 1) };
            if n <= 0 {
                break;
            }
            count += 1;
            if byte[0] == b'\r' || byte[0] == b'\n' {
                break;
            }
        }
    });
    let _ = tokio::time::timeout(timeout, wait_task).await;
    Ok(())
}

struct ActiveStream {
    session: ResolvedSession,
    parser: Box<dyn TranscriptParser>,
    tailer: JsonlTailer,
    _watcher: Option<RecommendedWatcher>,
}

pub async fn run_stream(cfg: StreamConfig) -> Result<()> {
    configure_tty_if_needed();

    if cfg.wait_ready {
        wait_for_ready_signal(Duration::from_secs(30)).await?;
        // Ensure frame 1 ("hello") begins on a clean line even if the PTY had prior escape codes.
        let mut out = io::stdout().lock();
        let _ = out.write_all(b"\n");
        let _ = out.flush();
    }

    let home_dir = std::env::var_os("HOME")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("/home/agent"));
    let ctx = ResolveContext {
        cwd: cfg.cwd.clone(),
        pid: cfg.pid,
        home_dir,
    };

    let deadline = if cfg.max_lifetime_secs > 0 {
        Some(Instant::now() + Duration::from_secs(cfg.max_lifetime_secs))
    } else {
        None
    };

    let mut writer = NdjsonWriter::new();
    let (fs_tx, mut fs_rx) = mpsc::channel::<()>(64);
    let (pi_cfg_tx, mut pi_cfg_rx) = mpsc::channel::<serde_json::Value>(4);

    let mut active: Option<ActiveStream> = None;
    let mut emitted_not_found = false;
    let mut pi_cfg_requested = false;
    let agent_dir = pi_agent_dir(&ctx.home_dir);
    let mut last_pi_settings_mtime = file_mtime(&agent_dir.join("settings.json"));
    let mut last_pi_models_mtime = file_mtime(&agent_dir.join("models.json"));

    let spawn_pi_config = |tx: mpsc::Sender<serde_json::Value>,
                           home: PathBuf,
                           cwd: PathBuf,
                           pid: Option<u32>| {
        tokio::spawn(async move {
            let snap = collect_pi_config(&home, Some(&cwd), pid, true).await;
            if let Ok(val) = serde_json::to_value(snap) {
                let _ = tx.send(val).await;
            }
        });
    };

    // Initial resolution attempt
    if let Some((adapter, session)) = resolve_session(&ctx, &cfg.agent)? {
        let is_pi = session.agent_id == "pi";
        let mut parser = adapter.create_parser(&session);
        let mut tailer = JsonlTailer::new(session.transcript_path.clone(), cfg.tail_bytes);
        let watcher = start_watcher(&session.watch_dir, fs_tx.clone());

        writer.emit(EmittedEvent::new(
            None,
            EventPayload::Hello {
                agent: session.agent_id.to_string(),
                session_id: session.session_id.clone(),
                cwd: session.cwd.clone(),
                title: session.title.clone(),
                source_path: Some(session.transcript_path.to_string_lossy().into_owned()),
            },
        ))?;

        let (_, initial_events) = tailer.poll(parser.as_mut(), Some(&session.session_id))?;
        writer.emit_all(initial_events)?;
        writer.emit(EmittedEvent::new(None, EventPayload::BacklogEnd {}))?;

        if is_pi {
            pi_cfg_requested = true;
            if !cfg.follow {
                let snap = collect_pi_config(&ctx.home_dir, Some(&ctx.cwd), ctx.pid, true).await;
                if let Ok(val) = serde_json::to_value(snap) {
                    writer.emit(EmittedEvent::new(None, EventPayload::PiConfig { config: val }))?;
                }
                return Ok(());
            }
            spawn_pi_config(
                pi_cfg_tx.clone(),
                ctx.home_dir.clone(),
                ctx.cwd.clone(),
                ctx.pid,
            );
        } else if !cfg.follow {
            return Ok(());
        }

        active = Some(ActiveStream {
            session,
            parser,
            tailer,
            _watcher: watcher,
        });
    } else {
        emitted_not_found = true;
        writer.emit(EmittedEvent::new(
            None,
            EventPayload::Status {
                state: AgentState::NotFound,
                detail: Some(format!(
                    "No conversation transcript found yet for {}",
                    cfg.cwd.display()
                )),
                model: None,
                mode: None,
                effort: None,
            },
        ))?;
        writer.emit(EmittedEvent::new(None, EventPayload::BacklogEnd {}))?;
        if cfg.agent.eq_ignore_ascii_case("pi") {
            pi_cfg_requested = true;
            if !cfg.follow {
                let snap = collect_pi_config(&ctx.home_dir, Some(&ctx.cwd), ctx.pid, true).await;
                if let Ok(val) = serde_json::to_value(snap) {
                    writer.emit(EmittedEvent::new(None, EventPayload::PiConfig { config: val }))?;
                }
                return Ok(());
            }
            spawn_pi_config(
                pi_cfg_tx.clone(),
                ctx.home_dir.clone(),
                ctx.cwd.clone(),
                ctx.pid,
            );
        } else if !cfg.follow {
            return Ok(());
        }
    }

    let mut poll_tick = tokio::time::interval(Duration::from_millis(cfg.poll_interval_ms.max(50)));
    poll_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);

    let mut resolve_tick = tokio::time::interval(Duration::from_secs(2));
    resolve_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);

    loop {
        if let Some(end) = deadline {
            if Instant::now() >= end {
                break;
            }
        }

        tokio::select! {
            Some(config) = pi_cfg_rx.recv() => {
                writer.emit(EmittedEvent::new(None, EventPayload::PiConfig { config }))?;
            }
            _ = fs_rx.recv() => {
                // Drain coalesced notify signals
                while fs_rx.try_recv().is_ok() {}
                if let Some(st) = active.as_mut() {
                    let (_, evs) = st.tailer.poll(st.parser.as_mut(), Some(&st.session.session_id))?;
                    writer.emit_all(evs)?;
                }
            }
            _ = poll_tick.tick() => {
                if let Some(st) = active.as_mut() {
                    let (_, evs) = st.tailer.poll(st.parser.as_mut(), Some(&st.session.session_id))?;
                    writer.emit_all(evs)?;
                }
            }
            _ = resolve_tick.tick() => {
                if let Ok(Some((adapter, session))) = resolve_session(&ctx, &cfg.agent) {
                    let is_pi = session.agent_id == "pi";
                    let switched = match &active {
                        None => true,
                        Some(st) => st.session.transcript_path != session.transcript_path,
                    };
                    if switched {
                        if active.is_some() {
                            writer.emit(EmittedEvent::new(
                                None,
                                EventPayload::Reset {
                                    reason: ResetReason::SessionSwitched,
                                    session_id: Some(session.session_id.clone()),
                                },
                            ))?;
                        }
                        let mut parser = adapter.create_parser(&session);
                        let mut tailer = JsonlTailer::new(session.transcript_path.clone(), cfg.tail_bytes);
                        let watcher = start_watcher(&session.watch_dir, fs_tx.clone());

                        writer.emit(EmittedEvent::new(
                            None,
                            EventPayload::Hello {
                                agent: session.agent_id.to_string(),
                                session_id: session.session_id.clone(),
                                cwd: session.cwd.clone(),
                                title: session.title.clone(),
                                source_path: Some(session.transcript_path.to_string_lossy().into_owned()),
                            },
                        ))?;
                        let (_, evs) = tailer.poll(parser.as_mut(), Some(&session.session_id))?;
                        writer.emit_all(evs)?;
                        writer.emit(EmittedEvent::new(None, EventPayload::BacklogEnd {}))?;

                        emitted_not_found = false;
                        active = Some(ActiveStream {
                            session,
                            parser,
                            tailer,
                            _watcher: watcher,
                        });
                        if is_pi && !pi_cfg_requested {
                            pi_cfg_requested = true;
                            spawn_pi_config(
                                pi_cfg_tx.clone(),
                                ctx.home_dir.clone(),
                                ctx.cwd.clone(),
                                ctx.pid,
                            );
                        }
                    }
                } else if active.is_none() && !emitted_not_found {
                    emitted_not_found = true;
                    writer.emit(EmittedEvent::new(
                        None,
                        EventPayload::Status {
                            state: AgentState::NotFound,
                            detail: Some(format!(
                                "No conversation transcript found yet for {}",
                                cfg.cwd.display()
                            )),
                            model: None,
                            mode: None,
                            effort: None,
                        },
                    ))?;
                }

                // Refresh Pi config if ~/.pi/agent/settings.json or models.json changed on disk.
                let is_pi_stream = cfg.agent.eq_ignore_ascii_case("pi")
                    || active.as_ref().map(|s| s.session.agent_id == "pi").unwrap_or(false);
                if is_pi_stream {
                    let cur_s = file_mtime(&agent_dir.join("settings.json"));
                    let cur_m = file_mtime(&agent_dir.join("models.json"));
                    if cur_s != last_pi_settings_mtime || cur_m != last_pi_models_mtime {
                        last_pi_settings_mtime = cur_s;
                        last_pi_models_mtime = cur_m;
                        spawn_pi_config(
                            pi_cfg_tx.clone(),
                            ctx.home_dir.clone(),
                            ctx.cwd.clone(),
                            ctx.pid,
                        );
                    }
                }
            }
            _ = tokio::signal::ctrl_c() => {
                break;
            }
        }
    }

    Ok(())
}

fn start_watcher(dir: &PathBuf, tx: mpsc::Sender<()>) -> Option<RecommendedWatcher> {
    let mut watcher = notify::recommended_watcher(move |res: notify::Result<Event>| {
        if res.is_ok() {
            let _ = tx.try_send(());
        }
    })
    .ok()?;
    if watcher.watch(dir, RecursiveMode::NonRecursive).is_err() {
        return None;
    }
    Some(watcher)
}
