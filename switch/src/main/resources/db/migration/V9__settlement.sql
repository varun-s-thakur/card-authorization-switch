-- What has been put into a settlement file. docs/design.md section 48. The amounts are not copied:
-- the columns of journal that a file holds never change once a row was approved.

-- One row for each day that was settled.
CREATE TABLE settlement (
  business_date date        NOT NULL CONSTRAINT settlement_pkey PRIMARY KEY,
  created_at    timestamptz NOT NULL
);

CREATE TABLE settlement_item (
  id            bigint GENERATED ALWAYS AS IDENTITY CONSTRAINT settlement_item_pkey PRIMARY KEY,
  business_date date   NOT NULL
                       CONSTRAINT settlement_item_settlement_fkey REFERENCES settlement (business_date),
  -- No foreign key, on purpose. Its check would lock each journal row until the whole day is
  -- committed, and the switch locks rows to finish a reversal. The ids are selected from journal by
  -- the statement that writes them, and no row of journal is ever deleted.
  journal_id    bigint NOT NULL,
  kind          text   NOT NULL,

  -- Each movement of money is in one file, once.
  CONSTRAINT settlement_item_movement_key UNIQUE (journal_id, kind),
  CONSTRAINT settlement_item_kind_known CHECK (kind IN ('SALE', 'REVERSAL'))
);

-- Serves the reading of one day's file, in its order.
CREATE INDEX settlement_item_day ON settlement_item (business_date, kind DESC, journal_id);
