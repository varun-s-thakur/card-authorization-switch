-- The database user of the ops console, who can read what the console shows and nothing else
-- (docs/design.md section 47). For psql, as the owner of the tables, after `switch migrate`:
--   CONSOLE_DB_PASSWORD=... psql -v ON_ERROR_STOP=1 --single-transaction -f console-reader.sql
-- Safe to run again, which also sets the password again. Compose and the tests both run this file.

-- From the environment, so that it is on no command line.
\set password ''
\getenv password CONSOLE_DB_PASSWORD
SELECT :'password' = '' AS no_password \gset
\if :no_password
  \warn 'set CONSOLE_DB_PASSWORD'
  -- psql has no command that ends it with an error.
  DO $$ BEGIN RAISE EXCEPTION 'console_reader needs a password'; END $$;
  \quit
\endif

SELECT 'CREATE ROLE console_reader'
  WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'console_reader') \gexec
ALTER ROLE console_reader LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS
  CONNECTION LIMIT 10 PASSWORD :'password';

-- The rights below are what protects. These settings are a second line: a session can change them.
ALTER ROLE console_reader SET default_transaction_read_only = on;
ALTER ROLE console_reader SET statement_timeout = '5s';
ALTER ROLE console_reader SET lock_timeout = '2s';
-- A plan made once for any state can't use an index that leaves some states out.
ALTER ROLE console_reader SET plan_cache_mode = 'force_custom_plan';

-- Column by column where a table holds more than the console shows: the encrypted card number and
-- its hash, and where an issuer listens. A new column can't be read until it is named here.
REVOKE ALL ON ALL TABLES IN SCHEMA public FROM console_reader;
-- Everyone may make temporary tables unless told otherwise. Nothing here uses them.
REVOKE TEMPORARY ON DATABASE :"DBNAME" FROM PUBLIC;
GRANT SELECT (id) ON issuer TO console_reader;
GRANT SELECT (id, acquirer_id, stan, transmitted_at, state, pan_masked, processing_code, amount,
  currency, local_time, local_date, rrn, terminal_id, merchant_id, issuer_id, issuer_stan,
  issuer_transmitted_at, response_code, auth_code, received_at, updated_at)
  ON journal TO console_reader;
GRANT SELECT ON journal_event, saf, reversal TO console_reader;
