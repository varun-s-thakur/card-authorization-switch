-- The searches of the ops console, which must not read a whole table in the database that payments
-- wait for (docs/design.md section 47). Partial where most rows would never be searched for: an
-- approved payment then costs nothing in the indexes of the state and the code.

-- The newest first, and a time range. The console's cursor is this pair.
CREATE INDEX journal_received ON journal (received_at, id);
CREATE INDEX journal_rrn ON journal (rrn);
-- The last 4 digits, which is all that anyone may search for of a card number.
CREATE INDEX journal_last4 ON journal (right(pan_masked, 4), received_at, id);
-- FORWARDED has journal_unfinished. The newest APPROVED ones are found with journal_received.
CREATE INDEX journal_state ON journal (state, received_at, id)
  WHERE state NOT IN ('APPROVED', 'FORWARDED');
CREATE INDEX journal_code ON journal (response_code, received_at, id) WHERE response_code <> '00';

-- What belongs to one transaction.
CREATE INDEX journal_event_journal ON journal_event (journal_id);
CREATE INDEX reversal_journal ON reversal (journal_id);

-- The advices of all issuers that are not done, the oldest first. saf_open starts with the issuer.
CREATE INDEX saf_waiting ON saf (state, created_at, id) WHERE state <> 'DONE';
