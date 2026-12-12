#!/usr/bin/env bash
# ADR-011 benchmark: generates the RECORDS-record file, validates every record against the linked records in the given
# database (batched lookups) and the payment-limits DMN, and publishes the measured figure (target <= 300 s).
# Usage: bench/run.sh <label> <jdbc-url> <jdbc-user> <heap> <managed-memory>; JDBC_PASSWORD from the environment.
set -euo pipefail
label=$1 url=$2 user=$3 heap=$4 managed=$5
: "${RECORDS:?}" "${ACCOUNTS:?}"
cd "$(dirname "$0")/.."
mvn -B -ntp -q exec:java -Dexec.classpathScope=test -Dexec.mainClass=dev.difme.flink.bulk.GenerateFile \
  -Dexec.args="/tmp/bench.csv ${RECORDS} ${ACCOUNTS}"
ls -lh /tmp/bench.csv
password=()
[ -n "${JDBC_PASSWORD:-}" ] && password=(--jdbc-password "$JDBC_PASSWORD")
start=$(date +%s)
# Separate JVM (exec:exec): Flink's embedded cluster can't deserialize user code inside Maven's classloader.
mvn -B -ntp -q exec:exec -Dexec.executable=java -Dexec.classpathScope=test \
  -Dexec.args="-Xmx${heap} -XX:+UseParallelGC -cp %classpath dev.difme.flink.bulk.BulkFileJob --local true --managed-memory ${managed} --parallelism 4 --input file:///tmp/bench.csv --out-dir file:///tmp/bench-out --valid-sink discard --dmn-file ../../processes/dmn/payment-limits.dmn --jdbc-url ${url} --jdbc-user ${user} ${password[*]} --batch 1000"
end=$(date +%s)
secs=$((end - start))
report=$(find /tmp/bench-out/report -type f -exec cat {} +)
rps=$((RECORDS / (secs > 0 ? secs : 1)))
verdict=$([ "$secs" -le 300 ] && echo "within the 5-minute target" || echo "over the 5-minute target on this runner")
{
  echo "## Bulk file benchmark (ADR-011): ${label}"
  echo "| Records | Seconds | Records/s | Result |"
  echo "|---|---|---|---|"
  echo "| ${RECORDS} | ${secs} | ${rps} | ${verdict} |"
  echo
  echo "Runner: GitHub-hosted ubuntu-24.04 (4 vCPU / 16 GB), parallelism 4, heap ${heap}. Report: \`${report}\`"
} >> "${GITHUB_STEP_SUMMARY:-/dev/stdout}"
echo "db=${label} records=${RECORDS} seconds=${secs} rps=${rps} report=${report}"
