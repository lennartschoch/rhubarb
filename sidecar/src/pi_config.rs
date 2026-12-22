use std::collections::{BTreeMap, HashMap};
use std::fs::{self, File};
use std::io::{BufRead, BufReader, Write};
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::time::{Duration, UNIX_EPOCH};

use anyhow::{Context, Result, anyhow};
use serde::{Deserialize, Serialize};
use serde_json::{Map, Value, json};

use crate::adapters::pi::{PiAdapter, encode_cwd};
use crate::adapters::{AgentAdapter, ResolveContext, file_mtime};
use crate::protocol::truncate_utf8;

pub const ALL_THINKING_LEVELS: &[&str] = &[
    "off", "minimal", "low", "medium", "high", "xhigh", "max",
];
pub const DEFAULT_THINKING_LEVEL: &str = "medium";

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PiModelInfo {
    pub provider: String,
    pub id: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub context_window: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub max_output: Option<String>,
    pub reasoning: bool,
    pub images: bool,
    pub thinking_levels: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PiSettingsSnapshot {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub default_provider: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub default_model: Option<String>,
    pub default_thinking_level: String,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub enabled_models: Vec<String>,
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub model_thinking_levels: BTreeMap<String, String>,
    pub auto_compact: bool,
    pub steering_mode: String,
    pub follow_up_mode: String,
    pub hide_thinking_block: bool,
    pub cache_warming: String,
    pub transport: String,
    pub auto_resize_images: bool,
    pub block_images: bool,
    pub enable_skill_commands: bool,
    pub default_project_trust: String,
    pub double_escape_action: String,
    pub tree_filter_mode: String,
    pub show_terminal_progress: bool,
    pub quiet_startup: String,
}

impl Default for PiSettingsSnapshot {
    fn default() -> Self {
        Self {
            default_provider: None,
            default_model: None,
            default_thinking_level: DEFAULT_THINKING_LEVEL.to_string(),
            enabled_models: Vec::new(),
            model_thinking_levels: BTreeMap::new(),
            auto_compact: true,
            steering_mode: "one-at-a-time".to_string(),
            follow_up_mode: "one-at-a-time".to_string(),
            hide_thinking_block: false,
            cache_warming: "idle".to_string(),
            transport: "auto".to_string(),
            auto_resize_images: true,
            block_images: false,
            enable_skill_commands: true,
            default_project_trust: "ask".to_string(),
            double_escape_action: "tree".to_string(),
            tree_filter_mode: "default".to_string(),
            show_terminal_progress: false,
            quiet_startup: "false".to_string(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct PiSessionStats {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub session_id: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub file_path: Option<String>,
    pub total_messages: u32,
    pub user_messages: u32,
    pub assistant_messages: u32,
    pub tool_calls: u32,
    pub compactions: u32,
    pub input_tokens: u64,
    pub output_tokens: u64,
    pub cache_read_tokens: u64,
    pub cache_write_tokens: u64,
    pub total_tokens: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub cache_hit_percent: Option<f64>,
    pub cost_usd: f64,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PiSessionSummary {
    pub id: String,
    pub path: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub preview: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub model: Option<String>,
    pub message_count: u32,
    pub updated_at_ms: u64,
    pub is_current: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PiCommandInfo {
    pub command: String,
    pub kind: String, // "prompt" | "skill" | "builtin"
    #[serde(skip_serializing_if = "Option::is_none")]
    pub description: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub argument_hint: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub source: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct PiConfigSnapshot {
    pub models: Vec<PiModelInfo>,
    pub settings: PiSettingsSnapshot,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub scoped_models: Vec<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub current_provider: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub current_model: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub current_thinking: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub session_name: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub session_stats: Option<PiSessionStats>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub recent_sessions: Vec<PiSessionSummary>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub commands: Vec<PiCommandInfo>,
}

/// Exact replica of `@earendil-works/pi-ai`'s `getSupportedThinkingLevels(model)`.
pub fn supported_thinking_levels(
    reasoning: bool,
    thinking_level_map: Option<&Map<String, Value>>,
    known_catalog_entry: bool,
) -> Vec<String> {
    if !reasoning {
        return vec!["off".to_string()];
    }
    // For built-in provider models not present in local JSON catalogs, keep all standard levels
    // so models like Claude Opus / GPT aren't artificially stripped of xhigh/max.
    if !known_catalog_entry && thinking_level_map.is_none() {
        return ALL_THINKING_LEVELS.iter().map(|s| (*s).to_string()).collect();
    }
    ALL_THINKING_LEVELS
        .iter()
        .filter(|&&level| {
            let mapped = thinking_level_map.and_then(|m| m.get(level));
            if matches!(mapped, Some(Value::Null)) {
                return false;
            }
            if level == "xhigh" || level == "max" {
                return mapped.is_some();
            }
            true
        })
        .map(|&s| s.to_string())
        .collect()
}

pub fn format_token_count(count: u64) -> String {
    if count >= 1_000_000 {
        let millions = count as f64 / 1_000_000.0;
        if (millions - millions.round()).abs() < 0.05 {
            format!("{}M", millions.round() as u64)
        } else {
            format!("{millions:.1}M")
        }
    } else if count >= 1_000 {
        let thousands = count as f64 / 1_000.0;
        if (thousands - thousands.round()).abs() < 0.05 {
            format!("{}K", thousands.round() as u64)
        } else {
            format!("{thousands:.1}K")
        }
    } else {
        count.to_string()
    }
}

pub fn pi_agent_dir(home_dir: &Path) -> PathBuf {
    if let Some(dir) = std::env::var_os("PI_CODING_AGENT_DIR") {
        let p = PathBuf::from(dir);
        if !p.as_os_str().is_empty() {
            return p;
        }
    }
    home_dir.join(".pi/agent")
}

/// Deep merge JSON objects (`override_val` wins over `base`), mirroring Pi's `deepMergeSettings`.
fn deep_merge(base: &Value, override_val: &Value) -> Value {
    match (base, override_val) {
        (Value::Object(b), Value::Object(o)) => {
            let mut merged = b.clone();
            for (k, v) in o {
                if let Some(existing) = merged.get(k) {
                    merged.insert(k.clone(), deep_merge(existing, v));
                } else {
                    merged.insert(k.clone(), v.clone());
                }
            }
            Value::Object(merged)
        }
        (_, o) => o.clone(),
    }
}

fn read_json_file(path: &Path) -> Option<Value> {
    let raw = fs::read_to_string(path).ok()?;
    let trimmed = raw.trim_start_matches('\u{feff}');
    serde_json::from_str(trimmed).ok()
}

pub fn load_pi_settings(agent_dir: &Path, cwd: Option<&Path>) -> PiSettingsSnapshot {
    let global = read_json_file(&agent_dir.join("settings.json")).unwrap_or(Value::Object(Map::new()));
    let merged = if let Some(dir) = cwd {
        if let Some(proj) = read_json_file(&dir.join(".pi/settings.json")) {
            deep_merge(&global, &proj)
        } else {
            global
        }
    } else {
        global
    };
    parse_settings_value(&merged)
}

pub fn parse_settings_value(v: &Value) -> PiSettingsSnapshot {
    let mut s = PiSettingsSnapshot::default();
    let Some(obj) = v.as_object() else {
        return s;
    };

    s.default_provider = obj
        .get("defaultProvider")
        .and_then(|x| x.as_str())
        .map(str::trim)
        .filter(|x| !x.is_empty())
        .map(ToString::to_string);
    s.default_model = obj
        .get("defaultModel")
        .and_then(|x| x.as_str())
        .map(str::trim)
        .filter(|x| !x.is_empty())
        .map(ToString::to_string);
    if let Some(lvl) = obj.get("defaultThinkingLevel").and_then(|x| x.as_str()) {
        if ALL_THINKING_LEVELS.contains(&lvl) {
            s.default_thinking_level = lvl.to_string();
        }
    }
    if let Some(arr) = obj.get("enabledModels").and_then(|x| x.as_array()) {
        s.enabled_models = arr
            .iter()
            .filter_map(|x| x.as_str().map(str::trim).filter(|t| !t.is_empty()).map(ToString::to_string))
            .collect();
    }
    if let Some(map) = obj.get("modelThinkingLevels").and_then(|x| x.as_object()) {
        for (k, v) in map {
            if let Some(lvl) = v.as_str() {
                if !k.trim().is_empty() && ALL_THINKING_LEVELS.contains(&lvl) {
                    s.model_thinking_levels.insert(k.clone(), lvl.to_string());
                }
            }
        }
    }
    if let Some(b) = obj
        .get("compaction")
        .and_then(|c| c.get("enabled"))
        .and_then(|x| x.as_bool())
    {
        s.auto_compact = b;
    }
    if let Some(m) = obj.get("steeringMode").and_then(|x| x.as_str()) {
        s.steering_mode = m.to_string();
    }
    if let Some(m) = obj.get("followUpMode").and_then(|x| x.as_str()) {
        s.follow_up_mode = m.to_string();
    }
    if let Some(b) = obj.get("hideThinkingBlock").and_then(|x| x.as_bool()) {
        s.hide_thinking_block = b;
    }
    if let Some(m) = obj.get("cacheWarming").and_then(|x| x.as_str()) {
        s.cache_warming = m.to_string();
    }
    if let Some(t) = obj.get("transport").and_then(|x| x.as_str()) {
        s.transport = t.to_string();
    }
    if let Some(b) = obj
        .get("images")
        .and_then(|i| i.get("autoResize"))
        .and_then(|x| x.as_bool())
    {
        s.auto_resize_images = b;
    }
    if let Some(b) = obj
        .get("images")
        .and_then(|i| i.get("blockImages"))
        .and_then(|x| x.as_bool())
    {
        s.block_images = b;
    }
    if let Some(b) = obj.get("enableSkillCommands").and_then(|x| x.as_bool()) {
        s.enable_skill_commands = b;
    }
    if let Some(t) = obj.get("defaultProjectTrust").and_then(|x| x.as_str()) {
        s.default_project_trust = t.to_string();
    }
    if let Some(a) = obj.get("doubleEscapeAction").and_then(|x| x.as_str()) {
        s.double_escape_action = a.to_string();
    }
    if let Some(m) = obj.get("treeFilterMode").and_then(|x| x.as_str()) {
        s.tree_filter_mode = m.to_string();
    }
    if let Some(b) = obj
        .get("terminal")
        .and_then(|t| t.get("showTerminalProgress"))
        .and_then(|x| x.as_bool())
    {
        s.show_terminal_progress = b;
    }
    if let Some(q) = obj.get("quietStartup") {
        s.quiet_startup = match q {
            Value::Bool(true) => "true".to_string(),
            Value::Bool(false) => "false".to_string(),
            Value::String(st) => st.clone(),
            _ => s.quiet_startup,
        };
    }

    s
}

#[derive(Debug, Clone)]
struct LocalModelMeta {
    provider: String,
    id: String,
    name: Option<String>,
    context_window: Option<String>,
    max_output: Option<String>,
    reasoning: bool,
    images: bool,
    thinking_levels: Vec<String>,
}

fn parse_model_entry(provider: &str, entry: &Value) -> Option<LocalModelMeta> {
    let obj = entry.as_object()?;
    let id = obj.get("id").and_then(|x| x.as_str())?.trim().to_string();
    if id.is_empty() {
        return None;
    }
    let name = obj
        .get("name")
        .and_then(|x| x.as_str())
        .map(str::trim)
        .filter(|n| !n.is_empty() && !n.eq_ignore_ascii_case(&id))
        .map(ToString::to_string);
    let context_window = obj
        .get("contextWindow")
        .and_then(|x| x.as_u64())
        .filter(|&n| n > 0)
        .map(format_token_count);
    let max_output = obj
        .get("maxTokens")
        .and_then(|x| x.as_u64())
        .filter(|&n| n > 0)
        .map(format_token_count);
    let reasoning = obj
        .get("reasoning")
        .and_then(|x| x.as_bool())
        .unwrap_or(false);
    let images = obj
        .get("input")
        .and_then(|x| x.as_array())
        .map(|arr| arr.iter().any(|v| v.as_str() == Some("image")))
        .unwrap_or(false);
    let thinking_level_map = obj.get("thinkingLevelMap").and_then(|x| x.as_object());
    let thinking_levels = supported_thinking_levels(reasoning, thinking_level_map, true);

    Some(LocalModelMeta {
        provider: provider.to_string(),
        id,
        name,
        context_window,
        max_output,
        reasoning,
        images,
        thinking_levels,
    })
}

fn load_local_model_catalog(agent_dir: &Path) -> HashMap<(String, String), LocalModelMeta> {
    let mut map = HashMap::new();

    // 1. models-store.json (cached provider catalogs)
    if let Some(Value::Object(store)) = read_json_file(&agent_dir.join("models-store.json")) {
        for (provider, pval) in store {
            if let Some(models) = pval.get("models").and_then(|x| x.as_array()) {
                for m in models {
                    if let Some(meta) = parse_model_entry(&provider, m) {
                        map.insert((meta.provider.clone(), meta.id.clone()), meta);
                    }
                }
            }
        }
    }

    // 2. models.json (custom / user-overridden providers take precedence)
    if let Some(Value::Object(custom)) = read_json_file(&agent_dir.join("models.json")) {
        if let Some(Value::Object(providers)) = custom.get("providers") {
            for (provider, pval) in providers {
                if let Some(models) = pval.get("models").and_then(|x| x.as_array()) {
                    for m in models {
                        if let Some(meta) = parse_model_entry(provider, m) {
                            map.insert((meta.provider.clone(), meta.id.clone()), meta);
                        }
                    }
                }
            }
        }
    }

    map
}

/// Parse tabular output from `pi --offline --list-models`.
pub fn parse_list_models_output(output: &str) -> Vec<PiModelInfo> {
    let mut out = Vec::new();
    for raw in output.lines() {
        let line = raw.trim();
        if line.is_empty() {
            continue;
        }
        let cols: Vec<&str> = line.split_whitespace().collect();
        if cols.len() < 6 {
            continue;
        }
        if cols[0].eq_ignore_ascii_case("provider") && cols[1].eq_ignore_ascii_case("model") {
            continue;
        }
        let thinking = match cols[cols.len() - 2] {
            "yes" => true,
            "no" => false,
            _ => continue,
        };
        let images = match cols[cols.len() - 1] {
            "yes" => true,
            "no" => false,
            _ => continue,
        };
        let provider = cols[0].to_string();
        let id = cols[1].to_string();
        let context_window = Some(cols[cols.len() - 4].to_string());
        let max_output = Some(cols[cols.len() - 3].to_string());
        let thinking_levels = supported_thinking_levels(thinking, None, false);
        out.push(PiModelInfo {
            provider,
            id,
            name: None,
            context_window,
            max_output,
            reasoning: thinking,
            images,
            thinking_levels,
        });
    }
    out
}

fn find_pi_command(home_dir: &Path, pid: Option<u32>) -> Option<(PathBuf, Vec<String>)> {
    if let Some(env_bin) = std::env::var_os("PI_BIN") {
        let p = PathBuf::from(env_bin);
        if p.is_file() {
            return Some((p, Vec::new()));
        }
    }

    // Check running process argv if PID is known (handles mise/nvm/custom node installs cleanly)
    if let Some(p) = pid.filter(|&x| x > 0) {
        if let Ok(bytes) = fs::read(format!("/proc/{p}/cmdline")) {
            let args: Vec<String> = bytes
                .split(|&b| b == 0)
                .filter(|s| !s.is_empty())
                .map(|s| String::from_utf8_lossy(s).into_owned())
                .collect();
            if args.len() >= 2 && args[1].contains("pi-coding-agent") && Path::new(&args[1]).is_file() {
                let exe = fs::read_link(format!("/proc/{p}/exe"))
                    .unwrap_or_else(|_| PathBuf::from(&args[0]));
                return Some((exe, vec![args[1].clone()]));
            }
            if let Some(first) = args.first() {
                if first.ends_with("/pi") && Path::new(first).is_file() {
                    return Some((PathBuf::from(first), Vec::new()));
                }
            }
        }
    }

    if let Some(path_var) = std::env::var_os("PATH") {
        for dir in std::env::split_paths(&path_var) {
            let cand = dir.join("pi");
            if cand.is_file() {
                return Some((cand, Vec::new()));
            }
        }
    }

    for cand in [
        home_dir.join(".local/share/mise/shims/pi"),
        home_dir.join(".local/bin/pi"),
        PathBuf::from("/usr/local/bin/pi"),
        PathBuf::from("/opt/homebrew/bin/pi"),
    ] {
        if cand.is_file() {
            return Some((cand, Vec::new()));
        }
    }

    None
}

async fn run_pi_list_models(home_dir: &Path, agent_dir: &Path, pid: Option<u32>) -> Option<Vec<PiModelInfo>> {
    let (exe, prefix_args) = find_pi_command(home_dir, pid)?;
    let mut cmd = tokio::process::Command::new(&exe);
    cmd.args(&prefix_args)
        .args(["--offline", "--no-extensions", "--agent-dir"])
        .arg(agent_dir)
        .arg("--list-models")
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .kill_on_drop(true);

    let output = tokio::time::timeout(Duration::from_secs(6), cmd.output())
        .await
        .ok()?
        .ok()?;
    if !output.status.success() {
        return None;
    }
    let text = String::from_utf8_lossy(&output.stdout);
    let parsed = parse_list_models_output(&text);
    if parsed.is_empty() {
        None
    } else {
        Some(parsed)
    }
}

fn read_pid_scoped_models(pid: Option<u32>) -> Vec<String> {
    let Some(p) = pid.filter(|&x| x > 0) else {
        return Vec::new();
    };
    let Ok(bytes) = fs::read(format!("/proc/{p}/cmdline")) else {
        return Vec::new();
    };
    let args: Vec<String> = bytes
        .split(|&b| b == 0)
        .filter(|s| !s.is_empty())
        .map(|s| String::from_utf8_lossy(s).into_owned())
        .collect();
    for w in args.windows(2) {
        if w[0] == "--models" {
            return w[1]
                .split(',')
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .map(ToString::to_string)
                .collect();
        }
    }
    Vec::new()
}

#[derive(Default)]
struct SessionCurrentState {
    session_id: Option<String>,
    file_path: Option<String>,
    provider: Option<String>,
    model: Option<String>,
    thinking: Option<String>,
    session_name: Option<String>,
    first_user_preview: Option<String>,
    total_messages: u32,
    user_messages: u32,
    assistant_messages: u32,
    tool_calls: u32,
    compactions: u32,
    input_tokens: u64,
    output_tokens: u64,
    cache_read_tokens: u64,
    cache_write_tokens: u64,
    cost_usd: f64,
}

fn add_usage(st: &mut SessionCurrentState, usage: &Value) {
    st.input_tokens += usage.get("input").and_then(|x| x.as_u64()).unwrap_or(0);
    st.output_tokens += usage.get("output").and_then(|x| x.as_u64()).unwrap_or(0);
    st.cache_read_tokens += usage.get("cacheRead").and_then(|x| x.as_u64()).unwrap_or(0);
    st.cache_write_tokens += usage.get("cacheWrite").and_then(|x| x.as_u64()).unwrap_or(0);
    if let Some(cost) = usage.get("cost") {
        if let Some(total) = cost.get("total").and_then(|x| x.as_f64()) {
            st.cost_usd += total;
        } else if let Some(n) = cost.as_f64() {
            st.cost_usd += n;
        }
    }
}

fn extract_user_preview(content: Option<&Value>) -> Option<String> {
    let raw = match content? {
        Value::String(s) => s.clone(),
        Value::Array(parts) => parts
            .iter()
            .filter_map(|p| {
                if p.get("type").and_then(|x| x.as_str()) == Some("text") {
                    p.get("text").and_then(|x| x.as_str())
                } else {
                    None
                }
            })
            .collect::<Vec<_>>()
            .join(" "),
        _ => return None,
    };
    let cleaned = if let (Some(a), Some(b)) = (raw.find("<openbot_saved_memories>"), raw.find("</openbot_saved_memories>")) {
        if b >= a {
            format!("{} {}", raw[..a].trim(), raw[b + "</openbot_saved_memories>".len()..].trim())
        } else {
            raw
        }
    } else {
        raw
    };
    let collapsed: String = cleaned.split_whitespace().collect::<Vec<_>>().join(" ");
    if collapsed.is_empty() {
        None
    } else {
        Some(truncate_utf8(&collapsed, 120).0)
    }
}

fn read_session_current_state(path: &Path) -> SessionCurrentState {
    let mut st = SessionCurrentState {
        file_path: Some(path.to_string_lossy().into_owned()),
        ..Default::default()
    };
    let Ok(file) = File::open(path) else {
        return st;
    };
    let reader = BufReader::new(file);
    for line in reader.lines().map_while(Result::ok) {
        let Ok(v) = serde_json::from_str::<Value>(&line) else {
            continue;
        };
        match v.get("type").and_then(|x| x.as_str()) {
            Some("session") => {
                if let Some(id) = v.get("id").and_then(|x| x.as_str()) {
                    st.session_id = Some(id.to_string());
                }
            }
            Some("model_change") => {
                if let Some(p) = v.get("provider").and_then(|x| x.as_str()) {
                    st.provider = Some(p.to_string());
                }
                if let Some(m) = v.get("modelId").and_then(|x| x.as_str()) {
                    st.model = Some(m.to_string());
                }
            }
            Some("thinking_level_change") => {
                if let Some(lvl) = v.get("thinkingLevel").and_then(|x| x.as_str()) {
                    st.thinking = Some(lvl.to_string());
                }
            }
            Some("session_info") => {
                if let Some(name) = v.get("name").and_then(|x| x.as_str()) {
                    let trimmed = name.trim();
                    st.session_name = if trimmed.is_empty() {
                        None
                    } else {
                        Some(trimmed.to_string())
                    };
                }
            }
            Some("usage") => {
                if let Some(u) = v.get("usage") {
                    add_usage(&mut st, u);
                }
            }
            Some("compaction") => {
                st.compactions += 1;
                if let Some(u) = v.get("usage") {
                    add_usage(&mut st, u);
                }
            }
            Some("branch_summary") => {
                if let Some(u) = v.get("usage") {
                    add_usage(&mut st, u);
                }
            }
            Some("message") => {
                if let Some(msg) = v.get("message") {
                    match msg.get("role").and_then(|x| x.as_str()) {
                        Some("user") => {
                            st.total_messages += 1;
                            st.user_messages += 1;
                            if st.first_user_preview.is_none() {
                                st.first_user_preview = extract_user_preview(msg.get("content"));
                            }
                        }
                        Some("assistant") => {
                            st.total_messages += 1;
                            st.assistant_messages += 1;
                            if let Some(p) = msg.get("provider").and_then(|x| x.as_str()) {
                                st.provider = Some(p.to_string());
                            }
                            if let Some(m) = msg.get("model").and_then(|x| x.as_str()) {
                                st.model = Some(m.to_string());
                            }
                            if let Some(parts) = msg.get("content").and_then(|x| x.as_array()) {
                                st.tool_calls += parts
                                    .iter()
                                    .filter(|p| p.get("type").and_then(|t| t.as_str()) == Some("toolCall"))
                                    .count() as u32;
                            }
                            if let Some(u) = msg.get("usage") {
                                add_usage(&mut st, u);
                            }
                        }
                        Some("toolResult") => {
                            if let Some(u) = msg.get("usage") {
                                add_usage(&mut st, u);
                            }
                        }
                        _ => {}
                    }
                }
            }
            _ => {}
        }
    }
    st
}

impl SessionCurrentState {
    fn to_stats(&self) -> PiSessionStats {
        let prompt_tokens = self.input_tokens + self.cache_read_tokens + self.cache_write_tokens;
        let cache_hit_percent = if prompt_tokens > 0 && (self.cache_read_tokens > 0 || self.cache_write_tokens > 0) {
            Some(((self.cache_read_tokens as f64 / prompt_tokens as f64) * 1000.0).round() / 10.0)
        } else {
            None
        };
        PiSessionStats {
            session_id: self.session_id.clone(),
            file_path: self.file_path.clone(),
            total_messages: self.total_messages,
            user_messages: self.user_messages,
            assistant_messages: self.assistant_messages,
            tool_calls: self.tool_calls,
            compactions: self.compactions,
            input_tokens: self.input_tokens,
            output_tokens: self.output_tokens,
            cache_read_tokens: self.cache_read_tokens,
            cache_write_tokens: self.cache_write_tokens,
            total_tokens: prompt_tokens + self.output_tokens,
            cache_hit_percent,
            cost_usd: (self.cost_usd * 10000.0).round() / 10000.0,
        }
    }
}

/// Discover recent Pi sessions for `cwd`, newest first (capped at 20).
pub fn list_recent_pi_sessions(
    agent_dir: &Path,
    cwd: &Path,
    current_path: Option<&Path>,
) -> Vec<PiSessionSummary> {
    let dir = agent_dir.join("sessions").join(encode_cwd(cwd));
    let Ok(entries) = fs::read_dir(&dir) else {
        return Vec::new();
    };
    let mut files: Vec<(u64, PathBuf)> = Vec::new();
    for entry in entries.flatten() {
        let p = entry.path();
        if p.extension().and_then(|e| e.to_str()) != Some("jsonl") || !p.is_file() {
            continue;
        }
        let mtime_ms = file_mtime(&p)
            .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
            .map(|d| d.as_millis() as u64)
            .unwrap_or(0);
        files.push((mtime_ms, p));
    }
    files.sort_by(|a, b| b.0.cmp(&a.0));
    files.truncate(20);

    let mut out = Vec::with_capacity(files.len());
    for (updated_at_ms, path) in files {
        let st = read_session_current_state(&path);
        let id = st.session_id.clone().unwrap_or_else(|| {
            path.file_stem()
                .and_then(|s| s.to_str())
                .unwrap_or("session")
                .to_string()
        });
        let model = match (&st.provider, &st.model) {
            (Some(p), Some(m)) => Some(format!("{p}/{m}")),
            (None, Some(m)) => Some(m.clone()),
            _ => None,
        };
        let is_current = current_path.map(|cp| cp == path).unwrap_or(false);
        out.push(PiSessionSummary {
            id,
            path: path.to_string_lossy().into_owned(),
            name: st.session_name,
            preview: st.first_user_preview,
            model,
            message_count: st.total_messages,
            updated_at_ms,
            is_current,
        });
    }
    out
}

/// Parse simple `--- ... ---` YAML frontmatter key/value pairs from Markdown prompt & skill files.
fn parse_frontmatter(text: &str) -> HashMap<String, String> {
    let mut map = HashMap::new();
    let trimmed = text.trim_start_matches('\u{feff}');
    let Some(rest) = trimmed.strip_prefix("---\n").or_else(|| trimmed.strip_prefix("---\r\n")) else {
        return map;
    };
    for line in rest.lines() {
        let l = line.trim_end();
        if l == "---" {
            break;
        }
        if let Some((k, v)) = l.split_once(':') {
            let key = k.trim().to_ascii_lowercase();
            let val = v.trim().trim_matches('"').trim_matches('\'').trim();
            if !key.is_empty() && !val.is_empty() {
                map.insert(key, val.to_string());
            }
        }
    }
    map
}

fn collect_prompts_from_dir(dir: &Path, source: &str, out: &mut BTreeMap<String, PiCommandInfo>) {
    let Ok(entries) = fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        let p = entry.path();
        if !p.is_file() || p.extension().and_then(|e| e.to_str()) != Some("md") {
            continue;
        }
        let Some(stem) = p.file_stem().and_then(|s| s.to_str()).filter(|s| !s.is_empty()) else {
            continue;
        };
        let cmd = format!("/{stem}");
        let raw = fs::read_to_string(&p).unwrap_or_default();
        let fm = parse_frontmatter(&raw);
        let description = fm
            .get("description")
            .cloned()
            .or_else(|| {
                raw.lines()
                    .map(str::trim)
                    .find(|l| !l.is_empty() && !l.starts_with("---") && !l.starts_with('#'))
                    .map(|l| truncate_utf8(l, 120).0)
            });
        out.entry(cmd.clone()).or_insert(PiCommandInfo {
            command: cmd,
            kind: "prompt".to_string(),
            description,
            argument_hint: fm.get("argument-hint").cloned(),
            source: Some(source.to_string()),
        });
    }
}

fn collect_skills_from_dir(dir: &Path, source: &str, out: &mut BTreeMap<String, PiCommandInfo>) {
    let Ok(entries) = fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        let p = entry.path();
        let skill_md = if p.is_dir() {
            p.join("SKILL.md")
        } else if p.file_name().and_then(|f| f.to_str()) == Some("SKILL.md") {
            p.clone()
        } else {
            continue;
        };
        if !skill_md.is_file() {
            continue;
        }
        let raw = fs::read_to_string(&skill_md).unwrap_or_default();
        let fm = parse_frontmatter(&raw);
        let name = fm
            .get("name")
            .cloned()
            .or_else(|| p.file_name().and_then(|n| n.to_str()).map(ToString::to_string));
        let Some(skill_name) = name.filter(|s| !s.is_empty()) else {
            continue;
        };
        let cmd = format!("/skill:{skill_name}");
        out.entry(cmd.clone()).or_insert(PiCommandInfo {
            command: cmd,
            kind: "skill".to_string(),
            description: fm.get("description").map(|d| truncate_utf8(d, 140).0),
            argument_hint: None,
            source: Some(source.to_string()),
        });
    }
}

fn collect_package_resources(
    agent_dir: &Path,
    enable_skills: bool,
    out: &mut BTreeMap<String, PiCommandInfo>,
) {
    let nm = agent_dir.join("npm/node_modules");
    let Ok(entries) = fs::read_dir(&nm) else {
        return;
    };
    let mut pkg_dirs = Vec::new();
    for entry in entries.flatten() {
        let p = entry.path();
        if !p.is_dir() {
            continue;
        }
        let fname = entry.file_name();
        let name_str = fname.to_string_lossy();
        if name_str.starts_with('@') {
            if let Ok(sub) = fs::read_dir(&p) {
                for s in sub.flatten() {
                    if s.path().is_dir() {
                        pkg_dirs.push(s.path());
                    }
                }
            }
        } else if !name_str.starts_with('.') {
            pkg_dirs.push(p);
        }
    }

    for pkg_dir in pkg_dirs {
        let Some(pkg_json) = read_json_file(&pkg_dir.join("package.json")) else {
            continue;
        };
        let Some(pi_manifest) = pkg_json.get("pi").and_then(|x| x.as_object()) else {
            continue;
        };
        let pkg_name = pkg_json
            .get("name")
            .and_then(|x| x.as_str())
            .unwrap_or("package");
        if let Some(prompts) = pi_manifest.get("prompts").and_then(|x| x.as_array()) {
            for rel in prompts.iter().filter_map(|x| x.as_str()) {
                collect_prompts_from_dir(&pkg_dir.join(rel), pkg_name, out);
            }
        }
        if enable_skills {
            if let Some(skills) = pi_manifest.get("skills").and_then(|x| x.as_array()) {
                for rel in skills.iter().filter_map(|x| x.as_str()) {
                    collect_skills_from_dir(&pkg_dir.join(rel), pkg_name, out);
                }
            }
        }
    }
}

/// Discover prompt templates, skills, and useful built-in Pi slash commands.
pub fn discover_pi_commands(
    agent_dir: &Path,
    cwd: Option<&Path>,
    enable_skill_commands: bool,
) -> Vec<PiCommandInfo> {
    let mut map: BTreeMap<String, PiCommandInfo> = BTreeMap::new();

    // Project resources first so project overrides win over user/package resources
    if let Some(dir) = cwd {
        collect_prompts_from_dir(&dir.join(".pi/prompts"), "project", &mut map);
        if enable_skill_commands {
            collect_skills_from_dir(&dir.join(".pi/skills"), "project", &mut map);
            collect_skills_from_dir(&dir.join(".agents/skills"), "project", &mut map);
        }
    }
    collect_prompts_from_dir(&agent_dir.join("prompts"), "user", &mut map);
    if enable_skill_commands {
        collect_skills_from_dir(&agent_dir.join("skills"), "user", &mut map);
    }
    collect_package_resources(agent_dir, enable_skill_commands, &mut map);

    // Built-in commands (kept concise & actionable from mobile)
    let builtins: &[(&str, &str, Option<&str>)] = &[
        ("/compact", "Manually compact the session context", Some("[instructions]")),
        ("/name", "Set session display name", Some("<name>")),
        ("/clone", "Duplicate the current session at this point", None),
        ("/copy", "Copy last assistant reply to clipboard", None),
        ("/export", "Export session to HTML or JSONL", Some("[path]")),
        ("/share", "Share session via Radius or GitHub Gist", None),
        ("/session", "Print full session stats in terminal", None),
        ("/tree", "Navigate session tree / switch branches", None),
        ("/fork", "Fork session from an earlier user message", None),
        ("/resume", "Resume another session in terminal", None),
        ("/scoped-models", "Configure models for Ctrl+P cycling", None),
        ("/trust", "Configure project trust decision", None),
        ("/reload", "Reload settings, extensions, skills, and prompts", None),
        ("/hotkeys", "Show Pi keyboard shortcuts", None),
        ("/new", "Start a new session", None),
    ];
    for &(cmd, desc, hint) in builtins {
        map.entry(cmd.to_string()).or_insert(PiCommandInfo {
            command: cmd.to_string(),
            kind: "builtin".to_string(),
            description: Some(desc.to_string()),
            argument_hint: hint.map(ToString::to_string),
            source: Some("pi".to_string()),
        });
    }

    let mut items: Vec<PiCommandInfo> = map.into_values().collect();
    items.sort_by(|a, b| {
        let rank = |k: &str| match k {
            "prompt" => 0,
            "skill" => 1,
            _ => 2,
        };
        rank(&a.kind).cmp(&rank(&b.kind)).then_with(|| a.command.cmp(&b.command))
    });
    items
}

pub async fn collect_pi_config(
    home_dir: &Path,
    cwd: Option<&Path>,
    pid: Option<u32>,
    allow_cli_probe: bool,
) -> PiConfigSnapshot {
    let agent_dir = pi_agent_dir(home_dir);
    let settings = load_pi_settings(&agent_dir, cwd);
    let local_catalog = load_local_model_catalog(&agent_dir);

    let cli_models = if allow_cli_probe {
        run_pi_list_models(home_dir, &agent_dir, pid).await
    } else {
        None
    };

    let models: Vec<PiModelInfo> = if let Some(list) = cli_models {
        list.into_iter()
            .map(|mut m| {
                if let Some(meta) = local_catalog.get(&(m.provider.clone(), m.id.clone())) {
                    m.name = meta.name.clone();
                    m.thinking_levels = meta.thinking_levels.clone();
                    if m.context_window.is_none() {
                        m.context_window = meta.context_window.clone();
                    }
                    if m.max_output.is_none() {
                        m.max_output = meta.max_output.clone();
                    }
                }
                m
            })
            .collect()
    } else {
        let mut by_key: BTreeMap<(String, String), PiModelInfo> = BTreeMap::new();
        for ((prov, id), meta) in local_catalog {
            by_key.insert(
                (prov.clone(), id.clone()),
                PiModelInfo {
                    provider: prov,
                    id,
                    name: meta.name,
                    context_window: meta.context_window,
                    max_output: meta.max_output,
                    reasoning: meta.reasoning,
                    images: meta.images,
                    thinking_levels: meta.thinking_levels,
                },
            );
        }
        by_key.into_values().collect()
    };

    let pid_scoped = read_pid_scoped_models(pid);
    let scoped_models = if !pid_scoped.is_empty() {
        pid_scoped
    } else {
        settings.enabled_models.clone()
    };

    let (session_state, resolved_path) = if let Some(dir) = cwd {
        let ctx = ResolveContext {
            cwd: dir.to_path_buf(),
            pid,
            home_dir: home_dir.to_path_buf(),
        };
        if let Some(resolved) = PiAdapter.resolve(&ctx).ok().flatten() {
            let st = read_session_current_state(&resolved.transcript_path);
            (Some(st), Some(resolved.transcript_path))
        } else {
            (None, None)
        }
    } else {
        (None, None)
    };

    let recent_sessions = cwd
        .map(|dir| list_recent_pi_sessions(&agent_dir, dir, resolved_path.as_deref()))
        .unwrap_or_default();
    let commands = discover_pi_commands(&agent_dir, cwd, settings.enable_skill_commands);

    PiConfigSnapshot {
        models,
        settings,
        scoped_models,
        current_provider: session_state.as_ref().and_then(|s| s.provider.clone()),
        current_model: session_state.as_ref().and_then(|s| s.model.clone()),
        current_thinking: session_state.as_ref().and_then(|s| s.thinking.clone()),
        session_name: session_state.as_ref().and_then(|s| s.session_name.clone()),
        session_stats: session_state.as_ref().map(SessionCurrentState::to_stats),
        recent_sessions,
        commands,
    }
}

fn ensure_nested_object<'a>(root: &'a mut Map<String, Value>, key: &str) -> &'a mut Map<String, Value> {
    if !matches!(root.get(key), Some(Value::Object(_))) {
        root.insert(key.to_string(), Value::Object(Map::new()));
    }
    root.get_mut(key).and_then(|v| v.as_object_mut()).unwrap()
}

fn require_enum<'a>(key: &str, val: &'a Value, allowed: &[&str]) -> Result<&'a str> {
    let s = val
        .as_str()
        .ok_or_else(|| anyhow!("{key} must be a string"))?;
    if !allowed.contains(&s) {
        return Err(anyhow!(
            "Invalid value \"{s}\" for {key}; expected one of: {}",
            allowed.join(", ")
        ));
    }
    Ok(s)
}

fn require_bool(key: &str, val: &Value) -> Result<bool> {
    val.as_bool()
        .ok_or_else(|| anyhow!("{key} must be a boolean"))
}

/// Atomically patch allowlisted settings in `<agent_dir>/settings.json`, preserving all other fields.
pub fn apply_pi_settings_patch(agent_dir: &Path, patch: &Value) -> Result<PiSettingsSnapshot> {
    let patch_obj = patch
        .as_object()
        .ok_or_else(|| anyhow!("Settings patch must be a JSON object"))?;

    let settings_path = agent_dir.join("settings.json");
    let mut root = match read_json_file(&settings_path) {
        Some(Value::Object(map)) => map,
        Some(_) => return Err(anyhow!("{} is not a JSON object", settings_path.display())),
        None => Map::new(),
    };

    for (key, val) in patch_obj {
        match key.as_str() {
            "default_provider" => {
                if val.is_null() {
                    root.remove("defaultProvider");
                } else {
                    let s = val
                        .as_str()
                        .map(str::trim)
                        .filter(|x| !x.is_empty())
                        .ok_or_else(|| anyhow!("default_provider must be a non-empty string or null"))?;
                    root.insert("defaultProvider".to_string(), Value::String(s.to_string()));
                }
            }
            "default_model" => {
                if val.is_null() {
                    root.remove("defaultModel");
                } else {
                    let s = val
                        .as_str()
                        .map(str::trim)
                        .filter(|x| !x.is_empty())
                        .ok_or_else(|| anyhow!("default_model must be a non-empty string or null"))?;
                    root.insert("defaultModel".to_string(), Value::String(s.to_string()));
                }
            }
            "default_thinking_level" => {
                let s = require_enum(key, val, ALL_THINKING_LEVELS)?;
                root.insert("defaultThinkingLevel".to_string(), Value::String(s.to_string()));
            }
            "enabled_models" => {
                let arr = val
                    .as_array()
                    .ok_or_else(|| anyhow!("enabled_models must be an array of model patterns"))?;
                let mut cleaned = Vec::new();
                for el in arr {
                    let s = el
                        .as_str()
                        .map(str::trim)
                        .filter(|x| !x.is_empty())
                        .ok_or_else(|| anyhow!("enabled_models entries must be non-empty strings"))?;
                    cleaned.push(Value::String(s.to_string()));
                }
                if cleaned.is_empty() {
                    root.remove("enabledModels");
                } else {
                    root.insert("enabledModels".to_string(), Value::Array(cleaned));
                }
            }
            "model_thinking_levels" => {
                let patch_map = val
                    .as_object()
                    .ok_or_else(|| anyhow!("model_thinking_levels must be an object"))?;
                let existing = ensure_nested_object(&mut root, "modelThinkingLevels");
                for (model_key, level_val) in patch_map {
                    if model_key.trim().is_empty() {
                        return Err(anyhow!("model_thinking_levels key cannot be empty"));
                    }
                    if level_val.is_null() {
                        existing.remove(model_key);
                    } else {
                        let lvl = require_enum(model_key, level_val, ALL_THINKING_LEVELS)?;
                        existing.insert(model_key.clone(), Value::String(lvl.to_string()));
                    }
                }
                if existing.is_empty() {
                    root.remove("modelThinkingLevels");
                }
            }
            "auto_compact" => {
                let b = require_bool(key, val)?;
                ensure_nested_object(&mut root, "compaction")
                    .insert("enabled".to_string(), Value::Bool(b));
            }
            "steering_mode" => {
                let s = require_enum(key, val, &["one-at-a-time", "all"])?;
                root.insert("steeringMode".to_string(), Value::String(s.to_string()));
            }
            "follow_up_mode" => {
                let s = require_enum(key, val, &["one-at-a-time", "all"])?;
                root.insert("followUpMode".to_string(), Value::String(s.to_string()));
            }
            "hide_thinking_block" => {
                let b = require_bool(key, val)?;
                root.insert("hideThinkingBlock".to_string(), Value::Bool(b));
            }
            "cache_warming" => {
                let s = require_enum(key, val, &["off", "streaming", "idle"])?;
                root.insert("cacheWarming".to_string(), Value::String(s.to_string()));
            }
            "transport" => {
                let s = require_enum(key, val, &["auto", "sse", "websocket", "websocket-cached"])?;
                root.insert("transport".to_string(), Value::String(s.to_string()));
            }
            "auto_resize_images" => {
                let b = require_bool(key, val)?;
                ensure_nested_object(&mut root, "images")
                    .insert("autoResize".to_string(), Value::Bool(b));
            }
            "block_images" => {
                let b = require_bool(key, val)?;
                ensure_nested_object(&mut root, "images")
                    .insert("blockImages".to_string(), Value::Bool(b));
            }
            "enable_skill_commands" => {
                let b = require_bool(key, val)?;
                root.insert("enableSkillCommands".to_string(), Value::Bool(b));
            }
            "default_project_trust" => {
                let s = require_enum(key, val, &["ask", "always", "never"])?;
                root.insert("defaultProjectTrust".to_string(), Value::String(s.to_string()));
            }
            "double_escape_action" => {
                let s = require_enum(key, val, &["tree", "fork", "none"])?;
                root.insert("doubleEscapeAction".to_string(), Value::String(s.to_string()));
            }
            "tree_filter_mode" => {
                let s = require_enum(
                    key,
                    val,
                    &["default", "no-tools", "user-only", "labeled-only", "all"],
                )?;
                root.insert("treeFilterMode".to_string(), Value::String(s.to_string()));
            }
            "show_terminal_progress" => {
                let b = require_bool(key, val)?;
                ensure_nested_object(&mut root, "terminal")
                    .insert("showTerminalProgress".to_string(), Value::Bool(b));
            }
            "quiet_startup" => {
                let stored = match val {
                    Value::Bool(b) => Value::Bool(*b),
                    Value::String(s) if s == "true" => Value::Bool(true),
                    Value::String(s) if s == "false" => Value::Bool(false),
                    Value::String(s) if s == "header" => Value::String("header".to_string()),
                    _ => return Err(anyhow!("quiet_startup must be true, false, or \"header\"")),
                };
                root.insert("quietStartup".to_string(), stored);
            }
            other => {
                return Err(anyhow!("Unsupported Pi setting key: {other}"));
            }
        }
    }

    fs::create_dir_all(agent_dir)
        .with_context(|| format!("create {}", agent_dir.display()))?;
    let serialized = serde_json::to_string_pretty(&Value::Object(root.clone()))? + "\n";

    let tmp_path = agent_dir.join(format!(".settings.json.tmp.{}", std::process::id()));
    let existing_perms = fs::metadata(&settings_path).ok().map(|m| m.permissions());
    {
        let mut f = File::create(&tmp_path)
            .with_context(|| format!("create {}", tmp_path.display()))?;
        f.write_all(serialized.as_bytes())?;
        f.sync_all()?;
    }
    if let Some(perms) = existing_perms {
        let _ = fs::set_permissions(&tmp_path, perms);
    }
    fs::rename(&tmp_path, &settings_path).with_context(|| {
        format!(
            "rename {} -> {}",
            tmp_path.display(),
            settings_path.display()
        )
    })?;

    Ok(parse_settings_value(&Value::Object(root)))
}

pub fn settings_patch_response(result: Result<PiSettingsSnapshot>) -> Value {
    match result {
        Ok(settings) => json!({ "ok": true, "settings": settings }),
        Err(err) => json!({ "ok": false, "error": err.to_string() }),
    }
}
