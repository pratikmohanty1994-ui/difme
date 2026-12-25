-- Which phone may pay from which account (ADR-016): core takes a payment from the QUIC hub only with the signature of a
-- device registered here for the account it debits. Empty: no phone may pay.
CREATE TABLE core.payment_device (
    account_id    uuid NOT NULL,
    device_id     varchar(128) NOT NULL,
    public_key    bytea NOT NULL CHECK (octet_length(public_key) = 65),   -- P-256, SEC1 uncompressed
    registered_at timestamptz NOT NULL DEFAULT now(),
    revoked_at    timestamptz,
    PRIMARY KEY (account_id, device_id)
);
