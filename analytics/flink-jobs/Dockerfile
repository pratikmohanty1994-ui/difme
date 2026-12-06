# Runtime image for every DIFME Flink job (PDF §5.5). Context: repo root (after mvn package).
FROM flink:2.2.1-java21
USER root
RUN apt-get update && apt-get upgrade -y && rm -rf /var/lib/apt/lists/*
USER flink
# S3 filesystem for checkpoints/savepoints (s3://flink/...). Flink 2.x images no longer bundle it under /opt/flink/opt.
ADD --chown=flink:flink https://repo1.maven.org/maven2/org/apache/flink/flink-s3-fs-presto/2.2.1/flink-s3-fs-presto-2.2.1.jar /opt/flink/plugins/s3-fs-presto/
# OpenLineage (owner decision 2026-11-20): Flink 2 job-status listener that posts dataset lineage to Marquez.
ADD --chown=flink:flink https://repo1.maven.org/maven2/io/openlineage/openlineage-flink/1.53.0/openlineage-flink-1.53.0.jar /opt/flink/lib/
# Prometheus metrics reporter (ADR-017 alerts on the dead-letter counter); added only if the image lacks the plugin.
ADD --chown=flink:flink https://repo1.maven.org/maven2/org/apache/flink/flink-metrics-prometheus/2.2.1/flink-metrics-prometheus-2.2.1.jar /tmp/
RUN if ls /opt/flink/plugins/metrics-prometheus/*.jar >/dev/null 2>&1; then rm /tmp/flink-metrics-prometheus-2.2.1.jar; \
    else mkdir -p /opt/flink/plugins/metrics-prometheus && mv /tmp/flink-metrics-prometheus-2.2.1.jar /opt/flink/plugins/metrics-prometheus/; fi
COPY --chown=flink:flink analytics/flink-jobs/target/difme-flink-jobs.jar /opt/flink/usrlib/difme-flink-jobs.jar
COPY --chown=flink:flink processes/dmn/payment-limits.dmn /opt/flink/usrlib/payment-limits.dmn
