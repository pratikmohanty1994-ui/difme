package dev.difme.vc.store;

/**
 * vc-mandate-svc's tables. A cap, a nonce and a status change in one transaction, so a closed mandate is never accepted
 * on a revoked mandate, twice for one nonce, or past the cap (NoExecutionAfterRevocation, NoCapOverflow in
 * DelegatedMandateLifecycle.tla).
 */
public final class VcSchema {
    private VcSchema() {}

    public static final String[] DDL = {
        """
        CREATE TABLE IF NOT EXISTS vc_mandate (
          id VARCHAR(36) PRIMARY KEY, holder_thumb VARCHAR(120) NOT NULL, jws TEXT NOT NULL, digest VARCHAR(43) NOT NULL,
          holder_jwk TEXT NOT NULL, cnf_jwk TEXT NOT NULL, currency CHAR(3) NOT NULL, max_order BIGINT NOT NULL,
          cap BIGINT NOT NULL, spent BIGINT NOT NULL, monthly_cap BIGINT, counterparties TEXT, action_schema VARCHAR(300) NOT NULL,
          max_depth INT NOT NULL, needs_esign BOOLEAN NOT NULL, state VARCHAR(12) NOT NULL, status_list INT NOT NULL,
          status_idx INT NOT NULL, exp BIGINT NOT NULL, created_at BIGINT NOT NULL, esign_txn VARCHAR(36),
          CONSTRAINT vc_mandate_status UNIQUE (status_list, status_idx))""",
        // paused by the human: nothing is allowed under it until they resume it; revoked and expired still win
        "ALTER TABLE vc_mandate ADD COLUMN IF NOT EXISTS paused BOOLEAN NOT NULL DEFAULT FALSE",
        "CREATE INDEX IF NOT EXISTS vc_mandate_holder ON vc_mandate (holder_thumb, created_at)",
        """
        CREATE TABLE IF NOT EXISTS vc_spend_month (
          mandate_id VARCHAR(36) NOT NULL, period CHAR(7) NOT NULL, spent BIGINT NOT NULL, PRIMARY KEY (mandate_id, period))""",
        """
        CREATE TABLE IF NOT EXISTS vc_nonce (
          mandate_id VARCHAR(36) NOT NULL, nonce VARCHAR(64) NOT NULL, closed_id VARCHAR(36) NOT NULL, amount BIGINT NOT NULL,
          at BIGINT NOT NULL, PRIMARY KEY (mandate_id, nonce))""",
        "CREATE INDEX IF NOT EXISTS vc_nonce_closed ON vc_nonce (mandate_id, closed_id)",
        """
        CREATE TABLE IF NOT EXISTS vc_release (
          mandate_id VARCHAR(36) NOT NULL, closed_id VARCHAR(36) NOT NULL, amount BIGINT NOT NULL, reason VARCHAR(32) NOT NULL,
          at BIGINT NOT NULL, PRIMARY KEY (mandate_id, closed_id))""",
        """
        CREATE TABLE IF NOT EXISTS vc_surface_event (
          jti VARCHAR(64) PRIMARY KEY, mandate_id VARCHAR(36) NOT NULL, action VARCHAR(16) NOT NULL, at BIGINT NOT NULL)""",
        """
        CREATE TABLE IF NOT EXISTS vc_idem (
          k VARCHAR(36) NOT NULL, op VARCHAR(64) NOT NULL, body_hash VARCHAR(43) NOT NULL, status INT NOT NULL,
          response TEXT NOT NULL, at BIGINT NOT NULL, PRIMARY KEY (k, op))""",
        """
        CREATE TABLE IF NOT EXISTS vc_outbox (
          id VARCHAR(36) PRIMARY KEY, aggregate_type VARCHAR(64) NOT NULL, aggregate_id VARCHAR(64) NOT NULL,
          type VARCHAR(128) NOT NULL, payload TEXT NOT NULL, trace_id VARCHAR(64), event_timestamp TIMESTAMP NOT NULL)"""
    };
}
