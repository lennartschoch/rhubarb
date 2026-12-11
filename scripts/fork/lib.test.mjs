import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import path from "node:path";
import test from "node:test";

import { applyVersion, nextForkNumber, readGradleVersion } from "./lib.mjs";

function gitRepo(tags) {
  const root = mkdtempSync(path.join(tmpdir(), "rhubarb-fork-lib-"));
  const git = (...args) => execFileSync("git", args, { cwd: root, stdio: "ignore" });
  git("init", "-b", "main");
  git("config", "user.email", "test@example.com");
  git("config", "user.name", "Fork test");
  writeFileSync(path.join(root, "file.txt"), "fixture\n");
  git("add", "file.txt");
  git("commit", "-m", "fixture");
  for (const tag of tags) git("tag", tag);
  return root;
}

test("next fork number counts builds across every upstream base", () => {
  const root = gitRepo([
    "fork-v0.21.0-fork.1",
    "fork-v0.22.0-beta.1-fork.3",
    "fork-v0.22.0-fork.2",
    "v0.22.0",
    "backup-fork-v0.21.0-fork.9",
  ]);
  try {
    assert.equal(nextForkNumber(root), 4);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("next fork number starts at one with no fork tags", () => {
  const root = gitRepo(["v0.21.0"]);
  try {
    assert.equal(nextForkNumber(root), 1);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("next fork number ignores malformed fork tags", () => {
  const root = gitRepo(["fork-v0.21.0-fork.7", "fork-v-nonsense", "fork-v0.22.0-fork.x"]);
  try {
    assert.equal(nextForkNumber(root), 8);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("applyVersion updates app/build.gradle.kts, sidecar/Cargo.toml, and sidecar/Cargo.lock", () => {
  const root = mkdtempSync(path.join(tmpdir(), "rhubarb-apply-ver-"));
  try {
    mkdirSync(path.join(root, "app"), { recursive: true });
    mkdirSync(path.join(root, "sidecar"), { recursive: true });
    writeFileSync(
      path.join(root, "app", "build.gradle.kts"),
      [
        "android {",
        "    defaultConfig {",
        "        versionCode = 55",
        '        versionName = "0.21.0"',
        "    }",
        "}",
        "",
      ].join("\n"),
    );
    writeFileSync(
      path.join(root, "sidecar", "Cargo.toml"),
      [
        "[package]",
        'name = "rex-sidecar"',
        'version = "0.1.0"',
        'edition = "2024"',
        "",
      ].join("\n"),
    );
    writeFileSync(
      path.join(root, "sidecar", "Cargo.lock"),
      [
        "[[package]]",
        'name = "anyhow"',
        'version = "1.0.105"',
        "",
        "[[package]]",
        'name = "rex-sidecar"',
        'version = "0.1.0"',
        "",
      ].join("\n"),
    );

    const applied = applyVersion(root, "0.21.0-fork.3");
    assert.equal(applied.versionCode, 21_000_003);
    assert.deepEqual(readGradleVersion(root), {
      versionName: "0.21.0-fork.3",
      versionCode: 21_000_003,
    });
    assert.match(readFileSync(path.join(root, "sidecar", "Cargo.toml"), "utf8"), /version = "0\.21\.0-fork\.3"/);
    const lock = readFileSync(path.join(root, "sidecar", "Cargo.lock"), "utf8");
    assert.match(lock, /name = "anyhow"\nversion = "1\.0\.105"/);
    assert.match(lock, /name = "rex-sidecar"\nversion = "0\.21\.0-fork\.3"/);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});
