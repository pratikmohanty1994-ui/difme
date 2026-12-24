package dev.difme.exchange.svc.task;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What outside agents may spend on tasks by themselves (ADR-036 §4). A person at the operator grants a budget once, in
 * the platform's configuration; without one an agent funds nothing. An entry is
 * {@code <agent id>=<total in minor units>:<currency>:<last day, UTC>}, for example {@code shopbot=5000000:INR:2027-03-31}.
 *
 * <p>The total covers everything the agent has ever had funded, not a month's worth: a larger total is how a budget is
 * topped up. What is used is read from the tasks themselves, so there is no second count that could drift from them.
 */
final class OutsideBudgets {
    record Budget(long totalMinor, String currency, LocalDate until) {}

    private static final Pattern ENTRY = Pattern.compile("([a-z0-9][a-z0-9-]{2,59})=([1-9][0-9]{0,14}):([A-Z]{3}):([0-9]{4}-[0-9]{2}-[0-9]{2})");
    private final Map<String, Budget> byAgent = new HashMap<>();

    /** A wrong entry stops the start: a budget is money, so it is never guessed or skipped. */
    OutsideBudgets(List<String> entries) {
        for (String e : entries) {
            Matcher m = ENTRY.matcher(e.trim());
            if (!m.matches()) throw new IllegalArgumentException("difme.tasks.outside.budgets: <agent id>=<minor units>:<currency>:<yyyy-mm-dd>, not " + e);
            LocalDate until;
            try {
                until = LocalDate.parse(m.group(4));
            } catch (DateTimeParseException x) {
                throw new IllegalArgumentException("difme.tasks.outside.budgets: no such day in " + e);
            }
            if (byAgent.put(m.group(1), new Budget(Long.parseLong(m.group(2)), m.group(3), until)) != null)
                throw new IllegalArgumentException("difme.tasks.outside.budgets: two entries for " + m.group(1));
        }
    }

    /** Refuses unless the agent's budget has room for this ceiling beside what its other tasks hold or have paid. */
    void require(String agent, long maxFeeMinor, String currency, long usedMinor, long nowMs) {
        Budget b = byAgent.get(agent);
        if (b == null) throw new TaskMarket.Refused(403, "you have no budget here: funding is arranged with the platform");
        if (!b.currency().equals(currency)) throw new TaskMarket.Refused(403, "your budget is in " + b.currency());
        if (nowMs >= b.until().plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
            throw new TaskMarket.Refused(403, "your budget ended on " + b.until());
        long left = Math.max(0, b.totalMinor() - usedMinor);
        if (maxFeeMinor > left) throw new TaskMarket.Refused(409, "the ceiling is over what is left of your budget, " + left);
    }

    /** What a task takes from its buyer's budget: the ceiling while it is held, then what was paid. */
    static long used(TaskMarket.View v) {
        return switch (v.state()) {
            case FUNDED, SUBMITTED -> v.maxFeeMinor();
            case COMPLETED -> v.paidMinor();
            case OPEN, REJECTED, EXPIRED -> 0;
        };
    }
}
