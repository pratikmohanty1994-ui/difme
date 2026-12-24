#!/bin/sh
# Before every start: the database and the emergency admin user once, then our settings with the client secret filled in.
set -eu
DATA=${DATA:-/data}
rm -f /tmp/setup.yaml   # left by a start that was cut off: the setup refuses to overwrite it
[ -e "$DATA/db" ] || warpgate -c /tmp/setup.yaml unattended-setup --data-path "$DATA" --http-port 8888 --postgres-port 55432 --record-sessions
umask 077
sed "s|@CLIENT_SECRET@|$CLIENT_SECRET|" "${CONFIG:-/config/warpgate-config.yaml}" > "$DATA/warpgate.yaml"
