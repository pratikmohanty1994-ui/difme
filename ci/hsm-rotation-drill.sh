#!/usr/bin/env bash
# LMK rotation drill on the cluster, with the live Trustee KBS and OpenBao (docs/knowledge-base/ops-hsm-lmk-rotation.md,
# ADR-026). Run last in the rails report: it restarts the security module three times.
#   1. generation 1 → rotate into generation 2 (HSM_KEY_GENERATION=2, HSM_ROTATE=true): every DES key translated under
#      a new LMK made inside the module, every AES/RSA block re-wrapped under a new KBPK, generation 2 stored create-only;
#   2. restart on generation 2 without HSM_ROTATE: released by attestation from the store;
#   3. rollback: Argo CD restores the manifest (generation 1), which is still in the store.
# After each step the keys must be the same keys: identical DES check values (the hsm logs them at start) and identical
# outputs of a CVV2 (DES), an AES-CMAC and the scheme CA certificate. Nothing secret is printed.
# Argo CD's automated sync is paused for the app during the drill (it would undo the env change) and restored at the end.
set -u
ns=rails; app=card-security; port=18701
pause_argo()   { kubectl -n argocd patch application "$app" --type merge -p '{"spec":{"syncPolicy":{"automated":null}}}' >/dev/null; }
restore_argo() { kubectl -n argocd patch application "$app" --type merge -p '{"spec":{"syncPolicy":{"automated":{"prune":true,"selfHeal":true}}}}' >/dev/null; }
trap restore_argo EXIT

kcv() { kubectl -n $ns logs deploy/hsm --tail=600 2>/dev/null | grep -o 'key [a-z0-9-]* [A-Z0-9-]* check value [0-9A-F]*' | sort | sha256sum | cut -c1-16; }
probe() {
  kubectl -n $ns port-forward deploy/hsm $port:8700 >/dev/null 2>&1 & local pf=$!; sleep 3
  local cvv cmac cert
  cvv=$(curl -s -m 10 -X POST -d '{"pan":"4375510000000007","expiry":"3012"}' localhost:$port/v1/cvv2 | sha256sum | cut -c1-12)
  cmac=$(curl -s -m 10 -X POST -d '{"data":"00112233445566778899AABBCCDDEEFF"}' localhost:$port/v1/mac/cmac | sha256sum | cut -c1-12)
  cert=$(curl -s -m 10 localhost:$port/v1/certs/scheme-ca | sha256sum | cut -c1-12)
  kill $pf 2>/dev/null; wait $pf 2>/dev/null
  echo "cvv2 $cvv cmac $cmac ca $cert"
}
restart_wait() { kubectl -n $ns rollout status deploy/hsm --timeout=300s >/dev/null 2>&1 && sleep 5; }
state() { echo "kcv $(kcv) $(probe)"; }

base=$(state); echo "  lmk drill: generation 1: $base"
pause_argo
kubectl -n $ns set env deploy/hsm HSM_KEY_GENERATION=2 HSM_ROTATE=true >/dev/null && restart_wait
echo "  lmk drill: $(kubectl -n $ns logs deploy/hsm --tail=600 2>/dev/null | grep -m1 -E 'LMK rotated|rotat|refus|Exception' | cut -c1-220)"
rot=$(state); echo "  lmk drill: rotated into generation 2: $rot"
kubectl -n $ns set env deploy/hsm HSM_ROTATE- >/dev/null && restart_wait
echo "  lmk drill: $(kubectl -n $ns logs deploy/hsm --tail=600 2>/dev/null | grep -m1 -E 'released by attestation|refus|Exception' | cut -c1-200)"
gen2=$(state); echo "  lmk drill: generation 2 from the store: $gen2"
restore_argo; trap - EXIT
# Argo CD puts the manifest's env back (no HSM_KEY_GENERATION: generation 1): the rollback path.
for _ in $(seq 30); do
  [ -z "$(kubectl -n $ns get deploy hsm -o jsonpath='{.spec.template.spec.containers[0].env[?(@.name=="HSM_KEY_GENERATION")].value}')" ] && break; sleep 10
done
restart_wait
back=$(state); echo "  lmk drill: rolled back to generation 1: $back"
if [ "$rot" = "$base" ] && [ "$gen2" = "$base" ] && [ "$back" = "$base" ] && ! grep -q "  0\{12\}\|e3b0c44298fc" <<<"$base"; then
  echo "  lmk drill: ok (same keys under the new LMK/KBPK, from the store, and after rollback)"
else
  echo "  lmk drill: FAILED (keys differ between steps, or a probe got no answer)"; exit 1
fi
