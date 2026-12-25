-- What has to be undone at an issuer, and the states that go with it. docs/design.md sections 30
-- and 31.

-- All seven states at once. REVERSING is reached from T15 on.
ALTER TABLE journal
  DROP CONSTRAINT journal_state_known,
  DROP CONSTRAINT journal_forwarded_has_issuer,
  DROP CONSTRAINT journal_approved_has_code,
  ADD CONSTRAINT journal_state_known
    CHECK (state IN ('REFUSED', 'FORWARDED', 'APPROVED', 'DECLINED', 'TIMED_OUT', 'REVERSING',
                     'REVERSED')),
  -- A CHECK passes when its result is null, so each of these names null itself.
  ADD CONSTRAINT journal_forwarded_has_issuer
    CHECK (state NOT IN ('FORWARDED', 'APPROVED', 'DECLINED', 'TIMED_OUT', 'REVERSING', 'REVERSED')
      OR (issuer_id IS NOT NULL AND issuer_stan IS NOT NULL AND issuer_transmitted_at IS NOT NULL)),
  ADD CONSTRAINT journal_approved_has_code
    CHECK (state NOT IN ('APPROVED', 'REVERSING')
      OR (response_code IS NOT NULL AND response_code = '00' AND auth_code IS NOT NULL)),
  ADD CONSTRAINT journal_timed_out_has_code
    CHECK (state <> 'TIMED_OUT'
      OR (response_code IS NOT NULL AND response_code = '68' AND auth_code IS NULL)),
  -- It keeps what it had, as TIMED_OUT or as REVERSING.
  ADD CONSTRAINT journal_reversed_has_code
    CHECK (state <> 'REVERSED'
      OR (response_code IS NOT NULL
        AND ((response_code = '68' AND auth_code IS NULL)
          OR (response_code = '00' AND auth_code IS NOT NULL))));

-- One reversal advice for each authorization that has to be undone. Sent again until the issuer
-- confirms it. This queue has no cap, on purpose: each row is money that an issuer may hold, so none
-- may be dropped or refused. It gets at most one row for each authorization.
CREATE TABLE saf (
  id              bigint      GENERATED ALWAYS AS IDENTITY CONSTRAINT saf_pkey PRIMARY KEY,
  journal_id      bigint      NOT NULL CONSTRAINT saf_journal_fkey REFERENCES journal (id)
                              CONSTRAINT saf_journal_key UNIQUE,
  issuer_id       text        NOT NULL CONSTRAINT saf_issuer_fkey REFERENCES issuer (id),
  state           text        NOT NULL,
  reason          text        NOT NULL,
  -- Fields 11 and 7 of the advice, the same in every repeat.
  stan            text        NOT NULL,
  transmitted_at  timestamptz NOT NULL,
  -- How often it was claimed.
  attempts        integer     NOT NULL,
  next_attempt_at timestamptz NOT NULL,
  -- The code that finished it.
  response_code   text,
  created_at      timestamptz NOT NULL,
  updated_at      timestamptz NOT NULL,

  CONSTRAINT saf_state_known CHECK (state IN ('PENDING', 'DONE')),
  CONSTRAINT saf_reason_known
    CHECK (reason IN ('timeout', 'link_lost', 'unusable_answer', 'acquirer_reversal', 'recovered')),
  CONSTRAINT saf_stan_format CHECK (stan ~ '^[0-9]{6}$'),
  CONSTRAINT saf_attempts_range CHECK (attempts >= 0),
  CONSTRAINT saf_pending_has_no_code CHECK (state <> 'PENDING' OR response_code IS NULL),
  CONSTRAINT saf_done_has_code
    CHECK (state <> 'DONE' OR (response_code IS NOT NULL AND response_code IN ('00', '94')))
);

-- Serves the claim: the advice of one issuer that has been due for longest.
CREATE INDEX saf_due ON saf (issuer_id, next_attempt_at, id) WHERE state = 'PENDING';
