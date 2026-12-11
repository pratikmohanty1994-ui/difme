package dev.difme.vc.mandate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Product match under an AccountOpenMandate (ADR-035 §1): the same cases as verticals/account-open/rules/product_test.rego. */
class AccountOpenMandateTest extends MandateFixture {

    ObjectNode accountOpen(long minInterestBps, long maxAmbMinor, boolean upiRequired) {
        ObjectNode o = open(Mandates.uuid7(), 1_000_000, 1_000_000, false);
        o.put("action_schema", ProductMatch.ACTION);
        ((ObjectNode) o.path("policy_constraints")).put("min_interest_bps", minInterestBps).put("max_amb_minor", maxAmbMinor)
                .put("upi_required", upiRequired).putArray("allowed_counterparties").removeAll().add("difme-bank");
        return o;
    }

    ObjectNode opening(ObjectNode open, String code, long interest, long amb, boolean upi, String nonce) {
        ObjectNode c = closed(open, 0, nonce).put("counterparty", "difme-bank");
        c.putObject("action").put("kind", "account_open").put("product_code", code).put("interest_bps", interest)
                .put("amb_minor", amb).put("upi", upi).put("application_id", "app-" + nonce.substring(nonce.length() - 4));
        return c;
    }

    List<String> check(ObjectNode open, ObjectNode closed) {
        return mandates.check(open.path("mandate_id").asText(), sign(closed, agent), null).reasons();
    }

    @Test
    void aProductInsideTheBoundsIsAllowed() {
        ObjectNode o = accountOpen(300, 1_000_000, true);
        register(o);
        Mandates.Check c = mandates.check(o.path("mandate_id").asText(), sign(opening(o, "difme-sb-plus", 350, 1_000_000, true, "nonce-000000000001"), agent), null);
        assertTrue(c.allowed(), c.reasons().toString());
    }

    @Test
    void productsOutsideTheBoundsAreRefused() {
        ObjectNode o = accountOpen(300, 1_000_000, true);
        register(o);
        assertEquals(List.of("product_interest_below_mandate"), check(o, opening(o, "difme-sb-basic", 250, 0, true, "nonce-000000000001")));
        assertEquals(List.of("product_amb_above_mandate"), check(o, opening(o, "difme-sb-max", 600, 10_000_000, true, "nonce-000000000002")));
        assertEquals(List.of("product_upi_missing"), check(o, opening(o, "difme-sb-passbook", 400, 50_000, false, "nonce-000000000003")));
    }

    @Test
    void theAgentCannotClaimBetterTermsOrAnUnknownProduct() {
        ObjectNode o = accountOpen(300, 1_000_000, true);
        register(o);
        assertEquals(List.of("product_not_in_catalogue"), check(o, opening(o, "difme-sb-plus", 900, 1_000_000, true, "nonce-000000000001")));
        assertEquals(List.of("product_not_in_catalogue"), check(o, opening(o, "other-bank-sb", 350, 0, true, "nonce-000000000002")));
        // a purchase is not an account opening
        ObjectNode wrong = closed(o, 0, "nonce-000000000003").put("counterparty", "difme-bank");
        assertEquals(List.of("action_schema"), check(o, wrong));
    }

    @Test
    void anAccountOpenMandateWithoutItsBoundsIsNotRegistered() {
        ObjectNode o = accountOpen(300, 1_000_000, true);
        ((ObjectNode) o.path("policy_constraints")).remove("upi_required");
        Mandates.Problem p = assertThrows(Mandates.Problem.class, () -> register(o));
        assertEquals(422, p.status);
        assertTrue(p.getMessage().contains("upi_required"), p.getMessage());
    }
}
