-- The two issuers of the demo and their card ranges (docs/design.md section 29). Run it once the
-- switch has made the tables, then start the switch again: it reads the issuers at the start.
-- Safe to run twice.

INSERT INTO issuer (id, host, port)
VALUES ('ISSUER_A', '127.0.0.1', 9001), ('ISSUER_B', '127.0.0.1', 9002)
ON CONFLICT (id) DO UPDATE SET host = EXCLUDED.host, port = EXCLUDED.port;

-- Card numbers of 8-digit BIN 99000100 to 99000199 go to A, 99000200 to 99000299 to B.
INSERT INTO route (bin_low, bin_high, issuer_id)
VALUES (99000100, 99000199, 'ISSUER_A'), (99000200, 99000299, 'ISSUER_B')
ON CONFLICT DO NOTHING;
