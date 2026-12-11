#!/usr/bin/env node
// Verifies that an upstream sync merge did not silently drop fork features or
// introduce non-building GitHub Actions workflows.

import { existsSync, readdirSync, readFileSync } from "node:fs";
import path from "node:path";
import { pathToFileURL } from "node:url";

import { repoRootFromModule } from "./lib.mjs";

const ALLOWED_WORKFLOWS = new Set(["ci.yml", "fork-release.yml"]);

const REQUIRED_FILES = [
  "sidecar/Cargo.toml",
  "sidecar/src/main.rs",
  "sidecar/src/protocol.rs",
  "sidecar/src/watch_ntfy.rs",
  "app/src/main/java/dev/jwise/rhubarb/ssh/SshEndpoint.kt",
  "app/src/main/java/dev/jwise/rhubarb/ssh/SshCrypto.kt",
  "app/src/main/java/dev/jwise/rhubarb/ssh/SshKeyStore.kt",
  "app/src/main/java/dev/jwise/rhubarb/ssh/SshTunnel.kt",
  "app/src/main/java/dev/jwise/rhubarb/service/UnifiedPushReceiver.kt",
  "app/src/main/java/dev/jwise/rhubarb/ui/SshKeySheet.kt",
];

export function verifyFork(root) {
  const problems = [];

  for (const rel of REQUIRED_FILES) {
    if (!existsSync(path.join(root, rel))) {
      problems.push(`missing required fork file: ${rel}`);
    }
  }

  const gradlePath = path.join(root, "app", "build.gradle.kts");
  if (!existsSync(gradlePath)) {
    problems.push("missing app/build.gradle.kts");
  } else {
    const gradle = readFileSync(gradlePath, "utf8");
    for (const dep of [
      "com.github.mwiede:jsch:",
      "org.bouncycastle:bcprov-jdk18on:",
      "org.unifiedpush.android:connector:",
    ]) {
      if (!gradle.includes(dep)) {
        problems.push(`app/build.gradle.kts is missing fork dependency "${dep}"`);
      }
    }
    for (const forbidden of ["com.google.firebase", "com.google.android.gms"]) {
      if (gradle.includes(forbidden)) {
        problems.push(`app/build.gradle.kts must not depend on "${forbidden}"`);
      }
    }
  }

  const transcriptPath = path.join(
    root,
    "app",
    "src",
    "main",
    "java",
    "dev",
    "jwise",
    "rhubarb",
    "agent",
    "Transcript.kt",
  );
  if (!existsSync(transcriptPath)) {
    problems.push("missing Transcript.kt");
  } else {
    const transcript = readFileSync(transcriptPath, "utf8");
    if (!transcript.includes("rex-sidecar")) {
      problems.push(
        "Transcript.kt no longer invokes rex-sidecar (was it overwritten by upstream's inline parser?)",
      );
    }
  }

  const workflowsDir = path.join(root, ".github", "workflows");
  if (!existsSync(workflowsDir)) {
    problems.push("missing .github/workflows/");
  } else {
    const files = readdirSync(workflowsDir).filter((name) => !name.startsWith("."));
    for (const name of files) {
      if (!ALLOWED_WORKFLOWS.has(name)) {
        problems.push(
          `.github/workflows/${name}: unexpected workflow (only build workflows ${[...ALLOWED_WORKFLOWS].join(", ")} are kept on the fork)`,
        );
      }
    }
    for (const expected of ALLOWED_WORKFLOWS) {
      if (!files.includes(expected)) {
        problems.push(`missing build workflow .github/workflows/${expected}`);
      }
    }
  }

  if (problems.length > 0) {
    throw new Error(
      `Fork verification failed:\n- ${problems.join("\n- ")}\n` +
        "Review .fork/README.md and restore the fork changes before continuing.",
    );
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  verifyFork(repoRootFromModule(import.meta.url));
  process.stdout.write("Fork invariants verified.\n");
}
