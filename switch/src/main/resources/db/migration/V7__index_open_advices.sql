-- The read of the queue for the metrics (docs/design.md section 39): finished advices stay in the
-- table for good, and it must not read them.
CREATE INDEX saf_open ON saf (issuer_id, state, created_at) WHERE state <> 'DONE';
