package dev.difme.exchange.rails.sim;

import dev.difme.exchange.rails.CardHolds;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The buyer's card on the simulated rails: approves every step, except what a test asks it to decline (a buyer whose
 * pre-authorisation is refused with 51, or the issuer declining every extension with 05).
 */
public final class SimBuyerCard implements CardHolds.Card {
    private final Set<String> decliningBuyers = ConcurrentHashMap.newKeySet();
    private volatile boolean declineExtensions, visa;
    private final java.util.List<String> steps = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** A Visa card: no zero-amount extension; the hold is re-authorised (an extension decline declines those too). */
    public void visa(boolean on) { visa = on; }

    /** The network steps so far ("preauth holdId", "void holdId", …), for tests. */
    public java.util.List<String> steps() { return java.util.List.copyOf(steps); }

    public void declinePreAuthFor(String buyer) { decliningBuyers.add(buyer); }

    public void declineExtensions(boolean on) { declineExtensions = on; }

    @Override public boolean zeroAmountExtension() { return !visa; }

    @Override public Answer reauthorise(String networkRef, String originalRef, String buyer, long amountMinor) {
        steps.add("reauth " + networkRef + " of " + originalRef);
        return declineExtensions || decliningBuyers.contains(buyer) ? new Answer("05", "Do not honour") : new Answer("00", "held");
    }

    @Override public Answer preAuth(String holdId, String buyer, long amountMinor, String cardRef) {
        steps.add("preauth " + holdId + (cardRef == null ? "" : " with a credential"));
        return decliningBuyers.contains(buyer) ? new Answer("51", "Insufficient funds") : new Answer("00", "held");
    }

    @Override public Answer extend(String holdId, int n) {
        return declineExtensions ? new Answer("05", "Do not honour") : new Answer("00", "extended");
    }

    @Override public Answer capture(String holdId, long amountMinor) {
        steps.add("capture " + holdId);
        return new Answer("00", "captured");
    }

    @Override public Answer voidHold(String holdId, String reason) {
        steps.add("void " + holdId);
        return new Answer("00", "released");
    }
}
