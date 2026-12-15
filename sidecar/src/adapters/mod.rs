pub mod antigravity;
pub mod claude_code;
pub mod pi;

use std::path::{Path, PathBuf};
use std::time::SystemTime;

use anyhow::Result;
use serde_json::Value;

use crate::protocol::{EmittedEvent, ToolKind, truncate_utf8};

#[derive(Debug, Clone)]
pub struct ResolveContext {
    pub cwd: PathBuf,
    pub pid: Option<u32>,
    pub home_dir: PathBuf,
}

#[derive(Debug, Clone)]
pub struct ResolvedSession {
    pub agent_id: &'static str,
    pub session_id: String,
    pub cwd: String,
    pub transcript_path: PathBuf,
    pub watch_dir: PathBuf,
    pub title: Option<String>,
    pub mtime: Option<SystemTime>,
    pub is_running: bool,
}

/// Stateful per-session parser turning raw JSONL transcript lines into normalized v1 events.
pub trait TranscriptParser: Send {
    fn parse_line(&mut self, line: &str) -> Vec<EmittedEvent>;
    fn reset(&mut self);
}

/// One self-contained module per coding agent CLI implements this trait.
pub trait AgentAdapter: Send + Sync {
    fn id(&self) -> &'static str;
    fn display_name(&self) -> &'static str;
    fn matches_process(&self, comm: &str, cmdline: &str) -> bool;
    fn resolve(&self, ctx: &ResolveContext) -> Result<Option<ResolvedSession>>;
    fn create_parser(&self, session: &ResolvedSession) -> Box<dyn TranscriptParser>;
}

/// Single registration point for all built-in adapters.
pub fn all_adapters() -> Vec<Box<dyn AgentAdapter>> {
    vec![
        Box::new(claude_code::ClaudeCodeAdapter),
        Box::new(antigravity::AntigravityAdapter),
        Box::new(pi::PiAdapter),
    ]
}

pub fn find_adapter(name: &str) -> Option<Box<dyn AgentAdapter>> {
    let norm = name.trim().to_ascii_lowercase();
    let canonical = match norm.as_str() {
        "claude" | "claude-code" | "claude_code" | "claude code" => "claude_code",
        "agy" | "antigravity" | "antigravity-cli" | "antigravity_cli" => "antigravity",
        "pi" | "pi-coding-agent" => "pi",
        other => other,
    };
    all_adapters().into_iter().find(|a| a.id() == canonical)
}

/// Resolve the best matching session across adapters (or a specific adapter if `requested` != "auto").
pub fn resolve_session(
    ctx: &ResolveContext,
    requested: &str,
) -> Result<Option<(Box<dyn AgentAdapter>, ResolvedSession)>> {
    if requested != "auto" && !requested.is_empty() {
        let Some(adapter) = find_adapter(requested) else {
            return Ok(None);
        };
        return Ok(adapter.resolve(ctx)?.map(|s| (adapter, s)));
    }

    // 1. If we have a live PID, inspect /proc/<pid> to prefer the exact running CLI.
    if let Some(pid) = ctx.pid.filter(|&p| p > 0) {
        if let Some((comm, cmdline)) = read_proc_info(pid) {
            for adapter in all_adapters() {
                if adapter.matches_process(&comm, &cmdline) {
                    if let Some(session) = adapter.resolve(ctx)? {
                        return Ok(Some((adapter, session)));
                    }
                }
            }
        }
    }

    // 2. Otherwise query all adapters and pick running first, then newest mtime.
    let mut best: Option<(Box<dyn AgentAdapter>, ResolvedSession)> = None;
    for adapter in all_adapters() {
        let session = match adapter.resolve(ctx) {
            Ok(Some(s)) => s,
            Ok(None) => continue,
            Err(err) => {
                eprintln!("rex-sidecar: adapter {} resolve warning: {err:#}", adapter.id());
                continue;
            }
        };
        let replace = match &best {
            None => true,
            Some((_, cur)) => {
                (session.is_running, session.mtime) > (cur.is_running, cur.mtime)
            }
        };
        if replace {
            best = Some((adapter, session));
        }
    }
    Ok(best)
}

pub fn read_proc_info(pid: u32) -> Option<(String, String)> {
    let comm = std::fs::read_to_string(format!("/proc/{pid}/comm"))
        .ok()
        .map(|s| s.trim().to_ascii_lowercase())
        .unwrap_or_default();
    let cmdline = std::fs::read(format!("/proc/{pid}/cmdline"))
        .ok()
        .map(|bytes| {
            bytes
                .split(|&b| b == 0)
                .filter(|s| !s.is_empty())
                .map(|s| String::from_utf8_lossy(s).to_ascii_lowercase())
                .collect::<Vec<_>>()
                .join(" ")
        })
        .unwrap_or_default();
    if !comm.is_empty() || !cmdline.is_empty() {
        return Some((comm, cmdline));
    }

    #[cfg(target_os = "macos")]
    {
        let pid_str = pid.to_string();
        let comm = std::process::Command::new("ps")
            .args(["-p", &pid_str, "-o", "comm="])
            .output()
            .ok()
            .filter(|o| o.status.success())
            .map(|o| {
                let raw = String::from_utf8_lossy(&o.stdout);
                basename(raw.trim()).to_ascii_lowercase()
            })
            .unwrap_or_default();
        let cmdline = std::process::Command::new("ps")
            .args(["-p", &pid_str, "-o", "args="])
            .output()
            .ok()
            .filter(|o| o.status.success())
            .map(|o| String::from_utf8_lossy(&o.stdout).trim().to_ascii_lowercase())
            .unwrap_or_default();
        if !comm.is_empty() || !cmdline.is_empty() {
            return Some((comm, cmdline));
        }
    }

    None
}

pub fn file_mtime(path: &Path) -> Option<SystemTime> {
    std::fs::metadata(path).ok().and_then(|m| m.modified().ok())
}

pub fn basename(path: &str) -> &str {
    path.trim_end_matches('/')
        .rsplit('/')
        .next()
        .filter(|s| !s.is_empty())
        .unwrap_or(path)
}

fn field_str<'a>(input: Option<&'a Value>, keys: &[&str]) -> Option<&'a str> {
    let obj = input?.as_object()?;
    for k in keys {
        if let Some(s) = obj.get(*k).and_then(|v| v.as_str()) {
            let t = s.trim();
            if !t.is_empty() {
                return Some(t);
            }
        }
    }
    None
}

/// Normalize any CLI's tool call name + input JSON into `(ToolKind, human_summary)`.
pub fn classify_tool(name: &str, input: Option<&Value>) -> (ToolKind, String) {
    let lower = name.to_ascii_lowercase();
    match lower.as_str() {
        "bash" | "run_command" | "shell" | "exec" | "command" | "codemode" => {
            let summary = field_str(input, &["toolSummary", "description", "CommandLine", "command", "cmd", "code"])
                .map(|s| truncate_utf8(s, 140).0)
                .unwrap_or_else(|| "Ran a command".to_string());
            (ToolKind::Command, summary)
        }
        "read" | "read_file" | "view_file" | "view_file_outline" | "view_code_item" => {
            let target = field_str(input, &["file_path", "Path", "path", "AbsolutePath", "file"])
                .map(basename)
                .unwrap_or("a file");
            (ToolKind::Read, format!("Read {target}"))
        }
        "edit" | "multiedit" | "edit_file" | "replace_file_content" | "multi_replace_file_content" => {
            let target = field_str(input, &["file_path", "Path", "path", "TargetFile", "file"])
                .map(basename)
                .unwrap_or("a file");
            (ToolKind::Edit, format!("Edited {target}"))
        }
        "write" | "write_file" | "write_to_file" => {
            let target = field_str(input, &["file_path", "Path", "path", "TargetFile", "file"])
                .map(basename)
                .unwrap_or("a file");
            (ToolKind::Edit, format!("Wrote {target}"))
        }
        "grep" | "grep_search" | "ripgrep" | "glob" | "find_by_name" | "list_dir" => {
            let pat = field_str(input, &["pattern", "Query", "Pattern", "query", "path", "SearchPath"])
                .map(|s| truncate_utf8(s, 80).0);
            let summary = match pat {
                Some(p) => format!("Searched for {p}"),
                None => "Searched files".to_string(),
            };
            (ToolKind::Search, summary)
        }
        "websearch" | "search_web" | "web_search" => {
            let q = field_str(input, &["query", "Query"])
                .map(|s| truncate_utf8(s, 100).0)
                .unwrap_or_default();
            let summary = if q.is_empty() {
                "Searched the web".to_string()
            } else {
                format!("Searched web: {q}")
            };
            (ToolKind::Search, summary)
        }
        "webfetch" | "fetch" | "read_url_content" => {
            let url = field_str(input, &["url", "Url"])
                .map(|s| truncate_utf8(s, 100).0)
                .unwrap_or_else(|| "a page".to_string());
            (ToolKind::Fetch, format!("Fetched {url}"))
        }
        "ask_question" | "askuserquestion" => {
            let q = field_str(input, &["question"])
                .map(|s| truncate_utf8(s, 100).0)
                .unwrap_or_else(|| "Asked a question".to_string());
            (ToolKind::Ask, q)
        }
        "agent" | "task" | "invoke_subagent" => {
            let desc = field_str(input, &["description", "Role", "Prompt"])
                .map(|s| truncate_utf8(s, 100).0)
                .unwrap_or_else(|| "a subtask".to_string());
            (ToolKind::Tool, format!("Agent: {desc}"))
        }
        "todowrite" | "taskcreate" | "taskupdate" | "update_steps" => {
            (ToolKind::Tool, "Updated task list".to_string())
        }
        _ => {
            let pretty = name
                .strip_prefix("mcp__")
                .unwrap_or(name)
                .replace("__", " · ");
            (ToolKind::Tool, pretty)
        }
    }
}
