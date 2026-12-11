import assert from "node:assert/strict";
import test from "node:test";
import {
  androidVersionCode,
  formatForkTag,
  formatForkVersion,
  isForkVersion,
  isStableUpstreamTag,
  isUpstreamReleaseTag,
  parseForkTag,
  parseForkVersion,
  stripForkSuffix,
} from "./version-utils.mjs";

test("formats a fork version from a stable upstream base", () => {
  assert.equal(formatForkVersion("0.21.0", 1), "0.21.0-fork.1");
});

test("formats a fork version from a beta upstream base", () => {
  assert.equal(formatForkVersion("0.22.0-beta.1", 7), "0.22.0-beta.1-fork.7");
});

test("parses fork versions", () => {
  assert.deepEqual(parseForkVersion("0.22.0-beta.1-fork.7"), {
    version: "0.22.0-beta.1-fork.7",
    baseVersion: "0.22.0-beta.1",
    buildNumber: 7,
  });
});

test("rejects an upstream version as a fork version", () => {
  assert.throws(() => parseForkVersion("0.22.0-beta.1"), /Unsupported fork version/);
  assert.equal(isForkVersion("0.22.0-beta.1"), false);
});

test("round-trips fork tags", () => {
  assert.equal(formatForkTag("0.22.0-beta.1-fork.2"), "fork-v0.22.0-beta.1-fork.2");
  assert.deepEqual(parseForkTag("refs/tags/fork-v0.22.0-beta.1-fork.2"), {
    version: "0.22.0-beta.1-fork.2",
    baseVersion: "0.22.0-beta.1",
    buildNumber: 2,
  });
});

test("accepts stable and prerelease upstream tags only", () => {
  assert.equal(isUpstreamReleaseTag("v0.21.0"), true);
  assert.equal(isUpstreamReleaseTag("v0.22.0-beta.1"), true);
  assert.equal(isUpstreamReleaseTag("v0.22.0-rc.1"), true);
  assert.equal(isUpstreamReleaseTag("v0.22.0-beta.1-fork.1"), false);
  assert.equal(isUpstreamReleaseTag("fork-v0.21.0-fork.1"), false);
});

test("only stable upstream tags are stable", () => {
  assert.equal(isStableUpstreamTag("v0.21.0"), true);
  assert.equal(isStableUpstreamTag("v0.22.0-beta.1"), false);
  assert.equal(isStableUpstreamTag("fork-v0.21.0-fork.1"), false);
});

test("strips a fork suffix", () => {
  assert.equal(stripForkSuffix("0.21.0-fork.9"), "0.21.0");
  assert.equal(stripForkSuffix("0.21.0"), "0.21.0");
});

test("derives strictly increasing Android versionCodes across beta, stable, minor, and major releases", () => {
  const c1 = androidVersionCode("0.21.0-fork.1");
  const c2 = androidVersionCode("0.21.0-fork.2");
  const c3 = androidVersionCode("0.22.0-beta.1-fork.3");
  const c4 = androidVersionCode("0.22.0-fork.4");
  const c5 = androidVersionCode("1.0.0-fork.5");

  assert.equal(c1, 21_000_001);
  assert.equal(c2, 21_000_002);
  assert.equal(c3, 22_000_003);
  assert.equal(c4, 22_000_004);
  assert.equal(c5, 1_000_000_005);
  assert.ok(c1 > 55 && c1 < c2 && c2 < c3 && c3 < c4 && c4 < c5);
});
