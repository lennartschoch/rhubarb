use std::path::{Path, PathBuf};

use anyhow::Result;
use serde_json::Value;

use crate::adapters::{AgentAdapter, ResolveContext, ResolvedSession, TranscriptParser, classify_tool, file_mtime};
use crate::protocol::{
    AgentState, EmittedEvent, EventPayload, MAX_TEXT_BYTES, MAX_THINKING_BYTES,
    MAX_TOOL_OUTPUT_BYTES, MessageRole, cap_tool_input, truncate_head_tail, truncate_utf8,
};

pub struct ClaudeCodeAdapter;

const SKIP_USER_PREFIXES: &[&str] = &[
    "<local-command-stdout>",
    "<local-command-caveat>",
    "<system-reminder>",
    "<local-command-stderr>",
    "Caveat:",
    "<bash-input>",
    "<bash-stdout>",
    "<bash-stderr>",
    "<task-notification>",
];

pub fn encode_cwd(cwd: &Path) -> String {
    cwd.to_string_lossy()
        .chars()
        .map(|c| if c.is_ascii_alphanumeric() { c } else { '-' })
        .collect()
}

fn find_session_by_pid(home: &Path, pid: u32) -> Option<(String, PathBuf)> {
    let path = home.join(".claude/sessions").join(format!("{pid}.json"));
    let data = std::fs::read_to_string(path).ok()?;
    let v: Value = serde_json::from_str(&data).ok()?;
    let sid = v.get("sessionId")?.as_str()?.to_string();
    let cwd = v.get("cwd")?.as_str()?;
    Some((sid, PathBuf::from(cwd)))
}

fn is_pid_alive(pid: u32) -> bool {
    if pid == 0 {
        return false;
    }
    let rc = unsafe { libc::kill(pid as libc::pid_t, 0) };
    if rc == 0 {
        return true;
    }
    std::io::Error::last_os_error().raw_os_error() == Some(libc::EPERM)
}

fn find_active_session_for_cwd(home: &Path, cwd: &Path) -> Option<(String, PathBuf)> {
    let dir = home.join(".claude/sessions");
    let entries = std::fs::read_dir(dir).ok()?;
    let mut best: Option<(u64, String, PathBuf)> = None;
    let cwd_norm = normalize_path_str(cwd);

    for entry in entries.flatten() {
        let p = entry.path();
        if p.extension().and_then(|e| e.to_str()) != Some("json") {
            continue;
        }
        let Ok(data) = std::fs::read_to_string(&p) else {
            continue;
        };
        let Ok(v) = serde_json::from_str::<Value>(&data) else {
            continue;
        };
        let Some(pid) = v.get("pid").and_then(|x| x.as_u64()).map(|x| x as u32) else {
            continue;
        };
        if !is_pid_alive(pid) {
            continue;
        }
        let Some(scwd) = v.get("cwd").and_then(|x| x.as_str()) else {
            continue;
        };
        if normalize_path_str(Path::new(scwd)) != cwd_norm {
            continue;
        }
        let Some(sid) = v.get("sessionId").and_then(|x| x.as_str()) else {
            continue;
        };
        let started = v.get("startedAt").and_then(|x| x.as_u64()).unwrap_or(0);
        if best.as_ref().map(|b| started >= b.0).unwrap_or(true) {
            best = Some((started, sid.to_string(), PathBuf::from(scwd)));
        }
    }
    best.map(|(_, sid, c)| (sid, c))
}

fn normalize_path_str(p: &Path) -> String {
    let s = p.to_string_lossy();
    let trimmed = s.trim_end_matches('/');
    if trimmed.is_empty() {
        "/".to_string()
    } else {
        trimmed.to_string()
    }
}

impl AgentAdapter for ClaudeCodeAdapter {
    fn id(&self) -> &'static str {
        "claude_code"
    }

    fn display_name(&self) -> &'static str {
        "Claude Code"
    }

    fn matches_process(&self, comm: &str, cmdline: &str) -> bool {
        comm == "claude"
            || comm == "claude-code"
            || cmdline.contains("/claude/")
            || cmdline.ends_with("/claude")
            || cmdline.split_whitespace().next() == Some("claude")
    }

    fn resolve(&self, ctx: &ResolveContext) -> Result<Option<ResolvedSession>> {
        let projects_root = ctx.home_dir.join(".claude/projects");

        // 1. Exact PID lookup via ~/.claude/sessions/<pid>.json
        if let Some(pid) = ctx.pid.filter(|&p| p > 0) {
            if let Some((sid, scwd)) = find_session_by_pid(&ctx.home_dir, pid) {
                let dir = projects_root.join(encode_cwd(&scwd));
                let file = dir.join(format!("{sid}.jsonl"));
                if file.is_file() {
                    return Ok(Some(ResolvedSession {
                        agent_id: self.id(),
                        session_id: sid,
                        cwd: scwd.to_string_lossy().into_owned(),
                        mtime: file_mtime(&file),
                        transcript_path: file,
                        watch_dir: dir,
                        title: None,
                        is_running: true,
                    }));
                }
            }
        }

        // 2. Active interactive Claude process running in this cwd
        if let Some((sid, scwd)) = find_active_session_for_cwd(&ctx.home_dir, &ctx.cwd) {
            let dir = projects_root.join(encode_cwd(&scwd));
            let file = dir.join(format!("{sid}.jsonl"));
            if file.is_file() {
                return Ok(Some(ResolvedSession {
                    agent_id: self.id(),
                    session_id: sid,
                    cwd: scwd.to_string_lossy().into_owned(),
                    mtime: file_mtime(&file),
                    transcript_path: file,
                    watch_dir: dir,
                    title: None,
                    is_running: true,
                }));
            }
        }

        // 3. Fallback: newest non-subagent *.jsonl in ~/.claude/projects/<encoded-cwd>/
        let dir = projects_root.join(encode_cwd(&ctx.cwd));
        if !dir.is_dir() {
            return Ok(None);
        }
        let mut newest: Option<(std::time::SystemTime, PathBuf)> = None;
        for entry in std::fs::read_dir(&dir)?.flatten() {
            let path = entry.path();
            if path.extension().and_then(|e| e.to_str()) != Some("jsonl") {
                continue;
            }
            let fname = path.file_name().and_then(|n| n.to_str()).unwrap_or("");
            if fname.starts_with("agent-") {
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
        let sid = path
            .file_stem()
            .and_then(|s| s.to_str())
            .unwrap_or("unknown")
            .to_string();
        Ok(Some(ResolvedSession {
            agent_id: self.id(),
            session_id: sid,
            cwd: ctx.cwd.to_string_lossy().into_owned(),
            transcript_path: path,
            watch_dir: dir,
            title: None,
            mtime: Some(mt),
            is_running: false,
        }))
    }

    fn create_parser(&self, _session: &ResolvedSession) -> Box<dyn TranscriptParser> {
        Box::new(ClaudeCodeParser::default())
    }
}

#[derive(Default)]
pub struct ClaudeCodeParser {
    line_seq: u64,
    last_model: Option<String>,
    last_mode: Option<String>,
    just_compacted: bool,
}

impl ClaudeCodeParser {
    fn emit_user_text(&mut self, key: String, raw: &str, images: u32, ts: Option<String>, out: &mut Vec<EmittedEvent>) {
        let t = raw.trim();
        if t.is_empty() && images == 0 {
            return;
        }
        if SKIP_USER_PREFIXES.iter().any(|p| t.starts_with(p)) {
            return;
        }
        if let Some(cmd) = extract_command(t) {
            out.push(EmittedEvent::new(
                ts,
                EventPayload::Message {
                    id: key,
                    role: MessageRole::Command,
                    text: cmd,
                    images: 0,
                    truncated: false,
                },
            ));
            return;
        }
        if t.starts_with("[Request interrupted") {
            out.push(EmittedEvent::new(
                ts,
                EventPayload::Message {
                    id: key,
                    role: MessageRole::Note,
                    text: "Interrupted".to_string(),
                    images: 0,
                    truncated: false,
                },
            ));
            return;
        }
        let (text, truncated) = truncate_utf8(t, MAX_TEXT_BYTES);
        out.push(EmittedEvent::new(
            ts,
            EventPayload::Message {
                id: key,
                role: MessageRole::User,
                text,
                images,
                truncated,
            },
        ));
    }
}

impl TranscriptParser for ClaudeCodeParser {
    fn reset(&mut self) {
        self.line_seq = 0;
        self.last_model = None;
        self.last_mode = None;
        self.just_compacted = false;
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
        let uuid = v
            .get("uuid")
            .and_then(|x| x.as_str())
            .map(ToString::to_string)
            .unwrap_or_else(|| format!("cc:{}", self.line_seq));

        let mut out = Vec::new();

        if v.get("isSidechain").and_then(|x| x.as_bool()) == Some(true) {
            return out;
        }

        if v.get("isCompactSummary").and_then(|x| x.as_bool()) == Some(true) {
            if !self.just_compacted {
                self.just_compacted = true;
                out.push(EmittedEvent::new(
                    ts,
                    EventPayload::Message {
                        id: format!("note:{uuid}"),
                        role: MessageRole::Note,
                        text: "Conversation compacted".to_string(),
                        images: 0,
                        truncated: false,
                    },
                ));
            }
            return out;
        }

        if v.get("isMeta").and_then(|x| x.as_bool()) == Some(true) {
            return out;
        }

        match rec_type {
            "permission-mode" | "mode" => {
                let mode = v
                    .get("permissionMode")
                    .or_else(|| v.get("mode"))
                    .and_then(|x| x.as_str())
                    .map(ToString::to_string);
                if mode.is_some() && mode != self.last_mode {
                    self.last_mode = mode.clone();
                    out.push(EmittedEvent::new(
                        ts,
                        EventPayload::Status {
                            state: AgentState::Watching,
                            detail: None,
                            model: self.last_model.clone(),
                            mode,
                            effort: None,
                        },
                    ));
                }
            }
            "system" => {
                let subtype = v.get("subtype").and_then(|x| x.as_str()).unwrap_or("");
                match subtype {
                    "compact_boundary" => {
                        self.just_compacted = true;
                        out.push(EmittedEvent::new(
                            ts,
                            EventPayload::Message {
                                id: format!("note:{uuid}"),
                                role: MessageRole::Note,
                                text: "Conversation compacted".to_string(),
                                images: 0,
                                truncated: false,
                            },
                        ));
                    }
                    "turn_duration" => {
                        out.push(EmittedEvent::new(
                            ts,
                            EventPayload::Status {
                                state: AgentState::Idle,
                                detail: None,
                                model: self.last_model.clone(),
                                mode: self.last_mode.clone(),
                                effort: None,
                            },
                        ));
                    }
                    "informational" => {
                        if let Some(content) = v.get("content").and_then(|x| x.as_str()) {
                            let (text, truncated) = truncate_utf8(content, 512);
                            if !text.is_empty() {
                                out.push(EmittedEvent::new(
                                    ts,
                                    EventPayload::Message {
                                        id: format!("info:{uuid}"),
                                        role: MessageRole::Note,
                                        text,
                                        images: 0,
                                        truncated,
                                    },
                                ));
                            }
                        }
                    }
                    _ => {}
                }
            }
            "user" => {
                self.just_compacted = false;
                let Some(content) = v.get("message").and_then(|m| m.get("content")) else {
                    return out;
                };
                match content {
                    Value::String(s) => {
                        self.emit_user_text(format!("u:{uuid}"), s, 0, ts, &mut out);
                    }
                    Value::Array(parts) => {
                        let mut text_parts: Vec<&str> = Vec::new();
                        let mut image_count: u32 = 0;

                        for (idx, part) in parts.iter().enumerate() {
                            let pt = part.get("type").and_then(|x| x.as_str()).unwrap_or("");
                            match pt {
                                "text" => {
                                    if let Some(t) = part.get("text").and_then(|x| x.as_str()) {
                                        text_parts.push(t);
                                    }
                                }
                                "image" => {
                                    image_count += 1;
                                }
                                "tool_result" => {
                                    let call_id = part
                                        .get("tool_use_id")
                                        .and_then(|x| x.as_str())
                                        .unwrap_or("")
                                        .to_string();
                                    if call_id.is_empty() {
                                        continue;
                                    }
                                    let is_error = part
                                        .get("is_error")
                                        .and_then(|x| x.as_bool())
                                        .unwrap_or(false);
                                    let raw_out = extract_tool_result_text(part.get("content"));
                                    let (output, truncated) = if is_error {
                                        truncate_head_tail(&raw_out, MAX_TOOL_OUTPUT_BYTES)
                                    } else {
                                        truncate_utf8(&raw_out, MAX_TOOL_OUTPUT_BYTES)
                                    };
                                    out.push(EmittedEvent::new(
                                        ts.clone(),
                                        EventPayload::ToolResult {
                                            id: format!("tr:{uuid}:{idx}"),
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

                        if !text_parts.is_empty() || image_count > 0 {
                            let joined = text_parts.join("\n");
                            self.emit_user_text(
                                format!("u:{uuid}"),
                                &joined,
                                image_count,
                                ts,
                                &mut out,
                            );
                        }
                    }
                    _ => {}
                }
            }
            "assistant" => {
                self.just_compacted = false;
                let Some(msg) = v.get("message") else {
                    return out;
                };
                if let Some(model) = msg.get("model").and_then(|x| x.as_str()) {
                    if self.last_model.as_deref() != Some(model) {
                        self.last_model = Some(model.to_string());
                        out.push(EmittedEvent::new(
                            ts.clone(),
                            EventPayload::Status {
                                state: AgentState::Working,
                                detail: None,
                                model: self.last_model.clone(),
                                mode: self.last_mode.clone(),
                                effort: None,
                            },
                        ));
                    }
                }
                let Some(parts) = msg.get("content").and_then(|c| c.as_array()) else {
                    return out;
                };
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
                                        id: format!("th:{uuid}:{idx}"),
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
                                        id: format!("a:{uuid}:{idx}"),
                                        role: MessageRole::Assistant,
                                        text,
                                        images: 0,
                                        truncated,
                                    },
                                ));
                            }
                        }
                        "tool_use" => {
                            let call_id = part
                                .get("id")
                                .and_then(|x| x.as_str())
                                .map(ToString::to_string)
                                .unwrap_or_else(|| format!("tc:{uuid}:{idx}"));
                            let name = part
                                .get("name")
                                .and_then(|x| x.as_str())
                                .unwrap_or("tool")
                                .to_string();
                            let input_val = part.get("input").cloned();
                            let (kind, summary) = classify_tool(&name, input_val.as_ref());
                            out.push(EmittedEvent::new(
                                ts.clone(),
                                EventPayload::ToolCall {
                                    id: call_id,
                                    name,
                                    kind,
                                    summary,
                                    input: cap_tool_input(input_val),
                                },
                            ));
                        }
                        _ => {}
                    }
                }
            }
            _ => {}
        }

        out
    }
}

fn extract_tool_result_text(content: Option<&Value>) -> String {
    match content {
        Some(Value::String(s)) => s.clone(),
        Some(Value::Array(items)) => items
            .iter()
            .filter_map(|item| {
                let t = item.get("type").and_then(|x| x.as_str()).unwrap_or("");
                if t == "text" {
                    item.get("text").and_then(|x| x.as_str()).map(ToString::to_string)
                } else if !t.is_empty() {
                    Some(format!("[{t}]"))
                } else {
                    None
                }
            })
            .collect::<Vec<_>>()
            .join("\n"),
        Some(other) => other.to_string(),
        None => String::new(),
    }
}

fn extract_command(s: &str) -> Option<String> {
    let start_tag = "<command-name>";
    let end_tag = "</command-name>";
    let a = s.find(start_tag)? + start_tag.len();
    let b = s[a..].find(end_tag)? + a;
    let name = s[a..b].trim();
    if name.is_empty() {
        return None;
    }
    let args = s.find("<command-args>").and_then(|as_i| {
        let start = as_i + "<command-args>".len();
        let end = s[start..].find("</command-args>")? + start;
        let v = s[start..end].trim();
        if v.is_empty() { None } else { Some(v) }
    });
    Some(match args {
        Some(a) => format!("{name} {a}"),
        None => name.to_string(),
    })
}
