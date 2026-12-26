-- The reversals that acquirers asked for, and what finds unfinished rows. docs/design.md sections 32
-- and 34.

-- One row for each 0400 that was answered 00. The row in journal has the card, not this one.
CREATE TABLE reversal (
  id             bigint      GENERATED ALWAYS AS IDENTITY CONSTRAINT reversal_pkey PRIMARY KEY,
  -- Of the 0400 itself, not of the 0100 that it undoes.
  acquirer_id    text        NOT NULL,
  stan           text        NOT NULL,
  transmitted_at timestamptz NOT NULL,
  journal_id     bigint      NOT NULL CONSTRAINT reversal_journal_fkey REFERENCES journal (id),
  received_at    timestamptz NOT NULL,

  -- A copy of an 0400 is known by this, and an 0400 for something else with a used key too.
  CONSTRAINT reversal_idempotency_key UNIQUE (acquirer_id, stan, transmitted_at),

  CONSTRAINT reversal_acquirer_id_format CHECK (acquirer_id ~ '^[0-9]{11}$'),
  CONSTRAINT reversal_stan_format CHECK (stan ~ '^[0-9]{6}$')
);

-- Serves the sweep: the rows that have been FORWARDED for longest. Nearly every row leaves that state
-- within seconds, so this stays small.
CREATE INDEX journal_unfinished ON journal (updated_at) WHERE state = 'FORWARDED';
