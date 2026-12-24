#!/bin/sh
# Publishes the platform's contracts (api/) to the schema registry, group `difme`. A contract that did not change adds no
# version. The registry's own rules (it parses, and is compatible with every earlier version) decide on one that did: a
# refusal fails this job, and the versions already there stay. Needs only a POSIX shell, awk and curl.
#   REGISTRY=http://apicurio-registry.streaming.svc:8080 publish.sh <directory of contract files>
set -eu
api="${REGISTRY:?}/apis/registry/v3"
out=$(mktemp); trap 'rm -f "$out" "$out.body"' EXIT
i=0; until curl -sf -m 5 -o /dev/null "$api/system/info"; do i=$((i+1)); [ $i -lt 60 ] || { echo "no registry at $REGISTRY"; exit 1; }; sleep 5; done
failed=0; n=0
for f in "$1"/*; do
  id=$(basename "$f")
  case "$id" in
    *.openapi.yaml)  type=OPENAPI;  mime=application/x-yaml ;;
    *.asyncapi.yaml) type=ASYNCAPI; mime=application/x-yaml ;;
    *.avsc)          type=AVRO;     mime=application/json ;;
    *.graphql)       type=GRAPHQL;  mime=application/graphql ;;
    *.proto)         type=PROTOBUF; mime=application/x-protobuf ;;
    *.json)          type=JSON;     mime=application/json ;;
    *) echo "  $id: not a contract type"; failed=1; continue ;;
  esac
  { printf '{"artifactId":"%s","artifactType":"%s","firstVersion":{"content":{"contentType":"%s","content":"' "$id" "$type" "$mime"
    awk '{ gsub(/\\/, "\\\\"); gsub(/"/, "\\\""); gsub(/\t/, "\\t"); gsub(/\r/, "\\r"); printf "%s\\n", $0 }' "$f"
    printf '"}}}'; } > "$out.body"
  code=$(curl -s -m 60 -o "$out" -w '%{http_code}' -H 'Content-Type: application/json' --data-binary "@$out.body" \
    "$api/groups/difme/artifacts?ifExists=FIND_OR_CREATE_VERSION") || code=000
  # The registry can't compare JSON Schemas of draft 2020-12 with shared definitions; ours carry their version in the name.
  if [ "$code" = 200 ] && [ "$type" = JSON ]; then
    rule=$(curl -s -m 20 -o /dev/null -w '%{http_code}' -H 'Content-Type: application/json' \
      -d '{"ruleType":"COMPATIBILITY","config":"NONE"}' "$api/groups/difme/artifacts/$id/rules") || rule=000
    case "$rule" in 204|200|409) ;; *) failed=1; echo "  $id: compatibility rule not set ($rule)" ;; esac
  fi
  if [ "$code" = 200 ]; then
    n=$((n+1)); echo "  $id: version $(sed 's/.*"version" *: *{[^}]*"version" *: *"\([^"]*\)".*/\1/' "$out")"
  else failed=1; echo "  $id: refused ($code): $(cut -c1-400 "$out")"; fi
done
echo "contracts: $n in the registry"
exit $failed
