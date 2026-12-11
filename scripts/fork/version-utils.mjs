const baseVersionPattern = /^\d+\.\d+\.\d+(?:-[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?$/;
const forkVersionPattern =
  /^(?<base>\d+\.\d+\.\d+(?:-[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?)-fork\.(?<build>\d+)$/;

const stableTagPattern = /^v\d+\.\d+\.\d+$/;
const upstreamReleaseTagPattern = /^v\d+\.\d+\.\d+(?:-(?:alpha|beta|rc)\.\d+)?$/;
const forkTagPattern = /^fork-v(?<version>\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?-fork\.\d+)$/;

export const FORK_BUILD_SLOTS = 10_000;
export const MAX_FORK_BUILD = 9_999;
export const MAX_ANDROID_VERSION_CODE = 2_100_000_000;

export function isBaseVersion(value) {
  return typeof value === "string" && baseVersionPattern.test(value) && !value.includes("-fork.");
}

export function formatForkVersion(baseVersion, buildNumber) {
  if (!isBaseVersion(baseVersion)) {
    throw new Error(
      `Unsupported base version "${baseVersion}". Expected semver like 0.21.0 or 0.22.0-beta.1.`,
    );
  }
  if (!Number.isInteger(buildNumber) || buildNumber < 1 || buildNumber > MAX_FORK_BUILD) {
    throw new Error(`Invalid fork build number: ${buildNumber} (must be 1..${MAX_FORK_BUILD})`);
  }
  return `${baseVersion}-fork.${buildNumber}`;
}

export function parseForkVersion(value) {
  const match = typeof value === "string" ? value.match(forkVersionPattern) : null;
  if (!match?.groups) {
    throw new Error(`Unsupported fork version "${value}". Expected <base>-fork.<build>.`);
  }
  const buildNumber = Number.parseInt(match.groups.build, 10);
  if (!Number.isSafeInteger(buildNumber) || buildNumber < 1 || buildNumber > MAX_FORK_BUILD) {
    throw new Error(`Invalid fork build number in "${value}".`);
  }
  return {
    version: value,
    baseVersion: match.groups.base,
    buildNumber,
  };
}

export function isForkVersion(value) {
  return typeof value === "string" && forkVersionPattern.test(value);
}

export function formatForkTag(version) {
  parseForkVersion(version);
  return `fork-v${version}`;
}

export function parseForkTag(tag) {
  const normalized = typeof tag === "string" ? tag.trim().replace(/^refs\/tags\//, "") : "";
  const match = normalized.match(forkTagPattern);
  if (!match?.groups) {
    throw new Error(`Unsupported fork tag "${tag}". Expected fork-v<base>-fork.<build>.`);
  }
  return parseForkVersion(match.groups.version);
}

export function isUpstreamReleaseTag(tag) {
  return typeof tag === "string" && upstreamReleaseTagPattern.test(tag.trim());
}

export function isStableUpstreamTag(tag) {
  return typeof tag === "string" && stableTagPattern.test(tag.trim());
}

export function stripForkSuffix(version) {
  return isForkVersion(version) ? parseForkVersion(version).baseVersion : version;
}

/**
 * Derives a strictly monotonic Android versionCode for a fork build:
 *
 *   (major * 100_000 + minor * 100 + patch) * 10_000 + buildNumber
 *
 * Examples:
 *   0.21.0-fork.1        ->   21_000_001
 *   0.22.0-beta.1-fork.2 ->   22_000_002
 *   0.22.0-fork.3        ->   22_000_003
 *   1.0.0-fork.4         -> 1_000_000_004
 *
 * Prerelease suffixes (`-beta.N`) are intentionally omitted from the base so the
 * global monotonic `buildNumber` orders betas and subsequent stable releases
 * without risking an Android downgrade rejection.
 */
export function androidVersionCode(versionOrBase, explicitBuildNumber) {
  let baseVersion;
  let buildNumber;
  if (explicitBuildNumber === undefined) {
    const parsed = parseForkVersion(versionOrBase);
    baseVersion = parsed.baseVersion;
    buildNumber = parsed.buildNumber;
  } else {
    baseVersion = stripForkSuffix(versionOrBase);
    buildNumber = explicitBuildNumber;
  }

  const parts = baseVersion
    .split("-")[0]
    .split(".")
    .map((part) => Number.parseInt(part, 10));
  if (parts.length !== 3 || !parts.every((part) => Number.isSafeInteger(part) && part >= 0)) {
    throw new Error(`Cannot derive Android versionCode from "${versionOrBase}".`);
  }
  const [major, minor, patch] = parts;
  if (minor > 999 || patch > 99) {
    throw new Error(
      `Cannot make a collision-free Android versionCode from "${versionOrBase}" (minor <= 999, patch <= 99).`,
    );
  }
  if (!Number.isSafeInteger(buildNumber) || buildNumber < 1 || buildNumber > MAX_FORK_BUILD) {
    throw new Error(`Fork build number must be between 1 and ${MAX_FORK_BUILD}.`);
  }

  const code = (major * 100_000 + minor * 100 + patch) * FORK_BUILD_SLOTS + buildNumber;
  if (!Number.isSafeInteger(code) || code <= 0 || code > MAX_ANDROID_VERSION_CODE) {
    throw new Error(`Derived Android versionCode is out of range: ${code}.`);
  }
  return code;
}
