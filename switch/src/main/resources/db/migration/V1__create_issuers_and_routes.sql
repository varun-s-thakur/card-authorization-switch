-- Where a card goes. docs/design.md section 20.

CREATE TABLE issuer (
  id   text    CONSTRAINT issuer_pkey PRIMARY KEY
               CONSTRAINT issuer_id_format CHECK (id ~ '^[A-Z0-9_]{1,20}$'),
  host text    NOT NULL CONSTRAINT issuer_host_present CHECK (host <> ''),
  port integer NOT NULL CONSTRAINT issuer_port_range CHECK (port BETWEEN 1 AND 65535)
);

CREATE TABLE route (
  id        bigint  GENERATED ALWAYS AS IDENTITY CONSTRAINT route_pkey PRIMARY KEY,
  -- Exactly 8 digits, both ends included.
  bin_low   integer NOT NULL,
  bin_high  integer NOT NULL,
  issuer_id text    NOT NULL CONSTRAINT route_issuer_fkey REFERENCES issuer (id),
  CONSTRAINT route_bins CHECK (bin_low BETWEEN 10000000 AND bin_high AND bin_high <= 99999999),
  -- A card never has two issuers.
  CONSTRAINT route_no_overlap EXCLUDE USING gist (int4range(bin_low, bin_high, '[]') WITH &&)
);
