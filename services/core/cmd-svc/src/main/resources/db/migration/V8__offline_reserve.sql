-- Offline spending rights backed by money (ADR-016, specs/tla/OfflineReserve.tla). Every move of money between a customer's
-- account and the reserve of one of their phones; the id is the ledger transfer's id, so a move that is tried again
-- moves nothing twice. A phone's rights are the sum of these moves: there is no running total to keep in step.
CREATE TABLE core.offline_move (
    id         uuid PRIMARY KEY,
    account_id uuid NOT NULL,
    device_id  varchar(128) NOT NULL,
    kind       varchar(9) NOT NULL CHECK (kind IN ('SET_ASIDE', 'BACK', 'CLOSE')),   -- CLOSE: the rest, once a phone is removed
    amount     bigint NOT NULL CHECK (amount >= 0),   -- 0: a removed phone left nothing
    state      varchar(7) NOT NULL DEFAULT 'NEW' CHECK (state IN ('NEW', 'DONE', 'REFUSED')),
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX offline_move_device ON core.offline_move (account_id, device_id);
CREATE INDEX offline_move_open ON core.offline_move (created_at) WHERE state = 'NEW';

-- The bank's replica of each account's offline wallet: an automerge document, written only under a lock on its row.
CREATE TABLE core.wallet_replica (
    account_id uuid PRIMARY KEY,
    doc        bytea NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT now()
);

-- Where a phone's payment takes its money: the phone's reserve. Null: the debited account itself.
ALTER TABLE core.payment ADD COLUMN source_account_id uuid;
CREATE INDEX payment_source_open ON core.payment (source_account_id) WHERE source_account_id IS NOT NULL AND status = 'ACCEPTED';
