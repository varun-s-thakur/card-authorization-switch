---
name: finish-task
description: Finish the current task: go through every row of the gate, fill logs/gates/<id>.md with evidence, back up to OneDrive, write the next session's prompt, and only then write TASK COMPLETE. Use when the work is done and before saying the task is complete.
---

Model to use: the task's own setting (from `.claude/plans/current-task.json`) | Effort to use: same | Mode: same

# finish-task

The gate is only worth its tokens if it is honest. One line of evidence per row, not a re-read of
every file.

## Steps

1. Run the full checks the task needs (`instructions/testing.md`). Note the counts. If a hook changed:
   `node --test .claude/hooks/test/`.
2. Run the `best-practices-check` skill on the diff, and the reviewer agents the task names. Fix serious
   findings first.
3. Copy `.claude/templates/gate-report.md` to `.claude/logs/gates/<id>.md`. Fill every row with
   `PASS` or `N/A` plus evidence (the `N/A` reason must be real). Do the backup row last (step 7).
4. Update knowledge in the same change: `docs/design.md` if behaviour changed, then
   `knowledge/design-index.md`, `code-map.md`, `lessons.md`. Add a rule to `rules/` for any new kind of
   mistake. Fix `instructions/` if the workflow proved wrong.
5. Logs. Append one line to `.claude/logs/work-log.md` (date, task id, what changed) and one to
   `.claude/logs/usage-log.md` (date | task | model | effort | mode | usage from `/usage` | gate first
   time? | better setting next time).
6. Plans: tick the "done when" points in the plan, set `.claude/plans/current-task.json` to the next task
   (its `next` field), and write the next session's prompt from `templates/session-prompt.md` to
   `.claude/plans/next-session.md`. Write the next task's spec to `.claude/plans/tasks/<next>.md` if it
   does not exist.
7. Backup, never with `/MIR` (a mirror would delete the backup if the local folder were lost):

   ```
   $dst = "$env:USERPROFILE\OneDrive\Documents\card-switch-claude"
   robocopy private "$dst\private" /E
   robocopy .claude\plans "$dst\plans" /E
   robocopy .claude\logs "$dst\logs" /E
   ```

   Exit codes below 8 are success. Put the highest code in the gate's `backup` row ("robocopy exit 1"),
   then copy once more so the finished gate file is in the backup.

8. Check: `node .claude/hooks/finish-gate.mjs --check <id>` prints `Gate passes.` Hooks may not be active
   in a session that just created them, so run this yourself.
9. Reply with: what changed, the test result, anything left open, the commit commands (do not commit or
   push unless asked), the next prompt in a copyable block, and `TASK COMPLETE: <id>` on its own line.
   If anything is missing, say the task is **not** complete and why; do not write the phrase.
