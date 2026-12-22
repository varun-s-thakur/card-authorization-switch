---
name: milestone-review
description: Review a finished milestone end to end before its pull request: build, tests, done-when points, design versus code, and what to write for interview notes. Use for the last task of each milestone (T05, T11, T17, T23, T29, T35, T43).
---

Model to use: Opus 5.5 | Effort to use: high | Mode: AUTO

# milestone-review

## Steps

1. Full build and every test, with the counts (use `test-runner` for the output). Docker must be running.
   For milestone 3, run the chaos test as the plan says (10 runs in a row, once on all CPUs and once
   limited to 2) and record every seed.
2. Walk the milestone's "done when" points one by one and show evidence for each. Anything unproven is
   reported as open, not assumed.
3. Compare `docs/design.md` with the code: every rule in the milestone's sections has a test, and no
   behaviour exists that the design does not describe. Fix the doc or the code; update
   `knowledge/design-index.md` and `knowledge/code-map.md`.
4. Run `best-practices-reviewer` over the whole milestone diff, and `concurrency-reviewer` if any thread,
   lock, state or SAF code changed. Handle every finding.
5. Public-repo check: no employer or client names, no personal notes, no full card numbers,
   no secrets, nothing from `private/` in tracked files (`git grep` for each).
6. Write 3 or 4 likely interview questions for the milestone, each with a short answer drawn from the real
   code and measurements, to `private/interview-notes.md` (git-ignored; never into tracked files).
7. Prepare the pull request description (what changed, why, tests with counts, design sections touched,
   open points) and the commit commands. The user commits, pushes and merges.
8. Finish with `finish-task`.

## Do not

- Do not declare the milestone done while a "done when" point lacks evidence.
- Do not put interview notes anywhere except `private/`.
