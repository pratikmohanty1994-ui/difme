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

        Answer preAuth(String holdId, String buyer, long amountMinor);

        /** n: the extension's number (1, 2, …), so that a retry of the same extension is not a second one. */
        Answer extend(String holdId, int n);

        Answer capture(String holdId, long amountMinor);

        Answer voidHold(String holdId, String reason);
    }

    private final Map<String, CardHold> holds = new ConcurrentHashMap<>();
    private volatile Card card;
    private volatile long validityMs;

    public CardHolds(Card card, long validityMs) {
        this.card = card;
        this.validityMs = validityMs;
    }

    public void useCard(Card c) { card = c; }

    public void validity(long ms) { validityMs = ms; }

    public long validityMs() { return validityMs; }

    @Override
    public synchronized CardHold preAuth(String holdId, String buyer, long amountMinor, long nowMs) {
        CardHold h = holds.get(holdId);
        if (h != null) return h;                                           // idempotent: the first answer stands
        Card.Answer a = card.preAuth(holdId, buyer, amountMinor);
        h = new CardHold(holdId, buyer, amountMinor, 0, a.approved() ? State.AUTHORISED : State.DECLINED, nowMs,
                a.approved() ? nowMs + validityMs : nowMs, 0, a.code(), a.detail());
        holds.put(holdId, h);
        return h;
    }

    @Override
    public synchronized CardHold extend(String holdId, long nowMs) {
        CardHold h = require(holdId);
        if (!h.authorised()) return h;
        Card.Answer a = card.extend(holdId, h.extensions() + 1);
        h = a.approved()
                ? new CardHold(h.holdId(), h.buyer(), h.amountMinor(), 0, State.AUTHORISED, h.createdAtMs(), nowMs + validityMs,
                        h.extensions() + 1, a.code(), a.detail())
                : new CardHold(h.holdId(), h.buyer(), h.amountMinor(), 0, State.AUTHORISED, h.createdAtMs(), h.validUntilMs(),
                        h.extensions(), a.code(), a.detail());
        holds.put(holdId, h);
        return h;
    }

    @Override
    public synchronized CardHold capture(String holdId, long amountMinor, long nowMs) {
        CardHold h = require(holdId);
        if (!h.authorised()) return h;
        if (amountMinor <= 0 || amountMinor > h.amountMinor()) throw new IllegalArgumentException("capture must be 1.." + h.amountMinor());
        if (nowMs > h.validUntilMs()) {
            h = new CardHold(h.holdId(), h.buyer(), h.amountMinor(), 0, State.VOIDED, h.createdAtMs(), h.validUntilMs(), h.extensions(),
                    "12", "the hold lapsed at the issuer before capture");
            holds.put(holdId, h);
            return h;
        }
        Card.Answer a = card.capture(holdId, amountMinor);
        h = new CardHold(h.holdId(), h.buyer(), h.amountMinor(), a.approved() ? amountMinor : 0, a.approved() ? State.CAPTURED : State.AUTHORISED,
                h.createdAtMs(), h.validUntilMs(), h.extensions(), a.code(), a.detail());
        holds.put(holdId, h);
        return h;
    }

    @Override
    public synchronized CardHold voidHold(String holdId, String reason) {
        CardHold h = require(holdId);
        if (!h.authorised()) return h;
        Card.Answer a = card.voidHold(holdId, reason);
        h = new CardHold(h.holdId(), h.buyer(), h.amountMinor(), 0, a.approved() ? State.VOIDED : State.AUTHORISED, h.createdAtMs(),
                h.validUntilMs(), h.extensions(), a.code(), a.detail());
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
