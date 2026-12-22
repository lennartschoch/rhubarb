use std::fs::{self, OpenOptions};
use std::io::Write;
use std::path::PathBuf;
use std::time::{Duration, Instant};

use rex_sidecar::adapters::antigravity::{AntigravityAdapter, AntigravityParser};
use rex_sidecar::adapters::claude_code::{ClaudeCodeAdapter, ClaudeCodeParser, encode_cwd as claude_encode_cwd};
use rex_sidecar::adapters::pi::{PiAdapter, PiParser, encode_cwd as pi_encode_cwd};
use rex_sidecar::adapters::{AgentAdapter, ResolveContext, TranscriptParser};
use rex_sidecar::pi_config::{
    apply_pi_settings_patch, collect_pi_config, parse_list_models_output, supported_thinking_levels,
};
use rex_sidecar::protocol::{EventPayload, MessageRole, PromptKind, ResetReason, ToolKind};
use rex_sidecar::tailer::{JsonlTailer, PollOutcome};
use rex_sidecar::watch_ntfy::{AlertTracker, WatchNtfyConfig};
use serde_json::json;

fn fixture_path(name: &str) -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("tests/fixtures")
        .join(name)
}

#[test]
fn claude_fixture_parses_all_turn_types() {
    let raw = fs::read_to_string(fixture_path("claude_sample.jsonl")).unwrap();
    let mut parser = ClaudeCodeParser::default();
    let events: Vec<_> = raw
        .lines()
        .flat_map(|l| parser.parse_line(l))
        .map(|e| e.payload)
        .collect();

    // User prompt (sidechain, meta, local-command-stdout skipped)
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::Message { role: MessageRole::User, text, .. }
            if text == "Check git status and fix the parser bug"
    )));
    assert!(!events.iter().any(|e| matches!(
        e,
        EventPayload::Message { text, .. } if text.contains("Subagent") || text.contains("Internal meta") || text.contains("ignored")
    )));

    // Slash command parsed cleanly
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::Message { role: MessageRole::Command, text, .. } if text == "/effort high"
    )));

    // Empty thinking skipped; non-empty thinking kept
    let thoughts: Vec<_> = events
        .iter()
        .filter_map(|e| match e {
            EventPayload::Thinking { text, .. } => Some(text.as_str()),
            _ => None,
        })
        .collect();
    assert_eq!(thoughts, vec!["Inspecting the repository status before editing."]);

    // Tool calls normalized
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::ToolCall { id, kind: ToolKind::Command, summary, .. }
            if id == "toolu_1" && summary == "git status"
    )));
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::ToolCall { id, kind: ToolKind::Read, summary, .. }
            if id == "toolu_2" && summary == "Read parser.rs"
    )));

    // Tool results attached with error flag
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::ToolResult { call_id, output, is_error: false, .. }
            if call_id == "toolu_1" && output == "On branch main"
    )));
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::ToolResult { call_id, output, is_error: true, .. }
            if call_id == "toolu_2" && output.contains("Exit code 2")
    )));

    // Assistant reply
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::Message { role: MessageRole::Assistant, text, .. }
            if text.contains("Found the issue")
    )));

    // Compaction emitted exactly once despite both compact_boundary and isCompactSummary
    let compactions = events
        .iter()
        .filter(|e| matches!(e, EventPayload::Message { role: MessageRole::Note, text, .. } if text == "Conversation compacted"))
        .count();
    assert_eq!(compactions, 1);

    // Interrupted note
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::Message { role: MessageRole::Note, text, .. } if text == "Interrupted"
    )));
}

#[test]
fn antigravity_fixture_hydrates_truncated_fields_and_correlates_tools() {
    let raw = fs::read_to_string(fixture_path("antigravity_compact.jsonl")).unwrap();
    let mut parser = AntigravityParser::new(Some(fixture_path("antigravity_full.jsonl")));
    let events: Vec<_> = raw
        .lines()
        .flat_map(|l| parser.parse_line(l))
        .map(|e| e.payload)
        .collect();

    // USER_INPUT hydrated from full transcript & metadata tags stripped
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::Message { role: MessageRole::User, text, .. }
            if text == "Build the sidecar with full hydration support."
    )));

    // PLANNER_RESPONSE thinking hydrated from full transcript
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::Thinking { text, .. }
            if text == "Full hydrated reasoning paragraph from transcript_full.jsonl."
    )));

    // Positional GENERIC results linked to tool calls & timestamps stripped
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::ToolCall { id, kind: ToolKind::Command, summary, .. }
            if id == "agy:tc:1:0" && summary == "Run cargo tests"
    )));
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::ToolResult { call_id, output, is_error: false, .. }
            if call_id == "agy:tc:1:0" && output.starts_with("Command exited with code 0.")
    )));
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::ToolResult { call_id, output, is_error: true, .. }
            if call_id == "agy:tc:1:1" && output == "file not found"
    )));

    // ask_question emits active prompt then clears it on GENERIC reply
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::Prompt { active: true, kind: PromptKind::Question, question: Some(q), options, .. }
            if q == "Which push transport?" && options.len() == 2
    )));
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::Prompt { active: false, .. }
    )));

    // CHECKPOINT, ERROR_MESSAGE, SYSTEM_MESSAGE, final Assistant response
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::Message { role: MessageRole::Note, text, .. } if text == "Conversation compacted"
    )));
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::Message { role: MessageRole::Error, text, .. } if text == "Rate limit exceeded"
    )));
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::Message { role: MessageRole::Note, text, .. } if text.contains("Task id")
    )));
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::Message { role: MessageRole::Assistant, text, .. } if text == "All done with **UnifiedPush**!"
    )));
}

#[test]
fn pi_fixture_parses_messages_tools_errors_and_compaction() {
    let raw = fs::read_to_string(fixture_path("pi_sample.jsonl")).unwrap();
    let mut parser = PiParser::default();
    let events: Vec<_> = raw
        .lines()
        .flat_map(|l| parser.parse_line(l))
        .map(|e| e.payload)
        .collect();

    // User message has openbot memory stripped and images counted
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::Message { role: MessageRole::User, text, images: 1, .. }
            if text == "Please run tests and inspect screenshot"
    )));
    // System message skipped
    assert!(!events.iter().any(|e| matches!(
        e,
        EventPayload::Message { text, .. } if text.contains("coding assistant")
    )));
    // Thinking + toolCall + malformed argumentsError toolResult
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::Thinking { text, .. } if text == "Checking test suite via bash."
    )));
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::ToolCall { id, kind: ToolKind::Command, summary, .. }
            if id == "call_1" && summary == "cargo test"
    )));
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::ToolResult { call_id, is_error: true, output, .. }
            if call_id == "call_bad" && output.contains("Unterminated string")
    )));
    // Tool result with text + [image]
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::ToolResult { call_id, output, is_error: false, .. }
            if call_id == "call_1" && output == "all passed\n[image]"
    )));
    // Compaction + abort note + final answer
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::Message { role: MessageRole::Note, text, .. } if text == "Conversation compacted"
    )));
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::Message { role: MessageRole::Note, text, .. } if text == "Request was aborted"
    )));
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::Message { role: MessageRole::Assistant, text, .. } if text == "Tests are green."
    )));
    // Provider + modelId and thinking level emitted via Status
    assert!(events.iter().any(|e| matches!(
        e,
        EventPayload::Status { model: Some(m), effort: Some(eff), .. }
            if m == "inference-server/qwen4-35b-a3b" && eff == "medium"
    )));
}

#[tokio::test]
async fn pi_config_parses_catalog_thinking_levels_and_patches_settings_safely() {
    // 1. Parse `pi --list-models` tabular output
    let table = "\
provider          model                context  max-out  thinking  images
deepseek          deepseek-v4-pro      1M       384K     yes       no
inference-server  gemma-4-e4b          32.8K    4.1K     no        no
inference-server  osmos35b             1.0M     131.1K   yes       yes
";
    let parsed = parse_list_models_output(table);
    assert_eq!(parsed.len(), 3);
    assert_eq!(parsed[0].provider, "deepseek");
    assert_eq!(parsed[0].id, "deepseek-v4-pro");
    assert!(parsed[0].reasoning);
    assert!(!parsed[0].images);
    assert!(!parsed[1].reasoning);
    assert_eq!(parsed[1].thinking_levels, vec!["off"]);

    // 2. Exact thinking level rules matching @earendil-works/pi-ai
    let map_val = json!({"minimal": null, "low": null, "medium": null, "high": "high", "max": "max"});
    assert_eq!(
        supported_thinking_levels(true, map_val.as_object(), true),
        vec!["off", "high", "max"]
    );
    assert_eq!(
        supported_thinking_levels(true, None, true),
        vec!["off", "minimal", "low", "medium", "high"]
    );
    assert_eq!(
        supported_thinking_levels(true, None, false),
        vec!["off", "minimal", "low", "medium", "high", "xhigh", "max"]
    );
    assert_eq!(supported_thinking_levels(false, None, true), vec!["off"]);

    // 3. collect_pi_config merges global + project settings, local models, and active session state
    let tmp = tempfile::tempdir().unwrap();
    let home = tmp.path();
    let agent_dir = home.join(".pi/agent");
    let cwd = home.join("workspace/demo");
    fs::create_dir_all(&agent_dir).unwrap();
    fs::create_dir_all(cwd.join(".pi")).unwrap();

    fs::write(
        agent_dir.join("settings.json"),
        json!({
            "packages": ["npm:pi-subagents"],
            "defaultProvider": "inference-server",
            "defaultModel": "osmos35b",
            "defaultThinkingLevel": "low",
            "compaction": {
                "enabled": true,
                "modelOverrides": { "inference-server/osmos35b": { "reserveTokens": 65536 } }
            },
            "steeringMode": "one-at-a-time",
            "subagents": { "keepMe": true }
        })
        .to_string(),
    )
    .unwrap();
    fs::write(
        cwd.join(".pi/settings.json"),
        json!({ "steeringMode": "all" }).to_string(),
    )
    .unwrap();
    fs::write(
        agent_dir.join("models.json"),
        json!({
            "providers": {
                "inference-server": {
                    "models": [
                        {
                            "id": "osmos35b",
                            "name": "Osmos 35B",
                            "reasoning": true,
                            "input": ["text", "image"],
                            "contextWindow": 1048576,
                            "maxTokens": 131072,
                            "thinkingLevelMap": { "xhigh": "xhigh", "max": "xhigh" }
                        },
                        {
                            "id": "gemma-4-e4b",
                            "name": "Gemma 4 E4B",
                            "reasoning": false,
                            "input": ["text"],
                            "contextWindow": 32768,
                            "maxTokens": 4096
                        }
                    ]
                }
            }
        })
        .to_string(),
    )
    .unwrap();

    let sess_dir = agent_dir.join("sessions").join(pi_encode_cwd(&cwd));
    fs::create_dir_all(&sess_dir).unwrap();
    fs::write(
        sess_dir.join("2026-12-22_s1.jsonl"),
        format!(
            "{{\"type\":\"session\",\"version\":3,\"id\":\"s1\",\"cwd\":\"{}\"}}\n\
             {{\"type\":\"model_change\",\"provider\":\"inference-server\",\"modelId\":\"osmos35b\"}}\n\
             {{\"type\":\"thinking_level_change\",\"thinkingLevel\":\"high\"}}\n\
             {{\"type\":\"session_info\",\"name\":\"Sprint Polish\"}}\n\
             {{\"type\":\"message\",\"message\":{{\"role\":\"user\",\"content\":\"Fix the parser\"}}}}\n\
             {{\"type\":\"message\",\"message\":{{\"role\":\"assistant\",\"provider\":\"inference-server\",\"model\":\"osmos35b\",\"content\":[{{\"type\":\"toolCall\",\"id\":\"c1\",\"name\":\"read\",\"arguments\":{{}}}}],\"usage\":{{\"input\":1000,\"output\":250,\"cacheRead\":3000,\"cacheWrite\":0,\"cost\":{{\"total\":0.0125}}}}}}}}\n",
            cwd.display()
        ),
    )
    .unwrap();
    fs::create_dir_all(agent_dir.join("prompts")).unwrap();
    fs::write(
        agent_dir.join("prompts/review.md"),
        "---\ndescription: Quick PR review\nargument-hint: \"<branch>\"\n---\nReview the diff.\n",
    )
    .unwrap();
    fs::create_dir_all(agent_dir.join("skills/testing")).unwrap();
    fs::write(
        agent_dir.join("skills/testing/SKILL.md"),
        "---\nname: testing\ndescription: Run thorough tests\n---\nInstructions.\n",
    )
    .unwrap();

    let snap = collect_pi_config(home, Some(&cwd), None, false).await;
    assert_eq!(snap.models.len(), 2);
    assert_eq!(snap.settings.default_provider.as_deref(), Some("inference-server"));
    assert_eq!(snap.settings.steering_mode, "all"); // project override applied
    assert_eq!(snap.current_provider.as_deref(), Some("inference-server"));
    assert_eq!(snap.current_model.as_deref(), Some("osmos35b"));
    assert_eq!(snap.current_thinking.as_deref(), Some("high"));
    assert_eq!(snap.session_name.as_deref(), Some("Sprint Polish"));
    let osmos = snap.models.iter().find(|m| m.id == "osmos35b").unwrap();
    assert_eq!(osmos.thinking_levels.len(), 7);
    assert!(osmos.images);

    // Session stats & recent sessions & discovered prompts/skills
    let stats = snap.session_stats.as_ref().unwrap();
    assert_eq!(stats.user_messages, 1);
    assert_eq!(stats.assistant_messages, 1);
    assert_eq!(stats.tool_calls, 1);
    assert_eq!(stats.total_tokens, 4250);
    assert_eq!(stats.cache_hit_percent, Some(75.0));
    assert!((stats.cost_usd - 0.0125).abs() < 1e-6);
    assert_eq!(snap.recent_sessions.len(), 1);
    assert!(snap.recent_sessions[0].is_current);
    assert_eq!(snap.recent_sessions[0].preview.as_deref(), Some("Fix the parser"));
    assert!(snap.commands.iter().any(|c| c.command == "/review" && c.kind == "prompt" && c.argument_hint.as_deref() == Some("<branch>")));
    assert!(snap.commands.iter().any(|c| c.command == "/skill:testing" && c.kind == "skill"));

    // 4. Patch settings atomically while preserving unrelated keys & nested objects
    let updated = apply_pi_settings_patch(
        &agent_dir,
        &json!({
            "auto_compact": false,
            "follow_up_mode": "all",
            "hide_thinking_block": true,
            "default_thinking_level": "xhigh",
            "quiet_startup": "header",
            "show_terminal_progress": true,
            "enabled_models": ["inference-server/osmos35b", "deepseek/deepseek-v4-pro"],
            "model_thinking_levels": {
                "inference-server/osmos35b": "high",
                "deepseek/deepseek-v4-pro": "max"
            }
        }),
    )
    .unwrap();
    assert!(!updated.auto_compact);
    assert_eq!(updated.follow_up_mode, "all");
    assert!(updated.hide_thinking_block);
    assert_eq!(updated.default_thinking_level, "xhigh");
    assert_eq!(updated.quiet_startup, "header");
    assert!(updated.show_terminal_progress);
    assert_eq!(updated.enabled_models, vec!["inference-server/osmos35b", "deepseek/deepseek-v4-pro"]);
    assert_eq!(updated.model_thinking_levels.get("deepseek/deepseek-v4-pro").map(String::as_str), Some("max"));

    // Clear one per-model override and clear enabled_models
    let cleared = apply_pi_settings_patch(
        &agent_dir,
        &json!({
            "enabled_models": [],
            "model_thinking_levels": { "deepseek/deepseek-v4-pro": null }
        }),
    )
    .unwrap();
    assert!(cleared.enabled_models.is_empty());
    assert!(!cleared.model_thinking_levels.contains_key("deepseek/deepseek-v4-pro"));
    assert_eq!(cleared.model_thinking_levels.get("inference-server/osmos35b").map(String::as_str), Some("high"));

    let disk: serde_json::Value =
        serde_json::from_str(&fs::read_to_string(agent_dir.join("settings.json")).unwrap()).unwrap();
    assert_eq!(disk["packages"][0], "npm:pi-subagents");
    assert_eq!(disk["subagents"]["keepMe"], true);
    assert_eq!(
        disk["compaction"]["modelOverrides"]["inference-server/osmos35b"]["reserveTokens"],
        65536
    );
    assert_eq!(disk["compaction"]["enabled"], false);
    assert_eq!(disk["quietStartup"], "header");

    // 5. Reject invalid keys and enum values cleanly without mutating disk
    assert!(apply_pi_settings_patch(&agent_dir, &json!({"unknown_key": true})).is_err());
    assert!(apply_pi_settings_patch(&agent_dir, &json!({"steering_mode": "invalid"})).is_err());
}

#[test]
fn resolvers_find_sessions_accurately() {
    let tmp = tempfile::tempdir().unwrap();
    let home = tmp.path().to_path_buf();
    let cwd = PathBuf::from("/home/agent/workspace/my.repo");

    // 1. Claude Code resolver (ignores agent-*.jsonl, prefers PID session file)
    let cc_dir = home.join(".claude/projects").join(claude_encode_cwd(&cwd));
    fs::create_dir_all(&cc_dir).unwrap();
    fs::write(cc_dir.join("agent-sub.jsonl"), "{}\n").unwrap();
    fs::write(cc_dir.join("main-sess.jsonl"), "{}\n").unwrap();
    let cc_sessions = home.join(".claude/sessions");
    fs::create_dir_all(&cc_sessions).unwrap();
    fs::write(
        cc_sessions.join("424242.json"),
        json!({"pid": 424242, "sessionId": "main-sess", "cwd": cwd.to_string_lossy()}).to_string(),
    )
    .unwrap();

    let ctx = ResolveContext { cwd: cwd.clone(), pid: Some(424242), home_dir: home.clone() };
    let cc_res = ClaudeCodeAdapter.resolve(&ctx).unwrap().unwrap();
    assert_eq!(cc_res.session_id, "main-sess");
    assert!(cc_res.is_running);

    // 2. Antigravity SQLite resolver (exact URI match, skips subagent nesting_depth > 0)
    let agy_dir = home.join(".gemini/antigravity-cli");
    fs::create_dir_all(agy_dir.join("brain/conv-parent/.system_generated/logs")).unwrap();
    fs::create_dir_all(agy_dir.join("brain/conv-sub/.system_generated/logs")).unwrap();
    fs::write(agy_dir.join("brain/conv-parent/.system_generated/logs/transcript.jsonl"), "{}\n").unwrap();
    fs::write(agy_dir.join("brain/conv-sub/.system_generated/logs/transcript.jsonl"), "{}\n").unwrap();
    let db = rusqlite::Connection::open(agy_dir.join("conversation_summaries.db")).unwrap();
    db.execute(
        "CREATE TABLE conversation_summaries (conversation_id text, title text, workspace_uris text, status text, last_modified_time text, parent_conversation_id text, nesting_depth integer)",
        [],
    )
    .unwrap();
    db.execute(
        "INSERT INTO conversation_summaries VALUES ('conv-sub', 'Sub', '[\"file:///home/agent/workspace/my.repo\"]', 'CASCADE_RUN_STATUS_RUNNING', '2026-12-11 12:01:00+00:00', 'conv-parent', 1)",
        [],
    )
    .unwrap();
    db.execute(
        "INSERT INTO conversation_summaries VALUES ('conv-parent', 'Main Task', '[\"file:///home/agent/workspace/my.repo\"]', 'CASCADE_RUN_STATUS_IDLE', '2026-12-11 12:00:00+00:00', '', 0)",
        [],
    )
    .unwrap();
    let agy_res = AntigravityAdapter.resolve(&ctx).unwrap().unwrap();
    assert_eq!(agy_res.session_id, "conv-parent");
    assert_eq!(agy_res.title.as_deref(), Some("Main Task"));

    // 3. Pi resolver (preserves dots in encoded cwd)
    assert_eq!(pi_encode_cwd(&cwd), "--home-agent-workspace-my.repo--");
    let pi_dir = home.join(".pi/agent/sessions").join(pi_encode_cwd(&cwd));
    fs::create_dir_all(&pi_dir).unwrap();
    fs::write(
        pi_dir.join("2026-12-11_pi1.jsonl"),
        format!("{{\"type\":\"session\",\"version\":3,\"id\":\"pi-id-1\",\"cwd\":\"{}\"}}\n", cwd.display()),
    )
    .unwrap();
    let pi_res = PiAdapter.resolve(&ctx).unwrap().unwrap();
    assert_eq!(pi_res.session_id, "pi-id-1");
}

#[test]
fn tailer_handles_partial_utf8_lines_truncation_and_rotation() {
    let tmp = tempfile::tempdir().unwrap();
    let file = tmp.path().join("stream.jsonl");
    let full_line = "{\"type\":\"user\",\"uuid\":\"u1\",\"message\":{\"role\":\"user\",\"content\":\"Hello 🚀 world\"}}\n";
    let bytes = full_line.as_bytes();
    // Split right in the middle of the 4-byte rocket emoji!
    let rocket_pos = full_line.find('🚀').unwrap();
    fs::write(&file, &bytes[..rocket_pos + 2]).unwrap();

    let mut parser = ClaudeCodeParser::default();
    let mut tailer = JsonlTailer::new(file.clone(), 0);

    let (outcome, evs) = tailer.poll(&mut parser, Some("s1")).unwrap();
    assert_eq!(outcome, PollOutcome::Read);
    assert!(evs.is_empty(), "partial line must wait for newline");

    // Append remaining bytes including newline
    {
        let mut f = OpenOptions::new().append(true).open(&file).unwrap();
        f.write_all(&bytes[rocket_pos + 2..]).unwrap();
    }
    let (outcome, evs) = tailer.poll(&mut parser, Some("s1")).unwrap();
    assert_eq!(outcome, PollOutcome::Read);
    assert!(matches!(
        &evs[0].payload,
        EventPayload::Message { text, .. } if text == "Hello 🚀 world"
    ));

    // In-place truncation -> Reset(Truncated) + replay
    fs::write(&file, "{\"type\":\"user\",\"uuid\":\"u2\",\"message\":{\"role\":\"user\",\"content\":\"After trunc\"}}\n").unwrap();
    // Force shorter than previous offset (full_line len = 88, new len = 85)
    let (outcome, evs) = tailer.poll(&mut parser, Some("s1")).unwrap();
    assert_eq!(outcome, PollOutcome::Truncated);
    assert!(matches!(evs[0].payload, EventPayload::Reset { reason: ResetReason::Truncated, .. }));
    assert!(matches!(&evs[1].payload, EventPayload::Message { text, .. } if text == "After trunc"));

    // Atomic file replacement (new inode) -> Reset(Rotated) + replay
    let new_tmp = tmp.path().join("stream.jsonl.new");
    fs::write(&new_tmp, "{\"type\":\"user\",\"uuid\":\"u3\",\"message\":{\"role\":\"user\",\"content\":\"After rotate — longer content than before!\"}}\n").unwrap();
    fs::rename(&new_tmp, &file).unwrap();
    let (outcome, evs) = tailer.poll(&mut parser, Some("s1")).unwrap();
    assert_eq!(outcome, PollOutcome::Rotated);
    assert!(matches!(evs[0].payload, EventPayload::Reset { reason: ResetReason::Rotated, .. }));
    assert!(matches!(&evs[1].payload, EventPayload::Message { text, .. } if text.starts_with("After rotate")));
}

#[test]
fn alert_tracker_debounces_flickers_and_emits_blocked_and_done() {
    let cfg = WatchNtfyConfig {
        rex_socket: PathBuf::from("/tmp/unused.sock"),
        endpoint: "https://ntfy.sh/test".to_string(),
        bearer_token: None,
        host_id: "rex.lennart.codes:2297".to_string(),
        blocked_debounce_ms: 1000,
        done_debounce_ms: 3000,
        error_debounce_ms: 2000,
        notify_done: true,
        notify_program: true,
    };
    let mut tracker = AlertTracker::new(&cfg);
    tracker.update_session_view(&json!({
        "session_id": "s1",
        "label": "rhubarb",
        "windows": [{
            "window_id": "w1",
            "label": "claude",
            "layers": [{"blocks": [{"block_id": "b1"}]}]
        }]
    }));

    let t0 = Instant::now();
    // working -> done -> working within 1s must cancel the debounced "done" alert
    let imm = tracker.on_block_event(
        "s1", "b1", "program_status_changed",
        Some(&json!({"id": "", "record": {"state": "working", "app": "claude-code"}})),
        t0,
    );
    assert!(imm.is_empty());
    let _ = tracker.on_block_event(
        "s1", "b1", "program_status_changed",
        Some(&json!({"id": "", "record": {"state": "done", "app": "claude-code"}})),
        t0 + Duration::from_millis(500),
    );
    let _ = tracker.on_block_event(
        "s1", "b1", "program_status_changed",
        Some(&json!({"id": "", "record": {"state": "working", "app": "claude-code"}})),
        t0 + Duration::from_millis(1200),
    );
    assert!(tracker.drain_due(t0 + Duration::from_secs(10)).is_empty());

    // working -> blocked fires after 1s debounce with permission title + where_label
    let _ = tracker.on_block_event(
        "s1", "b1", "program_status_changed",
        Some(&json!({"id": "", "record": {"state": "blocked", "kind": "permission", "app": "claude-code", "msg": "Run cargo test?"}})),
        t0 + Duration::from_secs(11),
    );
    assert!(tracker.drain_due(t0 + Duration::from_millis(11_500)).is_empty());
    let due = tracker.drain_due(t0 + Duration::from_secs(12));
    assert_eq!(due.len(), 1);
    assert_eq!(due[0].event, "blocked");
    assert_eq!(due[0].title, "Claude Code needs permission");
    assert_eq!(due[0].where_label, "rhubarb › claude");
    assert_eq!(due[0].msg, "Run cargo test?");

    // Desktop notification deduplicates within 5s
    let d1 = tracker.on_block_event(
        "s1", "b1", "desktop_notification",
        Some(&json!({"title": "Build", "body": "APK ready"})),
        t0 + Duration::from_secs(15),
    );
    let d2 = tracker.on_block_event(
        "s1", "b1", "desktop_notification",
        Some(&json!({"title": "Build", "body": "APK ready"})),
        t0 + Duration::from_secs(17),
    );
    assert_eq!(d1.len(), 1);
    assert!(d2.is_empty());
}
