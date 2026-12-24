-- The read side signs in as its own roles (db-init), which own nothing here. Without these grants every query of
-- qry-svc and replay-engine was refused (found 2026-12-24 on YugabyteDB 2.25.1).
GRANT USAGE ON SCHEMA read TO difme_reader, trino;
GRANT SELECT ON read.payment_view, read.account_view TO difme_reader, trino;
-- Trino's catalog "settlements"
GRANT USAGE ON SCHEMA settlement TO trino;
GRANT SELECT ON settlement.reservation, settlement.instruction TO trino;
