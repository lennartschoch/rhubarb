use std::collections::{HashMap, VecDeque};
use std::fs::File;
use std::io::{BufRead, BufReader, Seek, SeekFrom};
use std::path::PathBuf;
use std::time::Duration;

use anyhow::Result;
use rusqlite::{Connection, OpenFlags};
use serde_json::{Map, Value};

use crate::adapters::{AgentAdapter, ResolveContext, ResolvedSession, TranscriptParser, classify_tool, file_mtime};
use crate::protocol::{
    AgentState, EmittedEvent, EventPayload, MAX_TEXT_BYTES, MAX_THINKING_BYTES,
    MAX_TOOL_OUTPUT_BYTES, MessageRole, PromptKind, PromptOption, ToolKind, cap_tool_input,
    truncate_head_tail, truncate_utf8,
};

pub struct AntigravityAdapter;

fn normalize_dir(p: &str) -> String {
    let stripped = p.strip_prefix("file://").unwrap_or(p);
    let decoded = percent_decode(stripped);
    let trimmed = decoded.trim_end_matches('/');
    if trimmed.is_empty() {
        "/".to_string()
    } else {
        trimmed.to_string()
    }
}

fn percent_decode(s: &str) -> String {
    let bytes = s.as_bytes();
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'%' && i + 2 < bytes.len() {
            if let (Some(h), Some(l)) = (hex_val(bytes[i + 1]), hex_val(bytes[i + 2])) {
                out.push((h << 4) | l);
                i += 3;
                continue;
            }
        }
        out.push(bytes[i]);
        i += 1;
    }
    String::from_utf8_lossy(&out).into_owned()
}

fn hex_val(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

impl AgentAdapter for AntigravityAdapter {
    fn id(&self) -> &'static str {
        "antigravity"
    }

    fn display_name(&self) -> &'static str {
        "Antigravity"
    }

    fn matches_process(&self, comm: &str, cmdline: &str) -> bool {
        comm == "agy"
            || comm.starts_with("agy.")
            || comm.starts_with("antigravity")
            || cmdline.contains("/agy ")
            || cmdline.ends_with("/agy")
            || cmdline.contains("/agy.")
            || cmdline.contains("antigravity-cli")
    }

    fn resolve(&self, ctx: &ResolveContext) -> Result<Option<ResolvedSession>> {
        let agy_dir = ctx.home_dir.join(".gemini/antigravity-cli");
        let db_path = agy_dir.join("conversation_summaries.db");
        if !db_path.is_file() {
            return Ok(None);
        }

        let target_cwd = normalize_dir(&ctx.cwd.to_string_lossy());
        let conn = Connection::open_with_flags(
            &db_path,
            OpenFlags::SQLITE_OPEN_READ_ONLY | OpenFlags::SQLITE_OPEN_NO_MUTEX,
        )?;
        let _ = conn.busy_timeout(Duration::from_millis(500));

        let mut stmt = conn.prepare(
            "SELECT conversation_id, title, workspace_uris, status \
             FROM conversation_summaries \
             WHERE nesting_depth = 0 AND (parent_conversation_id = '' OR parent_conversation_id IS NULL) \
             ORDER BY (status = 'CASCADE_RUN_STATUS_RUNNING') DESC, last_modified_time DESC \
             LIMIT 300",
        )?;

        let rows = stmt.query_map([], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
                row.get::<_, String>(3)?,
            ))
        })?;

        for row in rows.flatten() {
            let (conv_id, title, workspace_uris, status) = row;
            let uris: Vec<String> = serde_json::from_str(&workspace_uris).unwrap_or_default();
            if !uris.iter().any(|u| normalize_dir(u) == target_cwd) {
                continue;
            }
            let logs_dir = agy_dir.join("brain").join(&conv_id).join(".system_generated/logs");
            let transcript = logs_dir.join("transcript.jsonl");
            if !transcript.is_file() {
                continue;
            }
            return Ok(Some(ResolvedSession {
                agent_id: self.id(),
                session_id: conv_id,
                cwd: target_cwd,
                mtime: file_mtime(&transcript),
                transcript_path: transcript,
                watch_dir: logs_dir,
                title: if title.trim().is_empty() {
                    None
                } else {
                    Some(title)
                },
                is_running: status == "CASCADE_RUN_STATUS_RUNNING",
            }));
        }

        Ok(None)
    }

    fn create_parser(&self, session: &ResolvedSession) -> Box<dyn TranscriptParser> {
        let full_path = session
            .transcript_path
            .parent()
            .map(|p| p.join("transcript_full.jsonl"));
        Box::new(AntigravityParser::new(full_path))
    }
}

#[derive(Debug, Clone)]
struct PendingCall {
    call_id: String,
    prompt_id: Option<String>,
}

/// Incremental O(1) offset cache over `transcript_full.jsonl`, consulted ONLY when a
/// `USER_INPUT` or `PLANNER_RESPONSE` line in `transcript.jsonl` reports `truncated_fields`.
struct FullTranscriptIndex {
    path: PathBuf,
    indexed_offset: u64,
    step_offsets: HashMap<u64, u64>,
}

impl FullTranscriptIndex {
    fn new(path: PathBuf) -> Self {
        Self {
            path,
            indexed_offset: 0,
            step_offsets: HashMap::new(),
        }
    }

    fn reset(&mut self) {
        self.indexed_offset = 0;
        self.step_offsets.clear();
    }

    fn lookup_step(&mut self, step_index: u64) -> Option<Value> {
        if !self.step_offsets.contains_key(&step_index) {
            self.index_new_lines();
        }
        let &offset = self.step_offsets.get(&step_index)?;
        let mut file = File::open(&self.path).ok()?;
        file.seek(SeekFrom::Start(offset)).ok()?;
        let mut reader = BufReader::new(file);
        let mut line = String::new();
        reader.read_line(&mut line).ok()?;
        serde_json::from_str::<Value>(line.trim()).ok()
    }

    fn index_new_lines(&mut self) {
        let Ok(file) = File::open(&self.path) else {
            return;
        };
        let Ok(meta) = file.metadata() else {
            return;
        };
        if meta.len() < self.indexed_offset {
            self.reset();
        }
        let mut reader = BufReader::new(file);
        if reader.seek(SeekFrom::Start(self.indexed_offset)).is_err() {
            return;
        }
        let mut buf = Vec::new();
        loop {
            buf.clear();
            let pos = self.indexed_offset;
            let Ok(n) = reader.read_until(b'\n', &mut buf) else {
                break;
            };
            if n == 0 || !buf.ends_with(b"\n") {
                break;
            }
            self.indexed_offset += n as u64;
            if let Some(si) = extract_step_index_fast(&buf) {
                self.step_offsets.insert(si, pos);
            }
        }
    }
}

fn extract_step_index_fast(line: &[u8]) -> Option<u64> {
    let s = std::str::from_utf8(line).ok()?;
    let idx = s.find("\"step_index\"")?;
    let rest = &s[idx + "\"step_index\"".len()..];
    let colon = rest.find(':')?;
    let num_str = rest[colon + 1..].trim_start();
    let digits_len = num_str.bytes().take_while(|b| b.is_ascii_digit()).count();
    if digits_len == 0 {
        return None;
    }
    num_str[..digits_len].parse::<u64>().ok()
}

pub struct AntigravityParser {
    full_index: Option<FullTranscriptIndex>,
    pending_calls: VecDeque<PendingCall>,
    last_model: Option<String>,
    active_prompt_id: Option<String>,
}

impl AntigravityParser {
    pub fn new(full_path: Option<PathBuf>) -> Self {
        Self {
            full_index: full_path.map(FullTranscriptIndex::new),
            pending_calls: VecDeque::new(),
            last_model: None,
            active_prompt_id: None,
        }
    }

    fn hydrate_if_truncated(&mut self, v: &Value, step_index: u64, want_fields: &[&str]) -> Option<Value> {
        let tf = v.get("truncated_fields")?.as_array()?;
        let needed = tf.iter().any(|f| {
            f.as_str()
                .map(|name| want_fields.contains(&name))
                .unwrap_or(false)
        });
        if !needed {
            return None;
        }
        self.full_index.as_mut()?.lookup_step(step_index)
    }
}

impl TranscriptParser for AntigravityParser {
    fn reset(&mut self) {
        self.pending_calls.clear();
        self.last_model = None;
        self.active_prompt_id = None;
        if let Some(idx) = &mut self.full_index {
            idx.reset();
        }
    }

    fn parse_line(&mut self, line: &str) -> Vec<EmittedEvent> {
        let Ok(v) = serde_json::from_str::<Value>(line) else {
            return Vec::new();
        };
        let Some(rec_type) = v.get("type").and_then(|x| x.as_str()) else {
            return Vec::new();
        };
        let step_index = v.get("step_index").and_then(|x| x.as_u64()).unwrap_or(0);
        let status = v.get("status").and_then(|x| x.as_str()).unwrap_or("DONE");
        let ts = v
            .get("created_at")
            .and_then(|x| x.as_str())
            .map(ToString::to_string);

        let mut out = Vec::new();

        match rec_type {
            "USER_INPUT" => {
                // Any previous pending prompt is resolved once the user submits a new turn.
                if let Some(pid) = self.active_prompt_id.take() {
                    out.push(EmittedEvent::new(
                        ts.clone(),
                        EventPayload::Prompt {
                            id: pid,
                            active: false,
                            kind: PromptKind::Question,
                            question: None,
                            context: Vec::new(),
                            options: Vec::new(),
                        },
                    ));
                }
                let full = self.hydrate_if_truncated(&v, step_index, &["content"]);
                let raw = full
                    .as_ref()
                    .and_then(|f| f.get("content"))
                    .or_else(|| v.get("content"))
                    .and_then(|x| x.as_str())
                    .unwrap_or("");
                let cleaned = extract_user_request(raw);
                if !cleaned.is_empty() {
                    let (text, truncated) = truncate_utf8(&cleaned, MAX_TEXT_BYTES);
                    out.push(EmittedEvent::new(
                        ts,
                        EventPayload::Message {
                            id: format!("agy:u:{step_index}"),
                            role: MessageRole::User,
                            text,
                            images: 0,
                            truncated,
                        },
                    ));
                }
            }
            "PLANNER_RESPONSE" => {
                if let Some(model) = v.get("model").and_then(|x| x.as_str()) {
                    if self.last_model.as_deref() != Some(model) {
                        self.last_model = Some(model.to_string());
                        out.push(EmittedEvent::new(
                            ts.clone(),
                            EventPayload::Status {
                                state: AgentState::Working,
                                detail: None,
                                model: self.last_model.clone(),
                                mode: None,
                                effort: None,
                            },
                        ));
                    }
                }

                let full = self.hydrate_if_truncated(&v, step_index, &["content", "thinking"]);
                let src = full.as_ref().unwrap_or(&v);

                if let Some(thinking) = src.get("thinking").and_then(|x| x.as_str()) {
                    let trimmed = thinking.trim();
                    if !trimmed.is_empty() {
                        let (text, truncated) = truncate_utf8(trimmed, MAX_THINKING_BYTES);
                        out.push(EmittedEvent::new(
                            ts.clone(),
                            EventPayload::Thinking {
                                id: format!("agy:th:{step_index}"),
                                text,
                                truncated,
                            },
                        ));
                    }
                }

                if let Some(content) = src.get("content").and_then(|x| x.as_str()) {
                    let trimmed = content.trim();
                    if !trimmed.is_empty() {
                        let (text, truncated) = truncate_utf8(trimmed, MAX_TEXT_BYTES);
                        out.push(EmittedEvent::new(
                            ts.clone(),
                            EventPayload::Message {
                                id: format!("agy:a:{step_index}"),
                                role: MessageRole::Assistant,
                                text,
                                images: 0,
                                truncated,
                            },
                        ));
                    }
                }

                let mut had_tool_calls = false;
                if let Some(calls) = v.get("tool_calls").and_then(|x| x.as_array()) {
                    had_tool_calls = !calls.is_empty();
                    if had_tool_calls {
                        self.pending_calls.clear();
                    }
                    for (idx, tc) in calls.iter().enumerate() {
                        let name = tc
                            .get("name")
                            .and_then(|x| x.as_str())
                            .unwrap_or("tool")
                            .to_string();
                        let decoded_args = decode_agy_args(tc.get("args"));
                        let call_id = format!("agy:tc:{step_index}:{idx}");

                        let prompt_ev = if name == "ask_question" {
                            build_ask_question_prompt(&call_id, decoded_args.as_ref(), ts.clone())
                        } else {
                            None
                        };

                        let (kind, summary) = if let Some((ref pid, _)) = prompt_ev {
                            self.active_prompt_id = Some(pid.clone());
                            (ToolKind::Ask, "Asked a question".to_string())
                        } else {
                            classify_tool(&name, decoded_args.as_ref())
                        };

                        self.pending_calls.push_back(PendingCall {
                            call_id: call_id.clone(),
                            prompt_id: prompt_ev.as_ref().map(|(pid, _)| pid.clone()),
                        });

                        out.push(EmittedEvent::new(
                            ts.clone(),
                            EventPayload::ToolCall {
                                id: call_id,
                                name,
                                kind,
                                summary,
                                input: cap_tool_input(decoded_args),
                            },
                        ));

                        if let Some((_, ev)) = prompt_ev {
                            out.push(ev);
                        }
                    }
                }

                if status == "CANCELED" {
                    out.push(EmittedEvent::new(
                        ts,
                        EventPayload::Message {
                            id: format!("agy:cancel:{step_index}"),
                            role: MessageRole::Note,
                            text: "Canceled".to_string(),
                            images: 0,
                            truncated: false,
                        },
                    ));
                } else if !had_tool_calls && status == "DONE" {
                    out.push(EmittedEvent::new(
                        ts,
                        EventPayload::Status {
                            state: AgentState::Idle,
                            detail: None,
                            model: self.last_model.clone(),
                            mode: None,
                            effort: None,
                        },
                    ));
                }
            }
            "GENERIC" => {
                let pending = self.pending_calls.pop_front();
                let call_id = pending
                    .as_ref()
                    .map(|p| p.call_id.clone())
                    .unwrap_or_else(|| format!("agy:orphan:{step_index}"));

                if let Some(pid) = pending.as_ref().and_then(|p| p.prompt_id.clone()) {
                    if self.active_prompt_id.as_deref() == Some(pid.as_str()) {
                        self.active_prompt_id = None;
                    }
                    out.push(EmittedEvent::new(
                        ts.clone(),
                        EventPayload::Prompt {
                            id: pid,
                            active: false,
                            kind: PromptKind::Question,
                            question: None,
                            context: Vec::new(),
                            options: Vec::new(),
                        },
                    ));
                }

                // Skip silent no-op update_steps outputs if nothing interesting to show
                let err_field = v.get("error").and_then(|x| x.as_str());
                let is_error = status == "ERROR" || err_field.is_some();
                let raw_content = err_field
                    .or_else(|| v.get("content").and_then(|x| x.as_str()))
                    .unwrap_or("");
                let cleaned = strip_agy_step_headers(raw_content);
                let (output, truncated) = if is_error {
                    truncate_head_tail(&cleaned, MAX_TOOL_OUTPUT_BYTES)
                } else {
                    truncate_utf8(&cleaned, MAX_TOOL_OUTPUT_BYTES)
                };

                if pending.is_some() || !output.is_empty() || is_error {
                    out.push(EmittedEvent::new(
                        ts,
                        EventPayload::ToolResult {
                            id: format!("agy:tr:{step_index}"),
                            call_id,
                            output,
                            is_error,
                            truncated,
                        },
                    ));
                }
            }
            "CHECKPOINT" => {
                out.push(EmittedEvent::new(
                    ts,
                    EventPayload::Message {
                        id: format!("agy:cp:{step_index}"),
                        role: MessageRole::Note,
                        text: "Conversation compacted".to_string(),
                        images: 0,
                        truncated: false,
                    },
                ));
            }
            "ERROR_MESSAGE" => {
                let raw = v
                    .get("error")
                    .or_else(|| v.get("content"))
                    .and_then(|x| x.as_str())
                    .unwrap_or("Error");
                let (text, truncated) = truncate_utf8(raw, MAX_TEXT_BYTES);
                out.push(EmittedEvent::new(
                    ts,
                    EventPayload::Message {
                        id: format!("agy:err:{step_index}"),
                        role: MessageRole::Error,
                        text,
                        images: 0,
                        truncated,
                    },
                ));
            }
            "SYSTEM_MESSAGE" => {
                let raw = v.get("content").and_then(|x| x.as_str()).unwrap_or("");
                if let Some(summary) = extract_task_finished_note(raw) {
                    out.push(EmittedEvent::new(
                        ts,
                        EventPayload::Message {
                            id: format!("agy:sys:{step_index}"),
                            role: MessageRole::Note,
                            text: summary,
                            images: 0,
                            truncated: false,
                        },
                    ));
                }
            }
            _ => {}
        }

        out
    }
}

/// Extract inner `<USER_REQUEST>...</USER_REQUEST>`, dropping `<ADDITIONAL_METADATA>` and `<USER_SETTINGS_CHANGE>`.
fn extract_user_request(raw: &str) -> String {
    let start_tag = "<USER_REQUEST>";
    let end_tag = "</USER_REQUEST>";
    if let Some(a) = raw.find(start_tag) {
        let body = &raw[a + start_tag.len()..];
        if let Some(b) = body.find(end_tag) {
            return body[..b].trim().to_string();
        }
        // Compact transcript may truncate before closing tag; strip trailing metadata if present
        let cut = body
            .find("<ADDITIONAL_METADATA>")
            .or_else(|| body.find("<USER_SETTINGS_CHANGE>"))
            .unwrap_or(body.len());
        return body[..cut].trim().to_string();
    }
    let cut = raw
        .find("<ADDITIONAL_METADATA>")
        .or_else(|| raw.find("<USER_SETTINGS_CHANGE>"))
        .unwrap_or(raw.len());
    raw[..cut].trim().to_string()
}

/// Agy serializes each entry of `tool_calls[].args` as a JSON-encoded string (e.g. `"\"git status\""`).
fn decode_agy_args(args: Option<&Value>) -> Option<Value> {
    let obj = args?.as_object()?;
    let mut out = Map::with_capacity(obj.len());
    for (k, v) in obj {
        let decoded = match v {
            Value::String(s) => serde_json::from_str::<Value>(s).unwrap_or_else(|_| Value::String(s.clone())),
            other => other.clone(),
        };
        out.insert(k.clone(), decoded);
    }
    Some(Value::Object(out))
}

fn strip_agy_step_headers(s: &str) -> String {
    let mut lines = s.lines().peekable();
    while let Some(&line) = lines.peek() {
        if line.starts_with("Created At:")
            || line.starts_with("Completed At:")
            || line.starts_with("Duration:")
        {
            lines.next();
        } else {
            break;
        }
    }
    lines.collect::<Vec<_>>().join("\n").trim().to_string()
}

fn extract_task_finished_note(s: &str) -> Option<String> {
    let idx = s.find("Task id ")?;
    let rest = &s[idx..];
    let first_line = rest.lines().next()?.trim();
    Some(truncate_utf8(first_line, 180).0)
}

fn build_ask_question_prompt(
    call_id: &str,
    decoded_args: Option<&Value>,
    ts: Option<String>,
) -> Option<(String, EmittedEvent)> {
    let questions = decoded_args?.get("questions")?.as_array()?;
    let first = questions.first()?;
    let question = first.get("question")?.as_str()?.trim().to_string();
    let options = first
        .get("options")
        .and_then(|x| x.as_array())
        .map(|arr| {
            arr.iter()
                .enumerate()
                .filter_map(|(i, o)| {
                    o.as_str().map(|label| PromptOption {
                        key: (i + 1).to_string(),
                        label: label.to_string(),
                    })
                })
                .collect::<Vec<_>>()
        })
        .unwrap_or_default();
    let pid = format!("pr:{call_id}");
    let ev = EmittedEvent::new(
        ts,
        EventPayload::Prompt {
            id: pid.clone(),
            active: true,
            kind: PromptKind::Question,
            question: Some(question),
            context: Vec::new(),
            options,
        },
    );
    Some((pid, ev))
}
