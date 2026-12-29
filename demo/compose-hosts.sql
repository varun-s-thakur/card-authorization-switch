-- Inside compose.yaml the issuers are services of their own, not this machine. Run after routes.sql,
-- which puts the hosts back for a switch that runs on the host.
UPDATE issuer SET host = 'issuer-a' WHERE id = 'ISSUER_A';
UPDATE issuer SET host = 'issuer-b' WHERE id = 'ISSUER_B';
