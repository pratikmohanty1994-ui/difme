# DIFME Flink jobs

| Job | Class | Mode | Purpose |
|---|---|---|---|
| Bulk file validation | `dev.difme.flink.bulk.BulkFileJob` | BATCH | ADR-011: 10M-record CSV/fixed-width/JSON (Excel via `ExcelToCsv`) with batched DB checks and embedded DMN |
| Fraud CEP | `dev.difme.flink.fraud.FraudCepJob` | STREAMING | PDF §7.4 L3 velocity / amount patterns → `fraud.alerts.v1` |
| Event archive | `dev.difme.flink.archive.EventArchiveJob` | STREAMING | Day-0 history: payments and fraud alerts → Iceberg (Polaris + SeaweedFS) |

In the cluster a bulk file is handled by `BulkRunner`: staff upload it in the back office (process-gateway, `/v1/bulk/files`),
KEDA starts one pod per waiting file (`deploy/platform/streaming/flink-jobs/bulk-runner.yaml`), the pod runs `BulkFileJob` in its
own JVM, and after a second person released the file another pod sends the valid records to the payment API (`PaymentSender`).
Tests: `BULK_TEST_DB=jdbc:postgresql://…?user=… DMN_FILE=<repo>/processes/dmn/payment-limits.dmn mvn test`. On a cluster:
`ci/bulk-check.py`. Benchmark: `.github/workflows/bulk-benchmark.yml`.
