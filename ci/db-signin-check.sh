#!/usr/bin/env bash
# YugabyteDB's sign-in on the cluster (ADR-001): the network needs each role's password, one entity's role cannot open
# another's database, and the read side can read payments and nothing else. Needs kubectl.
set -uo pipefail
rc=0
pw() { kubectl -n database-tier get secret "yb-$1" -o jsonpath='{.data.password}' | base64 -d; }
# as <role> <password> <database> <sql>: over the network, as every program connects; the password goes in on stdin
as() {
  printf '%s\n' "$2" | timeout 40 kubectl -n database-tier exec -i yb-tserver-0 -c yb-tserver -- sh -c 'read -r PGPASSWORD; export PGPASSWORD
    exec "$(command -v ysqlsh || echo /home/yugabyte/bin/ysqlsh)" -h yb-tservers.database-tier.svc -p 5433 -U "$0" -d "$1" -tAc "$2"' "$1" "$3" "$4" 2>&1
}
want() {  # want <what> <pattern> <answer>
  if grep -qE "$2" <<<"$3"; then echo "  db sign-in: ok ($1)"; else rc=1; echo "  db sign-in: FAILED ($1): $(head -c 200 <<<"$3")"; fi
}
want "the published password is refused" "password authentication failed" "$(as yugabyte yugabyte yugabyte 'SELECT 1')"
want "a wrong password is refused" "password authentication failed" "$(as difme wrong difme 'SELECT 1')"
want "the read side reads payments" "^[0-9]+$" "$(as difme_reader "$(pw difme-reader)" difme 'SELECT count(*) FROM read.payment_view')"
want "the read side writes nothing" "permission denied" "$(as difme_reader "$(pw difme-reader)" difme 'DELETE FROM read.payment_view')"
want "one entity cannot open another's database" "permission denied for database" "$(as vc "$(pw vc)" difme 'SELECT 1')"
exit $rc
