Model to use: Haiku 5.5 | Effort to use: low | Mode: AUTO

# Gate: <task id> <title>

Copy to `.claude/logs/gates/<id>.md`. Date: <YYYY-MM-DD>. Branch: <name>. Settings used: <model> / <effort> / <mode>.

Result is `PASS` or `N/A`. Every row needs evidence; `N/A` needs a reason (8 characters or more). An
empty, `TBD`, `TODO` or `<...>` evidence cell fails the gate. `finish-gate.mjs` reads this table, so keep
the three columns: Row, Result, Evidence. Check by hand: `node .claude/hooks/finish-gate.mjs --check <id>`.

| Row            | Result | Evidence                                                                                                                                                                       |
| -------------- | ------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| tests          |        | Full build green after the last code change: test counts, result files newer than sources. `N/A` only if no code changed                                                       |
| best-practices |        | `best-practices-check` ran on the diff: findings and what was done                                                                                                             |
| hooks          |        | No hook bypassed; `node --test` result if a hook changed (required then), else `N/A` with reason                                                                               |
| instructions   |        | The workflow was followed; file changed, or "no change"                                                                                                                        |
| rules          |        | A new kind of mistake became a rule: file changed, or "no change"                                                                                                              |
| knowledge      |        | `design.md` updated in the same change if behaviour changed; index, code map, lessons still correct: sections touched                                                          |
| skills         |        | Every skill named in the task was used: names                                                                                                                                  |
| agents         |        | Every reviewer named in the task ran and its findings were handled: verdict per agent                                                                                          |
| templates      |        | Spec, gate report and next prompt follow their templates: "yes"                                                                                                                |
| plans          |        | Every "done when" point ticked in `private/PLAN.md`; `current-task.json` moved to the next task: task ids                                                                      |
| logs           |        | Line in `work-log.md` and in `usage-log.md` for this task: "yes"                                                                                                               |
| next-session   |        | `.claude/plans/next-session.md` written: "yes"                                                                                                                                 |
| backup         |        | `private/`, `plans/` and `logs/` copied to OneDrive, this gate file included: "robocopy exit <code>" (below 8)                                                                 |
| ui             | N/A    | Console tasks only: screenshots in `logs/gates/<id>/` at 1280 and 768 px, no console errors, loading/empty/error states seen, axe check passed. Other tasks: `N/A` with reason |

## Notes

Open points, things skipped and why, anything unverified.
