// Model to use: Sonnet 5.5 | Effort to use: high | Mode: MANUAL
// Events: SessionStart, PostModelSwitch.
// Saves the active model to .claude/logs/session-state.json. On SessionStart it also prints a short
// summary (10 lines or fewer): current task, its recommended settings, branch and model.
import {
  readInput,
  projectDir,
  paths,
  readJson,
  writeJson,
  git,
  effortLevel,
} from "./lib.mjs";

function main() {
  const input = readInput();
  const root = projectDir(input);
  const p = paths(root);
  const event = input.hook_event_name || "";
  const old = readJson(p.state, {}) || {};

  // SessionStart may omit the model; PostModelSwitch reports it as to_model.
  const model =
    input.model ||
    input.to_model ||
    (event === "PostModelSwitch" ? old.model : null) ||
    "unknown";
  const sameSession =
    old.sessionId && input.session_id && old.sessionId === input.session_id;
  const state = {
    sessionId: input.session_id || old.sessionId || null,
    model,
    effort:
      effortLevel(input.effort) ??
      (sameSession || event === "PostModelSwitch" ? old.effort : null) ??
      null,
    permissionMode:
      input.permission_mode ??
      (sameSession || event === "PostModelSwitch"
        ? old.permissionMode
        : null) ??
      null,
    event,
    updatedAt: new Date().toISOString(),
    // Used by guard.mjs so a settings warning appears once per session.
    warnedSessionId: sameSession ? (old.warnedSessionId ?? null) : null,
  };
  writeJson(p.state, state);

  if (event !== "SessionStart") return;

  const task = readJson(p.task, null);
  const branch = git(root, "branch", "--show-current") || "(no commits yet)";
  const lines = [];
  if (task) {
    lines.push(`Current task: ${task.id} - ${task.title}`);
    lines.push(
      `Recommended: model ${task.model}, effort ${task.effort}, mode ${task.mode}`,
    );
    lines.push(`Spec: ${task.spec}`);
    lines.push(
      'Start with the start-task skill: show the settings table, wait for "go".',
    );
  } else {
    lines.push(
      "No .claude/plans/current-task.json found: ask the user which task this is.",
    );
  }
  lines.push(`Active model: ${model} | branch: ${branch}`);
  const text = lines.slice(0, 10).join("\n");
  process.stdout.write(
    JSON.stringify({
      systemMessage: text,
      hookSpecificOutput: {
        hookEventName: "SessionStart",
        additionalContext: text,
      },
    }) + "\n",
  );
}

try {
  main();
} catch {
  // A broken hook must never stop a session from starting.
}
process.exit(0);
