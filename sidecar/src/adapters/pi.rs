use std::fs::File;
use std::io::{BufRead, BufReader};
use std::path::{Path, PathBuf};

use anyhow::Result;
use serde_json::Value;

use crate::adapters::{AgentAdapter, ResolveContext, ResolvedSession, TranscriptParser, classify_tool, file_mtime};
use crate::protocol::{
    AgentState, EmittedEvent, EventPayload, MAX_TEXT_BYTES, MAX_THINKING_BYTES,
    MAX_TOOL_OUTPUT_BYTES, MessageRole, cap_tool_input, truncate_head_tail, truncate_utf8,
};

pub struct PiAdapter;

/// Pi encodes `/home/agent/workspace/rhubarb` as `--home-agent-workspace-rhubarb--` (dots preserved).
pub fn encode_cwd(cwd: &Path) -> String {
    let raw = cwd.to_string_lossy();
    let trimmed = raw.trim_matches('/');
    let replaced = trimmed.replace('/', "-");
    format!("--{replaced}--")
}

fn find_session_by_pid(home: &Path, pid: u32) -> Option<PathBuf> {
    let sessions_root = home.join(".pi/agent/sessions");
    // 1. Check /proc/<pid>/cmdline for explicit --session <path>
    let args: Vec<String> = if let Ok(bytes) = std::fs::read(format!("/proc/{pid}/cmdline")) {
        bytes
            .split(|&b| b == 0)
            .filter(|s| !s.is_empty())
            .map(|s| String::from_utf8_lossy(s).into_owned())
            .collect()
    } else {
        #[cfg(target_os = "macos")]
        {
            std::process::Command::new("ps")
                .args(["-p", &pid.to_string(), "-o", "args="])
                .output()
                .ok()
                .filter(|o| o.status.success())
                .map(|o| {
                    String::from_utf8_lossy(&o.stdout)
                        .split_whitespace()
                        .map(ToString::to_string)
                        .collect()
                })
                .unwrap_or_default()
        }
        #[cfg(not(target_os = "macos"))]
        {
            Vec::new()
        }
    };
    for w in args.windows(2) {
        if w[0] == "--session" || w[0] == "-s" {
            let p = PathBuf::from(&w[1]);
            if p.is_file() {
                return Some(p);
            }
        }
    }
    // 2. Check open file descriptors pointing to ~/.pi/agent/sessions/**/*.jsonl
    if let Ok(entries) = std::fs::read_dir(format!("/proc/{pid}/fd")) {
        for entry in entries.flatten() {
            if let Ok(target) = std::fs::read_link(entry.path()) {
                if target.starts_with(&sessions_root)
                    && target.extension().and_then(|e| e.to_str()) == Some("jsonl")
                    && target.is_file()
                {
                    return Some(target);
                }
            }
        }
    }
    None
}

fn read_session_header(path: &Path) -> Option<(String, Option<String>)> {
    let file = File::open(path).ok()?;
    let mut reader = BufReader::new(file);
    let mut first = String::new();
    reader.read_line(&mut first).ok()?;
    let v: Value = serde_json::from_str(first.trim()).ok()?;
    if v.get("type").and_then(|x| x.as_str()) != Some("session") {
        return None;
    }
    let id = v.get("id").and_then(|x| x.as_str())?.to_string();
    let cwd = v.get("cwd").and_then(|x| x.as_str()).map(ToString::to_string);
    Some((id, cwd))
}

impl AgentAdapter for PiAdapter {
    fn id(&self) -> &'static str {
        "pi"
    }

    fn display_name(&self) -> &'static str {
        "Pi"
    }

    fn matches_process(&self, comm: &str, cmdline: &str) -> bool {
        comm == "pi"
            || cmdline.contains("pi-coding-agent")
            || cmdline.ends_with("/pi")
            || cmdline.contains("/.bin/pi")
    }

    fn resolve(&self, ctx: &ResolveContext) -> Result<Option<ResolvedSession>> {
        if let Some(pid) = ctx.pid.filter(|&p| p > 0) {
            if let Some(path) = find_session_by_pid(&ctx.home_dir, pid) {
                let (sid, scwd) = read_session_header(&path).unwrap_or_else(|| {
                    (
                        path.file_stem()
                            .and_then(|s| s.to_str())
                            .unwrap_or("unknown")
                            .to_string(),
                        None,
                    )
                });
                let watch_dir = path
                    .parent()
                    .map(Path::to_path_buf)
                    .unwrap_or_else(|| ctx.home_dir.join(".pi/agent/sessions"));
                return Ok(Some(ResolvedSession {
                    agent_id: self.id(),
                    session_id: sid,
                    cwd: scwd.unwrap_or_else(|| ctx.cwd.to_string_lossy().into_owned()),
                    mtime: file_mtime(&path),
                    transcript_path: path,
                    watch_dir,
                    title: None,
                    is_running: true,
                }));
            }
        }

        let dir = ctx.home_dir.join(".pi/agent/sessions").join(encode_cwd(&ctx.cwd));
        if !dir.is_dir() {
            return Ok(None);
        }

        let mut newest: Option<(std::time::SystemTime, PathBuf)> = None;
        for entry in std::fs::read_dir(&dir)?.flatten() {
            let path = entry.path();
            if path.extension().and_then(|e| e.to_str()) != Some("jsonl") {
                continue;
            }
            if let Some(mt) = file_mtime(&path) {
                if newest.as_ref().map(|(t, _)| mt > *t).unwrap_or(true) {
                    newest = Some((mt, path));
                }
            }
        }
        let Some((mt, path)) = newest else {
            return Ok(None);
        };
        let (sid, scwd) = read_session_header(&path).unwrap_or_else(|| {
            (
                path.file_stem()
                    .and_then(|s| s.to_str())
                    .unwrap_or("unknown")
                    .to_string(),
                None,
            )
        });

        Ok(Some(ResolvedSession {
            agent_id: self.id(),
            session_id: sid,
            cwd: scwd.unwrap_or_else(|| ctx.cwd.to_string_lossy().into_owned()),
            transcript_path: path,
            watch_dir: dir,
            title: None,
            mtime: Some(mt),
            is_running: false,
        }))
    }

    fn create_parser(&self, _session: &ResolvedSession) -> Box<dyn TranscriptParser> {
        Box::new(PiParser::default())
    }
}

#[derive(Default)]
pub struct PiParser {
    line_seq: u64,
    last_provider: Option<String>,
    last_model: Option<String>,
    last_effort: Option<String>,
}

impl PiParser {
    fn formatted_model(&self) -> Option<String> {
        match (&self.last_provider, &self.last_model) {
            (Some(p), Some(m)) if !p.is_empty() && !m.contains('/') => Some(format!("{p}/{m}")),
            (_, Some(m)) => Some(m.clone()),
            _ => None,
        }
    }
}

impl TranscriptParser for PiParser {
    fn reset(&mut self) {
        self.line_seq = 0;
        self.last_provider = None;
        self.last_model = None;
        self.last_effort = None;
    }

    fn parse_line(&mut self, line: &str) -> Vec<EmittedEvent> {
        let Ok(v) = serde_json::from_str::<Value>(line) else {
            return Vec::new();
        };
        let Some(rec_type) = v.get("type").and_then(|x| x.as_str()) else {
            return Vec::new();
        };

        self.line_seq += 1;
        let ts = v
            .get("timestamp")
            .and_then(|x| x.as_str())
            .map(ToString::to_string);
        let id = v
            .get("id")
            .and_then(|x| x.as_str())
            .map(ToString::to_string)
            .unwrap_or_else(|| format!("pi:{}", self.line_seq));

        let mut out = Vec::new();

        match rec_type {
            "model_change" => {
                let provider = v.get("provider").and_then(|x| x.as_str()).map(ToString::to_string);
                if let Some(model) = v.get("modelId").and_then(|x| x.as_str()) {
                    if self.last_model.as_deref() != Some(model) || self.last_provider != provider {
                        self.last_provider = provider;
                        self.last_model = Some(model.to_string());
                        out.push(EmittedEvent::new(
                            ts,
                            EventPayload::Status {
                                state: AgentState::Watching,
                                detail: None,
                                model: self.formatted_model(),
                                mode: None,
                                effort: self.last_effort.clone(),
                            },
                        ));
                    }
                }
            }
            "thinking_level_change" => {
                if let Some(level) = v.get("thinkingLevel").and_then(|x| x.as_str()) {
                    if self.last_effort.as_deref() != Some(level) {
                        self.last_effort = Some(level.to_string());
                        out.push(EmittedEvent::new(
                            ts,
                            EventPayload::Status {
                                state: AgentState::Watching,
                                detail: None,
                                model: self.formatted_model(),
                                mode: None,
                                effort: self.last_effort.clone(),
                            },
                        ));
                    }
                }
            }
            "compaction" => {
                out.push(EmittedEvent::new(
                    ts,
                    EventPayload::Message {
                        id: format!("pi:cp:{id}"),
                        role: MessageRole::Note,
                        text: "Conversation compacted".to_string(),
                        images: 0,
                        truncated: false,
                    },
                ));
            }
            "message" => {
                let Some(msg) = v.get("message") else {
                    return out;
                };
                let role = msg.get("role").and_then(|x| x.as_str()).unwrap_or("");
                match role {
                    "system" => {}
                    "user" => {
                        let (raw_text, images) = extract_pi_user_content(msg.get("content"));
                        let cleaned = strip_openbot_memories(&raw_text);
                        if !cleaned.is_empty() || images > 0 {
                            let (text, truncated) = truncate_utf8(&cleaned, MAX_TEXT_BYTES);
                            out.push(EmittedEvent::new(
                                ts,
                                EventPayload::Message {
                                    id: format!("pi:u:{id}"),
                                    role: MessageRole::User,
                                    text,
                                    images,
                                    truncated,
                                },
                            ));
                        }
                    }
                    "assistant" => {
                        if let Some(provider) = msg.get("provider").and_then(|x| x.as_str()) {
                            self.last_provider = Some(provider.to_string());
                        }
                        if let Some(model) = msg.get("model").and_then(|x| x.as_str()) {
                            if self.last_model.as_deref() != Some(model) {
                                self.last_model = Some(model.to_string());
                            }
                        }
                        if let Some(parts) = msg.get("content").and_then(|c| c.as_array()) {
                            for (idx, part) in parts.iter().enumerate() {
                                let pt = part.get("type").and_then(|x| x.as_str()).unwrap_or("");
                                match pt {
                                    "thinking" => {
                                        let raw = part.get("thinking").and_then(|x| x.as_str()).unwrap_or("");
                                        let trimmed = raw.trim();
                                        if !trimmed.is_empty() {
                                            let (text, truncated) = truncate_utf8(trimmed, MAX_THINKING_BYTES);
                                            out.push(EmittedEvent::new(
                                                ts.clone(),
                                                EventPayload::Thinking {
                                                    id: format!("pi:th:{id}:{idx}"),
                                                    text,
                                                    truncated,
                                                },
                                            ));
                                        }
                                    }
                                    "text" => {
                                        let raw = part.get("text").and_then(|x| x.as_str()).unwrap_or("");
                                        let trimmed = raw.trim();
                                        if !trimmed.is_empty() {
                                            let (text, truncated) = truncate_utf8(trimmed, MAX_TEXT_BYTES);
                                            out.push(EmittedEvent::new(
                                                ts.clone(),
                                                EventPayload::Message {
                                                    id: format!("pi:a:{id}:{idx}"),
                                                    role: MessageRole::Assistant,
                                                    text,
                                                    images: 0,
                                                    truncated,
                                                },
                                            ));
                                        }
                                    }
                                    "toolCall" => {
                                        let call_id = part
                                            .get("id")
                                            .and_then(|x| x.as_str())
                                            .map(ToString::to_string)
                                            .unwrap_or_else(|| format!("pi:tc:{id}:{idx}"));
                                        let name = part
                                            .get("name")
                                            .and_then(|x| x.as_str())
                                            .unwrap_or("tool")
                                            .to_string();
                                        let args = part.get("arguments").cloned();
                                        let (kind, mut summary) = classify_tool(&name, args.as_ref());
                                        if let Some(arg_err) = part.get("argumentsError").and_then(|x| x.as_str()) {
                                            summary = format!("{summary} (malformed args)");
                                            out.push(EmittedEvent::new(
                                                ts.clone(),
                                                EventPayload::ToolCall {
                                                    id: call_id.clone(),
                                                    name,
                                                    kind,
                                                    summary,
                                                    input: cap_tool_input(args),
                                                },
                                            ));
                                            let (output, truncated) = truncate_utf8(arg_err, MAX_TOOL_OUTPUT_BYTES);
                                            out.push(EmittedEvent::new(
                                                ts.clone(),
                                                EventPayload::ToolResult {
                                                    id: format!("pi:tcerr:{id}:{idx}"),
                                                    call_id,
                                                    output,
                                                    is_error: true,
                                                    truncated,
                                                },
                                            ));
                                        } else {
                                            out.push(EmittedEvent::new(
                                                ts.clone(),
                                                EventPayload::ToolCall {
                                                    id: call_id,
                                                    name,
                                                    kind,
                                                    summary,
                                                    input: cap_tool_input(args),
                                                },
                                            ));
                                        }
                                    }
                                    _ => {}
                                }
                            }
                        }

                        let stop_reason = msg.get("stopReason").and_then(|x| x.as_str()).unwrap_or("");
                        match stop_reason {
                            "aborted" => {
                                let text = msg
                                    .get("errorMessage")
                                    .and_then(|x| x.as_str())
                                    .unwrap_or("Request aborted")
                                    .to_string();
                                out.push(EmittedEvent::new(
                                    ts.clone(),
                                    EventPayload::Message {
                                        id: format!("pi:abort:{id}"),
                                        role: MessageRole::Note,
                                        text,
                                        images: 0,
                                        truncated: false,
                                    },
                                ));
                                out.push(EmittedEvent::new(
                                    ts,
                                    EventPayload::Status {
                                        state: AgentState::Idle,
                                        detail: None,
                                        model: self.formatted_model(),
                                        mode: None,
                                        effort: self.last_effort.clone(),
                                    },
                                ));
                            }
                            "error" => {
                                let raw = msg
                                    .get("errorMessage")
                                    .and_then(|x| x.as_str())
                                    .unwrap_or("Model error");
                                let (text, truncated) = truncate_utf8(raw, MAX_TEXT_BYTES);
                                out.push(EmittedEvent::new(
                                    ts.clone(),
                                    EventPayload::Message {
                                        id: format!("pi:err:{id}"),
                                        role: MessageRole::Error,
                                        text,
                                        images: 0,
                                        truncated,
                                    },
                                ));
                                out.push(EmittedEvent::new(
                                    ts,
                                    EventPayload::Status {
                                        state: AgentState::Error,
                                        detail: None,
                                        model: self.formatted_model(),
                                        mode: None,
                                        effort: self.last_effort.clone(),
                                    },
                                ));
                            }
                            "toolUse" => {
                                out.push(EmittedEvent::new(
                                    ts,
                                    EventPayload::Status {
                                        state: AgentState::Working,
                                        detail: None,
                                        model: self.formatted_model(),
                                        mode: None,
                                        effort: self.last_effort.clone(),
                                    },
                                ));
                            }
                            "stop" => {
                                out.push(EmittedEvent::new(
                                    ts,
                                    EventPayload::Status {
                                        state: AgentState::Idle,
                                        detail: None,
                                        model: self.formatted_model(),
                                        mode: None,
                                        effort: self.last_effort.clone(),
                                    },
                                ));
                            }
                            _ => {}
                        }
                    }
                    "toolResult" => {
                        let call_id = msg
                            .get("toolCallId")
                            .and_then(|x| x.as_str())
                            .unwrap_or("")
                            .to_string();
                        if call_id.is_empty() {
                            return out;
                        }
                        let is_error = msg
                            .get("isError")
                            .and_then(|x| x.as_bool())
                            .unwrap_or(false);
                        let raw = extract_pi_tool_result_text(msg.get("content"));
                        let (output, truncated) = if is_error {
                            truncate_head_tail(&raw, MAX_TOOL_OUTPUT_BYTES)
                        } else {
                            truncate_utf8(&raw, MAX_TOOL_OUTPUT_BYTES)
                        };
                        out.push(EmittedEvent::new(
                            ts,
                            EventPayload::ToolResult {
                                id: format!("pi:tr:{id}"),
                                call_id,
                                output,
                                is_error,
                                truncated,
                            },
                        ));
                    }
                    _ => {}
                }
            }
            _ => {}
        }

        out
    }
}

fn extract_pi_user_content(content: Option<&Value>) -> (String, u32) {
    match content {
        Some(Value::String(s)) => (s.clone(), 0),
        Some(Value::Array(parts)) => {
            let mut texts = Vec::new();
            let mut images = 0u32;
            for p in parts {
                match p.get("type").and_then(|x| x.as_str()).unwrap_or("") {
                    "text" => {
                        if let Some(t) = p.get("text").and_then(|x| x.as_str()) {
                            texts.push(t);
                        }
                    }
                    "image" => images += 1,
                    _ => {}
                }
            }
            (texts.join("\n"), images)
        }
        _ => (String::new(), 0),
    }
}

fn extract_pi_tool_result_text(content: Option<&Value>) -> String {
    match content {
        Some(Value::String(s)) => s.clone(),
        Some(Value::Array(parts)) => parts
            .iter()
            .filter_map(|p| match p.get("type").and_then(|x| x.as_str()).unwrap_or("") {
                "text" => p.get("text").and_then(|x| x.as_str()).map(ToString::to_string),
                "image" => Some("[image]".to_string()),
                other if !other.is_empty() => Some(format!("[{other}]")),
                _ => None,
            })
            .collect::<Vec<_>>()
            .join("\n"),
        Some(other) => other.to_string(),
        None => String::new(),
    }
}

fn strip_openbot_memories(raw: &str) -> String {
    let start = "<openbot_saved_memories>";
    let end = "</openbot_saved_memories>";
    if let (Some(a), Some(b)) = (raw.find(start), raw.find(end)) {
        if b >= a {
            let mut s = String::with_capacity(raw.len());
            s.push_str(raw[..a].trim());
            let after = raw[b + end.len()..].trim();
            if !s.is_empty() && !after.is_empty() {
                s.push_str("\n\n");
            }
            s.push_str(after);
            return s.trim().to_string();
        }
    }
    raw.trim().to_string()
}
