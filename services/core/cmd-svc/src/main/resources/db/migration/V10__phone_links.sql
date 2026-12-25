-- Linking a further phone needs the word of one that is linked already (ADR-016). A phone's push topic is a random name it
-- makes itself: whoever knows it can read that phone's notices, so it is shown to nobody and never logged.
ALTER TABLE core.payment_device ADD COLUMN push_topic varchar(64);

CREATE TABLE core.phone_link (
    id         uuid PRIMARY KEY,
    account_id uuid NOT NULL,
    device_id  varchar(128) NOT NULL,
    public_key bytea NOT NULL CHECK (octet_length(public_key) = 65),
    push_topic varchar(64),
    state      varchar(8) NOT NULL DEFAULT 'WAITING' CHECK (state IN ('WAITING', 'LINKED', 'DECLINED', 'EXPIRED')),
    asked_at   timestamptz NOT NULL DEFAULT now(),
    decided_by varchar(128)
);
CREATE INDEX phone_link_account ON core.phone_link (account_id, asked_at);

-- What the phones are to be told. Written in the transaction it tells of; sent once at least, and dropped after 12 hours.
CREATE TABLE core.push_notice (
    id         uuid PRIMARY KEY,
    topic      varchar(64) NOT NULL,
    title      varchar(100) NOT NULL,
    body       varchar(500) NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX push_notice_created ON core.push_notice (created_at);
