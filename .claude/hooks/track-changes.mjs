// Model to use: Sonnet 5.5 | Effort to use: high | Mode: MANUAL
// Event: PostToolUse on Edit|Write.
// Adds the edited file's path to .claude/logs/touched-files.txt (one path per line, no duplicates),
// so the finish gate knows which rules apply. Prints nothing.
import { appendFileSync, mkdirSync } from 'node:fs';
import { dirname } from 'node:path';
import { readInput, projectDir, paths, readText, relPath } from './lib.mjs';

try {
  const input = readInput();
  const file = input.tool_input?.file_path;
  if (file) {
    const root = projectDir(input);
    const p = paths(root);
    const rel = relPath(root, file);
    const known = new Set(readText(p.touched).split(/\r?\n/).filter(Boolean));
    if (!known.has(rel)) {
      mkdirSync(dirname(p.touched), { recursive: true });
      appendFileSync(p.touched, rel + '\n');
    }
  }
} catch {
  // Tracking is best effort; never interrupt the tool call.
}
process.exit(0);
