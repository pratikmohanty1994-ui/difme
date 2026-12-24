#!/bin/sh
# New database passwords every 15 minutes, each valid for one hour (ADR-001). Every role a service signs in with has two
# logins, <role>_a and <role>_b, which act as the role itself (so it owns every table). Each run changes the login that
# the service's Secret does not name and then points the Secret at it. The previous login keeps working until its hour is
# over, open connections stay open, and the drivers read the mounted file again for each new connection.
# No login is ever dropped: on YugabyteDB, DROP ROLE aborts the transactions running at that moment.
# Three steps, one container each, over the shared directory /w: pick, change, publish.
set -eu
LOGINS="core-platform/difme core-platform/difme_reader vc/vc core-platform/offermate core-platform/spec
  open-finance/openfinance open-finance/aaconf commerce/commerce partner-agent/partneragent"
W=${W:-/w}
PW=${PW:-/pw}
API=${API:-https://kubernetes.default.svc}
SA=${SA:-/var/run/secrets/kubernetes.io/serviceaccount}

name() { echo "yb-login-$1" | tr _ -; }
api() {  # api <method> <namespace> <secret> [curl option]...
  m=$1; u="$API/api/v1/namespaces/$2/secrets/$3"; shift 3
  printf 'header = "Authorization: Bearer %s"\n' "$(cat "$SA/token")" | curl -sS -m 20 --cacert "$SA/ca.crt" -K - -X "$m" "$@" "$u"
}

pick() {  # the login each Secret does not name, with a new password; a service that is not installed is left out
  for l in $LOGINS; do
    ns=${l%/*} role=${l#*/}
    code=$(api GET "$ns" "$(name "$role")" -o "$W/secret" -w '%{http_code}')
    [ "$code" = 404 ] && continue
    [ "$code" = 200 ] || { echo "$l: reading its Secret answered $code"; exit 1; }
    now=$(sed -n 's/.*"pg_service.conf": *"\([^"]*\)".*/\1/p' "$W/secret" | base64 -d | sed -n 's/^user=//p')
    rm "$W/secret"
    [ "$now" = "${role}_a" ] && next=${role}_b || next=${role}_a
    head -c 24 /dev/urandom | od -An -tx1 | tr -d ' \n' > "$W/$next.pw"
    echo "$ns $role $next"
  done > "$W/plan"
}

change() {
  until pg_isready -q; do sleep 3; done
  PGPASSWORD=$(cat "$PW/yugabyte"); export PGPASSWORD
  while read -r ns role next; do
    [ "$(psql -tAc "SELECT 1 FROM pg_roles WHERE rolname = '$next'")" = 1 ] || { echo "$next: db-init has not made it yet"; exit 1; }
    {
      printf '\\set pw `cat "%s/%s.pw"`\n' "$W" "$next"
      echo "SELECT format('ALTER ROLE %I PASSWORD %L VALID UNTIL %L', '$next', :'pw', now() + interval '1 hour') \\gexec"
      # on the second change nobody uses the role's first, lasting password any more
      [ "$next" = "${role}_a" ] || echo "SELECT 'ALTER ROLE $role PASSWORD NULL' FROM pg_authid WHERE rolname = '$role' AND rolpassword IS NOT NULL \\gexec"
    } | psql -q -v ON_ERROR_STOP=1
    # published only once it is known to work
    PGPASSWORD=$(cat "$W/$next.pw") psql -U "$next" -d yugabyte -tAc 'SELECT 1' >/dev/null
  done < "$W/plan"
}

publish() {
  while read -r ns role next; do
    conf=$(printf '[yb]\nuser=%s\npassword=%s\n' "$next" "$(cat "$W/$next.pw")" | base64 | tr -d '\n')
    code=$(printf '{"data":{"pg_service.conf":"%s"}}' "$conf" > "$W/patch"
      api PATCH "$ns" "$(name "$role")" -H 'Content-Type: application/merge-patch+json' --data-binary "@$W/patch" -o /dev/null -w '%{http_code}')
    [ "$code" = 200 ] || { echo "$ns/$role: writing its Secret answered $code"; exit 1; }
    echo "$ns/$role signs in as $next"
  done < "$W/plan"
}

"$1"
