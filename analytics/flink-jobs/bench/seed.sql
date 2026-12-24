-- ADR-011 benchmark: the linked records every bulk record is validated against (1M accounts, their status, 10k
-- references already processed). Same data for the PostgreSQL and the YugabyteDB run; rows go in 100k at a time
-- (a distributed database keeps a transaction's provisional writes until it commits).
CREATE SCHEMA bulk_ref;
CREATE TABLE bulk_ref.account (account_id text PRIMARY KEY, currency char(3) NOT NULL, risk_level text NOT NULL);
CREATE TABLE bulk_ref.account_status (account_id text PRIMARY KEY, status text NOT NULL);
CREATE TABLE bulk_ref.processed_ref (external_ref text PRIMARY KEY, outcome text);
INSERT INTO bulk_ref.account SELECT 'ACC' || g, 'INR', CASE WHEN g % 10 = 0 THEN 'HIGH' WHEN g % 3 = 0 THEN 'MEDIUM' ELSE 'LOW' END FROM generate_series(0, 99999) g;
INSERT INTO bulk_ref.account SELECT 'ACC' || g, 'INR', CASE WHEN g % 10 = 0 THEN 'HIGH' WHEN g % 3 = 0 THEN 'MEDIUM' ELSE 'LOW' END FROM generate_series(100000, 199999) g;
INSERT INTO bulk_ref.account SELECT 'ACC' || g, 'INR', CASE WHEN g % 10 = 0 THEN 'HIGH' WHEN g % 3 = 0 THEN 'MEDIUM' ELSE 'LOW' END FROM generate_series(200000, 299999) g;
INSERT INTO bulk_ref.account SELECT 'ACC' || g, 'INR', CASE WHEN g % 10 = 0 THEN 'HIGH' WHEN g % 3 = 0 THEN 'MEDIUM' ELSE 'LOW' END FROM generate_series(300000, 399999) g;
INSERT INTO bulk_ref.account SELECT 'ACC' || g, 'INR', CASE WHEN g % 10 = 0 THEN 'HIGH' WHEN g % 3 = 0 THEN 'MEDIUM' ELSE 'LOW' END FROM generate_series(400000, 499999) g;
INSERT INTO bulk_ref.account SELECT 'ACC' || g, 'INR', CASE WHEN g % 10 = 0 THEN 'HIGH' WHEN g % 3 = 0 THEN 'MEDIUM' ELSE 'LOW' END FROM generate_series(500000, 599999) g;
INSERT INTO bulk_ref.account SELECT 'ACC' || g, 'INR', CASE WHEN g % 10 = 0 THEN 'HIGH' WHEN g % 3 = 0 THEN 'MEDIUM' ELSE 'LOW' END FROM generate_series(600000, 699999) g;
INSERT INTO bulk_ref.account SELECT 'ACC' || g, 'INR', CASE WHEN g % 10 = 0 THEN 'HIGH' WHEN g % 3 = 0 THEN 'MEDIUM' ELSE 'LOW' END FROM generate_series(700000, 799999) g;
INSERT INTO bulk_ref.account SELECT 'ACC' || g, 'INR', CASE WHEN g % 10 = 0 THEN 'HIGH' WHEN g % 3 = 0 THEN 'MEDIUM' ELSE 'LOW' END FROM generate_series(800000, 899999) g;
INSERT INTO bulk_ref.account SELECT 'ACC' || g, 'INR', CASE WHEN g % 10 = 0 THEN 'HIGH' WHEN g % 3 = 0 THEN 'MEDIUM' ELSE 'LOW' END FROM generate_series(900000, 999999) g;
INSERT INTO bulk_ref.account_status SELECT 'ACC' || g, CASE WHEN g % 500 = 0 THEN 'FROZEN' ELSE 'ACTIVE' END FROM generate_series(0, 99999) g;
INSERT INTO bulk_ref.account_status SELECT 'ACC' || g, CASE WHEN g % 500 = 0 THEN 'FROZEN' ELSE 'ACTIVE' END FROM generate_series(100000, 199999) g;
INSERT INTO bulk_ref.account_status SELECT 'ACC' || g, CASE WHEN g % 500 = 0 THEN 'FROZEN' ELSE 'ACTIVE' END FROM generate_series(200000, 299999) g;
INSERT INTO bulk_ref.account_status SELECT 'ACC' || g, CASE WHEN g % 500 = 0 THEN 'FROZEN' ELSE 'ACTIVE' END FROM generate_series(300000, 399999) g;
INSERT INTO bulk_ref.account_status SELECT 'ACC' || g, CASE WHEN g % 500 = 0 THEN 'FROZEN' ELSE 'ACTIVE' END FROM generate_series(400000, 499999) g;
INSERT INTO bulk_ref.account_status SELECT 'ACC' || g, CASE WHEN g % 500 = 0 THEN 'FROZEN' ELSE 'ACTIVE' END FROM generate_series(500000, 599999) g;
INSERT INTO bulk_ref.account_status SELECT 'ACC' || g, CASE WHEN g % 500 = 0 THEN 'FROZEN' ELSE 'ACTIVE' END FROM generate_series(600000, 699999) g;
INSERT INTO bulk_ref.account_status SELECT 'ACC' || g, CASE WHEN g % 500 = 0 THEN 'FROZEN' ELSE 'ACTIVE' END FROM generate_series(700000, 799999) g;
INSERT INTO bulk_ref.account_status SELECT 'ACC' || g, CASE WHEN g % 500 = 0 THEN 'FROZEN' ELSE 'ACTIVE' END FROM generate_series(800000, 899999) g;
INSERT INTO bulk_ref.account_status SELECT 'ACC' || g, CASE WHEN g % 500 = 0 THEN 'FROZEN' ELSE 'ACTIVE' END FROM generate_series(900000, 999999) g;
INSERT INTO bulk_ref.processed_ref SELECT 'REF' || g, 'ACCEPTED' FROM generate_series(0, 9999) g;
ANALYZE;
