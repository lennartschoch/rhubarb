import { execFileSync, spawnSync } from "node:child_process";
import { existsSync, readFileSync, writeFileSync } from "node:fs";
import path from "node:path";

import { androidVersionCode, parseForkTag, parseForkVersion } from "./version-utils.mjs";

export function repoRootFromModule(moduleUrl) {
  return path.resolve(path.dirname(new URL(moduleUrl).pathname), "..", "..");
}

export function run(command, args, options = {}) {
  return execFileSync(command, args, {
    stdio: "inherit",
    ...options,
  });
}

export function capture(command, args, options = {}) {
  return execFileSync(command, args, {
    encoding: "utf8",
    stdio: ["ignore", "pipe", "pipe"],
    ...options,
  }).trim();
}

export function git(root, args, options = {}) {
  return capture("git", args, { cwd: root, ...options });
}

export function readJson(filePath) {
  return JSON.parse(readFileSync(filePath, "utf8"));
}

export function writeJson(filePath, value) {
  writeFileSync(filePath, `${JSON.stringify(value, null, 2)}\n`);
}

export function readState(root) {
  const filePath = path.join(root, ".fork", "state.json");
  if (!existsSync(filePath)) return { upstreamTag: "", upstreamCommit: "" };
  return readJson(filePath);
}

export function writeState(root, state) {
  writeJson(path.join(root, ".fork", "state.json"), state);
}

export function readGradleVersion(root) {
  const gradlePath = path.join(root, "app", "build.gradle.kts");
  const text = readFileSync(gradlePath, "utf8");
  const nameMatch = text.match(/^\s*versionName\s*=\s*"([^"]+)"/m);
  const codeMatch = text.match(/^\s*versionCode\s*=\s*(\d+)/m);
  if (!nameMatch) {
    throw new Error(`${gradlePath}: could not find versionName = "..."`);
  }
  if (!codeMatch) {
    throw new Error(`${gradlePath}: could not find versionCode = <number>`);
  }
  return {
    versionName: nameMatch[1],
    versionCode: Number.parseInt(codeMatch[1], 10),
  };
}

export function readRootVersion(root) {
  return readGradleVersion(root).versionName;
}

/**
 * Stamps the fork version into build inputs at CI build time (never committed to main):
 *   - app/build.gradle.kts (`versionCode` and `versionName`)
 *   - sidecar/Cargo.toml (`[package] version`)
 *   - sidecar/Cargo.lock (`rex-sidecar` package version, if present)
 */
export function applyVersion(root, version) {
  const { baseVersion, buildNumber } = parseForkVersion(version);
  const versionCode = androidVersionCode(baseVersion, buildNumber);

  const gradlePath = path.join(root, "app", "build.gradle.kts");
  const gradleText = readFileSync(gradlePath, "utf8");
  let patchedGradle = gradleText.replace(
    /^(\s*versionCode\s*=\s*)\d+/m,
    `$1${versionCode}`,
  );
  if (patchedGradle === gradleText && !new RegExp(`^\\s*versionCode\\s*=\\s*${versionCode}$`, "m").test(gradleText)) {
    throw new Error(`${gradlePath}: could not update versionCode`);
  }
  const beforeName = patchedGradle;
  patchedGradle = patchedGradle.replace(
    /^(\s*versionName\s*=\s*)"[^"]+"/m,
    `$1"${version}"`,
  );
  if (patchedGradle === beforeName && !new RegExp(`^\\s*versionName\\s*=\\s*"${version.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}"$`, "m").test(beforeName)) {
    throw new Error(`${gradlePath}: could not update versionName`);
  }
  writeFileSync(gradlePath, patchedGradle);

  const cargoTomlPath = path.join(root, "sidecar", "Cargo.toml");
  if (existsSync(cargoTomlPath)) {
    const cargoText = readFileSync(cargoTomlPath, "utf8");
    const patchedCargo = cargoText.replace(
      /(\[package\][\s\S]*?^version\s*=\s*)"[^"]+"/m,
      `$1"${version}"`,
    );
    if (patchedCargo === cargoText && !cargoText.includes(`version = "${version}"`)) {
      throw new Error(`${cargoTomlPath}: could not update [package] version`);
    }
    writeFileSync(cargoTomlPath, patchedCargo);
  }

  const cargoLockPath = path.join(root, "sidecar", "Cargo.lock");
  if (existsSync(cargoLockPath)) {
    const lockText = readFileSync(cargoLockPath, "utf8");
    const patchedLock = lockText.replace(
      /(\[\[package\]\]\s*\nname = "rex-sidecar"\s*\nversion = )"[^"]+"/m,
      `$1"${version}"`,
    );
    if (patchedLock !== lockText) {
      writeFileSync(cargoLockPath, patchedLock);
    }
  }

  return { version, baseVersion, buildNumber, versionCode };
}

export function assertCleanWorktree(root, { allowStaged = false } = {}) {
  const status = git(root, ["status", "--porcelain"]);
  if (status.length === 0) return;

  const lines = status.split("\n");
  const disallowed = allowStaged ? lines.filter((line) => !/^[MADRC] /.test(line)) : lines;
  if (disallowed.length > 0) {
    throw new Error(
      `Working tree is not clean:\n${disallowed.join("\n")}\nCommit or stash these changes first.`,
    );
  }
}

export function currentBranch(root) {
  return git(root, ["branch", "--show-current"]);
}

export function hasUnmergedPaths(root) {
  return git(root, ["diff", "--name-only", "--diff-filter=U"]).length > 0;
}

export function mergeHeadExists(root) {
  const result = spawnSync("git", ["rev-parse", "--verify", "--quiet", "MERGE_HEAD"], {
    cwd: root,
    encoding: "utf8",
    stdio: ["ignore", "pipe", "ignore"],
  });
  return result.status === 0 && result.stdout.trim().length > 0;
}

export function tagExists(root, tag) {
  const result = spawnSync("git", ["rev-parse", "--verify", "--quiet", `refs/tags/${tag}`], {
    cwd: root,
    encoding: "utf8",
    stdio: ["ignore", "pipe", "ignore"],
  });
  return result.status === 0;
}

export function listForkTags(root) {
  const output = git(root, ["tag", "--list", "fork-v*"]);
  return output.length === 0 ? [] : output.split("\n").filter(Boolean);
}

/**
 * Next fork build number. Counts every `fork-v*-fork.N` tag across all upstream
 * bases so Android versionCode stays strictly monotonic across prereleases and
 * subsequent stable releases of the same base.
 */
export function nextForkNumber(root) {
  let highest = 0;
  for (const tag of listForkTags(root)) {
    try {
      highest = Math.max(highest, parseForkTag(tag).buildNumber);
    } catch {
      // Ignore malformed tags that happen to share the prefix.
    }
  }
  return highest + 1;
}

export function commitAll(root, message) {
  run("git", ["add", "-A"], { cwd: root });
  if (!git(root, ["status", "--porcelain"])) return false;
  run("git", ["commit", "--no-verify", "-m", message], { cwd: root });
  return true;
}

export function tagRelease(root, version, message) {
  const tag = `fork-v${version}`;
  run("git", ["tag", "-a", tag, "-m", message], { cwd: root });
  return tag;
}
