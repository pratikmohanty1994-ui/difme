package dev.difme.offermate.agent;

import dev.difme.offermate.agent.Model.Coupon;
import dev.difme.offermate.agent.Model.Offer;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.List;
import java.util.Locale;

/**
 * The shopper's side of FR-01's money (verticals/fr01-buy/vertical.yaml; the app's money.ts): A = P − d, B = A + Y + F,
 * S = P − B. OfferMate's fee F is 10 % of the discount, at least ₹49, and the agent caps the partners' yield so the
 * shopper keeps at least half of the whole discount d. The discount is expressed to the exchange in basis points and
 * the exchange rounds it back to paise; the route is priced on that rounded discount, so "you pay at most" holds.
 * P is what the store asks for the order: its price after a coupon, plus delivery. A bank offer is worked out on the
 * price after the coupon, never on delivery.
 */
public final class Pricing {
    public static final int FEE_PCT = 10;
    public static final long FEE_MIN_MINOR = 4_900;
    public static final int MIN_SAVE_SHARE_PCT = 50;

    private Pricing() {}

    /** The offer's discount on an order of {@code listMinor}: 0 below its minimum, never above its cap. */
    public static long discount(Offer o, long listMinor) {
        if (listMinor < o.minOrderMinor()) return 0;
        if (o.pct() == 0) return o.capMinor() < listMinor ? o.capMinor() : 0;
        return Math.min(o.capMinor(), Math.floorDiv(listMinor * o.pct(), 100));
    }

    /** What a coupon takes off at this price: 0 below its minimum or for another category, never the whole price. */
    public static long couponOff(Coupon c, long listMinor, String category) {
        if (listMinor < c.minOrderMinor() || c.category() != null && !c.category().equals(category)) return 0;
        long off = c.pct() == null ? c.capMinor() : Math.min(c.capMinor(), Math.floorDiv(listMinor * c.pct(), 100));
        return off < listMinor ? off : 0;
    }

    /** "HDFC Bank card", and "SBI Card" for a bank whose name already says it. */
    static String bankCard(String bank) {
        return bank.endsWith(" Card") ? bank : bank + " card";
    }

    /** Why a coupon isn't the one used, in a few words. */
    static String whyNot(Coupon c, long listMinor, String category) {
        if (c.category() != null && !c.category().equals(category)) return "only for " + c.category();
        if (listMinor < c.minOrderMinor()) return "from " + rupees(c.minOrderMinor());
        return c.withBankOffer() ? "saves less" : "not with a bank offer";
    }

    /** "10% off, up to ₹1,500" or "₹500 off". */
    public static String terms(Offer o) {
        return o.pct() == 0 ? rupees(o.capMinor()) + " off" : o.pct() + "% off, up to " + rupees(o.capMinor());
    }

    public static long fee(long discountMinor) {
        return Math.max(FEE_MIN_MINOR, Math.round(discountMinor / 10.0));
    }

    /** The offer with the largest discount at this price (ties: the lower minimum), or null when none applies. */
    public static Offer best(List<Offer> offers, long listMinor) {
        Offer best = null;
        long bestD = 0;
        for (Offer o : offers) {
            long d = discount(o, listMinor);
            if (d <= 0) continue;
            if (best == null || d > bestD || d == bestD && o.minOrderMinor() < best.minOrderMinor()) {
                best = o;
                bestD = d;
            }
        }
        return best;
    }

    /** The exchange route's numbers, or null when the fee and the shopper's half leave partners nothing. */
    public record Bounds(int discountBps, long discountMinor, long feeMinor, long maxYieldMinor, long payAtMostMinor, long saveAtLeastMinor) {}

    /** The offer on {@code priceMinor}, on an order the store asks {@code priceMinor + deliveryMinor} for. */
    public static Bounds bounds(Offer o, long priceMinor, long deliveryMinor) {
        long d = discount(o, priceMinor), due = priceMinor + deliveryMinor;
        if (d <= 0) return null;
        int bps = (int) Math.floorDiv(d * 10_000, due);
        if (bps <= 0) return null;
        long exchanged = Math.round(due * (bps / 10_000.0));     // as CommerceSplit.of and the exchange round it
        long f = fee(exchanged);
        long pool = exchanged - f;
        if (pool <= 1) return null;
        long keep = Math.ceilDiv(exchanged * MIN_SAVE_SHARE_PCT, 100);
        long maxYield = Math.min(pool - keep, pool - 1);               // the exchange's own room is d·P − F − 1
        if (maxYield <= 0) return null;
        return new Bounds(bps, exchanged, f, maxYield, due - exchanged + maxYield + f, exchanged - maxYield - f);
    }

    private static final DecimalFormatSymbols SYMBOLS = DecimalFormatSymbols.getInstance(Locale.ROOT);

    /** "₹69,999" or "₹1,23,456.50": Indian digit grouping, paise only when there are some. */
    public static String rupees(long minor) {
        String sign = minor < 0 ? "−" : "";
        long m = Math.abs(minor), whole = m / 100, paise = m % 100;
        String digits = Long.toString(whole);
        StringBuilder g = new StringBuilder();
        int n = digits.length();
        if (n <= 3) g.append(digits);
        else {
            String head = digits.substring(0, n - 3);
            for (int i = 0; i < head.length(); i++) {
                if (i > 0 && (head.length() - i) % 2 == 0) g.append(',');
                g.append(head.charAt(i));
            }
            g.append(',').append(digits, n - 3, n);
        }
        return sign + "₹" + g + (paise == 0 ? "" : "." + new DecimalFormat("00", SYMBOLS).format(paise));
    }
}
