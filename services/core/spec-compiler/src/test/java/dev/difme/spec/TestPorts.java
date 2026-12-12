package dev.difme.spec;

import dev.difme.spec.front.Ports;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import java.util.Optional;

/** In place of the HTTP ports in the Quarkus tests: one account-opening mandate, two Tier 1 providers. */
@ApplicationScoped
public class TestPorts {
    static final String MANDATE = "01930001-0000-7000-8000-000000000001";

    @Produces
    @ApplicationScoped
    Ports.Mandates mandates() {
        return id -> MANDATE.equals(id)
                ? Optional.of(new Ports.Mandate(MANDATE, "signed", 0, 500_000, "INR", 100_000,
                        "https://schemas.difme.local/difme.action.account-open.v1.json", true, 4_000_000_000L))
                : Optional.empty();
    }

    @Produces
    @ApplicationScoped
    Ports.Providers providers() {
        return tier -> 2;
    }
}
