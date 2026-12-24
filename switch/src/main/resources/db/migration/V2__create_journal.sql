-- One row for each authorization request, and its history. docs/design.md sections 20 to 22.

-- The switch's own trace numbers, for the messages it sends to issuers.
CREATE SEQUENCE issuer_stan_seq MINVALUE 1 MAXVALUE 999999 CYCLE;

CREATE TABLE journal (
  id                    bigint      GENERATED ALWAYS AS IDENTITY CONSTRAINT journal_pkey PRIMARY KEY,
  acquirer_id           text        NOT NULL,
  stan                  text        NOT NULL,
  transmitted_at        timestamptz NOT NULL,
  state                 text        NOT NULL,
  pan_masked            text        NOT NULL,
  pan_ciphertext        bytea       NOT NULL,
  pan_hash              bytea       NOT NULL,
  pan_key_version       smallint    NOT NULL,
  processing_code       text        NOT NULL,
  amount                bigint      NOT NULL,
  currency              text        NOT NULL,
  local_time            text        NOT NULL,
  local_date            text        NOT NULL,
  rrn                   text        NOT NULL,
  terminal_id           text        NOT NULL,
  merchant_id           text        NOT NULL,
  issuer_id             text        CONSTRAINT journal_issuer_fkey REFERENCES issuer (id),
  issuer_stan           text,
  issuer_transmitted_at timestamptz,
  response_code         text,
  auth_code             text,
  received_at           timestamptz NOT NULL,
  updated_at            timestamptz NOT NULL,

  -- A copy of a request can't be stored twice, so it can't be forwarded twice.
  CONSTRAINT journal_idempotency_key UNIQUE (acquirer_id, stan, transmitted_at),
  CONSTRAINT journal_issuer_key UNIQUE (issuer_id, issuer_stan, issuer_transmitted_at),

  CONSTRAINT journal_state_known
    CHECK (state IN ('REFUSED', 'FORWARDED', 'APPROVED', 'DECLINED')),
  -- A CHECK passes when its result is null, so each of these names null itself.
  CONSTRAINT journal_forwarded_has_issuer
    CHECK (state NOT IN ('FORWARDED', 'APPROVED', 'DECLINED')
      OR (issuer_id IS NOT NULL AND issuer_stan IS NOT NULL AND issuer_transmitted_at IS NOT NULL)),
  CONSTRAINT journal_approved_has_code
    CHECK (state <> 'APPROVED'
      OR (response_code IS NOT NULL AND response_code = '00' AND auth_code IS NOT NULL)),
  CONSTRAINT journal_not_approved_has_code
    CHECK (state NOT IN ('REFUSED', 'DECLINED')
      OR (response_code IS NOT NULL AND response_code <> '00')),

  -- Never a full card number: at least two stars, and room for no more than 10 digits.
  CONSTRAINT journal_pan_is_masked CHECK (pan_masked ~ '^[0-9]{6}[*]{2,9}[0-9]{4}$'),
  -- 12 bytes of nonce, 12 to 19 digits, 16 bytes of tag.
  CONSTRAINT journal_pan_ciphertext_length CHECK (octet_length(pan_ciphertext) BETWEEN 40 AND 47),
  CONSTRAINT journal_pan_hash_length CHECK (octet_length(pan_hash) = 32),
  CONSTRAINT journal_pan_key_version_range CHECK (pan_key_version >= 1),

  CONSTRAINT journal_acquirer_id_format CHECK (acquirer_id ~ '^[0-9]{11}$'),
  CONSTRAINT journal_stan_format CHECK (stan ~ '^[0-9]{6}$'),
  CONSTRAINT journal_processing_code_format CHECK (processing_code ~ '^[0-9]{6}$'),
  CONSTRAINT journal_amount_range CHECK (amount BETWEEN 0 AND 999999999999),
  CONSTRAINT journal_currency_format CHECK (currency ~ '^[0-9]{3}$'),
  CONSTRAINT journal_local_time_format CHECK (local_time ~ '^[0-9]{6}$'),
  CONSTRAINT journal_local_date_format CHECK (local_date ~ '^[0-9]{4}$'),
  CONSTRAINT journal_rrn_length CHECK (length(rrn) = 12),
  CONSTRAINT journal_terminal_id_length CHECK (length(terminal_id) = 8),
  CONSTRAINT journal_merchant_id_length CHECK (length(merchant_id) = 15),
  CONSTRAINT journal_issuer_stan_format CHECK (issuer_stan ~ '^[0-9]{6}$'),
  CONSTRAINT journal_response_code_length CHECK (length(response_code) = 2),
  CONSTRAINT journal_auth_code_length CHECK (length(auth_code) = 6)
);

-- Only ever added to.
CREATE TABLE journal_event (
  id         bigint      GENERATED ALWAYS AS IDENTITY CONSTRAINT journal_event_pkey PRIMARY KEY,
  journal_id bigint      NOT NULL CONSTRAINT journal_event_journal_fkey REFERENCES journal (id),
  at         timestamptz NOT NULL,
  event      text        NOT NULL CONSTRAINT journal_event_name_format
                         CHECK (event ~ '^[a-z_]{1,40}$'),
  -- Both null for an event that changed nothing.
  from_state text,
  to_state   text,
  detail     text        CONSTRAINT journal_event_detail_length CHECK (length(detail) <= 200)
);
