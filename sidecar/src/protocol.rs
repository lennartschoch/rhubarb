use serde::{Deserialize, Serialize};
use serde_json::Value;

pub const PROTOCOL_VERSION: u32 = 1;

pub const MAX_TEXT_BYTES: usize = 16 * 1024;
pub const MAX_THINKING_BYTES: usize = 12 * 1024;
pub const MAX_TOOL_INPUT_BYTES: usize = 2 * 1024;
pub const MAX_TOOL_OUTPUT_BYTES: usize = 4 * 1024;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum MessageRole {
    User,
    Assistant,
    Command,
    Note,
    Error,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ToolKind {
    Command,
    Read,
    Edit,
    Search,
    Fetch,
    Ask,
    Tool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum PromptKind {
    Permission,
    Question,
    Auth,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum AgentState {
    Loading,
    Watching,
    Working,
    Idle,
    Blocked,
    Done,
    Error,
    NotFound,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ResetReason {
    SessionSwitched,
    Truncated,
    Rotated,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PromptOption {
    pub key: String,
    pub label: String,
}

/// Unsequenced event payload produced by adapters or the tailer.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum EventPayload {
    Hello {
        agent: String,
        session_id: String,
        cwd: String,
        #[serde(skip_serializing_if = "Option::is_none")]
        title: Option<String>,
        #[serde(skip_serializing_if = "Option::is_none")]
        source_path: Option<String>,
    },
    BacklogEnd {},
    Reset {
        reason: ResetReason,
        #[serde(skip_serializing_if = "Option::is_none")]
        session_id: Option<String>,
    },
    Message {
        id: String,
        role: MessageRole,
        text: String,
        #[serde(default, skip_serializing_if = "is_zero")]
        images: u32,
        #[serde(default, skip_serializing_if = "is_false")]
        truncated: bool,
    },
    Thinking {
        id: String,
        text: String,
        #[serde(default, skip_serializing_if = "is_false")]
        truncated: bool,
    },
    ToolCall {
        id: String,
        name: String,
        kind: ToolKind,
        summary: String,
        #[serde(skip_serializing_if = "Option::is_none")]
        input: Option<Value>,
    },
    ToolResult {
        id: String,
        call_id: String,
        output: String,
        #[serde(default)]
        is_error: bool,
        #[serde(default, skip_serializing_if = "is_false")]
        truncated: bool,
    },
    Prompt {
        id: String,
        active: bool,
        kind: PromptKind,
        #[serde(skip_serializing_if = "Option::is_none")]
        question: Option<String>,
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        context: Vec<String>,
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        options: Vec<PromptOption>,
    },
    Status {
        state: AgentState,
        #[serde(skip_serializing_if = "Option::is_none")]
        detail: Option<String>,
        #[serde(skip_serializing_if = "Option::is_none")]
        model: Option<String>,
        #[serde(skip_serializing_if = "Option::is_none")]
        mode: Option<String>,
        #[serde(skip_serializing_if = "Option::is_none")]
        effort: Option<String>,
    },
    /// Optional agent-specific configuration snapshot (e.g., Pi available models & settings).
    /// Older clients ignore unknown v1 event types cleanly.
    PiConfig {
        config: Value,
    },
}

/// One serialized NDJSON v1 frame written to stdout.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Envelope {
    pub v: u32,
    pub seq: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub ts: Option<String>,
    #[serde(flatten)]
    pub payload: EventPayload,
}

#[derive(Debug, Clone, PartialEq)]
pub struct EmittedEvent {
    pub ts: Option<String>,
    pub payload: EventPayload,
}

impl EmittedEvent {
    pub fn new(ts: Option<String>, payload: EventPayload) -> Self {
        Self { ts, payload }
    }
}

fn is_zero(n: &u32) -> bool {
    *n == 0
}

fn is_false(b: &bool) -> bool {
    !*b
}

/// UTF-8 safe string truncation returning `(text, was_truncated)`.
pub fn truncate_utf8(input: &str, max_bytes: usize) -> (String, bool) {
    let trimmed = input.trim_end();
    if trimmed.len() <= max_bytes {
        return (trimmed.to_string(), false);
    }
    let mut end = max_bytes;
    while end > 0 && !trimmed.is_char_boundary(end) {
        end -= 1;
    }
    let mut out = trimmed[..end].trim_end().to_string();
    out.push('…');
    (out, true)
}

/// UTF-8 safe head+tail truncation for error tool outputs so exit codes / tracebacks at the end survive.
pub fn truncate_head_tail(input: &str, max_bytes: usize) -> (String, bool) {
    let trimmed = input.trim_end();
    if trimmed.len() <= max_bytes {
        return (trimmed.to_string(), false);
    }
    let marker = "\n… [truncated] …\n";
    let budget = max_bytes.saturating_sub(marker.len());
    let head_budget = budget / 2;
    let tail_budget = budget - head_budget;

    let mut head_end = head_budget.min(trimmed.len());
    while head_end > 0 && !trimmed.is_char_boundary(head_end) {
        head_end -= 1;
    }
    let mut tail_start = trimmed.len().saturating_sub(tail_budget);
    while tail_start < trimmed.len() && !trimmed.is_char_boundary(tail_start) {
        tail_start += 1;
    }
    let mut out = String::with_capacity(max_bytes + 8);
    out.push_str(trimmed[..head_end].trim_end());
    out.push_str(marker);
    out.push_str(trimmed[tail_start..].trim_start());
    (out, true)
}

/// Cap serialized JSON input object size cleanly without emitting broken JSON.
pub fn cap_tool_input(input: Option<Value>) -> Option<Value> {
    let val = input?;
    let serialized = serde_json::to_string(&val).ok()?;
    if serialized.len() <= MAX_TOOL_INPUT_BYTES {
        return Some(val);
    }
    match val {
        Value::Object(map) => {
            let mut slim = serde_json::Map::new();
            let per_field = (MAX_TOOL_INPUT_BYTES / map.len().max(1)).clamp(128, 512);
            for (k, v) in map {
                let nv = match v {
                    Value::String(s) => Value::String(truncate_utf8(&s, per_field).0),
                    other => {
                        let s = other.to_string();
                        if s.len() <= per_field {
                            other
                        } else {
                            Value::String(truncate_utf8(&s, per_field).0)
                        }
                    }
                };
                slim.insert(k, nv);
            }
            Some(Value::Object(slim))
        }
        other => Some(Value::String(
            truncate_utf8(&other.to_string(), MAX_TOOL_INPUT_BYTES).0,
        )),
    }
}
