// Drift guard for the toolchain pins that no Dependabot ecosystem moves together (node built-ins only;
// see .claude/docs/dependencies.md "CI toolchain pins and scans"):
//   node: mise.toml == .nvmrc == every `FROM node:<v>-…` in the Dockerfile == every `image: node:<v>-…` in docker-compose.yaml (the e2e fake Toadie, same digest too) and in e2e/compose.sso.yaml (the stub IdP)
//   java: mise.toml (temurin-<v>+…) == every `java-version:` in ci.yml == every `eclipse-temurin:<v>_…` in the Dockerfile,
//         the Docker tag including mise's respin (temurin-21.0.12+101 → 21.0.12.1)
// Run from anywhere: node scripts/check-toolchain-pins.mjs — exits 1 with one line per mismatch.
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const read = (f) => readFileSync(join(root, f), "utf8");
const all = (text, re) => [...text.matchAll(re)].map((m) => m[1]);

const mise = read("mise.toml");
const dockerfile = read("Dockerfile");
const compose = read("docker-compose.yaml");
// The SSO e2e overlay's stub identity provider runs the same node image as the fake Toadie (compose.sso.yaml).
const ssoOverlay = read("e2e/compose.sso.yaml");
const ci = read(".github/workflows/ci.yml");

const misePin = (tool) => mise.match(new RegExp(`^${tool}\\s*=\\s*"([^"]+)"`, "m"))?.[1];
const problems = [];
const expect = (label, want, wantFrom, got) => {
  if (got.length === 0) problems.push(`${label}: no pin found (expected ${want} from ${wantFrom})`);
  for (const g of got) if (g !== want) problems.push(`${label}: found ${g}, expected ${want} (${wantFrom})`);
};

const node = misePin("node");
const javaRaw = misePin("java"); // temurin-21.0.12+101.0.LTS
const javaMatch = javaRaw?.match(/^temurin-(\d+\.\d+\.\d+)\+(\d+)/);
// Adoptium's semver folds a respin into the build number: 21.0.12.1+1 is 21.0.12+101 (respin × 100 + build).
const java = javaMatch?.[1];
const javaRespin = javaMatch ? Math.floor(Number(javaMatch[2]) / 100) : 0;
const javaFull = javaRespin > 0 ? `${java}.${javaRespin}` : java;
if (!node) problems.push("mise.toml: no node pin");
if (!java) problems.push(`mise.toml: cannot read the java patch version from "${javaRaw}"`);

if (node) {
  expect(".nvmrc", node, "mise.toml node", [read(".nvmrc").trim().replace(/^v/, "")]);
  expect("Dockerfile node tag", node, "mise.toml node", all(dockerfile, /^FROM node:([\d.]+)-/gm));
  expect("docker-compose.yaml node tag", node, "mise.toml node", all(compose, /^\s*image:\s*node:([\d.]+)-/gm));
  expect("e2e/compose.sso.yaml node tag", node, "mise.toml node", all(ssoOverlay, /^\s*image:\s*node:([\d.]+)-/gm));
  // The e2e fake runs the Dockerfile's own node image: Dependabot's compose ecosystem could move its digest alone.
  const dockerDigests = all(dockerfile, /^FROM node:[\d.]+-alpine@(sha256:[0-9a-f]{64})/gm);
  if (dockerDigests.length === 1) {
    expect("docker-compose.yaml node digest", dockerDigests[0], "the Dockerfile node digest", all(compose, /^\s*image:\s*node:[\d.]+-alpine@(sha256:[0-9a-f]{64})/gm));
    expect("e2e/compose.sso.yaml node digest", dockerDigests[0], "the Dockerfile node digest", all(ssoOverlay, /^\s*image:\s*node:[\d.]+-alpine@(sha256:[0-9a-f]{64})/gm));
  } else problems.push(`Dockerfile: expected one digest-pinned node:<v>-alpine stage, found ${dockerDigests.length}`);
}
if (java) {
  // setup-java resolves a patch to its newest respin, so ci.yml names the patch only; the Docker tag names the respin.
  expect("ci.yml java-version", java, "mise.toml java", all(ci, /^\s*java-version:\s*([\d.]+)\s*$/gm));
  expect("Dockerfile eclipse-temurin tag", javaFull, "mise.toml java", all(dockerfile, /^FROM eclipse-temurin:([\d.]+)_/gm));
}

if (problems.length) {
  console.error("Toolchain pins have drifted apart — bump mise.toml, .nvmrc, ci.yml, the Dockerfile and docker-compose.yaml together:");
  for (const p of problems) console.error(`  - ${p}`);
  process.exit(1);
}
console.log(`toolchain pins agree: node ${node}, java ${javaFull}`);
