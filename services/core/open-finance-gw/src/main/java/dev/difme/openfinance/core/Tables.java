package dev.difme.openfinance.core;

/** The gateway's tables. Codes and tokens are kept only as hashes; a grant's state is read on every call. */
public final class Tables {
    private Tables() {}

    public static final String[] DDL = {
        "CREATE TABLE IF NOT EXISTS of_client (id VARCHAR(64) PRIMARY KEY, name VARCHAR(80) NOT NULL, jwk TEXT NOT NULL, redirects TEXT NOT NULL, created_at BIGINT NOT NULL)",
        // an assistant's budget (Grants.ASSISTANT); null for an agent with a key
        "ALTER TABLE of_client ADD COLUMN IF NOT EXISTS budget TEXT",
        "CREATE TABLE IF NOT EXISTS of_spent (kind VARCHAR(16) NOT NULL, id VARCHAR(160) NOT NULL, exp BIGINT NOT NULL, PRIMARY KEY (kind, id))",
        "CREATE INDEX IF NOT EXISTS of_spent_exp ON of_spent (exp)",
        // the customer's holder key: the first one that confirms something is the customer's from then on
        "CREATE TABLE IF NOT EXISTS of_customer (customer VARCHAR(64) PRIMARY KEY, holder_jkt VARCHAR(43) NOT NULL, at BIGINT NOT NULL)",
        """
        CREATE TABLE IF NOT EXISTS of_request (
          id VARCHAR(36) PRIMARY KEY, uri_hash VARCHAR(43) NOT NULL UNIQUE, client_id VARCHAR(64) NOT NULL, redirect_uri VARCHAR(500) NOT NULL,
          challenge VARCHAR(43) NOT NULL, jkt VARCHAR(43) NOT NULL, client_state VARCHAR(500), details TEXT NOT NULL, action VARCHAR(8) NOT NULL,
          grant_id VARCHAR(36), customer VARCHAR(64), account VARCHAR(64), state VARCHAR(10) NOT NULL, exp BIGINT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS of_grant (
          id VARCHAR(36) PRIMARY KEY, client_id VARCHAR(64) NOT NULL, customer VARCHAR(64) NOT NULL, account VARCHAR(64) NOT NULL,
          level VARCHAR(5) NOT NULL, details TEXT NOT NULL, version INT NOT NULL, state VARCHAR(8) NOT NULL, approval_id VARCHAR(36) NOT NULL,
          surface_jti VARCHAR(64) NOT NULL, created_at BIGINT NOT NULL, updated_at BIGINT NOT NULL, exp BIGINT NOT NULL)""",
        "CREATE INDEX IF NOT EXISTS of_grant_customer ON of_grant (customer)",
        """
        CREATE TABLE IF NOT EXISTS of_code (
          hash VARCHAR(43) PRIMARY KEY, grant_id VARCHAR(36) NOT NULL, version INT NOT NULL, client_id VARCHAR(64) NOT NULL,
          redirect_uri VARCHAR(500) NOT NULL, challenge VARCHAR(43) NOT NULL, jkt VARCHAR(43) NOT NULL, exp BIGINT NOT NULL, used BOOLEAN NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS of_token (
          hash VARCHAR(43) PRIMARY KEY, kind VARCHAR(7) NOT NULL, grant_id VARCHAR(36) NOT NULL, version INT NOT NULL, jkt VARCHAR(43) NOT NULL,
          exp BIGINT NOT NULL)""",
        // state NEW (written before the rail is asked, so that none is left there unknown), LIVE, ENDING (the rail not told yet), ENDED
        "CREATE TABLE IF NOT EXISTS of_mandate (id VARCHAR(40) PRIMARY KEY, grant_id VARCHAR(36), state VARCHAR(6) NOT NULL, at BIGINT NOT NULL)",
        "CREATE INDEX IF NOT EXISTS of_mandate_grant ON of_mandate (grant_id)",
        """
        CREATE TABLE IF NOT EXISTS of_service (
          id VARCHAR(36) PRIMARY KEY, grant_id VARCHAR(36) NOT NULL, verb VARCHAR(20) NOT NULL, body TEXT NOT NULL, state VARCHAR(9) NOT NULL,
          hold_until BIGINT, at BIGINT NOT NULL)""",
        "CREATE INDEX IF NOT EXISTS of_service_grant ON of_service (grant_id)",
        // state HELD (waits for the customer), ACCEPTED (goes to the bank, no answer yet), DONE, REFUSED; the customer's
        // confirmation and the bank's answer
        "ALTER TABLE of_service ADD COLUMN IF NOT EXISTS confirmation VARCHAR(64)",
        "ALTER TABLE of_service ADD COLUMN IF NOT EXISTS answer TEXT",
        "CREATE INDEX IF NOT EXISTS of_service_state ON of_service (state, at)",
        // an agent's Idempotency-Key and the action it named; the action's id is the rail's idempotency key
        """
        CREATE TABLE IF NOT EXISTS of_idem (
          grant_id VARCHAR(36) NOT NULL, idem_key VARCHAR(128) NOT NULL, body_hash VARCHAR(43) NOT NULL, ref VARCHAR(36) NOT NULL, mandate VARCHAR(40),
          at BIGINT NOT NULL, PRIMARY KEY (grant_id, idem_key))""",
        "CREATE INDEX IF NOT EXISTS of_idem_ref ON of_idem (ref)",
        "CREATE INDEX IF NOT EXISTS of_idem_key ON of_idem (idem_key)",
        """
        CREATE TABLE IF NOT EXISTS of_audit (
          id VARCHAR(36) PRIMARY KEY, grant_id VARCHAR(36) NOT NULL, customer VARCHAR(64) NOT NULL, actor VARCHAR(8) NOT NULL, action VARCHAR(40) NOT NULL,
          subject VARCHAR(80), outcome VARCHAR(40) NOT NULL, at BIGINT NOT NULL)""",
        "CREATE INDEX IF NOT EXISTS of_audit_customer ON of_audit (customer, at)"
    };
}
