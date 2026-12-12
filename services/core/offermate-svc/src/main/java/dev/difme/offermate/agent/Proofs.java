package dev.difme.offermate.agent;

import dev.difme.offermate.agent.Model.Proof;
import dev.difme.offermate.ports.Ports;
import java.util.List;

/**
 * The shopper's confirmations from the trusted surface. This service only checks that a confirmation is for what is
 * being done; vc-mandate-svc verifies the signature, the device EAT and that it is used once. A simulated proof (the
 * browser sample, which has no device key) is refused here so it never reaches the platform.
 */
final class Proofs {
    private Proofs() {}

    static void require(Proof p, String action, String subject) {
        if (p == null || p.eventJws() == null || p.deviceEat() == null || p.eventJws().isBlank() || p.deviceEat().isBlank())
            throw new Problem(403, "Approve this on your phone first.");
        if (Boolean.TRUE.equals(p.simulated())) throw new Problem(403, "Approve this in the OfferMate app on your phone.");
        if (!action.equals(p.action()) || !subject.equals(p.subject())) throw new Problem(403, "That approval was for something else. Please approve again.");
    }

    /** A downstream refusal, said plainly: 403 is the phone's approval; anything else, the service's reason as detail. */
    static Problem refusal(Ports.Refused e, String what) {
        if (e.status == 403) return new Problem(403, "Your phone's approval wasn't accepted. Please approve again.");
        String reason = e.reason();
        return new Problem(422, what + ". Please try again.", reason.isEmpty() ? List.of() : List.of(reason));
    }
}
