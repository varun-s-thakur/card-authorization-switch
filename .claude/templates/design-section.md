Model to use: Haiku 5.5 | Effort to use: low | Mode: AUTO

# Design section template

Each section of `docs/design.md` follows this shape. After adding or changing one, update
`knowledge/design-index.md` (section number, line range, when to read).

```
## <N>. <Title>

**Decision.** What we do, in one or two sentences.

**Why.** The reason, and the alternative that was rejected with its reason.

**Behaviour.** The rules a reader can test: inputs, outputs, states, failure cases, timeouts, caps and
the policy when a cap is hit. Use a table for states or message formats.

**Failure modes.** What breaks, how we notice, what happens next.

**Tests.** Which tests prove each rule (names, once they exist).

**Open questions.** Anything not decided yet, and who decides.
```

Rules for the text: public ISO 8583 only, no employer or client material, plain words, numbers with
units. Behaviour changes in code update the matching section in the same change.
