package dev.difme.exchange.rails.sim;

import dev.difme.exchange.rails.ProviderPort;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Provider simulator for the service verticals: accepts orders, except from providers told to decline (a full
 * calendar, no capacity: response 51, or a refusal: 05), so failover to the hot backups is testable.
 */
public final class SimProviders implements ProviderPort {
    public final List<Order> orders = new CopyOnWriteArrayList<>();
    private final Map<Long, String> declines = new ConcurrentHashMap<>();

    public void decline(long providerId, String code) {
        if (code == null) declines.remove(providerId); else declines.put(providerId, code);
    }

    @Override
    public String order(Order o) {
        String code = declines.getOrDefault(o.providerId(), "00");
        if ("00".equals(code)) orders.add(o);
        return code;
    }

    public Set<Long> declining() { return declines.keySet(); }
}
