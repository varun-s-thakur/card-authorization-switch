Model to use: Sonnet 5.5 | Effort to use: medium | Mode: AUTO

# Git: branches, commits, pull requests, approvals

Read before any git work. The repo is **public**: everything tracked is world-readable.

## What is never tracked

`private/`, `.claude/logs/`, `.claude/plans/`, `.claude/settings.local.json`, `.env` and key files,
build output, IDE folders. `.gitignore` covers them; check `git status` before every commit anyway.
Tracked files contain no employer or client names, no personal notes, and nothing copied from
`private/`.

## Branches

- `main` is protected by habit: nothing is committed to it directly after the first push.
- One branch per task: `t04a-framing`, `t13-issuer-timeout`. Each gets its own pull request. That of a
  milestone review task (T05, T11, ...) holds what the review changed and describes the whole milestone.
- The user makes the **first push** of `main` themselves, after checking `git status`. From then on the
  guard hook blocks any push to `main`.

## Commits

- Commit only when the user asks. Never amend or rewrite commits that were pushed. Never force-push (the
  guard hook blocks it).
- Message: imperative, 72 characters or fewer in the first line, then a short why. One logical change per
  commit; a design change and the code for it can be one commit.
- Add the attribution line the session's system reminder asks for.
- Check before committing: `git status`, `git diff --stat`, and a look for card-like numbers or secrets.
- Run `.\gradlew.bat build` right before the commit: an editor may have rewritten files since the gate.
- After a push, check that the CI run for that commit is green before building on the branch.

## Pull requests

- Opened only when the user asks. `gh` is not installed yet (T05 adds it); the browser works too.
- Description: what changed and why, how it was tested (test counts), design sections touched, open
  points. No private notes.
- The user merges. Claude never merges.

## What needs approval

| Action                                              | Approval                                                |
| --------------------------------------------------- | ------------------------------------------------------- |
| `git commit`                                        | Only when asked                                         |
| `git push` (feature branch)                         | Asked every time (hook + settings)                      |
| Push to `main`                                      | Blocked after the first push                            |
| Force push                                          | Blocked                                                 |
| Editing a migration git already tracks              | Blocked; add a new `V` file                             |
| `terraform apply` / `destroy`, AWS create or delete | Asked every time; show the plan and expected cost first |

## Migrations

Flyway migrations are append-only once committed. A mistake in `V3__x.sql` is fixed by `V4__fix.sql`.
The check is on what git tracks, so an uncommitted migration can still be edited.
