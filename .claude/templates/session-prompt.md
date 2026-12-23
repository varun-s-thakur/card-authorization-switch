Model to use: Haiku 5.5 | Effort to use: low | Mode: AUTO

# Session prompt template

Fill in and save as `.claude/plans/next-session.md`, then print the same text in the reply (the outer
text and the inner code block). The prompt must work on its own: the new session knows nothing about the
previous one. Fill every field; no `<...>` may stay in the result.

````
Before pasting: open <repo path>. Set model <X>, effort <Y>, mode <Z>.
Terminal version: claude --model <alias> --effort <level> --permission-mode <plan|auto|manual> -n "<id>"

```
Task <id>: <title>.

Follow CLAUDE.md and run the start-task skill. First show me the recommended model, effort and mode
against what is active now, and wait for my "go".

Goal: <one sentence>
Spec: .claude/plans/tasks/<id>.md
State: branch <name>, last task <id> <result>, open points: <list or none>
Read: design.md sections <numbers>; <files>
Use: skills <names>; agents <names>
Done when: <the points from the plan>

Finish with the finish-task skill: go through every row of the gate, write the next session's prompt,
and only then write TASK COMPLETE: <id>. Don't commit or push unless I ask.
```
````

## Mode names for the terminal flag

| Mode in the plan | `--permission-mode` |
| ---------------- | ------------------- |
| PLAN             | `plan`              |
| AUTO             | `auto`              |
| MANUAL           | `default`           |

## Model names for the terminal flag

`haiku`, `sonnet`, `opus`, `fable`.
