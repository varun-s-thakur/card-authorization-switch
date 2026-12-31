---
paths:
  - "**/*.sql"
  - "**/Journal*.java"
  - "**/Saf*.java"
  - "**/Database*.java"
---

Model to use: Sonnet 5.5 | Effort to use: medium | Mode: AUTO

# SQL and JDBC rules (PostgreSQL 18, Flyway, HikariCP)

## Statements

- **Bind parameters only.** No string concatenation into SQL, ever, including table names that come
  from input.
- **Compare-and-set state changes:** `UPDATE ... SET state = ? WHERE id = ? AND state = ?`, and check
  the returned row count. Zero rows means the caller lost the race: record an event, send nothing. In
  PostgreSQL 18, `RETURNING OLD.state, NEW.state` can return both sides in one statement.
- **Idempotency lives in a unique index**, not in memory. Insert and handle the unique violation
  (`ON CONFLICT DO NOTHING` plus a row-count check, or catch SQLState `23505`).
- **SAF and other queues:** `SELECT ... FOR UPDATE SKIP LOCKED` with a `LIMIT`. SKIP LOCKED gives a
  deliberately inconsistent view; that is fine for a queue, wrong for anything that must see every row.
- Every polling query has an index that serves its `WHERE` and `ORDER BY`. Check with `EXPLAIN`.
- Select the columns you need; no `SELECT *` in application code.
- **A statement that fills the table it looks in** uses `EXCEPT` or `INTERSECT`, not `NOT EXISTS`: planned for an empty
  table, it can reread the growing table for every row (L75). Time it from the empty state.

## Transactions and connections

- **One step, one statement, `autoCommit` on:** a state change and its event row go in one `WITH` statement
  (design section 21).
- **`ON CONFLICT DO NOTHING` undoes nothing else.** In a `WITH` statement the other parts still commit. Leave it out where
  they must fail together, and handle `23505`, which rolls the whole statement back (design section 32).
- **Two rows in one step:** lock and check both before the first is changed (`SELECT ... FOR UPDATE` as the first part of the
  `WITH`). A compare-and-set on the second row alone lets the first commit when it loses (lesson L25).
- **A statement that waited sees the old rows.** If it waits for a lock on one table, a row of another that came to match
  meanwhile stays invisible to it. Zero rows can then mean "too early": look again with a new statement (lesson L39).
- **Never log a database error's text:** it can quote the row. Log the SQLState and the exception class.
- **Short transactions.** No network call, sleep or wait inside one. Persist first, commit, then send.
- If a commit fails or its outcome is unknown, send nothing (see `CLAUDE.md` rule 1).
- Set `autoCommit` deliberately; commit or roll back on every path; close in try-with-resources.
- Every call has a timeout: Hikari `connectionTimeout` and `maxLifetime`, `statement_timeout` and
  `lock_timeout` on the server, `socketTimeout` and `connectTimeout` in the driver. `Database` sets them as
  properties, not `DB_URL` (design section 23). `Statement.setQueryTimeout` is not used.
- Pool size is a decision recorded in `design.md`, not the default.
- **`LISTEN` uses one dedicated connection outside the pool**, held for the life of the process, and it
  reconnects and re-`LISTEN`s after a failure. `NOTIFY` payloads must stay under 8000 bytes: send a key,
  not data. Notifications are delivered only after the sending transaction commits, and a full queue
  makes the sender's commit fail. A notification is a hint to refresh, never the only source of truth:
  reload on startup and on reconnect.

## Schema

- `timestamptz` for every instant. JVM and database sessions run in UTC (`-Duser.timezone=UTC`,
  `SET TIME ZONE 'UTC'` or the URL option), so no Windows time-zone name ever reaches the server.
- Money as `bigint` minor units plus a currency column. PAN: ciphertext (`bytea`) plus HMAC hash for
  matching, and the first 6 and last 4 as masked text. No full PAN column.
- Constraints in the schema: `NOT NULL`, `CHECK` on state values, foreign keys, unique keys.
- Primary keys: `bigint` identity, or `uuidv7()` (new in PostgreSQL 18) when ids are made outside the
  database. Say which in `design.md`.

## Migrations (Flyway)

- Append-only once committed: never edit a tracked `V` file; add a new one. The guard hook enforces it.
- One concern per migration; name it for what it does (`V3__add_saf_retry_columns.sql`).
- Test migrations from scratch in the integration tests (Testcontainers `postgres:18-alpine`), never
  against the local service on port 5432.
