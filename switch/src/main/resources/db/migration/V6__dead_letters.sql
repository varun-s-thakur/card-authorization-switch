-- An advice that its issuer has refused too often waits for a person. docs/design.md section 36.

ALTER TABLE saf
  -- How often the issuer has refused it since it was queued, or since a person put it back.
  ADD COLUMN refusals integer NOT NULL DEFAULT 0,
  DROP CONSTRAINT saf_state_known,
  ADD CONSTRAINT saf_state_known CHECK (state IN ('PENDING', 'DONE', 'DEAD_LETTER')),
  -- Never more than there were attempts. saf_attempts_range alone keeps those from being negative.
  ADD CONSTRAINT saf_refusals_range CHECK (refusals = 0 OR refusals BETWEEN 1 AND attempts),
  -- With the code of the last refusal. Names null itself: a CHECK passes when its result is null.
  ADD CONSTRAINT saf_dead_letter_was_refused
    CHECK (state <> 'DEAD_LETTER'
      OR (refusals > 0 AND response_code IS NOT NULL AND response_code NOT IN ('00', '94')));
