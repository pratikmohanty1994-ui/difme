-- A phone that was offline asks what became of its account's payments (ADR-016): rehydration-svc reads that here instead of
-- going through the whole event topic. Rows from before this have no idempotency key, and no phone waits for them.
ALTER TABLE read.payment_view ADD COLUMN idempotency_key uuid;
ALTER TABLE read.payment_view ADD COLUMN projected_at timestamptz NOT NULL DEFAULT now();
CREATE INDEX payment_view_by_account ON read.payment_view (debit_account_id, projected_at);
