package dev.difme.exchange.svc;

import dev.difme.exchange.rails.EscrowPort;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * Buying partners' deposits, held in escrow (FR-14, ADR-042). A deposit is taken when its mandate starts to bid, pays the
 * partner's slashes (FR-15), and what is left goes back when the mandate has ended and no order it won waits to be
 * bought. The escrow moves the money; this keeps what became of each deposit, so a bid counts only what is still there.
 */
final class Deposits {
    /** One mandate's deposit; returnedMinor is set once, when the mandate is over. */
    record Deposit(long mandateId, int nodeRef, long heldMinor, long slashedMinor, long returnedMinor, boolean returned) {
        long leftMinor() {
            return returned ? 0 : heldMinor - slashedMinor;
        }
    }

    private final Map<Long, Deposit> byMandate = new ConcurrentHashMap<>();
    private final Supplier<EscrowPort> escrow;
    private final BiConsumer<Deposit, EscrowPort.Hold> save;

    /** {@code save} keeps a deposit and its escrow hold (null for a deposit of nothing) through a restart. */
    Deposits(Supplier<EscrowPort> escrow, BiConsumer<Deposit, EscrowPort.Hold> save) {
        this.escrow = escrow;
        this.save = save;
    }

    static String holdId(long mandateId) {
        return "deposit-" + mandateId;
    }

    void restore(Deposit d) {
        byMandate.put(d.mandateId(), d);
    }

    Deposit get(long mandateId) {
        return byMandate.get(mandateId);
    }

    List<Deposit> open() {
        return byMandate.values().stream().filter(d -> !d.returned()).toList();
    }

    /** Takes a mandate's deposit into escrow, once. */
    Deposit take(long mandateId, int nodeRef, long amountMinor) {
        Deposit d = byMandate.get(mandateId);              // every bid asks: no lock once it is taken
        return d != null ? d : takeOnce(mandateId, nodeRef, amountMinor);
    }

    private synchronized Deposit takeOnce(long mandateId, int nodeRef, long amountMinor) {
        Deposit d = byMandate.get(mandateId);
        if (d != null) return d;
        EscrowPort.Hold h = amountMinor > 0 ? escrow.get().hold(holdId(mandateId), "partner-" + nodeRef, amountMinor) : null;
        return keep(new Deposit(mandateId, nodeRef, Math.max(0, amountMinor), 0, 0, false), h);
    }

    /** Pays a slash for one auction out of the deposit to {@code payee}, as far as it goes; answers what was paid. */
    synchronized long slash(long mandateId, long auctionId, String payee, long owedMinor) {
        Deposit d = byMandate.get(mandateId);
        long taken = d == null ? 0 : Math.min(owedMinor, d.leftMinor());
        if (taken <= 0) return 0;
        EscrowPort.Hold h = escrow.get().release(holdId(mandateId), "slash-" + auctionId, payee, taken);
        keep(new Deposit(mandateId, d.nodeRef(), d.heldMinor(), d.slashedMinor() + taken, 0, false), h);
        return taken;
    }

    /** Gives back what is left, once. */
    synchronized Deposit giveBack(long mandateId) {
        Deposit d = byMandate.get(mandateId);
        if (d == null || d.returned()) return d;
        long left = d.leftMinor();
        EscrowPort.Hold h = left > 0 ? escrow.get().refund(holdId(mandateId)) : null;
        return keep(new Deposit(mandateId, d.nodeRef(), d.heldMinor(), d.slashedMinor(), left, true), h);
    }

    private Deposit keep(Deposit d, EscrowPort.Hold h) {
        byMandate.put(d.mandateId(), d);
        save.accept(d, h);
        return d;
    }
}
