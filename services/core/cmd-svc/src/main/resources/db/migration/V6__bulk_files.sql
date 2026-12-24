-- Bulk payment files (ADR-011). process-gateway records uploads and releases, BulkRunner validates a file and, once a
-- second person released it, sends its records to the payment API. Both sign in as difme_bulk.
CREATE SCHEMA IF NOT EXISTS bulk_ref;

-- The account master every record is checked against; account provisioning fills it.
CREATE TABLE bulk_ref.account (
    account_id text PRIMARY KEY,
    currency   char(3) NOT NULL,
    risk_level varchar(8) NOT NULL CHECK (risk_level IN ('LOW', 'MEDIUM', 'HIGH'))
);
CREATE TABLE bulk_ref.account_status (
    account_id text PRIMARY KEY,
    status     varchar(16) NOT NULL
);

CREATE TABLE bulk_ref.file (
    file_id     uuid PRIMARY KEY,
    name        varchar(200) NOT NULL,
    format      varchar(8) NOT NULL CHECK (format IN ('csv', 'json', 'xlsx')),
    sha256      char(64) NOT NULL,
    size_bytes  bigint NOT NULL,
    status      varchar(12) NOT NULL CHECK (status IN
                ('UPLOADED', 'VALIDATING', 'VALIDATED', 'RELEASED', 'RELEASING', 'DONE', 'DISCARDED', 'FAILED')),
    uploaded_by varchar(100) NOT NULL,
    uploaded_at timestamptz NOT NULL DEFAULT now(),
    decided_by  varchar(100),
    decided_at  timestamptz,
    claimed_at  timestamptz,                    -- the runner's heartbeat
    attempts    int NOT NULL DEFAULT 0,
    valid       bigint,
    rejected    bigint,
    totals      varchar(1000),                  -- JSON: currency -> minor units of the valid records
    accepted    bigint,
    refused     bigint,
    error       varchar(500),
    finished_at timestamptz,
    -- whoever decides on a file is not who uploaded it
    CONSTRAINT two_people CHECK (decided_by IS NULL OR decided_by <> uploaded_by),
    CONSTRAINT released_by_someone CHECK (status NOT IN ('RELEASED', 'RELEASING', 'DONE') OR decided_by IS NOT NULL)
);
-- the same content once, unless the earlier upload came to nothing
CREATE UNIQUE INDEX file_once ON bulk_ref.file (sha256) WHERE status NOT IN ('DISCARDED', 'FAILED');
CREATE INDEX file_recent ON bulk_ref.file (uploaded_at DESC);

-- One row per external reference sent for payment, whatever file it came in.
CREATE TABLE bulk_ref.processed_ref (
    external_ref text PRIMARY KEY,
    file_id      uuid NOT NULL REFERENCES bulk_ref.file,
    outcome      varchar(8) CHECK (outcome IN ('ACCEPTED', 'REFUSED')),   -- null: sent, answer not recorded yet
    payment_id   uuid,
    reason       varchar(300),
    processed_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX processed_ref_file ON bulk_ref.processed_ref (file_id);

GRANT USAGE ON SCHEMA bulk_ref TO difme_bulk;
GRANT SELECT ON bulk_ref.account, bulk_ref.account_status TO difme_bulk;
GRANT SELECT, INSERT, UPDATE ON bulk_ref.file, bulk_ref.processed_ref TO difme_bulk;
