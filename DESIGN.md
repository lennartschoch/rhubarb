# Rex Mobile Terminal ⇄ Chat Client — Design & Protocol Spec (v1)

## 1. System Architecture

Two tightly coordinated components housed in this repository:

- **`app/` — Rhubarb Android Fork (`dev.jwise.rhubarb`, MIT)**
  - Retains Rhubarb's Ghostty VT native renderer (`native/` → `librexterm.so`), Rex control/data protocol (`RexControl.kt`, `TerminalStream.kt`, `RexHub.kt`), chat composer pill, live TUI prompt controls (`AgentProfiles.kt`, `PromptAnswers.kt`), and the **Terminal ⇄ Chat View** toggle.
  - Replaces inline Perl/Kotlin transcript parsers (`agent/Transcript.kt`) with a thin **NDJSON v1** consumer driven by the host sidecar.
  - Adds **`ssh://user@host[:port]` transport** with single-session channel multiplexing over `rex __internal dial-stdio`.
  - Adds **self-hosted `ntfy` push** (UnifiedPush + `rhubarb://open` deep-links) with a Settings toggle that stops and disables `WatchService`.
- **`sidecar/` — `rex-sidecar` (Rust `x86_64` Linux binary, installed to `~/.local/bin/rex-sidecar`)**
  - **`rex-sidecar stream`**: Invoked inside a detached Rex terminal block (`com.superlogical.terminal.shell`), resolves the target pane's active agent transcript locally as `agent` (zero network ports, keeps `--no-fs` enabled), tails incrementally, and emits normalized **NDJSON v1** to stdout.
  - **`rex-sidecar watch-ntfy`**: Long-running daemon subscribing to `unix:///home/agent/.local/state/rex/run/server.sock` (`rex.control.v1`), tracking OSC 7501 `program_status_changed` transitions and `desktop_notification` events, debouncing, and pushing to `https://ntfy.lennart.codes` with `Authorization: Bearer <token>` and `rhubarb://open?...` deep-link metadata.

```
Android (Rhubarb Fork)
  ├── Control WS (rex.control.v1)         ──┐
  ├── Terminal WS (rex.data.terminal.v1)  ──┼── OkHttp SocketFactory (ChannelSocket)
  ├── Chat Sidecar WS (detached block)    ──┤     └── 1 shared JSch Session (MaxSessions 32)
  └── Upload / Download WS (bytes.v1)     ──┘           └── exec: rex __internal dial-stdio
                                                              └── /usr/local/sbin/rex-ssh-gate
                                                                    └── unix:///.../rex/run/server.sock (--no-fs)

Host (agent-machine)
  ├── Detached Rex block → `rex-sidecar stream --cwd <dir> --pid <pid> --agent auto --wait-ready`
  │     └── AgentAdapter: claude_code | antigravity | pi → NDJSON v1 over PTY stdout
  └── systemd unit → `rex-sidecar watch-ntfy`
        └── Rex Unix socket (rex.control.v1) → HTTPS POST + Bearer token → https://ntfy.lennart.codes
                                                                               └── ntfy Android / UnifiedPush
                                                                                     └── rhubarb://open?...
```

---

## 2. Discovery Findings (Verified Against Live Host & Codebase)

### 2.1 Rhubarb Codebase (`v0.21.0`)
- **`rex/`**: `RexControl.kt` (OkHttp WebSocket `/api/control`, `rex.control.v1`), `TerminalStream.kt` (`/api/data`, `rex.data.terminal.v1`, GHOSTSNP restore + VT seed), `RexHub.kt` (live session/block/status state), `RexUpload.kt` & `RexDownload.kt` (`/api/data`, `rex.data.bytes.v1`).
  - `RexHub.kt` currently only extracts `foreground.name` and `foreground.path` from `com.superlogical.terminal.process`. Rex API rev 31 also returns `foreground.pid`, `foreground.script`, `foreground.argv0`, `foreground.cwd`, and `ancestors[]`. We will store `processPid`, `processScript`, and `processArgv0` in `BlockLive` so `programOf()` detects **`agy`** (executable `agy`) and **`pi`** (`node` with `script` ending in `pi-coding-agent/.../cli.js`), and `TerminalScreen` passes `--pid` to `rex-sidecar`.
- **`agent/`**:
  - `Transcript.kt` currently spawns a detached `com.superlogical.terminal.shell` block running inline Perl (`SH`/`PERL`, `CODEX_SH`/`CODEX_PERL`). We will remove those parsers and replace `TranscriptFollower` / `ChatModel` with a thin NDJSON v1 sidecar follower (`SidecarClient.kt` / `ChatModel.kt`).
  - `AgentProfiles.kt`, `ClaudeScreen.kt`, `PromptAnswers.kt`, `HelperAgents.kt` remain for live TUI quick-action strips, permission buttons, and helper-agent nesting; we will add `AgentProfile` entries for `agy` and `pi`.
- **Native Ghostty build (`native/`)**:
  - `app/src/main/jniLibs/` is not committed in git; `scripts/build-native.sh` compiles `librexterm.so` (`arm64-v8a`, `x86_64`) via Zig `0.17` + Android NDK.
  - Host tooling: `zig 0.17.1` is available via `mise`; Android SDK has `platforms/android-37.0` and NDK `29.0.14206865` installed (`app/build.gradle.kts` currently pins `ndkVersion = "30.0.16248370"` and `build.gradle.kts` redirects `buildDirectory` to `~/Library/Caches/rexAndroid/` for macOS iCloud).

### 2.2 Live Rex & Hardened SSH Gate (`agent-machine`)
- Rex v1.0.1 (API revision 31) listens solely on `unix:///home/agent/.local/state/rex/run/server.sock` (`0600`) with `--no-fs`.
- `/usr/local/sbin/rex-ssh-gate` pattern-matches `$SSH_ORIGINAL_COMMAND`:
  - `*"__internal dial-stdio"*` → `exec /usr/local/bin/rex --autostart=false -S unix:///home/agent/.local/state/rex/run/server.sock __internal dial-stdio`
  - `*"server status --json"* | *"server start --json"* | *"__internal autostart-status"*` → `server status --json`
  - Verified live: `rex __internal dial-stdio` bridges raw stdin/stdout bytes directly to Rex's HTTP/1.1 + WebSocket Unix socket.
- `rex.lennart.codes:2297` runs `OpenSSH_10.2p1` with an **`ssh-ed25519`** host key, `PubkeyAcceptedAlgorithms` (`ssh-ed25519`, `ecdsa-sha2-nistp256`, `sk-*`), `MaxAuthTries 3`, `MaxSessions 32`, behind HAProxy (`conn_rate(60s) <= 10`, `conn_cur <= 4`).

### 2.3 Real On-Disk Transcript Schemas

| CLI | Session Resolution | Transcript Path & Format | Key Schema Details Observed |
|---|---|---|---|
| **Claude Code** (`claude_code`) | 1. Exact PID: `~/.claude/sessions/<pid>.json` (`sessionId`, `cwd`)<br>2. CWD fallback: `~/.claude/projects/<non-alnum-to-dash>/` newest `*.jsonl` (excluding `agent-*.jsonl`) | Append-only JSONL | `type`: `user`, `assistant`, `system`, `permission-mode`, `mode`, etc. Skip `isSidechain` & `isMeta` (except `isCompactSummary`). `assistant.message.content[]`: `thinking` (skip empty `""`), `text`, `tool_use{id,name,input}`. `user.message.content` (str or array): `text`, `image`, `tool_result{tool_use_id,content,is_error}`. `system.subtype`: `compact_boundary`, `turn_duration`, `informational`. Strip `<system-reminder>` / `<local-command-*>`, parse `<command-name>` + `<command-args>`. |
| **Antigravity CLI** (`antigravity`) | 1. Read-only SQLite query on `~/.gemini/antigravity-cli/conversation_summaries.db` matching `workspace_uris` containing `"file://<cwd>"` with `nesting_depth = 0 AND parent_conversation_id = ''`, ordered by `(status = 'CASCADE_RUN_STATUS_RUNNING') DESC, last_modified_time DESC`<br>2. Fallback: scan recent `brain/*/.system_generated/logs/transcript.jsonl` | `brain/<id>/.system_generated/logs/transcript.jsonl` (compact) + targeted lookup of `transcript_full.jsonl` **only** when `truncated_fields` includes `"content"` or `"thinking"` on `USER_INPUT` / `PLANNER_RESPONSE` | Append-only JSONL, `step_index` 0..N. `USER_INPUT`: extract inner `<USER_REQUEST>...</USER_REQUEST>`, strip `<ADDITIONAL_METADATA>` & `<USER_SETTINGS_CHANGE>`. `PLANNER_RESPONSE`: `thinking`, `content`, `model`, `status` (`DONE`/`RUNNING`/`CANCELED`), `tool_calls[{name,args}]` (values in `args` are JSON-encoded strings — decode cleanly). `GENERIC`: positional tool result for the preceding `PLANNER_RESPONSE.tool_calls[k]` (strip `Created At:`/`Completed At:` header; `status == "ERROR"` or `error` sets `is_error`). `ask_question` without a subsequent `GENERIC` step emits an active `prompt`. `ERROR_MESSAGE` → `error`; `CHECKPOINT` → compaction `note`; `SYSTEM_MESSAGE` → background task result/note. |
| **Pi** (`pi`) | 1. Check `/proc/<pid>/fd` or `/proc/<pid>/cmdline` if `--pid` given<br>2. CWD dir `~/.pi/agent/sessions/--<cwd-no-leading-slash-slashes-as-dashes>--/*.jsonl` (dots preserved, verified against line 1 `session.cwd`), newest mtime | Append-only JSONL | Line 1: `{"type":"session","version":3,"id","timestamp","cwd"}`. `model_change{provider,modelId}`, `thinking_level_change{thinkingLevel}`, `compaction` → compaction `note`. `type == "message"`: skip `role == "system"`; `role == "user"` (`content[]` of `text`, `image`); `role == "assistant"` (`content[]` of `thinking{thinking}`, `text{text}`, `toolCall{id,name,arguments,argumentsError}`, plus `stopReason`: `toolUse`/`stop`/`aborted`/`error` and `errorMessage`); `role == "toolResult"` (`toolCallId`, `toolName`, `content[]` of `text`/`image`, `isError`). |

---

## 3. Normalized NDJSON Protocol (`v1`)

### 3.1 Invocation & Handshake Over Rex
Rhubarb spawns a detached `com.superlogical.terminal.shell` block inside the pane's Rex session with label `rhubarb-chat:<installId>:<paneId>`:

```json
{
  "session_id": "<sid>",
  "flavor": "com.superlogical.terminal.shell",
  "label": "rhubarb-chat:<installId>:<blockId>",
  "options": {
    "cwd": "<pane-cwd>",
    "command": [
      "/bin/sh", "-c",
      "exec \"${REX_SIDECAR:-$HOME/.local/bin/rex-sidecar}\" stream --cwd \"$1\" --pid \"$2\" --agent \"$3\" --wait-ready --max-lifetime 7200",
      "sh", "<pane-cwd>", "<fg-pid-or-0>", "<auto|claude_code|antigravity|pi>"
    ]
  }
}
```

- **`--wait-ready` handshake**: When stdout is a PTY, `rex-sidecar` immediately configures raw/non-echo output (`-echo -onlcr` via `termios`), waits for a single newline (`\r` or `\n`) from Rhubarb after `TerminalStream` completes its initial `Resize` seed (so zero backlog lines are dropped), then streams backlog + live tail.
- **`--max-lifetime 7200`**: Self-terminates after 2 hours as a safety net against orphaned blocks.
- **Line framing**: Pure UTF-8 single-line JSON + `\n`. Because `-onlcr` is set and JSON escapes all control chars (`\u0000`–`\u001f`), no ANSI sequences or `\r` interfere with parsing. Android still ignores any pre-`{` bytes on line 1 defensively.

### 3.2 Event Schema (`v: 1`)
Every line is a JSON object with `v` (integer `1`), `type` (string), `seq` (monotonic u64 per stream), and optional `ts` (RFC 3339 string). Unknown `type` values and unknown fields MUST be ignored by clients.

```jsonl
{"v":1,"type":"hello","seq":1,"agent":"claude_code","session_id":"7db1cf54-...","cwd":"/home/agent/workspace/rhubarb","title":"...","source_path":"..."}
{"v":1,"type":"status","seq":2,"state":"watching","model":"claude-opus-5-5","mode":"default","effort":"high"}
{"v":1,"type":"message","seq":3,"id":"u:8524c345","role":"user","text":"Fix the SSH retry loop","images":0,"ts":"2026-12-11T12:00:00Z"}
{"v":1,"type":"thinking","seq":4,"id":"th:msg_01:0","text":"Inspecting SshTunnel reconnect logic...","ts":"2026-12-11T12:00:01Z"}
{"v":1,"type":"tool_call","seq":5,"id":"toolu_01","name":"Bash","kind":"command","summary":"cargo test","input":{"command":"cargo test"},"ts":"2026-12-11T12:00:02Z"}
{"v":1,"type":"tool_result","seq":6,"id":"tr:toolu_01","call_id":"toolu_01","output":"test result: ok. 14 passed","is_error":false,"truncated":false,"ts":"2026-12-11T12:00:04Z"}
{"v":1,"type":"message","seq":7,"id":"a:msg_02:0","role":"assistant","text":"Fixed the retry loop in `SshTunnel.kt`.","ts":"2026-12-11T12:00:05Z"}
{"v":1,"type":"prompt","seq":8,"id":"pr:58","active":true,"kind":"question","question":"Which SSH backend?","context":[],"options":[{"key":"1","label":"JSch + eddsa"}]}
{"v":1,"type":"backlog_end","seq":9}
```

#### Event Type Reference
| `type` | Fields | Notes |
|---|---|---|
| `hello` | `agent`, `session_id`, `cwd`, `title?`, `source_path?` | Sent once a session is resolved (and again after `reset`). |
| `backlog_end` | *(none)* | Signals initial tail replay is complete; Android immediately renders without a silence timeout. |
| `reset` | `reason` (`session_switched` \| `truncated` \| `rotated`), `session_id?` | Tells client to clear its item list before replayed lines arrive. |
| `message` | `id`, `role` (`user` \| `assistant` \| `command` \| `note` \| `error`), `text`, `images?` | Stable `id` ensures idempotent deduplication across reconnects. Text capped at 16 KiB per message (`truncated: true` if capped). |
| `thinking` | `id`, `text`, `truncated?` | Rendered as a collapsible reasoning block in Chat View. Empty thinking blocks are omitted by adapters. |
| `tool_call` | `id`, `name`, `kind` (`command` \| `read` \| `edit` \| `search` \| `fetch` \| `ask` \| `tool`), `summary`, `input?` | Adapter computes human-readable `summary` and normalized `kind`; Android needs zero agent-specific tool tables. `input` capped at 2 KiB serialized. |
| `tool_result` | `id`, `call_id`, `output`, `is_error`, `truncated?` | Attaches to `tool_call.id`. Output capped at 4 KiB (with head/tail preservation for errors). |
| `prompt` | `id`, `active`, `kind` (`permission` \| `question` \| `auth`), `question?`, `context?`, `options?` | Emitted when a transcript exposes a pending structured prompt (e.g. `agy` `ask_question`); `active: false` clears it once answered. |
| `status` | `state` (`loading` \| `watching` \| `working` \| `idle` \| `blocked` \| `done` \| `error` \| `not_found`), `detail?`, `model?`, `mode?`, `effort?` | Drives Chat View empty/loading banners, working indicator, and footer metadata. |

### 3.3 Extensible Rust `AgentAdapter` Trait (`sidecar/src/adapters/mod.rs`)
```rust
pub trait AgentAdapter: Send + Sync {
    /// Stable identifier ("claude_code", "antigravity", "pi").
    fn id(&self) -> &'static str;
    /// Display name ("Claude Code", "Antigravity", "Pi").
    fn display_name(&self) -> &'static str;
    /// Resolve the active session transcript for (cwd, optional foreground pid).
    fn resolve(&self, ctx: &ResolveContext) -> Result<Option<ResolvedSession>>;
    /// Create a stateful per-session parser that maps raw JSONL lines → normalized v1 events.
    fn create_parser(&self, session: &ResolvedSession) -> Box<dyn TranscriptParser>;
}
```
Adding a new CLI later requires only adding `sidecar/src/adapters/<cli>.rs` implementing `AgentAdapter` + `TranscriptParser` and adding one entry to `ALL_ADAPTERS`.

---

## 4. SSH Transport Design (`app/src/main/java/dev/jwise/rhubarb/ssh/`)

### 4.1 Library Choice: `com.github.mwiede:jsch` + `org.bouncycastle:bcprov-jdk18on` (Latest Stable)
- Actively maintained, mature cryptographic stack: `com.github.mwiede:jsch` (latest stable `2.28.x`, with OpenSSH key format, RFC 8332, Encrypt-then-MAC, strict KEX / Terrapin protection) paired with latest stable **Bouncy Castle** (`bcprov-jdk18on` / `bcpkix-jdk18on`) instead of unmaintained `eddsa`.
- Registers Bouncy Castle-backed `Ed25519` (`ssh-ed25519` host key & client key auth) and `X25519` (`curve25519-sha256` KEX alongside `ecdh-sha2-nistp256/384/521`), ensuring full compatibility with `OpenSSH_10.2p1` at `rex.lennart.codes:2297` on Android API 28+.
- Sets `PreferredAuthentications = "publickey"` exclusively (respects `MaxAuthTries 3`).

### 4.2 Single-Session Multiplexing (`SshTunnel` + `ChannelSocket`)
- One shared `SshTunnel` (holding a single JSch `Session`) per configured SSH host — honors HAProxy limits (`conn_cur <= 4`, `conn_rate(60s) <= 10`) and `MaxSessions 32`.
- Exposes an `OkHttpClient` with a custom `SocketFactory` returning `ChannelSocket` + `ConnectionPool(0, 1, TimeUnit.NANOSECONDS)` (so dead exec channels are never pooled).
- Each WebSocket (`/api/control`, `/api/data` terminal, `/api/data` chat helper, `/api/data` upload/download) opens one `exec` channel running a PATH-safe command containing `rex __internal dial-stdio` (matches `/usr/local/sbin/rex-ssh-gate` and also works on standard SSH hosts).
- `ChannelSocket.OutputStream` explicitly calls `flush()` after each `write(...)`; `setSoTimeout()` is a no-op (liveness relies on OkHttp 30s WebSocket pings + SSH `ServerAliveInterval`).
- Captures `lastFailure()` so `SshHostKeyException` / `SshAuthException` / `SshCommandException` surface directly to the UI and halt automatic retry loops instead of being hidden behind OkHttp's `IOException("exhausted all routes")`.

### 4.3 Key Management & Host-Key Pinning
- **Client keys** (matching `PubkeyAcceptedAlgorithms: ssh-ed25519, ecdsa-sha2-nistp256, sk-*`):
  1. **Generate Ed25519 key** in-app (display/copy OpenSSH `ssh-ed25519 ...` public key; encrypt private key at rest with Android Keystore AES-256-GCM).
  2. **Generate hardware-backed ECDSA P-256 key** in Android Keystore (`KeyGenParameterSpec`, custom JSch `Identity` signing via `SHA256withECDSA` converted from ASN.1 DER to SSH `mpint(r)||mpint(s)`).
  3. **Import OpenSSH PEM private key** (Ed25519 or ECDSA P-256, optional passphrase, encrypted at rest with Android Keystore AES-256-GCM).
- **Host-key pinning**: First connect prompts user with the exact `SHA256:<base64-no-pad>` fingerprint (matching `ssh-keygen -lf`). Stored per `(host, port)`. Subsequent mismatch fails closed with a red warning and halts retries until explicitly accepted.

---

## 5. UnifiedPush (`ntfy`) & Deep-Linking Architecture

### 5.1 Host Watcher (`rex-sidecar watch-ntfy`)
- Connects directly to `unix:///home/agent/.local/state/rex/run/server.sock` using `rex.control.v1` (`hello` → `session.attach_all` with `event_scope: "all"` + `session.list`/`session.attach` to resolve labels).
- Watches:
  - `program_status_changed`:
    - `→ blocked` (`permission` / `question` / `auth`): high priority, immediate (1s coalesce).
    - `working → done`: default priority, debounced (default 3s so rapid multi-step flickers don't spam).
    - `→ error`: high priority, debounced (2s).
  - `desktop_notification` (OSC 9 / OSC 777): default priority, deduplicated within a short window.
- Publishes UnifiedPush JSON payloads over HTTPS `POST` to the configured UnifiedPush endpoint URL (e.g. `https://ntfy.lennart.codes/up...` with optional `Authorization: Bearer <token>` for `auth-default-access: deny-all`, or public `https://ntfy.sh/...` for testing):
  - Payload: `{"v":1,"event":"blocked"|"done"|"error"|"program","host":"...","session_id":"...","block_id":"...","state":"...","kind":"...","app":"...","title":"...","msg":"...","where":"...","ts":"..."}`.

### 5.2 Android UnifiedPush Receiver & Battery Savings
- UnifiedPush-only push pipeline using latest stable `org.unifiedpush.android:connector` (`MessagingReceiver`).
- When a push arrives via the user's UnifiedPush distributor (e.g. the `ntfy` Android app), Rhubarb decodes the JSON payload and posts a native notification (auto-suppressed if that `block_id` is currently open on screen) with `rhubarb://open?host=<host>&session=<sid>&block=<bid>&view=chat` deep-link intent (and Reply action).
- Registers `rhubarb://open` intent filter on `MainActivity` to switch to the target saved host (if needed) and open the exact session/pane directly.
- **Settings → Notifications → UnifiedPush (ntfy)**:
  - Registers/unregisters with the selected UnifiedPush distributor and displays the copyable UnifiedPush endpoint URL for `rex-sidecar watch-ntfy`.
  - **Enabling UnifiedPush automatically stops and disables `WatchService`** (and vice versa), ensuring zero persistent foreground Rex socket while backgrounded.

---

## 6. Phased Delivery Checklist

1. **Phase 0 (This document)**: Repo/transcript discovery + `DESIGN.md` sign-off.
2. **Phase 1 (`sidecar/`)**: `rex-sidecar` Rust binary (`stream` + `AgentAdapter` trait + `claude_code`, `antigravity`, `pi` adapters with anonymized fixture unit tests + `watch-ntfy` daemon + systemd unit).
3. **Phase 2 (`app/` SSH)**: `ssh://` host type, key generation/import (Ed25519 + Keystore P-256), SHA-256 host-key pinning, single-session `dial-stdio` channel multiplexing, verified against `ssh://agent@rex.lennart.codes:2297`.
4. **Phase 3 (`app/` Chat + `ntfy`)**: Replace Kotlin/Perl transcript parsers with NDJSON v1 sidecar consumer, add thinking blocks / normalized tools / `agy` & `pi` agent detection & controls, wire `ntfy` + UnifiedPush + `rhubarb://open` deep-links + `WatchService` mutual exclusion, build `librexterm.so` + debug APK, and verify live with `agy`, `pi`, and Claude Code.
