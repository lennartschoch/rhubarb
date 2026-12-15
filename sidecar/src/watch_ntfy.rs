use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::Arc;
use std::time::{Duration, Instant};

use anyhow::{Context, Result, anyhow};
use futures_util::{SinkExt, StreamExt};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use tokio::net::UnixStream;
use tokio::sync::Mutex;
use tokio_tungstenite::tungstenite::Message;

const API_REVISION: u32 = 13;

#[derive(Debug, Clone)]
pub struct WatchNtfyConfig {
    pub rex_socket: PathBuf,
    pub endpoint: String,
    pub bearer_token: Option<String>,
    pub host_id: String,
    pub blocked_debounce_ms: u64,
    pub done_debounce_ms: u64,
    pub error_debounce_ms: u64,
    pub notify_done: bool,
    pub notify_program: bool,
}

/// Compact JSON payload pushed to the UnifiedPush endpoint and decoded by Rhubarb's MessagingReceiver.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct UnifiedPushPayload {
    pub v: u32,
    pub event: String, // blocked | done | error | program
    pub host: String,
    pub session_id: String,
    pub block_id: String,
    pub state: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub kind: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub app: Option<String>,
    pub title: String,
    pub msg: String,
    pub where_label: String,
    pub ts: String,
}

#[derive(Debug, Clone)]
pub struct PendingAlert {
    pub fire_at: Instant,
    pub payload: UnifiedPushPayload,
}

#[derive(Debug, Default)]
struct SessionMeta {
    label: String,
    windows: HashMap<String, String>, // block_id -> window label
}

/// Pure, unit-testable state machine tracking OSC 7501 status transitions and debounce timers.
pub struct AlertTracker {
    host_id: String,
    blocked_debounce: Duration,
    done_debounce: Duration,
    error_debounce: Duration,
    notify_done: bool,
    notify_program: bool,
    sessions: HashMap<String, SessionMeta>,
    last_state: HashMap<String, String>, // "block_id/rec_id" -> last state
    pending: HashMap<String, PendingAlert>, // "block_id/rec_id" -> debounced alert
    last_desktop: HashMap<String, (String, Instant)>, // block_id -> (dedup key, time)
}

impl AlertTracker {
    pub fn new(cfg: &WatchNtfyConfig) -> Self {
        Self {
            host_id: cfg.host_id.clone(),
            blocked_debounce: Duration::from_millis(cfg.blocked_debounce_ms),
            done_debounce: Duration::from_millis(cfg.done_debounce_ms),
            error_debounce: Duration::from_millis(cfg.error_debounce_ms),
            notify_done: cfg.notify_done,
            notify_program: cfg.notify_program,
            sessions: HashMap::new(),
            last_state: HashMap::new(),
            pending: HashMap::new(),
            last_desktop: HashMap::new(),
        }
    }

    pub fn update_session_view(&mut self, view: &Value) {
        let Some(sid) = view.get("session_id").and_then(|x| x.as_str()) else {
            return;
        };
        let label = view
            .get("label")
            .and_then(|x| x.as_str())
            .unwrap_or("")
            .to_string();
        let mut windows = HashMap::new();
        if let Some(ws) = view.get("windows").and_then(|x| x.as_array()) {
            for w in ws {
                let wlabel = w.get("label").and_then(|x| x.as_str()).unwrap_or("").to_string();
                if let Some(layers) = w.get("layers").and_then(|x| x.as_array()) {
                    for layer in layers {
                        if let Some(blocks) = layer.get("blocks").and_then(|x| x.as_array()) {
                            for b in blocks {
                                if let Some(bid) = b.get("block_id").and_then(|x| x.as_str()) {
                                    windows.insert(bid.to_string(), wlabel.clone());
                                }
                            }
                        }
                    }
                }
            }
        }
        self.sessions
            .insert(sid.to_string(), SessionMeta { label, windows });
    }

    pub fn set_session_label(&mut self, sid: &str, label: &str) {
        if let Some(meta) = self.sessions.get_mut(sid) {
            meta.label = label.to_string();
        }
    }

    pub fn remove_session(&mut self, sid: &str) {
        self.sessions.remove(sid);
    }

    pub fn describe(&self, sid: &str, bid: &str) -> String {
        let Some(meta) = self.sessions.get(sid) else {
            return "Rex".to_string();
        };
        let w = meta.windows.get(bid).map(String::as_str).unwrap_or("");
        match (meta.label.trim(), w.trim()) {
            ("", "") => "Rex".to_string(),
            (s, "") => s.to_string(),
            ("", win) => win.to_string(),
            (s, win) => format!("{s} › {win}"),
        }
    }

    /// Process a Rex `block_event` at `now`. Returns any immediate (non-debounced) alerts to send.
    pub fn on_block_event(
        &mut self,
        sid: &str,
        bid: &str,
        name: &str,
        payload: Option<&Value>,
        now: Instant,
    ) -> Vec<UnifiedPushPayload> {
        let mut immediate = Vec::new();
        match name {
            "program_status_changed" => {
                let Some(bp) = payload else { return immediate };
                let rec_id = bp.get("id").and_then(|x| x.as_str()).unwrap_or("");
                let Some(rec) = bp.get("record") else { return immediate };
                let state = rec.get("state").and_then(|x| x.as_str()).unwrap_or("idle");
                let key = format!("{bid}/{rec_id}");
                let prev = self.last_state.insert(key.clone(), state.to_string());
                if prev.as_deref() == Some(state) {
                    return immediate;
                }

                // Cancel any prior pending notification for this key on state change
                self.pending.remove(&key);

                let app = rec
                    .get("effective_app")
                    .or_else(|| rec.get("app"))
                    .and_then(|x| x.as_str())
                    .map(ToString::to_string);
                let who = pretty_app(app.as_deref().unwrap_or("A program"));
                let kind = rec.get("kind").and_then(|x| x.as_str()).map(ToString::to_string);
                let msg = rec
                    .get("msg")
                    .or_else(|| rec.get("title"))
                    .and_then(|x| x.as_str())
                    .unwrap_or("")
                    .trim()
                    .to_string();
                let where_label = self.describe(sid, bid);
                let ts = rec
                    .get("updated_at")
                    .and_then(|x| x.as_str())
                    .map(ToString::to_string)
                    .unwrap_or_else(|| chrono::Utc::now().to_rfc3339());

                let (event_name, title, delay) = match state {
                    "blocked" => {
                        let what = match kind.as_deref() {
                            Some("permission") => "needs permission",
                            Some("question") => "has a question",
                            Some("auth") => "needs authentication",
                            _ => "is waiting for you",
                        };
                        ("blocked", format!("{who} {what}"), self.blocked_debounce)
                    }
                    "done" if self.notify_done && prev.as_deref() == Some("working") => {
                        ("done", format!("{who} finished"), self.done_debounce)
                    }
                    "error" => ("error", format!("{who} hit an error"), self.error_debounce),
                    _ => return immediate,
                };

                let alert = UnifiedPushPayload {
                    v: 1,
                    event: event_name.to_string(),
                    host: self.host_id.clone(),
                    session_id: sid.to_string(),
                    block_id: bid.to_string(),
                    state: state.to_string(),
                    kind,
                    app,
                    title,
                    msg: if msg.is_empty() { where_label.clone() } else { msg },
                    where_label,
                    ts,
                };

                if delay.is_zero() {
                    immediate.push(alert);
                } else {
                    self.pending.insert(
                        key,
                        PendingAlert {
                            fire_at: now + delay,
                            payload: alert,
                        },
                    );
                }
            }
            "program_status_removed" => {
                if let Some(ids) = payload
                    .and_then(|p| p.get("ids"))
                    .and_then(|x| x.as_array())
                {
                    for id in ids.iter().filter_map(|x| x.as_str()) {
                        let key = format!("{bid}/{id}");
                        self.last_state.remove(&key);
                        self.pending.remove(&key);
                    }
                }
            }
            "child_exited" => {
                let prefix = format!("{bid}/");
                self.pending.retain(|k, _| !k.starts_with(&prefix));
                self.last_state.retain(|k, _| !k.starts_with(&prefix));
            }
            "desktop_notification" if self.notify_program => {
                let Some(bp) = payload else { return immediate };
                let title_raw = bp.get("title").and_then(|x| x.as_str()).unwrap_or("").trim();
                let body_raw = bp.get("body").and_then(|x| x.as_str()).unwrap_or("").trim();
                if title_raw.is_empty() && body_raw.is_empty() {
                    return immediate;
                }
                let dedup_key = format!("{title_raw}\0{body_raw}");
                if let Some((last_k, last_t)) = self.last_desktop.get(bid) {
                    if last_k == &dedup_key && now.duration_since(*last_t) < Duration::from_secs(5) {
                        return immediate;
                    }
                }
                self.last_desktop.insert(bid.to_string(), (dedup_key, now));
                let where_label = self.describe(sid, bid);
                immediate.push(UnifiedPushPayload {
                    v: 1,
                    event: "program".to_string(),
                    host: self.host_id.clone(),
                    session_id: sid.to_string(),
                    block_id: bid.to_string(),
                    state: "program".to_string(),
                    kind: None,
                    app: None,
                    title: if title_raw.is_empty() {
                        where_label.clone()
                    } else {
                        title_raw.to_string()
                    },
                    msg: body_raw.to_string(),
                    where_label,
                    ts: chrono::Utc::now().to_rfc3339(),
                });
            }
            _ => {}
        }
        immediate
    }

    /// Pop all debounced alerts whose `fire_at <= now`.
    pub fn drain_due(&mut self, now: Instant) -> Vec<UnifiedPushPayload> {
        let due_keys: Vec<String> = self
            .pending
            .iter()
            .filter(|(_, a)| a.fire_at <= now)
            .map(|(k, _)| k.clone())
            .collect();
        let mut out = Vec::with_capacity(due_keys.len());
        for k in due_keys {
            if let Some(alert) = self.pending.remove(&k) {
                out.push(alert.payload);
            }
        }
        out
    }

    pub fn next_deadline(&self) -> Option<Instant> {
        self.pending.values().map(|a| a.fire_at).min()
    }
}

fn pretty_app(app: &str) -> String {
    match app.to_ascii_lowercase().as_str() {
        "claude-code" | "claude" => "Claude Code".to_string(),
        "agy" | "antigravity" => "Antigravity".to_string(),
        "pi" => "Pi".to_string(),
        _ => {
            let mut chars = app.chars();
            match chars.next() {
                None => "A program".to_string(),
                Some(c) => c.to_uppercase().collect::<String>() + chars.as_str(),
            }
        }
    }
}

pub async fn push_unifiedpush(
    client: &reqwest::Client,
    endpoint: &str,
    bearer_token: Option<&str>,
    payload: &UnifiedPushPayload,
) -> Result<()> {
    let body = serde_json::to_vec(payload)?;
    let mut req = client
        .post(endpoint)
        .header("Content-Type", "application/octet-stream")
        .header("TTL", "86400")
        .body(body);
    if let Some(tok) = bearer_token.filter(|t| !t.trim().is_empty()) {
        req = req.bearer_auth(tok.trim());
    }
    let resp = req.send().await.context("POST UnifiedPush endpoint")?;
    if !resp.status().is_success() {
        let status = resp.status();
        let text = resp.text().await.unwrap_or_default();
        return Err(anyhow!("UnifiedPush POST failed: HTTP {status} {text}"));
    }
    Ok(())
}

pub async fn run_watch_ntfy(cfg: WatchNtfyConfig) -> Result<()> {
    let http = reqwest::Client::builder()
        .timeout(Duration::from_secs(15))
        .build()?;
    let tracker = Arc::new(Mutex::new(AlertTracker::new(&cfg)));
    let mut reconnect_token: Option<String> = None;
    let mut backoff = Duration::from_secs(1);

    eprintln!(
        "rex-sidecar watch-ntfy: connecting to unix://{} -> {}",
        cfg.rex_socket.display(),
        cfg.endpoint
    );

    loop {
        match run_once(&cfg, &http, &tracker, &mut reconnect_token).await {
            Ok(()) => {
                eprintln!("rex-sidecar watch-ntfy: cleanly stopped");
                return Ok(());
            }
            Err(err) => {
                eprintln!(
                    "rex-sidecar watch-ntfy: disconnected ({err:#}); reconnecting in {}s",
                    backoff.as_secs()
                );
                tokio::select! {
                    _ = tokio::time::sleep(backoff) => {}
                    _ = tokio::signal::ctrl_c() => return Ok(()),
                }
                backoff = (backoff * 2).min(Duration::from_secs(15));
            }
        }
    }
}

async fn run_once(
    cfg: &WatchNtfyConfig,
    http: &reqwest::Client,
    tracker: &Arc<Mutex<AlertTracker>>,
    reconnect_token: &mut Option<String>,
) -> Result<()> {
    let stream = UnixStream::connect(&cfg.rex_socket)
        .await
        .with_context(|| format!("connect {}", cfg.rex_socket.display()))?;

    let req = http::Request::builder()
        .uri("ws://localhost/api/control")
        .header("Host", "localhost")
        .header("Connection", "Upgrade")
        .header("Upgrade", "websocket")
        .header("Sec-WebSocket-Version", "13")
        .header("Sec-WebSocket-Key", generate_ws_key())
        .header("Sec-WebSocket-Protocol", "rex.control.v1")
        .body(())?;

    let (ws, _) = tokio_tungstenite::client_async(req, stream)
        .await
        .context("WebSocket handshake on Rex Unix socket")?;
    let (mut sink, mut source) = ws.split();

    let mut hello = json!({
        "type": "hello",
        "api_revision": API_REVISION,
        "client": {
            "kind": "cli",
            "platform": std::env::consts::OS,
            "name": "rex-sidecar",
            "version": env!("CARGO_PKG_VERSION"),
            "label": "watch-ntfy"
        }
    });
    if let Some(tok) = reconnect_token.as_deref() {
        hello["reconnect_token"] = Value::String(tok.to_string());
    }
    sink.send(Message::Text(hello.to_string().into())).await?;

    let mut next_id: u64 = 1;
    let mut pending_methods: HashMap<String, String> = HashMap::new();
    let mut ping_interval = tokio::time::interval(Duration::from_secs(30));
    ping_interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);

    let mut debounce_tick = tokio::time::interval(Duration::from_millis(250));
    debounce_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);

    loop {
        tokio::select! {
            _ = tokio::signal::ctrl_c() => {
                let _ = sink.send(Message::Close(None)).await;
                return Ok(());
            }
            _ = ping_interval.tick() => {
                sink.send(Message::Ping(Vec::new().into())).await?;
            }
            _ = debounce_tick.tick() => {
                let due = {
                    let mut tr = tracker.lock().await;
                    tr.drain_due(Instant::now())
                };
                for alert in due {
                    spawn_push(http.clone(), cfg.endpoint.clone(), cfg.bearer_token.clone(), alert);
                }
            }
            frame = source.next() => {
                let Some(frame) = frame else {
                    return Err(anyhow!("EOF from Rex control socket"));
                };
                let msg = frame?;
                match msg {
                    Message::Text(txt) => {
                        let Ok(v) = serde_json::from_str::<Value>(&txt) else { continue };
                        match v.get("type").and_then(|x| x.as_str()).unwrap_or("") {
                            "welcome" => {
                                if let Some(tok) = v.pointer("/client/reconnect_token").and_then(|x| x.as_str()) {
                                    *reconnect_token = Some(tok.to_string());
                                }
                                let resumed = v.pointer("/client/resumed").and_then(|x| x.as_bool()).unwrap_or(false);
                                eprintln!("rex-sidecar watch-ntfy: connected (resumed={resumed})");
                                if !resumed {
                                    send_req(&mut sink, &mut next_id, &mut pending_methods, "session.attach_all", Some(json!({"event_scope": "all"}))).await?;
                                    send_req(&mut sink, &mut next_id, &mut pending_methods, "session.list", None).await?;
                                }
                            }
                            "response" => {
                                let id = v.get("id").and_then(|x| x.as_str()).unwrap_or("");
                                let method = pending_methods.remove(id);
                                if v.get("error").is_some() {
                                    continue;
                                }
                                let Some(payload) = v.get("payload") else { continue };
                                match method.as_deref() {
                                    Some("session.list") => {
                                        if let Some(sessions) = payload.get("sessions").and_then(|x| x.as_array()) {
                                            for s in sessions {
                                                if let Some(sid) = s.get("session_id").and_then(|x| x.as_str()) {
                                                    send_req(&mut sink, &mut next_id, &mut pending_methods, "session.attach", Some(json!({"session_id": sid}))).await?;
                                                }
                                            }
                                        }
                                    }
                                    Some("session.attach") | Some("session.view") => {
                                        let view = payload.get("view").unwrap_or(payload);
                                        tracker.lock().await.update_session_view(view);
                                    }
                                    _ => {}
                                }
                            }
                            "event" => {
                                let Some(ev) = v.get("payload") else { continue };
                                let ev_type = ev.get("type").and_then(|x| x.as_str()).unwrap_or("");
                                let ep = ev.get("payload");
                                match ev_type {
                                    "session_created" => {
                                        if let Some(sid) = ep.and_then(|p| p.pointer("/session/session_id")).and_then(|x| x.as_str()) {
                                            send_req(&mut sink, &mut next_id, &mut pending_methods, "session.attach", Some(json!({"session_id": sid}))).await?;
                                        }
                                    }
                                    "session_destroyed" => {
                                        if let Some(sid) = ep.and_then(|p| p.get("session_id")).and_then(|x| x.as_str()) {
                                            tracker.lock().await.remove_session(sid);
                                        }
                                    }
                                    "session_event" => {
                                        let Some(sid) = ep.and_then(|p| p.get("session_id")).and_then(|x| x.as_str()) else { continue };
                                        let Some(inner) = ep.and_then(|p| p.get("event")) else { continue };
                                        let itype = inner.get("type").and_then(|x| x.as_str()).unwrap_or("");
                                        let ip = inner.get("payload");
                                        match itype {
                                            "session_view_changed" => {
                                                send_req(&mut sink, &mut next_id, &mut pending_methods, "session.view", Some(json!({"session_id": sid}))).await?;
                                            }
                                            "session_label_changed" => {
                                                if let Some(lbl) = ip.and_then(|p| p.get("label")).and_then(|x| x.as_str()) {
                                                    tracker.lock().await.set_session_label(sid, lbl);
                                                }
                                            }
                                            "block_event" => {
                                                let Some(bid) = ip.and_then(|p| p.get("block_id")).and_then(|x| x.as_str()) else { continue };
                                                let Some(name) = ip.and_then(|p| p.get("name")).and_then(|x| x.as_str()) else { continue };
                                                let bp = ip.and_then(|p| p.get("payload"));
                                                let immediate = tracker.lock().await.on_block_event(sid, bid, name, bp, Instant::now());
                                                for alert in immediate {
                                                    spawn_push(http.clone(), cfg.endpoint.clone(), cfg.bearer_token.clone(), alert);
                                                }
                                            }
                                            _ => {}
                                        }
                                    }
                                    _ => {}
                                }
                            }
                            _ => {}
                        }
                    }
                    Message::Close(frame) => {
                        return Err(anyhow!("server closed connection: {frame:?}"));
                    }
                    Message::Ping(data) => {
                        let _ = sink.send(Message::Pong(data)).await;
                    }
                    _ => {}
                }
            }
        }
    }
}

fn spawn_push(
    http: reqwest::Client,
    endpoint: String,
    bearer: Option<String>,
    alert: UnifiedPushPayload,
) {
    tokio::spawn(async move {
        if let Err(err) = push_unifiedpush(&http, &endpoint, bearer.as_deref(), &alert).await {
            eprintln!("rex-sidecar watch-ntfy: push error: {err:#}");
        } else {
            eprintln!(
                "rex-sidecar watch-ntfy: pushed {} [{}] {}",
                alert.event, alert.where_label, alert.title
            );
        }
    });
}

async fn send_req<S>(
    sink: &mut S,
    next_id: &mut u64,
    pending: &mut HashMap<String, String>,
    method: &str,
    payload: Option<Value>,
) -> Result<()>
where
    S: futures_util::Sink<Message, Error = tokio_tungstenite::tungstenite::Error> + Unpin,
{
    let id = next_id.to_string();
    *next_id += 1;
    pending.insert(id.clone(), method.to_string());
    let mut req = json!({
        "type": "request",
        "id": id,
        "method": method,
    });
    if let Some(p) = payload {
        req["payload"] = p;
    }
    sink.send(Message::Text(req.to_string().into())).await?;
    Ok(())
}

fn generate_ws_key() -> String {
    // RFC 6455 Sec-WebSocket-Key: 16 bytes base64-encoded.
    let mut bytes = [0u8; 16];
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_nanos();
    for (i, b) in bytes.iter_mut().enumerate() {
        *b = ((now >> ((i % 8) * 8)) as u8) ^ (i as u8).wrapping_mul(37);
    }
    base64_encode(&bytes)
}

fn base64_encode(input: &[u8]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(input.len().div_ceil(3) * 4);
    for chunk in input.chunks(3) {
        let b0 = chunk[0] as u32;
        let b1 = chunk.get(1).copied().unwrap_or(0) as u32;
        let b2 = chunk.get(2).copied().unwrap_or(0) as u32;
        let n = (b0 << 16) | (b1 << 8) | b2;
        out.push(TABLE[((n >> 18) & 0x3F) as usize] as char);
        out.push(TABLE[((n >> 12) & 0x3F) as usize] as char);
        if chunk.len() > 1 {
            out.push(TABLE[((n >> 6) & 0x3F) as usize] as char);
        } else {
            out.push('=');
        }
        if chunk.len() > 2 {
            out.push(TABLE[(n & 0x3F) as usize] as char);
        } else {
            out.push('=');
        }
    }
    out
}
