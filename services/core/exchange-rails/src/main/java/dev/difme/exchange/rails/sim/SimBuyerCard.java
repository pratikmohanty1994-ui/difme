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
    private volatile boolean declineExtensions;

    public void declinePreAuthFor(String buyer) { decliningBuyers.add(buyer); }

    public void declineExtensions(boolean on) { declineExtensions = on; }

    @Override public Answer preAuth(String holdId, String buyer, long amountMinor) {
        return decliningBuyers.contains(buyer) ? new Answer("51", "Insufficient funds") : new Answer("00", "held");
    }

    @Override public Answer extend(String holdId, int n) {
        return declineExtensions ? new Answer("05", "Do not honour") : new Answer("00", "extended");
    }

    @Override public Answer capture(String holdId, long amountMinor) { return new Answer("00", "captured"); }

    @Override public Answer voidHold(String holdId, String reason) { return new Answer("00", "released"); }
}
