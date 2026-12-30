import { execFile, spawn } from "node:child_process";
import { fileURLToPath } from "node:url";
import { promisify } from "node:util";

// The running Compose project, from outside, as a person in a terminal uses it. Which project that is comes from
// Compose's own variables, such as COMPOSE_PROJECT_NAME.

const run = promisify(execFile);
// The repository's root, where compose.yaml is.
const ROOT = fileURLToPath(new URL("../..", import.meta.url));

async function compose(args: string[], timeout = 30_000): Promise<string> {
  const { stdout } = await run("docker", ["compose", ...args], { cwd: ROOT, timeout });
  return stdout;
}

export type Purchase = { stan: string; code: string };

/** One purchase at the switch, by `acquirer-sim` in a container (design 29). */
export async function authorize(bin: string): Promise<Purchase> {
  const args = ["run", "--rm", "-T", "acquirer-sim", "authorize", "--host", "switch", "--bin", bin];
  // The first run of a clone builds the image.
  const output = await compose(args, 180_000);
  const [, stan, code] = /recv 0110 stan=([0-9]{6}) rc=([0-9]{2}) matched/.exec(output) ?? [];
  if (stan === undefined || code === undefined) {
    throw new Error(`No answer to the purchase:\n${output}`);
  }
  return { stan, code };
}

/** Types an outage into a simulated issuer (design 29) and returns once it says that it holds. */
export async function typeOutage(service: string, line: "silent" | "up"): Promise<void> {
  const container = (await compose(["ps", "-q", service])).trim();
  const expected = `event=outage kind=${line === "up" ? "none" : line}`;
  // `docker attach` and not `compose attach`: one process, so that kill() ends all of it.
  const attached = spawn("docker", ["attach", "--sig-proxy=false", container]);
  let limit: NodeJS.Timeout | undefined;
  try {
    await new Promise<void>((resolve, reject) => {
      let seen = "";
      const read = (chunk: Buffer) => {
        seen += chunk.toString();
        if (seen.includes(expected)) {
          resolve();
        }
      };
      attached.stdout.on("data", read);
      attached.stderr.on("data", read);
      attached.on("error", reject);
      attached.on("exit", () => {
        reject(new Error(`docker attach ended before ${service} said "${expected}": ${seen}`));
      });
      limit = setTimeout(() => {
        reject(new Error(`${service} did not say "${expected}"`));
      }, 15_000);
      attached.stdin.write(`${line}\n`);
    });
  } finally {
    clearTimeout(limit);
    attached.kill();
  }
}

/** Ends an outage that an earlier run may have left. An issuer that is up says nothing to `up`, so ask its log first. */
export async function bringUp(service: string): Promise<void> {
  const whole = await compose(["logs", "--no-log-prefix", service]);
  // Of this run only: a container that was stopped and started keeps the lines of the run before.
  const log = whole.slice(whole.lastIndexOf("event=start "));
  const last = [...log.matchAll(/event=outage kind=([a-z_]+)/g)].at(-1)?.[1] ?? "none";
  if (last !== "none") {
    await typeOutage(service, "up");
  }
}
