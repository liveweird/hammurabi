import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import path from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

// The temporary directory below must not have "gradle" in its name: the script demands --no-daemon of any command that has.
const SCRIPT = path.join(path.dirname(fileURLToPath(import.meta.url)), "gradle-retry.sh");

const RATE_LIMITED = "> Could not GET 'https://repo.maven.apache.org/x.pom'. Received status code 429 from server: Too Many Requests";
const WRAPPER_RATE_LIMITED = "java.io.IOException: Server returned HTTP response code: 429 for URL: https://services.gradle.org/x.zip";
const MISSING = "> Could not find io.ktor:ktor-version-catalog:3.6.2.";
const COMPILE_ERROR = "> Compilation error. See log for more details";

/**
 * Runs the script over a fake command that prints outputs[i] and fails on attempt i, then succeeds. `sleep` is a stub on the PATH that
 * only records its argument, so the real default pauses are asserted without waiting.
 */
function run(outputs, env = {}) {
  const dir = mkdtempSync(path.join(tmpdir(), "retry-test-"));
  try {
    const metadata = path.join(dir, "home/caches/modules-2/metadata-2.107");
    mkdirSync(metadata, { recursive: true });
    outputs.forEach((text, i) => writeFileSync(path.join(dir, `out-${i + 1}`), text));
    const command = path.join(dir, "fake-build");
    writeFileSync(
      command,
      `#!/usr/bin/env bash\necho x >> "${dir}/calls"\nn=$(wc -l < "${dir}/calls" | tr -d ' ')\n` +
        `if [ -f "${dir}/out-$n" ]; then cat "${dir}/out-$n"; exit 7; fi\necho done\n`,
    );
    const sleep = path.join(dir, "sleep");
    writeFileSync(sleep, `#!/usr/bin/env bash\necho "$1" >> "${dir}/sleeps"\n`);
    chmodSync(command, 0o755);
    chmodSync(sleep, 0o755);
    const inherited = Object.fromEntries(Object.entries(process.env).filter(([key]) => !key.startsWith("GRADLE_")));
    const result = spawnSync("bash", [SCRIPT, command], {
      encoding: "utf8",
      env: { ...inherited, GRADLE_USER_HOME: path.join(dir, "home"), PATH: `${dir}:${process.env.PATH}`, ...env },
    });
    const lines = (name) => (existsSync(path.join(dir, name)) ? readFileSync(path.join(dir, name), "utf8").trim().split("\n") : []);
    return { code: result.status, calls: lines("calls").length, pauses: lines("sleeps").map(Number), stderr: result.stderr, metadataKept: existsSync(metadata) };
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

const times = (n, text) => Array.from({ length: n }, () => text);

test("a rate limit is waited out with long, growing pauses and five attempts", () => {
  const { code, calls, pauses, stderr, metadataKept } = run(times(4, RATE_LIMITED));
  assert.deepEqual({ code, calls, pauses, metadataKept }, { code: 0, calls: 5, pauses: [60, 120, 240, 240], metadataKept: false });
  assert.match(stderr, /attempt 1 of 5 failed on a rate limit \(HTTP 429\); retrying in 60s/);
});

test("a rate limit that never lifts fails with the command's own exit code", () => {
  const { code, calls, pauses } = run(times(9, RATE_LIMITED));
  assert.deepEqual({ code, calls, pauses }, { code: 7, calls: 5, pauses: [60, 120, 240, 240] });
});

test("the wrapper's rate-limited distribution download counts as one", () => {
  assert.deepEqual(run([WRAPPER_RATE_LIMITED]).pauses, [60]);
});

test("any other transient miss keeps three attempts and short pauses", () => {
  const { code, calls, pauses, stderr } = run(times(9, MISSING));
  assert.deepEqual({ code, calls, pauses }, { code: 7, calls: 3, pauses: [15, 30] });
  assert.match(stderr, /attempt 1 of 3 failed on a transient dependency-resolution error/);
});

test("a transient miss after the third attempt is final even when rate limits came before it", () => {
  const { code, calls, pauses } = run([...times(3, RATE_LIMITED), MISSING]);
  assert.deepEqual({ code, calls, pauses }, { code: 7, calls: 4, pauses: [60, 120, 240] });
});

test("a real failure is final on the first attempt", () => {
  for (const output of [COMPILE_ERROR, `${RATE_LIMITED}\nDependency verification failed for configuration ':x'`]) {
    const { code, calls, pauses, metadataKept } = run([output]);
    assert.deepEqual({ code, calls, pauses, metadataKept }, { code: 7, calls: 1, pauses: [], metadataKept: true }, output);
  }
});

test("the attempts and the pause of a rate limit can be set", () => {
  const { calls, pauses } = run(times(9, RATE_LIMITED), {
    GRADLE_RETRY_RATE_LIMIT_ATTEMPTS: "2",
    GRADLE_RETRY_RATE_LIMIT_PAUSE_SECONDS: "5",
  });
  assert.deepEqual({ calls, pauses }, { calls: 2, pauses: [5] });
});
