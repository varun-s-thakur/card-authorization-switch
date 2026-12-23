Model to use: Haiku 5.5 | Effort to use: low | Mode: AUTO

# Task <id>: <title>

Copy to `.claude/plans/tasks/<id>.md`. Written by the design task of the milestone (or by S0 for T01).
A spec must let a fresh session start without asking what the author meant.

|                       |                                                   |
| --------------------- | ------------------------------------------------- |
| Milestone             | <number and name>                                 |
| Model / effort / mode | <Sonnet 5.5 / medium / AUTO> and why, in one line |
| Branch                | <name>                                            |
| Depends on            | <task ids, or none>                               |

## Goal

One sentence.

## Read first

- `docs/design.md` sections <numbers> (find the lines in `knowledge/design-index.md`)
- <code files or classes, via `knowledge/code-map.md`>
- `knowledge/lessons.md`: <entries>

## Scope

What to build, in order. Name the classes, tables, endpoints or files. Say what is **out of scope**.

## Approach

The decisions already made, with the reason. If the approach proves wrong, stop and say so.

## Tests

What must be tested, including the failure cases. Name the test classes and what each proves.

## Use

- Skills: <names>
- Agents: <names>, chosen by task type (`best-practices-reviewer` for any `switch/src/main` change; also
  `concurrency-reviewer` for threads, locks, state or SAF)

## Done when

- [ ] <point from the plan>
- [ ] Full build green; gate file complete; next-session prompt written
