package dev.difme.offermate.agent;

import dev.difme.offermate.agent.Model.Cashback;
import dev.difme.offermate.agent.Model.WithdrawIn;
import dev.difme.offermate.ports.Ports;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * Pays the shopper's cashback out to their own account (ADR-046, decision 12). Cashback is there only once a store has
 * confirmed its commission ({@link Referrals}). A withdrawal is written down, and off the balance, before the rail is
 * asked, and its id is the rail's idempotency key, so it is paid once however often it is sent. Only the rail's own no
 * gives the money back to the balance. An order returned after its cashback was paid leaves the balance below zero, and
 * later cashback makes up for it first.
 *
 * <p>The UPI ID is kept sealed under the address key. The rail is a simulator, and every answer says so.
 */
public final class Cashbacks {
    public static final long MIN = 1_000;
    static final long AGAIN = 60_000L;
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final Pattern UPI = Pattern.compile("^[a-z0-9][a-z0-9._-]{1,63}@[a-z][a-z0-9]{1,31}$"), TWELVE = Pattern.compile("\\d{12}");
    private static final Logger LOG = Logger.getLogger(Cashbacks.class);

    private final Context x;
    private final Ports.Payouts rail;
    private final long yearMax;

    /** {@code rail}: null where cashback can't be paid out. {@code yearMax}: the most a shopper is paid in a financial year. */
    public Cashbacks(Context x, Ports.Payouts rail, long yearMax) {
        this.x = x;
        this.rail = rail;
        this.yearMax = yearMax;
    }

    public Cashback view(String sub) {
        Cashback c = x.store().cashback(sub, 50);
        boolean paying = c.withdrawals().stream().anyMatch(w -> "PAYING".equals(w.state()));
        return new Cashback(c.balanceMinor(), c.entries(), rail != null && !paying && c.balanceMinor() >= MIN, MIN, c.withdrawals(), true);
    }

    public Cashback withdraw(String sub, WithdrawIn in) {
        if (rail == null) throw new Problem(404, "Cashback can't be withdrawn here yet.");
        String upi = in.upiId() == null ? "" : in.upiId().strip().toLowerCase(java.util.Locale.ROOT);
        if (TWELVE.matcher(upi.replaceAll("[._-]", "")).find()) throw new Problem(422, "That looks like an identity number. Enter your UPI ID.");
        if (!UPI.matcher(upi).matches()) throw new Problem(422, "Enter your UPI ID, like name@bank.");
        if (in.amountMinor() < MIN) throw new Problem(422, "You can withdraw from " + Pricing.rupees(MIN) + ".");
        String id = Ids.uuid7(x.now()), masked = upi.substring(0, 2) + "••••" + upi.substring(upi.indexOf('@'));
        x.store().addWithdrawal(id, sub, x.keys().seal(upi.getBytes(StandardCharsets.UTF_8), aad(sub, id)), masked, in.amountMinor(), x.now(), yearStart(), yearMax);
        carry(id);
        return view(sub);
    }

    /** Sends a withdrawal that waits; also the worker's look at one the rail had not answered. */
    public void carry(String id) {
        if (rail == null) return;
        var w = x.store().claimWithdrawal(id, x.now(), AGAIN).orElse(null);
        if (w == null) return;                                                 // answered already, or someone else is asking
        String upi = new String(x.keys().open(w.payee(), aad(w.customer(), id)), StandardCharsets.UTF_8);
        boolean paid;
        try {
            rail.pay(id, upi, w.amountMinor());
            paid = true;
        } catch (Ports.Refused e) {
            // only its no to this payment; anything else (this service not let in, another payment under this id) says nothing about the money
            if (e.status != 400 && e.status != 422) {
                LOG.errorf("cashback %s: the rail answered HTTP %d; asked again later", id, e.status);
                return;
            }
            LOG.warnf("cashback %s: refused by the rail: %s", id, e.reason());
            paid = false;
        } catch (Ports.Unavailable e) {
            LOG.warnf("cashback %s: asked again later: %s", id, e.getMessage());
            return;
        }
        if (!x.store().settleWithdrawal(id, paid)) return;
        x.notify(w.customer(), paid ? "Your cashback of " + Pricing.rupees(w.amountMinor()) + " was sent to " + w.masked() + " (simulated)."
                : "Your cashback of " + Pricing.rupees(w.amountMinor()) + " couldn't be sent to " + w.masked() + ". It is back in your balance.");
    }

    public dev.difme.offermate.store.Store.CashbackTotals totals() {
        return x.store().cashbackTotals();
    }

    private long yearStart() {
        LocalDate d = LocalDate.ofInstant(Instant.ofEpochMilli(x.now()), IST);
        return LocalDate.of(d.getMonthValue() < 4 ? d.getYear() - 1 : d.getYear(), 4, 1).atStartOfDay(IST).toInstant().toEpochMilli();
    }

    private static byte[] aad(String sub, String id) {
        return ("offermate:cashback:" + sub + ":" + id).getBytes(StandardCharsets.UTF_8);
    }
}
