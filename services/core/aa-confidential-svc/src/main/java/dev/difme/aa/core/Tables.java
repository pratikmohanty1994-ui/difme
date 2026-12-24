package dev.difme.aa.core;

/** The enclave's tables. Account data is only here as the ciphertext the provider delivered, and only until its time is up. */
public final class Tables {
    private Tables() {}

    public static final String[] DDL = {
        "CREATE TABLE IF NOT EXISTS aa_party (id VARCHAR(48) PRIMARY KEY, role VARCHAR(12) NOT NULL, name VARCHAR(80) NOT NULL, jwk TEXT NOT NULL, enc_jwk TEXT)",
        "CREATE TABLE IF NOT EXISTS aa_spent (party VARCHAR(48) NOT NULL, jti VARCHAR(64) NOT NULL, exp BIGINT NOT NULL, PRIMARY KEY (party, jti))",
        "CREATE INDEX IF NOT EXISTS aa_spent_exp ON aa_spent (exp)",
        "CREATE TABLE IF NOT EXISTS aa_server (id VARCHAR(48) PRIMARY KEY, url VARCHAR(300) NOT NULL, image_digest VARCHAR(71) NOT NULL, tools TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS aa_class (hash VARCHAR(43) PRIMARY KEY, class VARCHAR(48) NOT NULL, operator VARCHAR(48) NOT NULL, manifest TEXT NOT NULL, jws TEXT NOT NULL, at BIGINT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS aa_countersign (hash VARCHAR(43) NOT NULL, institution VARCHAR(48) NOT NULL, live BOOLEAN NOT NULL, jws TEXT NOT NULL, at BIGINT NOT NULL, PRIMARY KEY (hash, institution))",
        "CREATE TABLE IF NOT EXISTS aa_certificate (hash VARCHAR(43) PRIMARY KEY, suite VARCHAR(40) NOT NULL, level VARCHAR(16) NOT NULL, live BOOLEAN NOT NULL, jws TEXT NOT NULL, at BIGINT NOT NULL)",
        // consents a certifier tries a class on before it is certified
        "CREATE TABLE IF NOT EXISTS aa_trial (hash VARCHAR(43) NOT NULL, handle VARCHAR(36) NOT NULL, certifier VARCHAR(48) NOT NULL, at BIGINT NOT NULL, PRIMARY KEY (hash, handle))",
        // seq and head: the last receipt of the consent's chain; the row's lock orders everything done under the consent
        """
        CREATE TABLE IF NOT EXISTS aa_consent (
          handle VARCHAR(36) PRIMARY KEY, aa VARCHAR(48) NOT NULL, provider VARCHAR(48) NOT NULL, institution VARCHAR(48) NOT NULL, body TEXT NOT NULL,
          jws TEXT NOT NULL, digest VARCHAR(43) NOT NULL, holder_jkt VARCHAR(43) NOT NULL, state VARCHAR(8) NOT NULL, at BIGINT NOT NULL, exp BIGINT NOT NULL,
          ended_at BIGINT, seq INT NOT NULL, head VARCHAR(43))""",
        "CREATE INDEX IF NOT EXISTS aa_consent_exp ON aa_consent (state, exp)",
        // jwe is emptied when the data is deleted; the row stays, because the frequency counts deliveries
        "CREATE TABLE IF NOT EXISTS aa_delivery (id VARCHAR(36) PRIMARY KEY, handle VARCHAR(36) NOT NULL, digest VARCHAR(43) NOT NULL, jwe TEXT, at BIGINT NOT NULL, delete_at BIGINT NOT NULL)",
        "CREATE INDEX IF NOT EXISTS aa_delivery_handle ON aa_delivery (handle, at)",
        """
        CREATE TABLE IF NOT EXISTS aa_run (
          id VARCHAR(36) PRIMARY KEY, handle VARCHAR(36) NOT NULL, hash VARCHAR(43) NOT NULL, parent VARCHAR(36), spawned_by VARCHAR(43), depth INT NOT NULL,
          scope TEXT NOT NULL, delivery VARCHAR(36), read_receipt VARCHAR(43), state VARCHAR(10) NOT NULL, at BIGINT NOT NULL)""",
        "CREATE INDEX IF NOT EXISTS aa_run_handle ON aa_run (handle)",
        // a tool call is written here before it is made, so that a crash cannot lose it
        "CREATE TABLE IF NOT EXISTS aa_call (id VARCHAR(36) PRIMARY KEY, run VARCHAR(36) NOT NULL, handle VARCHAR(36) NOT NULL, tool TEXT NOT NULL, done BOOLEAN NOT NULL, at BIGINT NOT NULL)",
        "CREATE INDEX IF NOT EXISTS aa_call_open ON aa_call (done, at)",
        "CREATE TABLE IF NOT EXISTS aa_retained (id VARCHAR(36) PRIMARY KEY, handle VARCHAR(36) NOT NULL, run VARCHAR(36) NOT NULL, output VARCHAR(40) NOT NULL, jwe TEXT NOT NULL, at BIGINT NOT NULL, delete_at BIGINT NOT NULL)",
        "CREATE INDEX IF NOT EXISTS aa_retained_handle ON aa_retained (handle)",
        "CREATE TABLE IF NOT EXISTS aa_receipt (handle VARCHAR(36) NOT NULL, seq INT NOT NULL, id VARCHAR(43) NOT NULL, jws TEXT NOT NULL, PRIMARY KEY (handle, seq))"
    };
}
