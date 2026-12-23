// Model to use: Sonnet 5.5 | Effort to use: high | Mode: MANUAL
// Event: Stop.
//
// If the last assistant message has a line "TASK COMPLETE: <id>" (outside code fences), the gate file
// .claude/logs/gates/<id>.md is checked and the stop is blocked with the list of missing items.
// Without that line the hook does nothing, so questions and pauses are never blocked.
//
// The hook can't loop forever: Claude can end the turn by saying the task is NOT complete and why
// (no TASK COMPLETE line), and Claude Code itself stops after 8 blocks in a row.
import { readFileSync, existsSync } from "node:fs";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { readInput, projectDir, paths, readJson, readText } from "./lib.mjs";

export const REQUIRED_ROWS = [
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

const PLACEHOLDER =
  /^(|-|--|—|–|\.{2,}|…|tbd|todo|\?+|pending|<[^>]*>|\[[^\]]*\])$/i;

/** The completed task id from a message, or null. Code fences are ignored. */
export function completedTaskId(message) {
  const text = String(message || "").replace(/```[\s\S]*?(```|$)/g, "");
  const m = text.match(
    /^[ \t>*_]*TASK COMPLETE:[ \t]*([A-Za-z0-9][A-Za-z0-9._-]*)[ \t]*[.!]?[*_]*[ \t]*$/m,
  );
  return m ? m[1] : null;
}

/** Last assistant text: from the hook input, else from the end of the transcript. */
function lastMessage(input) {
  if (typeof input.last_assistant_message === "string")
    return input.last_assistant_message;
  try {
    const raw = readFileSync(input.transcript_path, "utf8")
      .split(/\r?\n/)
      .filter(Boolean)
      .slice(-200);
    for (let i = raw.length - 1; i >= 0; i--) {
      const e = JSON.parse(raw[i]);
      const msg = e.message ?? e;
      if (
        (e.type === "assistant" || msg.role === "assistant") &&
        Array.isArray(msg.content)
      ) {
        const text = msg.content
          .filter((c) => c.type === "text")
          .map((c) => c.text)
          .join("\n");
        if (text.trim()) return text;
      }
    }
  } catch {
    // no transcript
  }
  return "";
}

function parseRows(markdown) {
  const rows = new Map();
  for (const line of markdown.split(/\r?\n/)) {
    if (!line.trim().startsWith("|")) continue;
    const cells = line
      .trim()
      .replace(/^\|/, "")
      .replace(/\|$/, "")
      .split("|")
      .map((c) => c.trim());
    if (cells.length < 3 || /^[\s:-]+$/.test(cells[0])) continue;
    const name = cells[0].replace(/[`*_]/g, "").trim().toLowerCase();
    if (name === "row") continue;
    rows.set(name, {
      result: cells[1].replace(/[`*_]/g, "").trim().toUpperCase(),
      evidence: cells.slice(2).join("|").trim(),
    });
  }
  return rows;
}

/** Returns the list of problems with the gate for task `id`; empty means the gate passes. */
export function checkGate(root, id) {
  const p = paths(root);
  const gateFile = join(p.gates, `${id}.md`);
  if (!existsSync(gateFile))
    return [
      `Gate file .claude/logs/gates/${id}.md does not exist. Create it from templates/gate-report.md.`,
    ];

  const rows = parseRows(readText(gateFile));
  const touched = readText(p.touched).split(/\r?\n/).filter(Boolean);
  const problems = [];
  const touchedAny = (re) => touched.some((f) => re.test(f));
  const needsUi = touchedAny(/^console\//);

  const required = [...REQUIRED_ROWS, ...(needsUi ? ["ui"] : [])];
  for (const name of required) {
    const row = rows.get(name);
    if (!row) {
      problems.push(`Row "${name}" is missing.`);
      continue;
    }
    if (row.result !== "PASS" && row.result !== "N/A") {
      problems.push(
        `Row "${name}": result must be PASS or N/A, found "${row.result || "empty"}".`,
      );
      continue;
    }
    const minLength = row.result === "N/A" ? 8 : 4;
    if (PLACEHOLDER.test(row.evidence) || row.evidence.length < minLength) {
      problems.push(
        `Row "${name}": ${row.result === "N/A" ? "N/A needs a reason" : "evidence is empty or a placeholder"}.`,
      );
    }
  }

  const row = (n) => rows.get(n);
  if (touchedAny(/^\.claude\/hooks\//)) {
    const r = row("hooks");
    if (r && (r.result !== "PASS" || !/node --test/i.test(r.evidence))) {
      problems.push(
        'Row "hooks": a hook changed, so the row must be PASS with the "node --test" result as evidence.',
      );
    }
  }
  if (touchedAny(/\.(java|kts|sql)$/)) {
    const r = row("tests");
    if (r && r.result === "N/A")
      problems.push('Row "tests": code changed, so N/A is not allowed.');
  }
  if (needsUi && row("ui")?.result === "N/A")
    problems.push('Row "ui": console files changed, so N/A is not allowed.');

  const backup = row("backup");
  if (backup?.result === "PASS") {
    const code = backup.evidence.match(/exit(?:\s*code)?\s*[:=]?\s*(\d+)/i);
    if (!/robocopy/i.test(backup.evidence) || !code)
      problems.push(
        'Row "backup": evidence must name robocopy and its exit code ("robocopy exit 1").',
      );
    else if (Number(code[1]) >= 8)
      problems.push(
        `Row "backup": robocopy exit code ${code[1]} is 8 or more (a failure).`,
      );
  }

  const task = readJson(p.task, null);
  if (!task)
    problems.push(
      ".claude/plans/current-task.json is missing or not valid JSON.",
    );
  else if (task.id === id)
    problems.push(
      `.claude/plans/current-task.json still names ${id}. Move it to the next task.`,
    );

  const next = readText(p.nextSession);
  if (next.trim().length < 200)
    problems.push(
      ".claude/plans/next-session.md is missing or too short to be a prompt.",
    );
  else if (task && task.id !== id && !next.includes(task.id))
    problems.push(
      `.claude/plans/next-session.md does not mention the next task ${task.id}.`,
    );

  for (const [file, label] of [
    [p.workLog, "work-log.md"],
    [p.usageLog, "usage-log.md"],
  ]) {
    if (
      !new RegExp(`\\b${id.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}\\b`).test(
        readText(file),
      )
    ) {
      problems.push(`.claude/logs/${label} has no line for ${id}.`);
    }
  }
  return problems;
}

function main() {
  const input = readInput();
  const id = completedTaskId(lastMessage(input));
  if (!id) return;
  const problems = checkGate(projectDir(input), id);
  if (!problems.length) return;
  const reason = [
    `The gate for ${id} is not complete, so TASK COMPLETE: ${id} is refused. Fix these, then try again:`,
    ...problems.map((x) => `- ${x}`),
    `If the task really is not finished, say so without the TASK COMPLETE line.`,
  ].join("\n");
  process.stdout.write(JSON.stringify({ decision: "block", reason }) + "\n");
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  // Manual use: `node finish-gate.mjs --check S0` prints the problems for a task and exits 1 if any.
  const i = process.argv.indexOf("--check");
  if (i > 0) {
    const problems = checkGate(projectDir(), process.argv[i + 1]);
    console.log(
      problems.length
        ? problems.map((x) => `- ${x}`).join("\n")
        : "Gate passes.",
    );
    process.exit(problems.length ? 1 : 0);
  }
  try {
    main();
  } catch {
    // Fail open.
  }
  process.exit(0);
}
