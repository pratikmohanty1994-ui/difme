#!/usr/bin/env bash
# Proves the invariants bite: each mutant switches on one deliberate bug and TLC
# must report the named property as violated. Exits non-zero if a mutant passes.
set -euo pipefail
JAR=${TLA_JAR:-/opt/tla/tla2tools.jar}
cd "$(dirname "$0")"
work=$(mktemp -d); trap 'rm -rf "$work"' EXIT
status=0
#  spec                        mutant              property that must fail
while read -r spec mutant prop; do
  [ -z "$spec" ] && continue
  sed "s/Mutants = {}/Mutants = {\"$mutant\"}/" "$spec.cfg" > "$work/$spec.cfg"
  cp "$spec.tla" "$work/"
  out=$( (cd "$work" && java -XX:+UseParallelGC -cp "$JAR" tlc2.TLC -workers auto -deadlock \
          -metadir "$work/meta-$mutant" -config "$spec.cfg" "$spec.tla") 2>&1 || true)
  if grep -qE "(Invariant|Temporal property) $prop (is|was) violated" <<<"$out"; then
    echo "✓ $spec [$mutant] breaks $prop"
  else
    echo "✗ $spec [$mutant] did not break $prop"; grep -E "violated|Error|No error" <<<"$out" | head -5; status=1
  fi
done <<'LIST'
DelegatedMandateLifecycle   cached-status       NoExecutionAfterRevocation
DelegatedMandateLifecycle   no-tx-cap           NoCapOverflow
DelegatedMandateLifecycle   no-cum-cap          NoCapOverflow
DelegatedMandateLifecycle   agent-esign         NoAutonomousESign
DelegatedMandateLifecycle   deep-chain          BoundedDelegationChain
DelegatedMandateLifecycle   stranger-acts       BoundedDelegationChain
DelegatedMandateLifecycle   lazy-consent        RevocationForcesRefusalReceipt
DelegatedMandateLifecycle   over-debit          ReserveBlockConservation
DelegatedMandateLifecycle   stranded-funds      ReserveBlockConservation
DelegatedMandateLifecycle   silent-escalation   ReadToWriteRequiresEscalation
DelegatedMandateLifecycle   read-writes         ReadToWriteRequiresEscalation
TaskVerificationClearing    leaky-meter         EscrowConservation
TaskVerificationClearing    settle-unverified   NoSettlementWithoutAffirmedReceipt
TaskVerificationClearing    split-slash         AtomicSlashingOnCounterexample
TaskVerificationClearing    hookable-expiry     NonHookableExpiryLiveness
LIST
exit $status
