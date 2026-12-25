--------------------------- MODULE OfflineReserve ---------------------------
(* ADR-016 — the money behind what one phone may spend offline. Core moves    *)
(* money from the account into the phone's reserve (a ledger account), then   *)
(* the bank's wallet replica grants the rights; payments the phone signed     *)
(* offline are paid from the reserve when they arrive. CrdtMerge.tla covers   *)
(* the document itself: here the phone holds what it last heard.              *)
(*                                                                           *)
(* A move is stored, made in the ledger, then marked; a crash or a lost       *)
(* answer leaves it in between (…New, …Moved) for as long as it likes, and    *)
(* trying again moves nothing twice because its id is the transfer's id.      *)
(* Everything is in units of one. Phones have separate reserves, so one is    *)
(* enough. The phone is honest: one that isn't is held by the ledger, which   *)
(* never lets the reserve pay more than it has (reserve \in Nat).             *)
(*                                                                           *)
(* Safety: what the phone may still spend and what it has spent and not       *)
(* delivered is in its reserve; a payment it signed while linked, delivered   *)
(* before its waiting time is over, never bounces for lack of money.          *)
EXTENDS Naturals, Integers

CONSTANTS Money,      \* what the account holds at first
          MaxAsk, MaxPay, MaxGive, MaxRemove   \* finite model only

VARIABLES account, reserve, paid,       \* the ledger
          setNew, setMoved, setDone,    \* moves in: stored, made, marked
          backNew, backMoved, backDone, \* rights given back, on their way to the account
          closeNew, closed,             \* a removed phone's rest: underway; in all, from the moment it is stored
          linked, expired,              \* expired: removed, and the waiting time is over
          granted, current,             \* the phone: rights it has heard of; it has synced since it was last linked
          given,                        \* ... rights it gave up, in its own wallet
          good, stale,                  \* ... signed, not delivered; stale: signed when not linked, or delivered too late
          accGood, accStale,            \* taken by core, not yet in the ledger
          refused,                      \* turned down by the ledger, and the phone has not heard
          bounced,                      \* a good payment that the reserve could not pay: must not happen
          asks, pays, removes

ledger == <<account, reserve, paid>>
moves == <<setNew, setMoved, setDone, backNew, backMoved, backDone, closeNew, closed>>
link == <<linked, expired, removes>>
phone == <<granted, current, given, good, stale, pays>>
core == <<accGood, accStale, refused, bounced>>
vars == <<ledger, moves, link, phone, core, asks>>

Min(a, b) == IF a <= b THEN a ELSE b
Undelivered == good + stale + accGood + accStale
Rights == granted - given - Undelivered - refused - paid

Init == /\ account = Money /\ reserve = 0 /\ paid = 0
        /\ setNew = 0 /\ setMoved = 0 /\ setDone = 0
        /\ backNew = 0 /\ backMoved = 0 /\ backDone = 0
        /\ closeNew = 0 /\ closed = 0
        /\ linked = TRUE /\ expired = FALSE /\ removes = 0
        /\ granted = 0 /\ current = FALSE /\ given = 0 /\ good = 0 /\ stale = 0 /\ pays = 0
        /\ accGood = 0 /\ accStale = 0 /\ refused = 0 /\ bounced = 0
        /\ asks = 0

\* The customer asks; the ledger moves the money or refuses for good; core marks it.
Ask == /\ linked /\ asks < MaxAsk
       /\ asks' = asks + 1 /\ setNew' = setNew + 1
       /\ UNCHANGED <<ledger, setMoved, setDone, backNew, backMoved, backDone, closeNew, closed, link, phone, core>>
MoveIn == /\ setNew > 0
          /\ setNew' = setNew - 1
          /\ IF account > 0
             THEN /\ account' = account - 1 /\ reserve' = reserve + 1 /\ setMoved' = setMoved + 1
             ELSE UNCHANGED <<account, reserve, setMoved>>
          /\ UNCHANGED <<paid, setDone, backNew, backMoved, backDone, closeNew, closed, link, phone, core, asks>>
MarkIn == /\ setMoved > 0
          /\ setMoved' = setMoved - 1 /\ setDone' = setDone + 1
          /\ UNCHANGED <<ledger, setNew, backNew, backMoved, backDone, closeNew, closed, link, phone, core, asks>>

\* The phone syncs: core learns what it gave back and answers with its rights. The answer may be lost.
Sync == /\ linked
        /\ LET due == given - (backNew + backMoved + backDone)
               amount == Min(due, reserve - (backNew + backMoved))
           IN backNew' = IF amount > 0 THEN backNew + amount ELSE backNew
        /\ \/ granted' = setDone - closed /\ current' = TRUE
           \/ UNCHANGED <<granted, current>>
        /\ UNCHANGED <<ledger, setNew, setMoved, setDone, backMoved, backDone, closeNew, closed, link, given, good, stale, pays, core, asks>>
MoveBack == /\ backNew > 0 /\ reserve > 0
            /\ backNew' = backNew - 1 /\ backMoved' = backMoved + 1
            /\ reserve' = reserve - 1 /\ account' = account + 1
            /\ UNCHANGED <<paid, setNew, setMoved, setDone, backDone, closeNew, closed, link, phone, core, asks>>
MarkBack == /\ backMoved > 0
            /\ backMoved' = backMoved - 1 /\ backDone' = backDone + 1
            /\ UNCHANGED <<ledger, setNew, setMoved, setDone, backNew, closeNew, closed, link, phone, core, asks>>

\* The phone, with or without a network. It may not know that it was removed.
Pay == /\ current /\ Rights >= 1 /\ pays < MaxPay
       /\ pays' = pays + 1
       /\ IF linked THEN good' = good + 1 /\ UNCHANGED stale ELSE stale' = stale + 1 /\ UNCHANGED good
       /\ UNCHANGED <<ledger, moves, link, granted, current, given, core, asks>>
GiveBack == /\ Rights >= 1 /\ given < MaxGive
            /\ given' = given + 1
            /\ UNCHANGED <<ledger, moves, link, granted, current, good, stale, pays, core, asks>>
Hear == /\ refused > 0
        /\ refused' = refused - 1
        /\ UNCHANGED <<ledger, moves, link, phone, accGood, accStale, bounced, asks>>

\* A payment arrives. A removed phone's is taken only if it was signed before, and in time.
Arrive == \/ /\ good > 0 /\ ~expired
             /\ good' = good - 1 /\ accGood' = accGood + 1
             /\ UNCHANGED <<ledger, moves, link, granted, current, given, stale, pays, accStale, refused, bounced, asks>>
          \/ /\ stale > 0 /\ linked
             /\ stale' = stale - 1 /\ accStale' = accStale + 1
             /\ UNCHANGED <<ledger, moves, link, granted, current, given, good, pays, accGood, refused, bounced, asks>>
Settle == \/ /\ accGood > 0 /\ accGood' = accGood - 1
             /\ IF reserve > 0
                THEN reserve' = reserve - 1 /\ paid' = paid + 1 /\ UNCHANGED <<refused, bounced>>
                ELSE refused' = refused + 1 /\ bounced' = bounced + 1 /\ UNCHANGED <<reserve, paid>>
             /\ UNCHANGED <<account, moves, link, phone, accStale, asks>>
          \/ /\ accStale > 0 /\ accStale' = accStale - 1
             /\ IF reserve > 0
                THEN reserve' = reserve - 1 /\ paid' = paid + 1 /\ UNCHANGED refused
                ELSE refused' = refused + 1 /\ UNCHANGED <<reserve, paid>>
             /\ UNCHANGED <<account, moves, link, phone, accGood, bounced, asks>>

\* The owner removes the phone, or links it again: then it must sync before it pays.
Remove == /\ linked /\ removes < MaxRemove
          /\ linked' = FALSE /\ removes' = removes + 1
          /\ UNCHANGED <<ledger, moves, expired, phone, core, asks>>
Expire == /\ ~linked /\ ~expired
          /\ expired' = TRUE /\ good' = 0 /\ stale' = stale + good
          /\ UNCHANGED <<ledger, moves, linked, removes, granted, current, given, pays, core, asks>>
Relink == /\ ~linked
          /\ linked' = TRUE /\ expired' = FALSE /\ current' = FALSE
          /\ UNCHANGED <<ledger, moves, removes, granted, given, good, stale, pays, core, asks>>

\* What a removed phone leaves goes back, once nothing of it is underway.
Close == /\ expired /\ closeNew = 0 /\ reserve > 0
         /\ setNew + setMoved + backNew + backMoved + accGood + accStale = 0
         /\ closeNew' = reserve /\ closed' = closed + reserve
         /\ UNCHANGED <<ledger, setNew, setMoved, setDone, backNew, backMoved, backDone, link, phone, core, asks>>
MoveClose == /\ closeNew > 0
             /\ closeNew' = 0
             /\ IF reserve >= closeNew
                THEN reserve' = reserve - closeNew /\ account' = account + closeNew /\ UNCHANGED closed
                ELSE closed' = closed - closeNew /\ UNCHANGED <<reserve, account>>
             /\ UNCHANGED <<paid, setNew, setMoved, setDone, backNew, backMoved, backDone, link, phone, core, asks>>

Next == Ask \/ MoveIn \/ MarkIn \/ Sync \/ MoveBack \/ MarkBack \/ Pay \/ GiveBack \/ Hear \/ Arrive \/ Settle
        \/ Remove \/ Expire \/ Relink \/ Close \/ MoveClose

Spec == Init /\ [][Next]_vars

TypeOK == /\ \A n \in {account, reserve, paid, setNew, setMoved, setDone, backNew, backMoved, backDone, closeNew, closed,
                       given, good, stale, accGood, accStale, refused, bounced} : n \in Nat
          /\ granted \in Nat
MoneyConserved == account + reserve + paid = Money
RightsAreBacked == (current /\ ~expired /\ Rights >= 0) => Rights + Undelivered <= reserve
GoodPaymentsNeverBounce == bounced = 0
=============================================================================
