// Model to use: Sonnet 5.5 | Effort to use: high | Mode: MANUAL
// Event: PreToolUse on Bash|PowerShell|Edit|Write.
//
// BLOCKS : force push; push to main once main exists on GitHub; editing a migration git already
//          tracks; writing .env or key files.
// ASKS   : any git push; writing a Luhn-valid 15-19 digit number that does not start with 99;
//          terraform apply/destroy; aws commands that create or delete.
// WARNS  : once per session, if effort or permission mode differ from the current task.
//
// Fails open: if the hook itself throws, the tool call goes ahead (the permission rules in
// settings.json still apply).
import { basename } from "node:path";
import { pathToFileURL } from "node:url";
import {
  readInput,
  projectDir,
  paths,
  readJson,
  writeJson,
  git,
  relPath,
  effortLevel,
} from "./lib.mjs";

const SHELL_TOOLS = new Set(["Bash", "PowerShell"]);
const FILE_TOOLS = new Set(["Edit", "Write"]);

const unquote = (t) => t.replace(/^['"`]+|['"`]+$/g, "");
const segments = (cmd) =>
  cmd
    .split(/&&|\|\||[;&|\n]/)
    .map((s) => s.trim())
    .filter(Boolean)
    .map((s) => s.split(/\s+/).map(unquote));
const isCmd = (token, name) =>
  new RegExp(`(^|[\\\\/])${name}(\\.exe)?$`, "i").test(token || "");

export function luhnValid(digits) {
  let sum = 0;
  let double = false;
  for (let i = digits.length - 1; i >= 0; i--) {
    let d = digits.charCodeAt(i) - 48;
    if (double) {
      d *= 2;
      if (d > 9) d -= 9;
    }
    sum += d;
    double = !double;
  }
  return sum % 10 === 0;
}

/** True when `text` holds a Luhn-valid 15-19 digit number that does not start with 99. */
export function hasSuspectCardNumber(text) {
  for (const m of text.matchAll(/(?<!\d)\d(?:[ -]?\d){14,18}(?!\d)/g)) {
    const digits = m[0].replace(/[ -]/g, "");
    if (
      digits.length >= 15 &&
      digits.length <= 19 &&
      !digits.startsWith("99") &&
      luhnValid(digits)
    )
      return true;
  }
  return false;
}

const isMigration = (p) =>
  /\/migrations?\/V[^/]*\.sql$/i.test("/" + p.replaceAll("\\", "/"));
const isSecretFile = (p) => {
  const b = basename(p);
  if (/^\.env(\..+)?$/.test(b) && !/\.(example|sample|template)$/.test(b))
    return true;
  return (
    /\.(key|pem|p12|pfx|jks)$/i.test(b) ||
    /^id_(rsa|dsa|ecdsa|ed25519)$/.test(b)
  );
};
const WRITE_OP =
  /(^|\s)(tee|cp|mv|copy|move|touch|Set-Content|Add-Content|Out-File|Copy-Item|Move-Item|New-Item|Remove-Item|rm|del|sed\s+-i)(\s|$)|>/i;

function checkPush(root, cmd) {
  let sawPush = false;
  for (const tokens of segments(cmd)) {
    const g = tokens.findIndex((t) => isCmd(t, "git"));
    if (g < 0) continue;
    const pushAt = tokens.indexOf("push", g + 1);
    if (pushAt < 0) continue;
    sawPush = true;
    const rest = tokens.slice(pushAt + 1);
    const flags = rest.filter((t) => t.startsWith("-") || t.startsWith("+"));
    const force = flags.some(
      (t) =>
        /^--(force|force-with-lease|force-if-includes|mirror)(=.*)?$/.test(t) ||
        /^-[a-zA-Z]*f[a-zA-Z]*$/.test(t) ||
        t.startsWith("+"),
    );
    if (force)
      return {
        decision: "deny",
        reason:
          "Force push is blocked. Fix history with a new commit, or ask the user to do it.",
      };

    const positional = rest.filter(
      (t) => !t.startsWith("-") && !t.startsWith("+"),
    );
    const current = git(root, "branch", "--show-current");
    const refspecs = positional.slice(1);
    let toMain = rest.includes("--all");
    if (refspecs.length === 0) toMain = toMain || current === "main";
    for (const spec of refspecs) {
      let dest = spec.includes(":") ? spec.split(":")[1] : spec;
      if (dest === "HEAD") dest = current || "";
      if (/^(refs\/heads\/)?main$/.test(dest)) toMain = true;
    }
    const mainOnRemote =
      git(
        root,
        "rev-parse",
        "--verify",
        "--quiet",
        "refs/remotes/origin/main",
      ) !== null;
    if (toMain && mainOnRemote) {
      return {
        decision: "deny",
        reason:
          "Push to main is blocked: main already exists on GitHub. Use a branch and a pull request.",
      };
    }
  }
  if (sawPush)
    return {
      decision: "ask",
      reason: "git push sends work outside this machine. Confirm it.",
    };
  return null;
}

function checkInfra(cmd) {
  for (const tokens of segments(cmd)) {
    const tf = tokens.findIndex(
      (t) => isCmd(t, "terraform") || isCmd(t, "tofu"),
    );
    if (tf >= 0) {
      const sub = tokens.slice(tf + 1).find((t) => !t.startsWith("-"));
      if (sub === "apply" || sub === "destroy") {
        return {
          decision: "ask",
          reason: `terraform ${sub} changes real infrastructure. Show the plan and the expected cost first.`,
        };
      }
    }
    const aws = tokens.findIndex((t) => isCmd(t, "aws"));
    if (aws >= 0) {
      const words = tokens.slice(aws + 1).filter((t) => !t.startsWith("-"));
      const [service, op] = words;
      const creates =
        /^(create|delete|terminate|remove|deregister|destroy)-/.test(
          op || "",
        ) ||
        op === "run-instances" ||
        (service === "s3" && ["rm", "rb", "mb"].includes(op)) ||
        (service === "cloudformation" && op === "deploy");
      if (creates)
        return {
          decision: "ask",
          reason: `aws ${service} ${op} creates or deletes AWS resources. Confirm it.`,
        };
    }
  }
  return null;
}

function checkShellWrites(root, cmd) {
  for (const tokens of segments(cmd)) {
    const line = tokens.join(" ");
    if (!WRITE_OP.test(line)) continue;
    if (tokens.some((t) => isSecretFile(t))) {
      return {
        decision: "deny",
        reason:
          "Writing .env or key files is blocked. Put variable names in .env.example and let the user create the real file.",
      };
    }
    for (const t of tokens) {
      if (/(^|[\\/])V\d[^\s\\/]*\.sql$/i.test(t)) {
        const tracked = git(root, "ls-files", "--", relPath(root, t));
        if (tracked)
          return {
            decision: "deny",
            reason: `${t} is a migration git already tracks. Add a new V file instead of editing it.`,
          };
      }
    }
  }
  return null;
}

function checkFile(root, toolInput) {
  const file = toolInput.file_path;
  if (!file) return null;
  if (isSecretFile(file)) {
    return {
      decision: "deny",
      reason:
        "Writing .env or key files is blocked. Put variable names in .env.example and let the user create the real file.",
    };
  }
  if (isMigration(file)) {
    const tracked = git(root, "ls-files", "--", relPath(root, file));
    if (tracked)
      return {
        decision: "deny",
        reason: `${basename(file)} is a migration git already tracks. Add a new V file instead of editing it.`,
      };
  }
  return null;
}

function contentOf(toolName, toolInput) {
  if (SHELL_TOOLS.has(toolName)) return toolInput.command || "";
  const parts = [toolInput.content, toolInput.new_string];
  for (const e of toolInput.edits || []) parts.push(e?.new_string);
  return parts.filter((x) => typeof x === "string").join("\n");
}

const MODES = { AUTO: ["auto"], PLAN: ["plan"], MANUAL: ["default", "manual"] };

function settingsWarning(root, input) {
  const p = paths(root);
  const task = readJson(p.task, null);
  if (!task) return null;
  const state = readJson(p.state, {}) || {};
  const sid = input.session_id || "no-session";
  if (state.warnedSessionId === sid) return null;
  const problems = [];
  const effort = effortLevel(input.effort);
  if (
    effort &&
    task.effort &&
    effort.toLowerCase() !== String(task.effort).toLowerCase()
  ) {
    problems.push(
      `effort is ${effort}, task ${task.id} recommends ${task.effort}`,
    );
  }
  const allowed = MODES[String(task.mode || "").toUpperCase()];
  if (
    input.permission_mode &&
    allowed &&
    !allowed.includes(input.permission_mode)
  ) {
    problems.push(
      `mode is ${input.permission_mode}, task ${task.id} recommends ${task.mode}`,
    );
  }
  if (!problems.length) return null;
  writeJson(p.state, { ...state, warnedSessionId: sid });
  return `Settings differ from the task: ${problems.join("; ")}. Change them at the start of a session (see .claude/instructions/model-routing.md). This warning appears once.`;
}

export function evaluate(input) {
  const root = projectDir(input);
  const tool = input.tool_name;
  const ti = input.tool_input || {};
  let verdict = null;

  if (SHELL_TOOLS.has(tool)) {
    const cmd = ti.command || "";
    verdict =
      checkShellWrites(root, cmd) || checkPush(root, cmd) || checkInfra(cmd);
  } else if (FILE_TOOLS.has(tool)) {
    verdict = checkFile(root, ti);
  }
  if (
    !verdict &&
    (SHELL_TOOLS.has(tool) || FILE_TOOLS.has(tool)) &&
    hasSuspectCardNumber(contentOf(tool, ti))
  ) {
    verdict = {
      decision: "ask",
      reason:
        "This writes a Luhn-valid 15-19 digit number that does not start with 99. It may be a real card number. Test cards use BINs starting with 99 and are generated, never typed.",
    };
  }
  const warn =
    verdict?.decision === "deny" ? null : settingsWarning(root, input);
  return { verdict, warn };
}

function main() {
  const input = readInput();
  const { verdict, warn } = evaluate(input);
  if (!verdict && !warn) return;
  const hso = { hookEventName: "PreToolUse" };
  if (verdict) {
    hso.permissionDecision = verdict.decision;
    hso.permissionDecisionReason = verdict.reason;
  }
  if (warn) hso.additionalContext = warn;
  const out = { hookSpecificOutput: hso };
  if (warn) out.systemMessage = warn;
  process.stdout.write(JSON.stringify(out) + "\n");
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  try {
    main();
  } catch {
    // Fail open.
  }
  process.exit(0);
}
