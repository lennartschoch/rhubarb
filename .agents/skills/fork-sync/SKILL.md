---
name: fork-sync
description: Merge the newest upstream Rhubarb release into the fork, resolve conflicts, verify build/tests, cut a fork release, and report the GitHub release. Use when the daily fork sync schedule runs.
---

# Fork sync

The repository is `lennartschoch/rhubarb`. `upstream` is `Joshua-Wise/rhubarb`; `origin` is this
fork. Read `.fork/README.md` for the versioning, signing, and build-only CI design.

## Run the sync

From the fork checkout (normally `/home/agent/workspace/rhubarb`):

```bash
node scripts/fork/sync-upstream.mjs --push
```

The script fetches `upstream` tags, resolves the newest upstream release, merges it into `main`
with `--no-ff`, verifies fork invariants (`scripts/fork/verify-fork.mjs`), updates
`.fork/state.json`, commits `chore(fork): sync <tag>`, tags `fork-v<base>-fork.<n>`, and pushes
both `main` and the tag. The tag starts `.github/workflows/fork-release.yml`.

Exit codes:

- `0` — synced and pushed, or upstream was already included. Report which.
- `2` — the merge has conflicts. Resolve them as described below, then continue.
- anything else — stop and report the error. Do not push a partial result.

## Resolve a conflict

1. Inspect `git status` and the conflicted files. `main` (`HEAD`) holds the fork changes; the
   incoming side is the upstream release.
2. Keep upstream improvements while preserving all fork features listed in `.fork/README.md`:
   - `sidecar/`, `DESIGN.md`, `.fork/`, `scripts/fork/`, `.agents/skills/fork-sync/`
   - `.github/workflows/` — keep **only** `ci.yml` and `fork-release.yml`. If upstream adds any
     non-building workflows (Play Store publish, moderation, CLA, docs deploy, etc.), delete them
     before committing.
   - `app/build.gradle.kts` — keep upstream's updated `versionCode` and `versionName` on `main`,
     while preserving fork dependencies (`com.github.mwiede:jsch`, `org.bouncycastle:bcprov-jdk18on`,
     `org.bouncycastle:bcpkix-jdk18on`, `org.unifiedpush.android:connector`), `packaging.resources.excludes`,
     `RHUBARB_UPLOAD_KEY_PASSWORD`, and keeping Firebase / Play Services out. If upstream bumps
     `ndkVersion`, also update `NDK_VERSION` in `.github/workflows/ci.yml` and
     `.github/workflows/fork-release.yml` (and rebuild `librexterm.so` if `native/` changed).
   - `build.gradle.kts` — preserve the macOS-only `layout.buildDirectory` guard so Linux/CI builds
     write to the standard `build/` directory.
   - `app/src/main/java/dev/jwise/rhubarb/ssh/` and `ui/SshKeySheet.kt` — SSH `dial-stdio`
     multiplexed transport, Ed25519/P-256 key management, and SHA-256 host-key pinning.
   - `app/src/main/java/dev/jwise/rhubarb/service/UnifiedPushReceiver.kt`, `AndroidManifest.xml`,
     `MainActivity.kt`, `Settings.kt`, `ui/SettingsScreen.kt` — UnifiedPush-only push delivery,
     `rhubarb://open` deep-links, and automatic `WatchService` disable when UnifiedPush is active.
   - `app/src/main/java/dev/jwise/rhubarb/agent/Transcript.kt` — keep the thin NDJSON v1 consumer
     spawning `rex-sidecar stream` (do NOT revert to upstream's inline Perl transcript parser).
   - `app/src/main/java/dev/jwise/rhubarb/rex/{RexControl,TerminalStream,RexUpload,RexDownload,RexHub}.kt` —
     keep `ssh://` routing through `SshTunnel` alongside upstream HTTP/HTTPS changes.
3. Run verification checks before continuing:
   ```bash
   node --test scripts/fork/version-utils.test.mjs scripts/fork/lib.test.mjs
   node scripts/fork/verify-fork.mjs
   cargo test --manifest-path sidecar/Cargo.toml
   ./gradlew testDebugUnitTest
   ```
   If `native/` changed in the upstream release, also verify `scripts/build-native.sh` compiles
   cleanly (and update `ZIG_VERSION` in `.github/workflows/*.yml` if `native/build.zig.zon` bumped
   `minimum_zig_version`).
4. Stage the resolved files, then finish the merge, tag, and push:
   ```bash
   git add -A
   node scripts/fork/sync-upstream.mjs --continue --tag <upstream-tag> --push
   ```

## Verify the release

The tag push starts `.github/workflows/fork-release.yml` (typically 5–15 minutes):

```bash
gh run list --repo lennartschoch/rhubarb --workflow fork-release.yml --limit 3
gh release view fork-v<version> --repo lennartschoch/rhubarb --json isDraft,isPrerelease,assets,url
```

The release remains a draft until both `android` and `sidecar` succeed. If a job fails, inspect the
failed run logs, fix the root cause, and re-run or cut a new `-fork.<n>` tag (never overwrite a
published release).

Report: upstream tag and commit, fork version and tag, release URL, whether it is a prerelease, and
whether any job failed.

## If there is no new upstream release

The script exits `0` with `Upstream <tag> is already part of main; nothing to do.` Report that and
stop. Do not cut a release just to have one.

## Fork-only release

If `main` has fork changes to ship without an upstream merge:

```bash
node scripts/fork/cut-release.mjs --push
```

This tags another `-fork.<n>` build of the current upstream base without creating a version-bump
commit.
