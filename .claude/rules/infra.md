---
paths:
  - "infra/**"
---

Model to use: Sonnet 5.5 | Effort to use: medium | Mode: AUTO

# Terraform rules (`infra/`, design 42)

- **One way in.** Inbound only from one `/32`. Services stay on 127.0.0.1 and are reached through SSH.
- **It ends by itself.** Anything billed by the hour has a deadline fixed at its first start (lesson L54).
- **No secret, state, plan or `.tfvars` in git**, and none in user data: keys are made on the instance.
- **Ask before every `apply` and `destroy`**, with the plan and the cost per hour shown first.
- `terraform fmt -check`, `validate` and `test` pass; a new guard has a test in `infra/tests/`.
- After `destroy`, check each kind of resource in its own service, not by tag alone (lesson L56).
