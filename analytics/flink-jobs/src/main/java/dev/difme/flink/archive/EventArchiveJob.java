package dev.difme.flink.archive;

import org.apache.flink.util.ParameterTool;
import org.apache.flink.streaming.api.environment.StreamExecutionEnvironment;
import org.apache.flink.table.api.StatementSet;
import org.apache.flink.table.api.TableEnvironment;
import org.apache.flink.table.api.bridge.java.StreamTableEnvironment;

/**
 * PDF §1.1 / §15 — Day-0 event history: every payment CloudEvent and fraud alert is archived to Iceberg tables in
 * the Polaris REST catalog on SeaweedFS (ADR-005/006). These tables back the compliance time-travel explorer and dbt.
 */
public final class EventArchiveJob {
    private EventArchiveJob() {}

    public static void main(String[] args) throws Exception {
        ParameterTool p = ParameterTool.fromArgs(args);
        StreamExecutionEnvironment env = StreamExecutionEnvironment.getExecutionEnvironment();
        env.enableCheckpointing(p.getLong("checkpoint-ms", 2_000));   // Iceberg commits per checkpoint → E2E < 3 s
        StreamTableEnvironment t = StreamTableEnvironment.create(env);
        t.getConfig().setLocalTimeZone(java.time.ZoneOffset.UTC);     // LOCALTIMESTAMP beside the events' own UTC times
        String bootstrap = p.get("kafka-bootstrap", "difme-kafka-bootstrap.streaming.svc:9092");

        t.executeSql("""
            CREATE CATALOG lake WITH (
              'type' = 'iceberg', 'catalog-type' = 'rest',
              'uri' = '%s', 'warehouse' = 'difme', 'credential' = '%s', 'scope' = 'PRINCIPAL_ROLE:ALL',
              'io-impl' = 'org.apache.iceberg.aws.s3.S3FileIO',
              's3.endpoint' = '%s', 's3.path-style-access' = 'true')
            """.formatted(p.get("catalog-uri", "http://polaris.lakehouse.svc:8181/api/catalog"),
                System.getenv().getOrDefault("POLARIS_CREDENTIAL", ""),
                p.get("s3-endpoint", "http://seaweedfs-s3.lakehouse.svc:8333")));
        t.executeSql("CREATE DATABASE IF NOT EXISTS lake.events");
        t.executeSql("""
            CREATE TABLE IF NOT EXISTS lake.events.payment_events (
              event_id STRING, aggregate_id STRING, type STRING, event_timestamp TIMESTAMP(3), actor STRING, payload STRING,
              archived_at TIMESTAMP(3))
            """);
        addArchiveTime(t);
        t.executeSql("""
            CREATE TABLE IF NOT EXISTS lake.events.fraud_alerts (
              payment_id STRING, layer STRING, action STRING, score DOUBLE, rule STRING, archived_at TIMESTAMP(3))
            """);
        // Edge fraud scores per device (EdgeFraudScore, edge-scores.events.v1): the source of the Feast device_geo features.
        // score is the on-device fraud probability (0..1, higher = riskier), as in PaymentInitiated.edgeFraudScore.
        t.executeSql("""
            CREATE TABLE IF NOT EXISTS lake.events.edge_scores (
              device_id STRING, payment_id STRING, score DOUBLE, model_version STRING, attested BOOLEAN, archived_at TIMESTAMP(3))
            """);
        // TaskSpec job transitions (ADR-036, TaskTransitioned on tasks.events.v1): the registries' history. Reputation
        // and validation can be recomputed from it; event_id is the CloudEvent id (exchange-svc's outbox id).
        t.executeSql("""
            CREATE TABLE IF NOT EXISTS lake.events.task_events (
              event_id STRING, task_id STRING, from_state STRING, to_state STRING, buyer STRING, provider STRING,
              paid_minor BIGINT, slashed_minor BIGINT, receipt_id STRING, hook_veto STRING, event_timestamp TIMESTAMP(3))
            """);

        // Audit trails kept verbatim: mandates registered, signed and killed (ADR-034), account-opening steps (ADR-035).
        t.executeSql("""
            CREATE TABLE IF NOT EXISTS lake.events.audit_events (
              event_id STRING, topic STRING, subject_id STRING, type STRING, event_timestamp TIMESTAMP(3), payload STRING)
            """);

        t.executeSql("""
            CREATE TEMPORARY TABLE payments_src (
              payload STRING, headers MAP<STRING, BYTES> METADATA FROM 'headers')
            WITH ('connector' = 'kafka', 'topic' = 'payments.events.v1', 'properties.bootstrap.servers' = '%s',
                  'properties.group.id' = 'event-archive', 'scan.startup.mode' = 'group-offsets',
                  'properties.auto.offset.reset' = 'earliest', 'value.format' = 'raw')
            """.formatted(bootstrap));
        t.executeSql("""
            CREATE TEMPORARY TABLE alerts_src (paymentId STRING, layer STRING, action STRING, score DOUBLE, rule STRING)
            WITH ('connector' = 'kafka', 'topic' = 'fraud.alerts.v1', 'properties.bootstrap.servers' = '%s',
                  'properties.group.id' = 'event-archive-alerts', 'scan.startup.mode' = 'group-offsets',
                  'properties.auto.offset.reset' = 'earliest', 'value.format' = 'json')
            """.formatted(bootstrap));

        t.executeSql("""
            CREATE TEMPORARY TABLE edge_src (deviceId STRING, paymentId STRING, score DOUBLE, modelVersion STRING, attested BOOLEAN)
            WITH ('connector' = 'kafka', 'topic' = 'edge-scores.events.v1', 'properties.bootstrap.servers' = '%s',
                  'properties.group.id' = 'event-archive-edge', 'scan.startup.mode' = 'group-offsets',
                  'properties.auto.offset.reset' = 'earliest', 'value.format' = 'json',
                  'value.json.ignore-parse-errors' = 'true')
            """.formatted(bootstrap));

        t.executeSql("""
            CREATE TEMPORARY TABLE tasks_src (
              payload STRING, headers MAP<STRING, BYTES> METADATA FROM 'headers')
            WITH ('connector' = 'kafka', 'topic' = 'tasks.events.v1', 'properties.bootstrap.servers' = '%s',
                  'properties.group.id' = 'event-archive-tasks', 'scan.startup.mode' = 'group-offsets',
                  'properties.auto.offset.reset' = 'earliest', 'value.format' = 'raw')
            """.formatted(bootstrap));

        t.executeSql("""
            CREATE TEMPORARY TABLE audit_src (
              payload STRING, headers MAP<STRING, BYTES> METADATA FROM 'headers', topic STRING METADATA VIRTUAL)
            WITH ('connector' = 'kafka', 'topic' = 'mandates.status.v1;kyc.stepup.v1', 'properties.bootstrap.servers' = '%s',
                  'properties.group.id' = 'event-archive-audit', 'scan.startup.mode' = 'group-offsets',
                  'properties.auto.offset.reset' = 'earliest', 'value.format' = 'raw')
            """.formatted(bootstrap));

        StatementSet set = t.createStatementSet();
        set.addInsertSql("""
            INSERT INTO lake.events.payment_events
            SELECT CAST(headers['ce_id'] AS STRING), JSON_VALUE(payload, '$.paymentId'), CAST(headers['ce_type'] AS STRING),
                   TO_TIMESTAMP(REGEXP_REPLACE(REPLACE(JSON_VALUE(payload, '$.occurredAt'), 'T', ' '), 'Z$', '')),
                   CAST(headers['actor'] AS STRING), payload, LOCALTIMESTAMP
            FROM payments_src
            """);
        set.addInsertSql("""
            INSERT INTO lake.events.fraud_alerts
            SELECT paymentId, layer, action, score, rule, LOCALTIMESTAMP FROM alerts_src
            """);
        set.addInsertSql("""
            INSERT INTO lake.events.edge_scores
            SELECT deviceId, paymentId, score, modelVersion, attested, LOCALTIMESTAMP FROM edge_src WHERE deviceId IS NOT NULL
            """);
        set.addInsertSql("""
            INSERT INTO lake.events.task_events
            SELECT CAST(headers['ce_id'] AS STRING), JSON_VALUE(payload, '$.task_id'), JSON_VALUE(payload, '$.from'),
                   JSON_VALUE(payload, '$.to'), JSON_VALUE(payload, '$.buyer'), JSON_VALUE(payload, '$.provider'),
                   CAST(JSON_VALUE(payload, '$.paid_minor') AS BIGINT), CAST(JSON_VALUE(payload, '$.slashed_minor') AS BIGINT),
                   JSON_VALUE(payload, '$.receipt_id'), JSON_VALUE(payload, '$.hook_veto'),
                   TO_TIMESTAMP(REGEXP_REPLACE(REPLACE(CAST(headers['ce_time'] AS STRING), 'T', ' '), 'Z$', ''))
            FROM tasks_src
            """);
        set.addInsertSql("""
            INSERT INTO lake.events.audit_events
            SELECT CAST(headers['ce_id'] AS STRING), topic,
                   COALESCE(JSON_VALUE(payload, '$.mandate_id'), JSON_VALUE(payload, '$.application_id')),
                   CAST(headers['ce_type'] AS STRING),
                   TO_TIMESTAMP(REGEXP_REPLACE(REPLACE(CAST(headers['ce_time'] AS STRING), 'T', ' '), 'Z$', '')), payload
            FROM audit_src
            """);
        set.execute();
    }

    /** A table made before 2026-12-25 gets the column that says when an event reached it; older rows have none. */
    static void addArchiveTime(TableEnvironment t) {
        if (!t.from("lake.events.payment_events").getResolvedSchema().getColumnNames().contains("archived_at"))
            t.executeSql("ALTER TABLE lake.events.payment_events ADD archived_at TIMESTAMP(3)");
    }
}
