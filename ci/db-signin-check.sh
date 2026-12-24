#!/usr/bin/env bash
# YugabyteDB's sign-in on the cluster (ADR-001): the network needs each role's password, one entity's role cannot open
# another's database, and the read side can read payments and nothing else. Needs kubectl.
set -uo pipefail
rc=0
# login <namespace> <role>: the user and password a service has now (they change every 15 minutes, db-init/rotate.sh)
login() { kubectl -n "$1" get secret "yb-login-$2" -o jsonpath='{.data.pg_service\.conf}' | base64 -d | sed -n 's/^\(user\|password\)=//p'; }
# as <role> <password> <database> <sql>: over the network, as every program connects; the password goes in on stdin
as() {
  printf '%s\n' "$2" | timeout 40 kubectl -n database-tier exec -i yb-tserver-0 -c yb-tserver -- sh -c 'read -r PGPASSWORD; export PGPASSWORD
    exec "$(command -v ysqlsh || echo /home/yugabyte/bin/ysqlsh)" -h yb-tservers.database-tier.svc -p 5433 -U "$0" -d "$1" -tAc "$2"' "$1" "$3" "$4" 2>&1
}
want() {  # want <what> <pattern> <answer>
  if grep -qE "$2" <<<"$3"; then echo "  db sign-in: ok ($1)"; else rc=1; echo "  db sign-in: FAILED ($1): $(head -c 200 <<<"$3")"; fi
}
{ read -r reader; read -r rpw; } < <(login core-platform difme-reader)
{ read -r difme; read -r dpw; } < <(login core-platform difme)
want "the published password is refused" "password authentication failed" "$(as yugabyte yugabyte yugabyte 'SELECT 1')"
want "a wrong password is refused" "password authentication failed" "$(as difme wrong difme 'SELECT 1')"
want "the read side reads payments" "^[0-9]+$" "$(as "$reader" "$rpw" difme 'SELECT count(*) FROM read.payment_view')"
want "the read side writes nothing" "permission denied" "$(as "$reader" "$rpw" difme 'DELETE FROM read.payment_view')"
want "one entity cannot open another's database" "permission denied for database" "$(as "$difme" "$dpw" vc 'SELECT 1')"
# two changes of the passwords: the Secret names a new login each time, and the old password of the first is dead
change() {
  kubectl -n database-tier delete job db-credentials-check --ignore-not-found >/dev/null 2>&1
  kubectl -n database-tier create job --from=cronjob/db-credentials db-credentials-check >/dev/null &&
    kubectl -n database-tier wait --for=condition=complete job/db-credentials-check --timeout=100s >/dev/null 2>&1 ||
    { kubectl -n database-tier logs job/db-credentials-check --all-containers --tail=5 2>&1 | cut -c1-300; return 1; }
}
if change; then
  { read -r now; read -r npw; } < <(login core-platform difme)
  want "a change moves the service to its other login" "^$now\|difme\$" "$([ "$now" != "$difme" ] && as "$now" "$npw" difme 'SELECT session_user, current_user')"
  want "the login before it still works" "^1\$" "$(as "$difme" "$dpw" difme 'SELECT 1')"
  change && want "after the next change it does not" "password authentication failed" "$(as "$difme" "$dpw" difme 'SELECT 1')"
  want "it lives one hour at most" "^t\$" "$({ read -r u; read -r p; as "$u" "$p" difme "SELECT rolvaliduntil <= now() + interval '1 hour' FROM pg_roles WHERE rolname = session_user"; } < <(login core-platform difme))"
else
  rc=1; echo "  db sign-in: FAILED (the change of passwords)"
fi
kubectl -n database-tier delete job db-credentials-check --ignore-not-found >/dev/null 2>&1
exit $rc
