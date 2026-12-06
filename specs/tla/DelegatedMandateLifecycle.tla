------------------------ MODULE DelegatedMandateLifecycle ------------------------
(* ADR-034: a human's open intent mandate, delegated to agents (dSD-JWT chain), *)
(* executed on rails, legally signed (CCA eSign) and revocable (status list).    *)
(*                                                                             *)
(* Safety:                                                                     *)
(*  NoExecutionAfterRevocation  no execution is logged after the revocation    *)
(*                              (rails check the status list, not a cache)     *)
(*  NoCapOverflow               each execution <= PerTxCap, the sum <= Cap     *)
(*  NoAutonomousESign           every statutory signature consumes its own     *)
(*                              live trusted-surface event of the human        *)
(*  BoundedDelegationChain      every holder chains back to the human's key    *)
(*                              in at most MaxDepth links; only holders act    *)
(*                                                                             *)
(* Mutants: each name turns on one deliberate bug (mutants.sh); the          *)
(* normal configuration uses Mutants = {}.                                     *)
EXTENDS Naturals, Sequences, FiniteSets

CONSTANTS Agents,      \* agent keys that may receive delegation
          Cap,         \* cumulative cap of the open mandate (minor units)
          PerTxCap,    \* per-execution cap
          MaxDepth,    \* longest permitted delegation chain from the human
          Mutants

Human == "human"
Keys == {Human} \cup Agents
NoParent == "none"

VARIABLES
  status,     \* the mandate's status-list entry: "active" | "revoked"
  railView,   \* what a rail last cached of that entry (stale until synced)
  parent,     \* delegation links: parent[k] signed k's key into the chain
  spent,      \* cumulative executed amount
  surface,    \* unconsumed trusted-surface events of the human (count)
  esigns,     \* history: signers of completed eSigns, as a sequence
  surfaceUsed,\* history: trusted-surface events consumed by eSigns
  execs       \* history: set of [by, amt, revoked] for every execution

vars == <<status, railView, parent, spent, surface, esigns, surfaceUsed, execs>>

TypeOK ==
  /\ status \in {"active", "revoked"}
  /\ railView \in {"active", "revoked"}
  /\ parent \in [Keys -> Keys \cup {NoParent}]
  /\ spent \in 0..Cap + PerTxCap
  /\ surface \in 0..2
  /\ Len(esigns) \in 0..2

Holders == {k \in Keys : k = Human \/ parent[k] # NoParent}

RECURSIVE Depth(_, _)
Depth(k, n) == IF k = Human THEN n
               ELSE IF parent[k] = NoParent \/ n > Cardinality(Keys) THEN Cardinality(Keys) + 1
               ELSE Depth(parent[k], n + 1)

Init ==
  /\ status = "active"
  /\ railView = "active"
  /\ parent = [k \in Keys |-> NoParent]
  /\ spent = 0
  /\ surface = 0
  /\ esigns = <<>>
  /\ surfaceUsed = 0
  /\ execs = {}

(* The human confirms something on the edge trusted surface (device-key signed, *)
(* attestation-appraised). Bounded so the state space stays finite.            *)
SurfaceEvent ==
  /\ surface < 2
  /\ surfaceUsed + surface < 2
  /\ surface' = surface + 1
  /\ UNCHANGED <<status, railView, parent, spent, esigns, surfaceUsed, execs>>

(* CCA eSign of the open mandate. Only the human, only on a live surface event. *)
ESign(actor) ==
  /\ Len(esigns) < 2
  /\ IF "agent-esign" \in Mutants THEN TRUE ELSE (actor = Human /\ surface > 0)
  /\ surface' = IF surface > 0 THEN surface - 1 ELSE 0
  /\ surfaceUsed' = IF surface > 0 THEN surfaceUsed + 1 ELSE surfaceUsed
  /\ esigns' = Append(esigns, actor)
  /\ UNCHANGED <<status, railView, parent, spent, execs>>

(* A holder delegates to a new agent key (a Key Binding SD-JWT in the chain).  *)
Delegate(from, to) ==
  /\ from \in Holders
  /\ to \in Agents /\ to \notin Holders
  /\ status = "active"
  /\ IF "deep-chain" \in Mutants THEN TRUE ELSE Depth(from, 0) < MaxDepth
  /\ parent' = [parent EXCEPT ![to] = from]
  /\ UNCHANGED <<status, railView, spent, surface, esigns, surfaceUsed, execs>>

(* A rail executes a closed mandate presented by an agent.                     *)
Execute(a, amt) ==
  /\ a \in Agents
  /\ IF "stranger-acts" \in Mutants THEN TRUE ELSE a \in Holders
  /\ Len(esigns) > 0                                         \* legally effective
  /\ IF "cached-status" \in Mutants THEN railView = "active" ELSE status = "active"
  /\ IF "no-tx-cap" \in Mutants THEN TRUE ELSE amt <= PerTxCap
  /\ IF "no-cum-cap" \in Mutants THEN TRUE ELSE spent + amt <= Cap
  /\ spent + amt <= Cap + PerTxCap                          \* keeps mutants finite
  /\ spent' = spent + amt
  /\ execs' = execs \cup {[by |-> a, amt |-> amt, revoked |-> status = "revoked"]}
  /\ UNCHANGED <<status, railView, parent, surface, esigns, surfaceUsed>>

(* The kill switch on the trusted surface flips the status-list entry.         *)
Revoke ==
  /\ status = "active"
  /\ status' = "revoked"
  /\ UNCHANGED <<railView, parent, spent, surface, esigns, surfaceUsed, execs>>

(* A rail refreshes its cached copy of the status list.                        *)
SyncRail ==
  /\ railView # status
  /\ railView' = status
  /\ UNCHANGED <<status, parent, spent, surface, esigns, surfaceUsed, execs>>

Next ==
  \/ SurfaceEvent
  \/ \E k \in Keys : ESign(k)
  \/ \E f \in Keys, t \in Agents : Delegate(f, t)
  \/ \E a \in Agents, n \in 1..PerTxCap + 1 : Execute(a, n)
  \/ Revoke
  \/ SyncRail

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
NoExecutionAfterRevocation == \A e \in execs : ~e.revoked

NoCapOverflow ==
  /\ spent <= Cap
  /\ \A e \in execs : e.amt <= PerTxCap

NoAutonomousESign ==
  /\ \A i \in 1..Len(esigns) : esigns[i] = Human
  /\ surfaceUsed = Len(esigns)

BoundedDelegationChain ==
  /\ \A k \in Holders : Depth(k, 0) <= MaxDepth
  /\ \A e \in execs : e.by \in Holders
=============================================================================
