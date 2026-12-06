------------------------- MODULE TaskVerificationClearing -------------------------
(* ADR-036/037: one TaskSpec job in exchange-svc, cleared by the independent    *)
(* verifier. Dual lock: the buyer's budget and the provider's bond are held as   *)
(* two pending legs of the same job. Hooks (ERC-8183 style) may veto submit and  *)
(* settle, never expiry or slashing.                                             *)
(*                                                                               *)
(* Safety:                                                                       *)
(*  EscrowConservation                  money is only moved, never made or lost  *)
(*  NoSettlementWithoutAffirmedReceipt  a provider is paid only on a receipt     *)
(*                                      from the verifier that affirms the spec  *)
(*  AtomicSlashingOnCounterexample      a counterexample refunds the buyer and   *)
(*                                      moves the bond in one step, no half-way  *)
(* Liveness:                                                                     *)
(*  NonHookableExpiryLiveness           every job ends, whatever the hooks and   *)
(*                                      the verifier do (expiry cannot be vetoed)*)
(*                                                                               *)
(* Mutants: each name turns on one deliberate bug (mutants.sh); the normal       *)
(* configuration uses Mutants = {}.                                              *)
EXTENDS Naturals

CONSTANTS Budget,     \* ceiling the buyer locks (minor units)
          Bond,       \* provider's performance bond
          Deadline,   \* expiry, in ticks
          Mutants

BuyerInit == Budget
ProviderInit == Bond
Total == BuyerInit + ProviderInit
Terminal == {"settled", "slashed", "expired"}

VARIABLES
  job,          \* "open" | "locked" | "submitted" | "slashing" | Terminal
  receipt,      \* verifier's signed verdict: "none" | "affirmed" | "counterexample"
  hook,         \* TRUE once a hook vetoes (an adversarial or broken hook)
  clock,
  buyer, provider, escrowBuyer, escrowBond,
  paidOn        \* history: the receipt in force when the provider was paid

vars == <<job, receipt, hook, clock, buyer, provider, escrowBuyer, escrowBond, paidOn>>

TypeOK ==
  /\ job \in {"open", "locked", "submitted", "slashing"} \cup Terminal
  /\ receipt \in {"none", "affirmed", "counterexample"}
  /\ hook \in BOOLEAN
  /\ clock \in 0..Deadline
  /\ {buyer, provider, escrowBuyer, escrowBond} \subseteq 0..Total + Budget
  /\ paidOn \in {"never", "none", "affirmed", "counterexample"}

Init ==
  /\ job = "open"
  /\ receipt = "none"
  /\ hook = FALSE
  /\ clock = 0
  /\ buyer = BuyerInit /\ provider = ProviderInit
  /\ escrowBuyer = 0 /\ escrowBond = 0
  /\ paidOn = "never"

(* Both legs pend in one ledger batch (TigerBeetle linked transfers).          *)
Lock ==
  /\ job = "open"
  /\ buyer' = buyer - Budget /\ escrowBuyer' = Budget
  /\ provider' = provider - Bond /\ escrowBond' = Bond
  /\ job' = "locked"
  /\ UNCHANGED <<receipt, hook, clock, paidOn>>

Submit ==
  /\ job = "locked"
  /\ ~hook
  /\ job' = "submitted"
  /\ UNCHANGED <<receipt, hook, clock, buyer, provider, escrowBuyer, escrowBond, paidOn>>

(* The isolated verifier signs a receipt (EAT-appraised key). It may never      *)
(* answer: nothing below is fair to it.                                        *)
Verify(v) ==
  /\ job = "submitted" /\ receipt = "none"
  /\ receipt' = v
  /\ UNCHANGED <<job, hook, clock, buyer, provider, escrowBuyer, escrowBond, paidOn>>

(* Metered settlement: the provider earns m <= Budget, the rest goes back.     *)
Settle(m) ==
  /\ job = "submitted"
  /\ ~hook
  /\ IF "settle-unverified" \in Mutants THEN TRUE ELSE receipt = "affirmed"
  /\ provider' = provider + m + escrowBond
  /\ buyer' = buyer + (escrowBuyer - m)
       + (IF "leaky-meter" \in Mutants THEN 1 ELSE 0)
  /\ escrowBuyer' = 0 /\ escrowBond' = 0
  /\ paidOn' = receipt
  /\ job' = "settled"
  /\ UNCHANGED <<receipt, hook, clock>>

(* A counterexample: buyer refunded and bond forfeited to the buyer together.  *)
Slash ==
  /\ job = "submitted" /\ receipt = "counterexample"
  /\ IF "split-slash" \in Mutants
       THEN /\ buyer' = buyer + escrowBond /\ escrowBond' = 0
            /\ escrowBuyer' = escrowBuyer /\ job' = "slashing"
       ELSE /\ buyer' = buyer + escrowBuyer + escrowBond
            /\ escrowBuyer' = 0 /\ escrowBond' = 0 /\ job' = "slashed"
  /\ UNCHANGED <<receipt, hook, clock, provider, paidOn>>

(* Only reachable under split-slash: the second half of a non-atomic slash.    *)
FinishSlash ==
  /\ job = "slashing"
  /\ buyer' = buyer + escrowBuyer /\ escrowBuyer' = 0
  /\ job' = "slashed"
  /\ UNCHANGED <<receipt, hook, clock, provider, escrowBond, paidOn>>

SetHook ==
  /\ job \notin Terminal /\ ~hook
  /\ hook' = TRUE
  /\ UNCHANGED <<job, receipt, clock, buyer, provider, escrowBuyer, escrowBond, paidOn>>

Tick ==
  /\ clock < Deadline /\ job \notin Terminal
  /\ clock' = clock + 1
  /\ UNCHANGED <<job, receipt, hook, buyer, provider, escrowBuyer, escrowBond, paidOn>>

(* Refund at expiry: both legs return to their owners. Not hookable.           *)
Expire ==
  /\ clock = Deadline
  /\ job \in {"open", "locked", "submitted"}
  /\ IF "hookable-expiry" \in Mutants THEN ~hook ELSE TRUE
  /\ buyer' = buyer + escrowBuyer /\ provider' = provider + escrowBond
  /\ escrowBuyer' = 0 /\ escrowBond' = 0
  /\ job' = "expired"
  /\ UNCHANGED <<receipt, hook, clock, paidOn>>

Next ==
  \/ Lock \/ Submit \/ Verify("affirmed") \/ Verify("counterexample")
  \/ \E m \in 0..Budget : Settle(m)
  \/ Slash \/ FinishSlash \/ SetHook \/ Tick \/ Expire

Spec == Init /\ [][Next]_vars /\ WF_vars(Tick) /\ WF_vars(Expire) /\ WF_vars(FinishSlash)

-----------------------------------------------------------------------------
EscrowConservation == buyer + provider + escrowBuyer + escrowBond = Total

NoSettlementWithoutAffirmedReceipt ==
  (job = "settled" => paidOn = "affirmed") /\ paidOn \in {"never", "affirmed"}

AtomicSlashingOnCounterexample ==
  /\ job # "slashing"
  /\ job = "slashed" =>
       /\ escrowBuyer = 0 /\ escrowBond = 0
       /\ buyer = BuyerInit + Bond /\ provider = ProviderInit - Bond

NonHookableExpiryLiveness == <>(job \in Terminal)
=============================================================================
