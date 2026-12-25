package dev.difme.offermate.agent;

import dev.difme.offermate.agent.Model.Billed;
import dev.difme.offermate.agent.Model.Item;
import dev.difme.offermate.agent.Model.Payable;
import dev.difme.offermate.agent.Model.Product;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Recharges and bills paid like any purchase (ADR-047): a plan has its price, a bill the amount printed on it, and the
 * shopper adds the number. Offers, budgets and the ways to pay are the same; there is no price to wait for. The app
 * applies the same rules (edge/app/src/offermate/bills.ts).
 */
final class Payables {
    static final Set<String> RECHARGES = Set.of("mobile", "dth", "broadband"), SORTS = Set.of("mobile", "dth", "broadband", "electricity", "gas", "water");
    /** ", ending 1234" joins the name, which stays within 80 characters. */
    static final int MAX_NAME = 66;
    private static final long MIN_MINOR = 1_000, MAX_MINOR = 10_000_000;
    private static final Pattern ACCOUNT = Pattern.compile("^[A-Za-z0-9-]+$"), DIGITS = Pattern.compile("^[0-9]+$"), TWELVE = Pattern.compile("^[0-9]{12}$");

    private Payables() {}

    static List<String> check(Product p) {
        Payable b = p.bill();
        List<String> bad = new ArrayList<>();
        if (b.sort() == null || !SORTS.contains(b.sort())) bad.add("bill sort one of " + new java.util.TreeSet<>(SORTS));
        if (b.account() == null || !Catalogue.WORDS.matcher(b.account()).matches()) bad.add("bill account: what the number is called");
        if (b.min() < 4 || b.max() > 30 || b.min() > b.max()) bad.add("bill min and max: the number has 4 to 30 characters");
        if (b.detail() != null && b.detail().length() > 120) bad.add("bill detail up to 120 characters");
        if (p.name() != null && p.name().length() > MAX_NAME) bad.add("a bill's name up to " + MAX_NAME + " characters");
        if (p.deliveryMinor() != null || p.booking() != null) bad.add("a bill has no delivery or booking");
        return bad;
    }

    /** The product for this number. Only its last four characters are in what is kept and shown. */
    static Item to(Product p, String account, Long amountMinor) {
        Payable b = p.bill();
        String a = account == null ? "" : account.strip();
        if (TWELVE.matcher(a).matches()) throw new Problem(422, "That looks like an identity number. Enter the number printed on your bill.");
        boolean digits = Boolean.TRUE.equals(b.digits()), open = Boolean.TRUE.equals(b.open());
        if (a.length() < b.min() || a.length() > b.max() || !(digits ? DIGITS : ACCOUNT).matcher(a).matches())
            throw new Problem(422, "Enter the " + b.account() + ": " + (b.min() == b.max() ? "" : b.min() + " to ") + b.max() + (digits ? " digits." : " letters and digits."));
        if (!open && amountMinor != null) throw new Problem(422, "A plan has its own price.");
        if (open && (amountMinor == null || amountMinor < MIN_MINOR || amountMinor > MAX_MINOR)) throw new Problem(422, "Enter the amount on your bill, from ₹10 to ₹1,00,000.");
        String ending = a.substring(a.length() - 4);
        return new Item(p.name() + ", ending " + ending, p.store(), p.kind(), open ? amountMinor : p.listMinor(), null, null, null, null,
                new Billed(b.sort(), b.account(), b.min(), b.max(), b.digits(), b.open(), b.detail(), ending, p.id()));
    }
}
