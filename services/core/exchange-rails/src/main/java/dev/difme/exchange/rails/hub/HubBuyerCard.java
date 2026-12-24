package dev.difme.exchange.rails.hub;

import dev.difme.exchange.rails.CardHolds;
import dev.difme.exchange.rails.PaymentHub;

/**
 * The buyer's card through the payment hub (PH-EE DifmeCardHold, answered by the rails worker through Hyperswitch).
 * The flows carry only the card's reference, never its number. A hub that cannot answer now (PSP unreachable) throws,
 * and the exchange retries the step on its next pass.
 */
public final class HubBuyerCard implements CardHolds.Card {
    private final PaymentHub hub;
    private final PaymentHub.CardOnFile card;

    public HubBuyerCard(PaymentHub hub, PaymentHub.CardOnFile card) {
        this.hub = hub;
        this.card = card;
    }

    private static Answer answer(PaymentHub.Outcome o, String approved) {
        if (approved.equals(o.status())) return new Answer("00", o.detail());
        String d = o.detail() == null ? "" : o.detail();
        return new Answer(d.length() >= 2 && Character.isDigit(d.charAt(0)) && Character.isDigit(d.charAt(1)) ? d.substring(0, 2) : "05", d);
    }

    @Override public Answer preAuth(String holdId, String buyer, long amountMinor, String cardRef) {
        PaymentHub.CardOnFile on = cardRef == null ? card : new PaymentHub.CardOnFile(null, null, null, null, cardRef);
        return answer(hub.holdCard(holdId + ":preauth", holdId, "preauth", amountMinor, on, null), "AUTHORISED");
    }

    @Override public Answer reauthorise(String networkRef, String originalRef, String buyer, long amountMinor) {
        return answer(hub.reauthoriseCard(networkRef + ":reauthorise", networkRef, originalRef, amountMinor, card), "AUTHORISED");
    }

    @Override public Answer extend(String holdId, int n) {
        return answer(hub.holdCard(holdId + ":extend:" + n, holdId, "extend", 0, card, null), "EXTENDED");
    }

    @Override public Answer capture(String holdId, long amountMinor) {
        return answer(hub.holdCard(holdId + ":capture", holdId, "capture", amountMinor, card, null), "CAPTURED");
    }

    /** Visa (BIN 4…): no zero-amount extension, so the hold is re-authorised ({@link #reauthorise}) instead. */
    @Override public boolean zeroAmountExtension() { return card.pan() == null || !card.pan().startsWith("4"); }

    @Override public Answer voidHold(String holdId, String reason) {
        return answer(hub.holdCard(holdId + ":void", holdId, "void", 0, card, reason), "VOIDED");
    }
}
