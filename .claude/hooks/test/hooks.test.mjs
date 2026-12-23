// Model to use: Sonnet 5.5 | Effort to use: high | Mode: MANUAL
// Tests for the four hooks. Run: node --test .claude/hooks/test/
// Each test runs the real script with JSON on stdin, in a throwaway project folder.
import { test } from "node:test";
import assert from "node:assert/strict";
import { spawnSync, execFileSync } from "node:child_process";
import {
  mkdtempSync,
  mkdirSync,
  writeFileSync,
  readFileSync,
  existsSync,
  rmSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { join, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import { luhnValid } from "../guard.mjs";

const HOOKS = join(dirname(fileURLToPath(import.meta.url)), "..");
const dirs = [];

/** A card-like number built here, so no card number is ever typed into this file. */
function luhnNumber(prefix, length) {
  let body = prefix;
  while (body.length < length - 1) body += String((body.length * 7 + 3) % 10);
  for (let check = 0; check < 10; check++)
    if (luhnValid(body + check)) return body + check;
  throw new Error("unreachable");
}

function git(cwd, ...args) {
  return execFileSync(
    "git",
    ["-c", "user.name=t", "-c", "user.email=t@example.invalid", ...args],
    { cwd, encoding: "utf8" },
  );
}

function project({ task = null, commit = false, files = {} } = {}) {
  const dir = mkdtempSync(join(tmpdir(), "hooktest-"));
  dirs.push(dir);
  git(dir, "init", "-q", "-b", "main");
  put(
    dir,
    ".claude/plans/current-task.json",
    task ? JSON.stringify(task) : null,
  );
  for (const [f, c] of Object.entries(files)) put(dir, f, c);
  if (commit) {
    git(dir, "add", "-A");
    git(dir, "commit", "-q", "--allow-empty", "-m", "init");
  }
  return dir;
}

function put(dir, rel, content) {
  if (content === null) return;
  const f = join(dir, rel);
  mkdirSync(dirname(f), { recursive: true });
  writeFileSync(f, content);
}

function run(script, dir, input) {
  const r = spawnSync(process.execPath, [join(HOOKS, script)], {
    input: JSON.stringify({ cwd: dir, session_id: "s1", ...input }),
    env: { ...process.env, CLAUDE_PROJECT_DIR: dir },
    encoding: "utf8",
  });
  assert.equal(r.status, 0, `${script} exited ${r.status}: ${r.stderr}`);
  return { out: r.stdout.trim() ? JSON.parse(r.stdout) : null, raw: r.stdout };
}

const guard = (dir, tool_name, tool_input, extra = {}) =>
  run("guard.mjs", dir, {
    hook_event_name: "PreToolUse",
    tool_name,
    tool_input,
    ...extra,
  });
const decision = (r) => r.out?.hookSpecificOutput?.permissionDecision ?? null;
const bash = (dir, command, extra) => guard(dir, "Bash", { command }, extra);

test.after(() =>
  dirs.forEach((d) => rmSync(d, { recursive: true, force: true })),
);

// ---------------------------------------------------------------- guard

test("guard: allows an ordinary command with no output", () => {
  const dir = project();
  assert.equal(bash(dir, "git status").out, null);
  assert.equal(
    guard(dir, "Write", { file_path: join(dir, "a.md"), content: "hello" }).out,
    null,
  );
});

test("guard: blocks every kind of force push", () => {
  const dir = project();
  for (const cmd of [
    "git push --force origin feat",
    "git push -f origin feat",
    "git push origin feat --force-with-lease",
    "git push -fu origin feat",
    "git push origin +feat",
    "git add . && git push --force",
  ]) {
    assert.equal(decision(bash(dir, cmd)), "deny", cmd);
  }
});

test("guard: asks before a plain push to a feature branch", () => {
  const dir = project({ commit: true });
  assert.equal(decision(bash(dir, "git push origin feature/x")), "ask");
  assert.equal(
    decision(
      guard(dir, "PowerShell", { command: "git push -u origin feature/x" }),
    ),
    "ask",
  );
});

test("guard: push to main asks before main exists on GitHub, is blocked after", () => {
  const dir = project({ commit: true });
  assert.equal(decision(bash(dir, "git push origin main")), "ask");
  git(dir, "update-ref", "refs/remotes/origin/main", "HEAD"); // what the first push leaves behind
  for (const cmd of [
    "git push origin main",
    "git push",
    "git push origin HEAD",
    "git push origin HEAD:main",
    "git push --all",
  ]) {
    assert.equal(decision(bash(dir, cmd)), "deny", cmd);
  }
  assert.equal(decision(bash(dir, "git push origin feature/x")), "ask");
});

test("guard: blocks editing a tracked migration, allows a new one", () => {
  const dir = project({
    commit: true,
    files: {
      "switch/src/main/resources/db/migration/V1__init.sql":
        "create table t(id int);",
    },
  });
  const tracked = join(
    dir,
    "switch/src/main/resources/db/migration/V1__init.sql",
  );
  assert.equal(
    decision(
      guard(dir, "Edit", {
        file_path: tracked,
        old_string: "a",
        new_string: "b",
      }),
    ),
    "deny",
  );
  assert.equal(
    decision(guard(dir, "Write", { file_path: tracked, content: "x" })),
    "deny",
  );
  assert.equal(
    decision(
      bash(
        dir,
        `sed -i s/t/u/ switch/src/main/resources/db/migration/V1__init.sql`,
      ),
    ),
    "deny",
  );
  const fresh = join(
    dir,
    "switch/src/main/resources/db/migration/V2__more.sql",
  );
  assert.equal(
    guard(dir, "Write", {
      file_path: fresh,
      content: "create table u(id int);",
    }).out,
    null,
  );
});

test("guard: blocks writing .env and key files, allows .env.example", () => {
  const dir = project();
  for (const f of [
    ".env",
    ".env.local",
    "cfg/server.pem",
    "a/b.key",
    "id_rsa",
  ]) {
    assert.equal(
      decision(guard(dir, "Write", { file_path: join(dir, f), content: "x" })),
      "deny",
      f,
    );
  }
  assert.equal(decision(bash(dir, "echo SECRET=1 > .env")), "deny");
  assert.equal(
    decision(bash(dir, "Set-Content -Path server.pem -Value x")),
    "deny",
  );
  assert.equal(
    guard(dir, "Write", {
      file_path: join(dir, ".env.example"),
      content: "DB_URL=",
    }).out,
    null,
  );
  assert.equal(bash(dir, "cat .env.example").out, null);
});

test("guard: asks for a Luhn-valid number outside the 99 BINs, allows the rest", () => {
  const dir = project();
  const real = luhnNumber("4", 16);
  assert.equal(luhnValid(real), true);
  assert.equal(
    decision(
      guard(dir, "Write", {
        file_path: join(dir, "x.md"),
        content: `card ${real}`,
      }),
    ),
    "ask",
  );
  assert.equal(decision(bash(dir, `echo ${real}`)), "ask");
  const test99 = luhnNumber("99", 16);
  assert.equal(
    guard(dir, "Write", { file_path: join(dir, "x.md"), content: test99 }).out,
    null,
  );
  const notLuhn = real.slice(0, -1) + ((Number(real.at(-1)) + 1) % 10);
  assert.equal(
    guard(dir, "Write", { file_path: join(dir, "x.md"), content: notLuhn }).out,
    null,
  );
  assert.equal(
    guard(dir, "Write", {
      file_path: join(dir, "x.md"),
      content: "short 12345678 number",
    }).out,
    null,
  );
});

test("guard: terraform apply/destroy and aws create/delete ask; read-only commands pass", () => {
  const dir = project();
  for (const cmd of [
    "terraform apply",
    "terraform -chdir=infra destroy -auto-approve",
    "aws ec2 run-instances --image-id x",
    "aws ec2 terminate-instances --instance-ids i-1",
    "aws s3 rb s3://b",
    "aws iam create-role --role-name r",
  ]) {
    assert.equal(decision(bash(dir, cmd)), "ask", cmd);
  }
  for (const cmd of [
    "terraform plan",
    "terraform validate",
    "aws ec2 describe-instances",
    "aws s3 ls",
    "aws sts get-caller-identity",
  ]) {
    assert.equal(bash(dir, cmd).out, null, cmd);
  }
});

test("guard: warns once per session when effort or mode differ from the task", () => {
  const task = { id: "T01", effort: "high", mode: "PLAN" };
  const dir = project({ task });
  const first = bash(dir, "git status", {
    effort: "medium",
    permission_mode: "auto",
  });
  assert.match(
    first.out.hookSpecificOutput.additionalContext,
    /effort is medium.*recommends high/,
  );
  assert.match(
    first.out.hookSpecificOutput.additionalContext,
    /mode is auto.*recommends PLAN/,
  );
  assert.match(first.out.systemMessage, /once/);
  assert.equal(
    bash(dir, "git status", { effort: "medium", permission_mode: "auto" }).out,
    null,
    "second call is silent",
  );
  const other = bash(dir, "git status", { session_id: "s2", effort: "medium" });
  assert.ok(other.out, "a new session warns again");
});

test("guard: no warning when settings match, or when the input has no effort or mode", () => {
  const dir = project({ task: { id: "T01", effort: "high", mode: "AUTO" } });
  assert.equal(
    bash(dir, "git status", { effort: "HIGH", permission_mode: "auto" }).out,
    null,
  );
  assert.equal(bash(dir, "git status", { session_id: "s9" }).out, null);
});

test('guard: effort arrives as {"level": ...} from Claude Code and is compared by level', () => {
  const dir = project({ task: { id: "T01", effort: "high", mode: "AUTO" } });
  assert.equal(
    bash(dir, "git status", {
      effort: { level: "high" },
      permission_mode: "auto",
    }).out,
    null,
  );
  const warned = bash(dir, "git status", {
    session_id: "s7",
    effort: { level: "medium" },
    permission_mode: "auto",
  });
  assert.match(
    warned.out.hookSpecificOutput.additionalContext,
    /effort is medium, task T01 recommends high/,
  );
  assert.doesNotMatch(
    warned.out.hookSpecificOutput.additionalContext,
    /\[object/,
  );
});

test("guard: fails open on garbage input", () => {
  const r = spawnSync(process.execPath, [join(HOOKS, "guard.mjs")], {
    input: "not json",
    encoding: "utf8",
  });
  assert.equal(r.status, 0);
  assert.equal(r.stdout.trim(), "");
});

// --------------------------------------------------------- record-model

test("record-model: SessionStart saves the model and prints at most 10 lines about the task", () => {
  const dir = project({
    task: {
      id: "T01",
      title: "Design",
      model: "Opus 5.5",
      effort: "high",
      mode: "PLAN",
      spec: ".claude/plans/tasks/T01.md",
    },
  });
  const r = run("record-model.mjs", dir, {
    hook_event_name: "SessionStart",
    model: "claude-opus-5-5",
    effort: "high",
    permission_mode: "plan",
  });
  const lines = r.out.hookSpecificOutput.additionalContext.split("\n");
  assert.ok(lines.length <= 10);
  assert.match(r.out.hookSpecificOutput.additionalContext, /T01 - Design/);
  assert.match(
    r.out.hookSpecificOutput.additionalContext,
    /Opus 5\.5, effort high, mode PLAN/,
  );
  const state = JSON.parse(
    readFileSync(join(dir, ".claude/logs/session-state.json"), "utf8"),
  );
  assert.equal(state.model, "claude-opus-5-5");
});

test("record-model: stores effort as a plain level when it arrives as an object", () => {
  const dir = project();
  run("record-model.mjs", dir, {
    hook_event_name: "SessionStart",
    model: "claude-sonnet-5-5",
    effort: { level: "high" },
  });
  assert.equal(
    JSON.parse(
      readFileSync(join(dir, ".claude/logs/session-state.json"), "utf8"),
    ).effort,
    "high",
  );
});

test('record-model: SessionStart without a model writes "unknown"', () => {
  const dir = project();
  const r = run("record-model.mjs", dir, { hook_event_name: "SessionStart" });
  assert.match(
    r.out.hookSpecificOutput.additionalContext,
    /No .*current-task\.json/,
  );
  assert.equal(
    JSON.parse(
      readFileSync(join(dir, ".claude/logs/session-state.json"), "utf8"),
    ).model,
    "unknown",
  );
});

test("record-model: PostModelSwitch updates the model, keeps effort, prints nothing", () => {
  const dir = project();
  run("record-model.mjs", dir, {
    hook_event_name: "SessionStart",
    model: "claude-sonnet-5-5",
    effort: "high",
  });
  const r = run("record-model.mjs", dir, {
    hook_event_name: "PostModelSwitch",
    from_model: "claude-sonnet-5-5",
    to_model: "claude-opus-5-5",
  });
  assert.equal(r.raw.trim(), "");
  const state = JSON.parse(
    readFileSync(join(dir, ".claude/logs/session-state.json"), "utf8"),
  );
  assert.equal(state.model, "claude-opus-5-5");
  assert.equal(state.effort, "high");
});

// -------------------------------------------------------- track-changes

test("track-changes: records each edited file once, relative to the project, with no output", () => {
  const dir = project();
  const file = join(dir, "switch", "src", "A.java");
  const a = run("track-changes.mjs", dir, {
    hook_event_name: "PostToolUse",
    tool_name: "Edit",
    tool_input: { file_path: file },
  });
  run("track-changes.mjs", dir, {
    hook_event_name: "PostToolUse",
    tool_name: "Write",
    tool_input: { file_path: file },
  });
  run("track-changes.mjs", dir, {
    hook_event_name: "PostToolUse",
    tool_name: "Write",
    tool_input: { file_path: join(dir, "README.md") },
  });
  assert.equal(a.raw, "");
  assert.deepEqual(
    readFileSync(join(dir, ".claude/logs/touched-files.txt"), "utf8")
      .trim()
      .split("\n"),
    ["switch/src/A.java", "README.md"],
  );
});

test("track-changes: ignores input without a file path", () => {
  const dir = project();
  run("track-changes.mjs", dir, {
    hook_event_name: "PostToolUse",
    tool_name: "Edit",
    tool_input: {},
  });
  assert.equal(existsSync(join(dir, ".claude/logs/touched-files.txt")), false);
});

// ---------------------------------------------------------- finish-gate

const ROWS = [
  "tests",
  "best-practices",
  "hooks",
  "instructions",
  "rules",
  "knowledge",
  "skills",
  "agents",
  "templates",
  "plans",
  "logs",
  "next-session",
  "backup",
];

function gateTable(overrides = {}) {
  const evidence = { backup: "robocopy exit 1" };
  const lines = ["| Row | Result | Evidence |", "|---|---|---|"];
  for (const r of ROWS) {
    const o = overrides[r];
    if (o === null) continue;
    lines.push(
      `| ${r} | ${o?.result ?? "PASS"} | ${o?.evidence ?? evidence[r] ?? "checked, see work log"} |`,
    );
  }
  return lines.join("\n") + "\n";
}

function gateProject({ gate = gateTable(), taskId = "T01", files = {} } = {}) {
  return project({
    task: { id: taskId },
    files: {
      ".claude/logs/gates/S0.md": gate,
      ".claude/logs/work-log.md": "2026-12-22 S0 done\n",
      ".claude/logs/usage-log.md": "2026-12-22 | S0 | sonnet\n",
      ".claude/plans/next-session.md": "Task T01: design. ".padEnd(300, "x"),
      ...files,
    },
  });
}

const stop = (dir, message) =>
  run("finish-gate.mjs", dir, {
    hook_event_name: "Stop",
    last_assistant_message: message,
  });
const blocked = (r) => r.out?.decision === "block";

test("finish-gate: ignores normal messages, questions and quotes of the phrase", () => {
  const dir = project();
  assert.equal(stop(dir, "What should I do next?").out, null);
  assert.equal(
    stop(dir, "I will write TASK COMPLETE: S0 only after the gate passes.").out,
    null,
  );
  assert.equal(
    stop(
      dir,
      "Prompt:\n```\nOnly then write TASK COMPLETE: T01\nTASK COMPLETE: T01\n```\n",
    ).out,
    null,
  );
});

test("finish-gate: blocks when the gate file does not exist", () => {
  const dir = project();
  const r = stop(dir, "Done.\n\nTASK COMPLETE: S0");
  assert.ok(blocked(r));
  assert.match(r.out.reason, /gates\/S0\.md does not exist/);
});

test("finish-gate: blocks an incomplete gate and lists what is missing", () => {
  const gate = gateTable({
    tests: { result: "PASS", evidence: "TBD" },
    rules: { result: "N/A", evidence: "n/a" },
    knowledge: { result: "PENDING", evidence: "x" },
    skills: null,
  });
  const dir = gateProject({ gate });
  const r = stop(dir, "TASK COMPLETE: S0");
  assert.ok(blocked(r));
  assert.match(r.out.reason, /Row "tests"/);
  assert.match(r.out.reason, /Row "rules": N\/A needs a reason/);
  assert.match(r.out.reason, /Row "knowledge": result must be PASS or N\/A/);
  assert.match(r.out.reason, /Row "skills" is missing/);
});

test("finish-gate: passes a complete gate", () => {
  const dir = gateProject();
  assert.equal(
    stop(dir, "Everything is in place.\n\n**TASK COMPLETE: S0**").out,
    null,
  );
  assert.equal(stop(dir, "TASK COMPLETE: S0").out, null);
});

test("finish-gate: reads the transcript when the input has no last message", () => {
  const dir = project();
  const transcript = join(dir, "t.jsonl");
  writeFileSync(
    transcript,
    JSON.stringify({
      type: "assistant",
      message: {
        role: "assistant",
        content: [{ type: "text", text: "TASK COMPLETE: S0" }],
      },
    }) + "\n",
  );
  const r = run("finish-gate.mjs", dir, {
    hook_event_name: "Stop",
    transcript_path: transcript,
  });
  assert.ok(blocked(r));
});

test("finish-gate: blocks while current-task.json still names the finished task, or a log line is missing", () => {
  const dir = gateProject({
    taskId: "S0",
    files: { ".claude/logs/usage-log.md": "nothing here\n" },
  });
  const r = stop(dir, "TASK COMPLETE: S0");
  assert.match(r.out.reason, /current-task\.json still names S0/);
  assert.match(r.out.reason, /usage-log\.md has no line for S0/);
});

test("finish-gate: blocks a missing or short next-session prompt", () => {
  const dir = gateProject({
    files: { ".claude/plans/next-session.md": "short" },
  });
  assert.match(
    stop(dir, "TASK COMPLETE: S0").out.reason,
    /next-session\.md is missing or too short/,
  );
});

test("finish-gate: backup needs robocopy and an exit code below 8", () => {
  const bad = stop(
    gateProject({
      gate: gateTable({
        backup: { result: "PASS", evidence: "robocopy exit 8" },
      }),
    }),
    "TASK COMPLETE: S0",
  );
  assert.match(bad.out.reason, /exit code 8 is 8 or more/);
  const vague = stop(
    gateProject({
      gate: gateTable({ backup: { result: "PASS", evidence: "copied it" } }),
    }),
    "TASK COMPLETE: S0",
  );
  assert.match(vague.out.reason, /must name robocopy/);
});

test("finish-gate: a changed hook needs the hooks row to be PASS with node --test evidence", () => {
  const touched = {
    ".claude/logs/touched-files.txt": ".claude/hooks/guard.mjs\n",
  };
  const weak = stop(
    gateProject({
      files: touched,
      gate: gateTable({ hooks: { result: "PASS", evidence: "looked fine" } }),
    }),
    "TASK COMPLETE: S0",
  );
  assert.match(weak.out.reason, /node --test/);
  const ok = stop(
    gateProject({
      files: touched,
      gate: gateTable({
        hooks: { result: "PASS", evidence: "node --test: 40 pass, 0 fail" },
      }),
    }),
    "TASK COMPLETE: S0",
  );
  assert.equal(ok.out, null);
});

test("finish-gate: changed code cannot mark tests N/A; console changes need a ui row", () => {
  const code = stop(
    gateProject({
      files: {
        ".claude/logs/touched-files.txt": "switch/src/main/java/A.java\n",
      },
      gate: gateTable({
        tests: { result: "N/A", evidence: "no tests needed here" },
      }),
    }),
    "TASK COMPLETE: S0",
  );
  assert.match(code.out.reason, /code changed, so N\/A is not allowed/);
  const ui = stop(
    gateProject({
      files: { ".claude/logs/touched-files.txt": "console/src/App.tsx\n" },
    }),
    "TASK COMPLETE: S0",
  );
  assert.match(ui.out.reason, /Row "ui" is missing/);
});
