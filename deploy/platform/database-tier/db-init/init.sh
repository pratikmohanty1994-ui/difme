#!/bin/sh
# Roles, their passwords and databases on YugabyteDB, after every sync; running it again changes nothing.
# /pw/<role> holds each role's password (Secrets yb-<role>, deploy/bootstrap/dev-secrets.sh).
set -eu
PW=${PW:-/pw}
until pg_isready -q; do sleep 3; done

can() { PGPASSWORD=$(cat "$PW/$1") psql -U "$1" -d yugabyte -tAc 'SELECT 1' >/dev/null 2>&1; }
# the password goes in as a psql variable read from the file, so it is in no process list
setpw() { printf '\\set pw `cat "%s/%s"`\nALTER ROLE "%s" LOGIN PASSWORD :'"'pw'"';\n' "$PW" "$1" "$1" | psql -q -v ON_ERROR_STOP=1 -d yugabyte; }

# A new YugabyteDB starts with the superuser's published password: that is the first thing to go.
export PGUSER=yugabyte
if ! can yugabyte; then PGPASSWORD=yugabyte setpw yugabyte; echo "the superuser has its own password"; fi
PGPASSWORD=$(cat "$PW/yugabyte"); export PGPASSWORD
sql() { psql -v ON_ERROR_STOP=1 -q "$@"; }

for role in difme difme_reader difme_bulk debezium trino feast vc offermate spec openfinance commerce aaconf partneragent support dbadmin; do
  [ "$(sql -d yugabyte -tAc "SELECT 1 FROM pg_roles WHERE rolname = '$role'")" = 1 ] || sql -d yugabyte -c "CREATE ROLE $role"
  # once its short-lived logins are in use, the role itself has no password any more (rotate.sh)
  [ "$(sql -d yugabyte -tAc "SELECT 1 FROM pg_authid WHERE rolname = '${role}_b' AND rolpassword IS NOT NULL")" = 1 ] && continue
  can $role || { setpw $role; echo "password set: $role"; }
done
# the services' two logins each, which act as the role; rotate.sh gives them their passwords
for role in difme difme_reader vc offermate spec openfinance commerce aaconf partneragent; do
  for l in ${role}_a ${role}_b; do
    [ "$(sql -d yugabyte -tAc "SELECT 1 FROM pg_roles WHERE rolname = '$l'")" = 1 ] && continue
    sql -d yugabyte -c "CREATE ROLE $l LOGIN IN ROLE $role" -c "ALTER ROLE $l SET role = '$role'"
  done
done
sql -d yugabyte -c "ALTER ROLE debezium REPLICATION"
# operators, through Warpgate only (ingress-system/warpgate): one reads what qry-svc reads, one owns the payment tables
sql -d yugabyte -c "GRANT difme_reader TO support" -c "ALTER ROLE support SET default_transaction_read_only = on" \
  -c "GRANT difme TO dbadmin" -c "ALTER ROLE dbadmin SET role = 'difme'"

# one database per owner; nobody else may even connect to it (ADR-031)
for db in difme feast vc offermate spec openfinance commerce aaconf partneragent; do
  [ "$(sql -d yugabyte -tAc "SELECT 1 FROM pg_database WHERE datname = '$db'")" = 1 ] || sql -d yugabyte -c "CREATE DATABASE $db OWNER $db"
  sql -d yugabyte -c "REVOKE CONNECT, TEMPORARY ON DATABASE $db FROM PUBLIC"
done
sql -d yugabyte -c "GRANT CONNECT ON DATABASE difme TO difme_reader, difme_bulk, debezium, trino"
echo "db-init done"
