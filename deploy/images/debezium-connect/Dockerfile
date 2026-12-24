# Kafka Connect for Debezium CDC (PDF §5.5), built in CI instead of by Strimzi's in-cluster build: the cluster
# has no push credentials and no push registry, and a prebuilt, scanned, signed image is what production runs anyway.
# Base: the Strimzi Kafka image matching the operator (1.4.0) and Kafka (4.3.2, the first 4.3 release with every
# 2026 fix that concerns us; Debezium 3.7 is built against 4.3) versions.
FROM quay.io/strimzi/kafka:1.4.0-kafka-4.3.2
ARG DEBEZIUM=3.7.1.Final
ARG APICURIO=3.3.4
USER root:root
# Cruise Control (bundled Netty) and kafka_exporter (Go stdlib) are never used by Connect, and their CVEs would stop the
# image at the gate. The base has no package manager (ubi-micro): Java and CA fixes come with the next Strimzi release.
RUN set -eux; rm -rf /opt/cruise-control /opt/kafka-exporter
# A public Maven Central mirror: repo1 returned HTTP 429 to CI runners (2026-11-20).
RUN set -eux; m=https://maven-central.storage-download.googleapis.com/maven2; \
    mkdir -p /opt/kafka/plugins/debezium-postgres /opt/kafka/plugins/apicurio-converters; \
    curl -fsSL "$m/io/debezium/debezium-connector-postgres/$DEBEZIUM/debezium-connector-postgres-$DEBEZIUM-plugin.tar.gz" \
      | tar -xz -C /opt/kafka/plugins/debezium-postgres; \
    curl -fsSL "$m/io/apicurio/apicurio-registry-distro-connect-converter/$APICURIO/apicurio-registry-distro-connect-converter-$APICURIO.tar.gz" \
      | tar -xz -C /opt/kafka/plugins/apicurio-converters
# The converter's copy of kafka-clients goes: Connect loads org.apache.kafka classes from its own libraries, never from
# a plugin, and the copy would keep an older release's CVEs in the image.
RUN set -eux; find /opt/kafka/plugins -name 'kafka-clients-*.jar' -delete
USER 1001
