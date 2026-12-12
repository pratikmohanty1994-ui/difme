---- MODULE Impl ----
EXTENDS Naturals
VARIABLE \* @type: Int;
  x
Init == x = 0
Next == x' = IF x < 3 THEN x + 1 ELSE x
====
