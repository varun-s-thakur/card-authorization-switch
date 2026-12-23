// Model to use: Sonnet 5.5 | Effort to use: high | Mode: MANUAL
// Shared helpers for the four hooks. Keep it small: every hook imports it on every run.
import { readFileSync, writeFileSync, mkdirSync, existsSync } from "node:fs";
import { dirname, join, resolve, relative, isAbsolute } from "node:path";
import { execFileSync } from "node:child_process";

/** Reads the hook input (JSON on stdin). Returns {} when stdin is empty or not JSON. */
export function readInput() {
  try {
    const raw = readFileSync(0, "utf8");
    return raw.trim() ? JSON.parse(raw) : {};
  } catch {
    return {};
  }
}

/** Project root: the env var Claude Code sets, else the cwd in the input, else the process cwd. */
export function projectDir(input = {}) {
  return resolve(process.env.CLAUDE_PROJECT_DIR || input.cwd || process.cwd());
}

/**
 * The effort level as a string. Claude Code sends `effort` as {"level":"high"} (checked in S0); an
 * older or different client may send a plain string. Returns null when it is neither.
 */
export function effortLevel(effort) {
  if (typeof effort === "string") return effort || null;
  if (effort && typeof effort === "object" && typeof effort.level === "string")
    return effort.level || null;
  return null;
}

export const paths = (root) => ({
  root,
  task: join(root, ".claude", "plans", "current-task.json"),
  nextSession: join(root, ".claude", "plans", "next-session.md"),
  state: join(root, ".claude", "logs", "session-state.json"),
  touched: join(root, ".claude", "logs", "touched-files.txt"),
  workLog: join(root, ".claude", "logs", "work-log.md"),
  usageLog: join(root, ".claude", "logs", "usage-log.md"),
  gates: join(root, ".claude", "logs", "gates"),
});

export function readJson(file, fallback = null) {
  try {
    return JSON.parse(readFileSync(file, "utf8"));
  } catch {
    return fallback;
  }
}

export function writeJson(file, value) {
  mkdirSync(dirname(file), { recursive: true });
  writeFileSync(file, JSON.stringify(value, null, 2) + "\n");
}

export function readText(file, fallback = "") {
  try {
    return readFileSync(file, "utf8");
  } catch {
    return fallback;
  }
}

/** Runs git in `cwd`; returns trimmed stdout, or null when git fails. */
export function git(cwd, ...args) {
  try {
    return execFileSync("git", args, {
      cwd,
      encoding: "utf8",
      stdio: ["ignore", "pipe", "ignore"],
      timeout: 5000,
    }).trim();
  } catch {
    return null;
  }
}

/** Path of `file` relative to `root` with forward slashes (absolute if outside). */
export function relPath(root, file) {
  const abs = isAbsolute(file) ? file : resolve(root, file);
  const rel = relative(root, abs);
  return (rel.startsWith("..") || isAbsolute(rel) ? abs : rel).replaceAll(
    "\\",
    "/",
  );
}

export { existsSync };
