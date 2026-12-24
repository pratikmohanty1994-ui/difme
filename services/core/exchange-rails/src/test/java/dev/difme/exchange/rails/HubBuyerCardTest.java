package dev.difme.exchange.rails;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import dev.difme.exchange.rails.hub.HubBuyerCard;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** ADR-042 decision 14: the hold is placed with the credential the shopper's agent brought, which is then forgotten. */
class HubBuyerCardTest {
    private static final String CREDENTIAL = "nt:4895370000000001:1230:07:TAVV:AAEC";

    @Test
    void theHoldIsPlacedOnTheCredentialAndNothingKeepsIt() {
        List<String> steps = new ArrayList<>();
        PaymentHub hub = (PaymentHub) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {PaymentHub.class}, (p, m, a) -> {
            if (!"holdCard".equals(m.getName())) throw new UnsupportedOperationException(m.getName());
            steps.add(a[2] + " " + a[3] + " " + ((PaymentHub.CardOnFile) a[4]).ref());
            return new PaymentHub.Outcome("preauth".equals(a[2]) ? "AUTHORISED" : "CAPTURED", "00: ok");
        });
        CardHolds holds = new CardHolds(new HubBuyerCard(hub, new PaymentHub.CardOnFile(null, null, null, null, "buyer")), 86_400_000L);

        var hold = holds.preAuth("h1", "buyer-1", 6_749_903, 1_000, CREDENTIAL);
        assertEquals(CardHoldPort.State.AUTHORISED, hold.state());
        assertEquals(hold, holds.preAuth("h1", "buyer-1", 6_749_903, 2_000, CREDENTIAL), "asked again: the first answer stands");
        assertFalse(hold.toString().contains("4895"), "a hold is saved: it must not carry the credential");
        assertEquals(CardHoldPort.State.CAPTURED, holds.capture("h1", 6_749_903, 3_000).state());
        holds.preAuth("h2", "buyer-2", 100, 1_000);

        assertEquals(List.of("preauth 6749903 " + CREDENTIAL, "capture 6749903 buyer", "preauth 100 buyer"), steps);
    }
}
