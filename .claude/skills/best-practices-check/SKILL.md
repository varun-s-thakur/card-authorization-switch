---
name: best-practices-check
description: Check the files changed in this task against the project's rules in .claude/rules. Use once per task, on the diff, before the finish gate, and whenever the user asks for a best-practices review. Reports file, line, rule, severity and fix.
---

Model to use: Sonnet 5.5 | Effort to use: medium | Mode: AUTO

# best-practices-check

Layer 3 of the best-practices system. Layer 1 (compiler flags, Spotless, Error Prone) and layer 2
(`rules/` loaded on edit) already ran; this catches what they cannot, once, on the diff.

## Steps

1. Get the file list: `.claude/logs/touched-files.txt` (written by the track-changes hook), plus
   `git status --short` for files changed through the shell.
2. Match each file to its rule file by the `paths:` frontmatter in `.claude/rules/*.md`
   (`java.md`, `concurrency.md`, `sql-jdbc.md`, `gradle.md`, `testing.md`; `react-ts.md` and `infra.md`
   once they exist). Read only the rule files that match.
3. Check each file against its rules. For `switch/src/main` changes, hand the list to the
   `best-practices-reviewer` agent (and `concurrency-reviewer` for threads, locks, state or SAF) instead
   of reading everything here, and ask for file, line, rule and severity only.
4. Also check, for every file: no employer or client names, no personal notes, no full card
   number, no secrets, no content from `private/`.
5. Report as a table:

   | File:line | Rule | Severity | Fix |
   | --------- | ---- | -------- | --- |

   Severity: **serious** (breaks a `CLAUDE.md` rule, loses money or data, races, leaks a PAN), **normal**,
   **nit**.

6. Fix every serious finding before the gate. Fix the rest, or write each down with its reason in the
   gate's `best-practices` row.

## Do not

- Do not restate rules the build already enforces.
- Do not review files outside the diff.
