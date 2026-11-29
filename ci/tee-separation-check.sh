#!/usr/bin/env bash
# Per-resource separation in Trustee (ADR-026, deploy/platform/security/tee-key-release/resource-policy.rego): the
# security module's keys (difme/hsm/*) are released only to the hsm's measurement, the notary's seed only to the
# notary's. Check: the hsm image, presenting the notary's measurement (sample TEE svn 2), must not get the hsm keys.
# It runs as a throwaway pod with the hsm's service account (Trustee's mesh policy admits it), no OpenBao bootstrap
# (nothing can be written), and is deleted afterwards. Exit 1 when the keys were released (no separation).
set -u
ns=rails; pod=tee-separation-check
ovr=$(python3 -c 'import json
c={"name":"hsm","image":"ghcr.io/pratikmohanty1994-ui/difme-hsm:0.1.0",
   "env":[{"name":"HSM_KBS_URL","value":"http://trustee-kbs.security.svc:8080"},{"name":"HSM_TEE_SVN","value":"2"},
          {"name":"HSM_TMPFS","value":"/run/hsm"},{"name":"JAVA_TOOL_OPTIONS","value":"-XX:MaxRAMPercentage=70"}],
   "volumeMounts":[{"name":"run","mountPath":"/run/hsm"},{"name":"tmp","mountPath":"/tmp"}],
   "resources":{"requests":{"cpu":"20m","memory":"128Mi"},"limits":{"memory":"256Mi"}},
   "securityContext":{"allowPrivilegeEscalation":False,"readOnlyRootFilesystem":True,"capabilities":{"drop":["ALL"]}}}
print(json.dumps({"spec":{"serviceAccountName":"hsm","restartPolicy":"Never",
  "securityContext":{"runAsNonRoot":True,"runAsUser":185,"runAsGroup":185,"seccompProfile":{"type":"RuntimeDefault"}},
  "volumes":[{"name":"run","emptyDir":{"medium":"Memory","sizeLimit":"1Mi"}},{"name":"tmp","emptyDir":{"medium":"Memory","sizeLimit":"16Mi"}}],
  "containers":[c]}}))')
kubectl -n $ns delete pod $pod --ignore-not-found >/dev/null 2>&1
kubectl -n $ns run $pod --image=ghcr.io/pratikmohanty1994-ui/difme-hsm:0.1.0 --restart=Never \
  --labels=difme/team=rails,business.metric=security-module --overrides="$ovr" >/dev/null
for _ in $(seq 24); do
  log=$(kubectl -n $ns logs $pod 2>/dev/null)
  grep -qE "released by attestation|KBS|refus|denied|Exception|HTTP [0-9]{3}" <<<"$log" && break
  phase=$(kubectl -n $ns get pod $pod -o jsonpath='{.status.phase}' 2>/dev/null)
  [ "$phase" = Failed ] || [ "$phase" = Succeeded ] && break
  sleep 5
done
log=$(kubectl -n $ns logs $pod 2>/dev/null)
kubectl -n $ns delete pod $pod --wait=false >/dev/null 2>&1
echo "$log" | grep -E "hsm:|KBS|refus|denied|Exception" | head -4 | sed 's/^/  tee separation: notary measurement asking for hsm keys: /' | cut -c1-300
if grep -q "keys released by attestation" <<<"$log"; then
  echo "  tee separation: FAILED - the hsm keys were released to another workload's measurement"
  exit 1
fi
if grep -qE "Refused.*HTTP (401|403)" <<<"$log"; then
  echo "  tee separation: ok (the KBS refused the hsm keys to the notary's measurement)"
else
  echo "  tee separation: inconclusive - no KBS refusal seen (the pod failed for another reason, or never reached the KBS)"
  exit 1
fi
