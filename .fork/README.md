# Rhubarb fork

This is `lennartschoch/rhubarb`, a fork of [`Joshua-Wise/rhubarb`](https://github.com/Joshua-Wise/rhubarb)
tailored for driving coding agents (`agy` / Antigravity CLI, `pi`, and Claude Code) on the go over a
hardened SSH Rex gate, with a Rust host sidecar (`rex-sidecar`) and UnifiedPush-only alerts.

Upstream `Joshua-Wise/rhubarb` is the `upstream` remote. This fork is `origin`.

## Branches and tags

- `main` is the fork branch. Upstream releases (`vX.Y.Z` and optional prereleases) are merged into
  `main` with `--no-ff`. Never rebase or force-push `main`; the history is append-only so fork
  commits stay reachable.
- `main` keeps upstream's `versionCode` and `versionName` in `app/build.gradle.kts` (currently `55`
  / `0.21.0`). Fork versions live only in tags, never in version-bump commits, which avoids
  version-line merge conflicts on every upstream sync.
- Fork releases are tagged `fork-v<base>-fork.<n>`, where `<n>` is a **single global monotonic
  counter** across all upstream bases (`nextForkNumber()` in `scripts/fork/lib.mjs`).
- Android `versionCode` is derived from the base version and the global counter:

  ```text
  (major * 100_000 + minor * 100 + patch) * 10_000 + n
  ```

  For example, `0.21.0-fork.1` codes to `210000001` (well above upstream's `55`), `0.22.0-beta.1-fork.2`
  codes to `220000002`, and `0.22.0-fork.3` codes to `220000003`. Because `<n>` keeps rising across
  bases, a stable release after a beta never codes lower and Android never rejects the update as a
  downgrade.
- The `fork-v` tag prefix avoids colliding with upstream `v*` tags.

## Cutting a release

```bash
# Merge the newest upstream release into main and tag a fork build.
node scripts/fork/sync-upstream.mjs --push

# Tag another build of the current upstream base (fork-only changes or rebuild).
node scripts/fork/cut-release.mjs --push
```

`sync-upstream.mjs` merges the newest upstream release, updates `.fork/state.json`, checks fork
invariants via `scripts/fork/verify-fork.mjs`, commits `chore(fork): sync <tag>`, tags
`fork-v<base>-fork.<n>`, and pushes both `main` and the tag. Pass `--no-release` to merge without
tagging.

Neither command commits a fork version bump to `main`. Pushing a `fork-v*` tag triggers
`.github/workflows/fork-release.yml`, which runs `node scripts/fork/apply-version.mjs --version "$FORK_VERSION"`
before building the APK and `rex-sidecar` binary.

## CI workflows (build-only)

Only build workflows are kept in `.github/workflows/`:

| Workflow | Trigger | What it builds |
| --- | --- | --- |
| `ci.yml` | `push` (`main`), `pull_request` | Fork script tests + invariants, `rex-sidecar` (`cargo test` + release build), Ghostty `librexterm.so` + Android unit tests + debug APK |
| `fork-release.yml` | `push` (`fork-v*`), `workflow_dispatch` | Draft GitHub Release with `rhubarb-fork-<version>-android.apk` (+ `.sha256` + `latest-android.json`) and `rex-sidecar-<version>-linux-x86_64.tar.gz` (+ `.sha256`) |

`scripts/fork/verify-fork.mjs` enforces that no non-building upstream workflows sneak into
`.github/workflows/` during a sync merge.

### Release workflow outputs

| Job | Output |
| --- | --- |
| `android` | `rhubarb-fork-<version>-android.apk`, `.sha256`, and `latest-android.json` |
| `sidecar` | `rex-sidecar-<version>-linux-x86_64.tar.gz` (`rex-sidecar` + `rex-sidecar-ntfy.service` + `install.sh`) and `.sha256` |

The release is created as a draft and only published in `finalize` when both `android` and
`sidecar` succeed.

### Installing `rex-sidecar` from a release

```bash
curl -LO https://github.com/lennartschoch/rhubarb/releases/download/fork-v<version>/rex-sidecar-<version>-linux-x86_64.tar.gz
tar xzf rex-sidecar-<version>-linux-x86_64.tar.gz
./install.sh
```

## Android release signing

Configure these repository secrets (same naming convention as `lennartschoch/openbot`) so every
sideloaded fork APK shares one stable signing key and upgrades in place:

| Secret | Use |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | Base64-encoded `.jks` / `.keystore` file |
| `ANDROID_KEYSTORE_PASSWORD` | Keystore password |
| `ANDROID_KEY_ALIAS` | Key alias inside the keystore |
| `ANDROID_KEY_PASSWORD` | Key password |

All four secrets are required by `.github/workflows/fork-release.yml` (the Android release job fails
closed if any secret is missing so an ephemeral debug-signed APK is never shipped). The matching
public certificate is checked in at `.fork/rhubarb-fork-android.crt`.

## Daily sync on the agent machine

Run the `fork-sync` skill on a daily schedule (same pattern as `lennartschoch/paseo` and
`lennartschoch/openbot`):

```bash
paseo schedule create \
  --name "Rhubarb fork sync" \
  --every 24h \
  --cwd /home/agent/workspace/rhubarb \
  "Run the fork-sync skill in /home/agent/workspace/rhubarb. Merge the newest upstream Rhubarb release into fork main, resolve conflicts, run the checks, cut a fork release, and report the release URL. If there is no new upstream release, say so and stop."
```

`sync-upstream.mjs` refuses to run on a dirty working tree or non-`main` branch.

## Fork-only files & patches to protect

| Path | Purpose |
| --- | --- |
| `sidecar/` | Rust `rex-sidecar` binary (`stream` NDJSON v1 + `watch-ntfy` UnifiedPush daemon) and systemd unit |
| `DESIGN.md` | Shared NDJSON v1 protocol, SSH gate, and UnifiedPush design spec |
| `.fork/`, `scripts/fork/`, `.agents/skills/fork-sync/` | Fork state, versioning, sync/release tooling, and sync skill |
| `.github/workflows/ci.yml`, `.github/workflows/fork-release.yml` | Build-only CI and fork release pipelines (drop any non-build workflows upstream adds) |
| `app/src/main/java/dev/jwise/rhubarb/ssh/`, `ui/SshKeySheet.kt` | `ssh://` `dial-stdio` multiplexed transport, Ed25519/P-256 keys, SHA-256 host-key pinning |
| `app/src/main/java/dev/jwise/rhubarb/service/UnifiedPushReceiver.kt` | UnifiedPush-only receiver (`rhubarb://open` deep-links, disables `WatchService`) |
| `app/src/main/java/dev/jwise/rhubarb/agent/Transcript.kt` | Thin NDJSON v1 consumer spawning `rex-sidecar stream` (do not revert to upstream Perl parser) |
| `app/src/main/java/dev/jwise/rhubarb/rex/{RexControl,TerminalStream,RexUpload,RexDownload,RexHub,DemoServer}.kt` | SSH tunnel routing for control/data/upload/download channels |
| `app/build.gradle.kts`, `build.gradle.kts`, `app/proguard-rules.pro` | `mwiede:jsch`, Bouncy Castle, UnifiedPush connector, `RHUBARB_UPLOAD_KEY_PASSWORD`, NDK `29.0.14206865`, Linux build dir support |
| `app/src/main/AndroidManifest.xml`, `MainActivity.kt`, `RexApp.kt`, `Settings.kt`, `service/Notifier.kt`, `agent/AgentProfiles.kt`, `ui/{ChatView,HomeScreen,NewSheet,ServerScreen,SettingsScreen,TerminalScreen,Theme}.kt` | `rhubarb://open` deep-link, UnifiedPush settings/WatchService gate, SSH UI & host-key prompts, `agy`/`pi`/`claude` presets |
