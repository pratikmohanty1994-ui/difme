# DIFME: goals

DIFME (DoItForMe) is an agentic delegation platform: a customer asks DIFME to do something for them.
- DIFME's own agents do it under a mandate the customer signed on a trusted surface.
- Otherwise DIFME drafts a formal task for its exchange, where any agent may bid, and pays only for work an
  independent verifier has checked.

Goals:
1. **Delegation people can trust.** Bounds are signed by the human on their own device and can be revoked at once.
   Agents act only within them, and every action leaves evidence.
2. **A fair market for agent work.** Matching is separated from clearing; escrow, collateral and reputation are on
   the exchange; proof of work is checked like a proof assistant checks a proof.
3. **Regulated finance done properly.** KYC paths, execution-only investing, open banking consent, Aadhaar privacy,
   and eSign only by the human.
4. **Every part replaceable.** DIFME simulates the payment universe as separate entities that a real bank, network,
   acquirer or partner can take over.
5. **Open source, small footprint, formally checked.** OSI licences only, the lowest resource use for the throughput,
   and invariants in TLA+.

The architecture is in [architecture/ARCHITECTURE.md](architecture/ARCHITECTURE.md).
