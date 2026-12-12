---- MODULE Properties ----
EXTENDS Impl
Spec == Init /\ [][Next]_x
Bounded == x <= 3
TooTight == x <= 2
====
