# Apache Fineract (vendored)

Core banking (CBS) simulator for DIFME (owner decision 2026-11-21). Upstream https://github.com/apache/fineract, tag
`1.16.1`, commit in `vendor/VENDORED.json`. Licence: Apache-2.0 (see `LICENSE_SOURCE`/`NOTICE` in this tree).

Not committed on purpose:
- `fineract-provider/src/main/resources/keystore.jks`: upstream's development TLS keystore (it holds a private key).
  DIFME runs Fineract with `server.ssl.enabled=false`; traffic between pods is encrypted by the Istio ambient mesh.

Building: set `VERSIONING_DISABLE=true` (or `-Dversioning.disable=true`). Upstream computes the version from git
tags, and this copy lives inside the DIFME repo, which has no Fineract tags. With the switch the jar reports
`0.0.0-SNAPSHOT`; the real version is the tag above.

Local changes (patch files in `vendor/patches/fineract/`, re-applied by `ci/vendor-sync.sh`):
- `0001-backport-postgresql-report-fixes.patch` (2026-12-12): tenant changelog part `0270_difme_backport_postgresql_report_fixes.xml`,
  a backport of two changesets upstream added after 1.16.1 (`parts/0293_fix_stretchy_report_sql.xml`). On PostgreSQL,
  Portfolio at Risk and Aging Summary failed with "data integrity issue": the `currencyIdSelectAll` parameter is typed
  as a number, so `-1` (all currencies) was bound as a bigint against the varchar `currency_code`; and `CAST(x AS CHAR)`
  is `CHAR(1)` there, truncating Portfolio at Risk's percentages. Both changesets are idempotent.
- `0002-spring-boot-4.1.4-security.patch` (2026-12-24): Spring Boot 4.1.1 to 4.1.4, for critical CVEs in Spring Boot, Tomcat and
  kafka-clients. The version pins the newer BOM has overtaken (Tomcat, Jackson 3, Log4j, HttpClient) are gone.
- `0003-resume-interrupted-first-migration.patch` (2026-12-26): a first start interrupted while creating the tables is resumed.
  Upstream took the half-made database for a finished one and failed on every later start (cluster run 30).
  Liquibase's lock, left behind by the same interruption, is released after 15 minutes.

Infrastructure it expects and the DIFME component used instead: `docs/architecture/component-reuse.md`.
