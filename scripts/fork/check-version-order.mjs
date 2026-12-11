#!/usr/bin/env node
// Guard the invariant every fork release has to preserve: a later fork release
// must have a strictly higher Android versionCode than every earlier fork release
// (and higher than upstream's versionCode in app/build.gradle.kts).

import { git, readGradleVersion, repoRootFromModule } from "./lib.mjs";
import { androidVersionCode, parseForkTag } from "./version-utils.mjs";

const root = repoRootFromModule(import.meta.url);

function parseArgs(argv) {
  let tag = "";
  let allowUntagged = false;
  for (let index = 0; index < argv.length; index += 1) {
    const arg = argv[index];
    if (arg === "--tag") {
      tag = argv[index + 1] ?? "";
      index += 1;
      continue;
    }
    if (arg === "--allow-untagged") {
      allowUntagged = true;
      continue;
    }
    throw new Error(`Unknown argument: ${arg}`);
  }
  if (!tag) tag = process.env.GITHUB_REF_NAME ?? "";
  if (!tag) {
    throw new Error(
      "Usage: node scripts/fork/check-version-order.mjs --tag fork-v<version> [--allow-untagged]",
    );
  }
  return { tag, allowUntagged };
}

function versionCodeOf(parsed) {
  return androidVersionCode(parsed.baseVersion, parsed.buildNumber);
}

const { tag, allowUntagged } = parseArgs(process.argv.slice(2));
const target = parseForkTag(tag);
const targetCode = versionCodeOf(target);

const gradle = readGradleVersion(root);
if (targetCode <= gradle.versionCode) {
  throw new Error(
    `Fork version ${target.version} codes to Android versionCode ${targetCode}, which is not above ` +
      `app/build.gradle.kts versionCode ${gradle.versionCode}.`,
  );
}

const chronology = git(root, [
  "for-each-ref",
  "--sort=creatordate",
  "--format=%(refname:short)",
  "refs/tags/fork-v*",
])
  .split("\n")
  .filter(Boolean);

const position = chronology.findIndex((candidate) => candidate.trim() === tag.trim());
if (position === -1 && !allowUntagged) {
  throw new Error(`Tag ${tag} is not in this checkout; fetch tags before checking its version.`);
}

const earlierRefs = position === -1 ? chronology : chronology.slice(0, position);
const earlier = earlierRefs
  .map((candidate) => {
    try {
      return parseForkTag(candidate);
    } catch {
      return null;
    }
  })
  .filter(Boolean);

const stale = earlier
  .filter((other) => versionCodeOf(other) >= targetCode)
  .sort((a, b) => versionCodeOf(b) - versionCodeOf(a));

if (stale.length > 0) {
  const detail = stale
    .slice(0, 5)
    .map((other) => `${other.version} (${versionCodeOf(other)})`)
    .join(", ");
  throw new Error(
    `Fork version ${target.version} codes to Android versionCode ${targetCode}, which is not above ` +
      `earlier fork releases: ${detail}. Installing over them would be a downgrade.`,
  );
}

process.stdout.write(
  `${target.version}: versionCode ${targetCode}, above gradle (${gradle.versionCode}) and all ${earlier.length} earlier fork builds.\n`,
);
