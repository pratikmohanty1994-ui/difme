package dev.difme.exchange.rails;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The exchange's record of the buyers' card holds (state, validity, extensions), over a {@link Card} that does the
 * network step: the simulator, or the buyer's card through the payment hub (PH-EE DifmeCardHold → Hyperswitch →
 * acquirer → scheme → issuer). The validity the issuer gives a pre-authorisation (30 days on the simulated scheme) is
 * configured, since the network does not say it in its answer.
 */
public final class CardHolds implements CardHoldPort {
    /** One network step on a hold; answers the response code ("00" approved) and a detail. */
    public interface Card {
        record Answer(String code, String detail) {
            public boolean approved() { return "00".equals(code); }
        }

        /** cardRef: the card to hold it on, or null for the buyer's card this port is set up with. */
        Answer preAuth(String holdId, String buyer, long amountMinor, String cardRef);

        /** n: the extension's number (1, 2, …), so that a retry of the same extension is not a second one. */
        Answer extend(String holdId, int n);

        Answer capture(String holdId, long amountMinor);

        Answer voidHold(String holdId, String reason);

        /**
         * Whether the card's scheme extends a pre-authorisation with a zero-amount one (Mastercard). Visa has none for
         * this merchant category (Core Rules, public edition 24 Oct 2026: extended authorisation in India is MCC 6300
         * only, and an incremental does not extend the timeframe), so a Visa hold is re-authorised instead.
         */
        default boolean zeroAmountExtension() { return true; }

        /**
         * A re-authorisation: a new merchant-initiated authorisation for the full amount under its own network id,
         * replacing a hold about to lapse before the goods are presented (Visa: delayed shipment). originalRef is the
         * first authorisation, the one the buyer took part in; the network is told its transaction id.
         */
        Answer reauthorise(String networkRef, String originalRef, String buyer, long amountMinor);
    }

    private final Map<String, CardHold> holds = new ConcurrentHashMap<>();
    private volatile Card card;
    private volatile long validityMs, reauthValidityMs;

    public CardHolds(Card card, long validityMs) {
        this.card = card;
        this.validityMs = validityMs;
        this.reauthValidityMs = validityMs;
    }

    public void useCard(Card c) { card = c; }

    public void validity(long ms) { validityMs = ms; }

    /** How long the issuer keeps an authorisation on a card that is re-authorised (Visa), set apart from validity. */
    public void reauthValidity(long ms) { reauthValidityMs = ms; }

    /** The validity the buyer's card gets from its issuer, by scheme. */
    public long validityMs() { return card.zeroAmountExtension() ? validityMs : reauthValidityMs; }

    /** Whether the buyer's card is kept alive by re-authorising (Visa) rather than a zero-amount extension. */
    public boolean reauthorises() { return !card.zeroAmountExtension(); }

    @Override
    public synchronized CardHold preAuth(String holdId, String buyer, long amountMinor, long nowMs, String cardRef) {
        CardHold h = holds.get(holdId);
        if (h != null) return h;                                           // idempotent: the first answer stands
        Card.Answer a = card.preAuth(holdId, buyer, amountMinor, cardRef);
        h = new CardHold(holdId, buyer, amountMinor, 0, a.approved() ? State.AUTHORISED : State.DECLINED, nowMs,
                a.approved() ? nowMs + validityMs() : nowMs, 0, a.code(), a.detail());
        holds.put(holdId, h);
        return h;
    }

    @Override
    public synchronized CardHold extend(String holdId, long nowMs) {
        CardHold h = require(holdId);
        if (!h.authorised()) return h;
        int n = h.extensions() + 1;
        if (!card.zeroAmountExtension()) return reauthorise(h, n, nowMs);
        Card.Answer a = card.extend(h.ref(), n);
        h = a.approved()
                ? new CardHold(h.holdId(), h.buyer(), h.amountMinor(), 0, State.AUTHORISED, h.createdAtMs(), nowMs + validityMs,
                        n, a.code(), a.detail(), h.networkRef())
                : new CardHold(h.holdId(), h.buyer(), h.amountMinor(), 0, State.AUTHORISED, h.createdAtMs(), h.validUntilMs(),
                        h.extensions(), a.code(), a.detail(), h.networkRef());
        holds.put(holdId, h);
        return h;
    }

    /**
     * Visa: authorise the full amount again under a new network id (holdId~n, so a retried step is the same one), then
     * reverse the authorisation it replaces. Declined: the old hold stands until it lapses, and the next pass tries
     * again. A reversal the network cannot answer now is not fatal: the replaced authorisation lapses on its own, and
     * the issuer releases it then.
     */
    private CardHold reauthorise(CardHold h, int n, long nowMs) {
        String ref = h.holdId() + "~" + n;
        Card.Answer a = card.reauthorise(ref, h.holdId(), h.buyer(), h.amountMinor());
        if (!a.approved()) {
            h = new CardHold(h.holdId(), h.buyer(), h.amountMinor(), 0, State.AUTHORISED, h.createdAtMs(), h.validUntilMs(),
                    h.extensions(), a.code(), a.detail(), h.networkRef());
            holds.put(h.holdId(), h);
            return h;
        }
        String replaced = h.ref();
        h = new CardHold(h.holdId(), h.buyer(), h.amountMinor(), 0, State.AUTHORISED, h.createdAtMs(), nowMs + reauthValidityMs, n,
                a.code(), "re-authorised as " + ref, ref);
        holds.put(h.holdId(), h);
        try {
            card.voidHold(replaced, "re-authorised as " + ref);
        } catch (RuntimeException ignored) {
            // the replaced authorisation lapses at the issuer by itself
        }
        return h;
    }

    @Override
    public synchronized CardHold capture(String holdId, long amountMinor, long nowMs) {
        CardHold h = require(holdId);
        if (!h.authorised()) return h;
        if (amountMinor <= 0 || amountMinor > h.amountMinor()) throw new IllegalArgumentException("capture must be 1.." + h.amountMinor());
        if (nowMs > h.validUntilMs()) {
            h = new CardHold(h.holdId(), h.buyer(), h.amountMinor(), 0, State.VOIDED, h.createdAtMs(), h.validUntilMs(), h.extensions(),
                    "12", "the hold lapsed at the issuer before capture", h.networkRef());
            holds.put(holdId, h);
            return h;
        }
        Card.Answer a = card.capture(h.ref(), amountMinor);
        h = new CardHold(h.holdId(), h.buyer(), h.amountMinor(), a.approved() ? amountMinor : 0, a.approved() ? State.CAPTURED : State.AUTHORISED,
                h.createdAtMs(), h.validUntilMs(), h.extensions(), a.code(), a.detail(), h.networkRef());
        holds.put(holdId, h);
        return h;
    }

    @Override
    public synchronized CardHold voidHold(String holdId, String reason) {
        CardHold h = require(holdId);
        if (!h.authorised()) return h;
        Card.Answer a = card.voidHold(h.ref(), reason);
        h = new CardHold(h.holdId(), h.buyer(), h.amountMinor(), 0, a.approved() ? State.VOIDED : State.AUTHORISED, h.createdAtMs(),
                h.validUntilMs(), h.extensions(), a.code(), a.detail(), h.networkRef());
        holds.put(holdId, h);
        return h;
    }

    @Override
    public CardHold get(String holdId) { return holds.get(holdId); }

    public List<CardHold> all() { return List.copyOf(holds.values()); }

    /** Restores a hold from the exchange's durable state. */
    public void restore(CardHold h) { holds.put(h.holdId(), h); }

    private CardHold require(String holdId) {
        CardHold h = holds.get(holdId);
        if (h == null) throw new IllegalArgumentException("no card hold " + holdId);
        return h;
    }
}
