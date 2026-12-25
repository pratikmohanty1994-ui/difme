-- YugabyteDB hashes the first column of a key and of an index, and nothing else. Both parts were found with cluster run 27
-- (2026-12-25) and measured on YugabyteDB 2.25.1 with 24 writers. PostgreSQL is indifferent to them.
--
-- 1. The inbox. ON CONFLICT looks for the event under the hashed part of the key; with "consumer" there, every event of a
--    service waited for every other one: with one writer 705 events a second, with two 23, with three none, and tens of
--    thousands of deadlock probes. With the event first: 2000. The table is rewritten: on a database in use, stop
--    projection-svc while this runs.
ALTER TABLE inbox.processed_event DROP CONSTRAINT processed_event_pkey;
ALTER TABLE inbox.processed_event ADD CONSTRAINT processed_event_pkey PRIMARY KEY (event_id, consumer);

-- 2. The jobs that look for what is older than a moment. A hashed time finds only equal times, so each of them read the
--    whole table. ASC keeps the index in the order of time.
DROP INDEX inbox.processed_event_ttl;
CREATE INDEX processed_event_ttl ON inbox.processed_event (processed_at ASC);
DROP INDEX core.idempotency_key_ttl;
CREATE INDEX idempotency_key_ttl ON core.idempotency_key (stored_at ASC);
DROP INDEX core.payment_undispatched;
CREATE INDEX payment_undispatched ON core.payment (updated_at ASC) WHERE status = 'ACCEPTED' AND dispatched_at IS NULL;
DROP INDEX core.offline_move_open;
CREATE INDEX offline_move_open ON core.offline_move (created_at ASC) WHERE state = 'NEW';
DROP INDEX core.push_notice_created;
CREATE INDEX push_notice_created ON core.push_notice (created_at ASC);
