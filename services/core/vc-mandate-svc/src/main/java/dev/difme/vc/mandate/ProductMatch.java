package dev.difme.vc.mandate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Product match for an agent's account opening under an AccountOpenMandate (ADR-035 §1). The catalogue is the
 * account-open pack's {@code catalogue.json} (verticals/account-open, copied onto the classpath at build); the same
 * checks are the pack's Rego policy ({@code rules/product.rego}), which CI tests against the same file.
 *
 * <p>A product is allowed only if it is in the catalogue with exactly the terms the agent states (an agent cannot claim
 * a better rate than the bank offers) and meets the open mandate's {@code min_interest_bps}, {@code max_amb_minor} and
 * {@code upi_required}.
 */
public final class ProductMatch {
    public static final String ACTION = dev.difme.vc.schema.Schemas.BASE + "difme.action.account-open.v1.json";
    public static final List<String> BOUNDS = List.of("min_interest_bps", "max_amb_minor", "upi_required");

    private final JsonNode products;

    public ProductMatch(JsonNode catalogue) {
        this.products = catalogue.path("products");
    }

    /** The pack's catalogue from the classpath. */
    public static ProductMatch fromClasspath() {
        try (InputStream in = ProductMatch.class.getResourceAsStream("/packs/account-open/catalogue.json")) {
            if (in == null) throw new IllegalStateException("packs/account-open/catalogue.json not on the classpath");
            return new ProductMatch(new ObjectMapper().readTree(in));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Why the open mandate's bounds are unusable for account opening, or null when they are complete. */
    public static String boundsProblem(JsonNode pc) {
        if (!pc.path("min_interest_bps").isIntegralNumber() || pc.path("min_interest_bps").asLong() < 0) return "min_interest_bps";
        if (!pc.path("max_amb_minor").isIntegralNumber() || pc.path("max_amb_minor").asLong() < 0) return "max_amb_minor";
        if (!pc.path("upi_required").isBoolean()) return "upi_required";
        return null;
    }

    /** The refusal reasons (empty when the product may be opened). */
    public List<String> check(JsonNode bounds, JsonNode action) {
        List<String> reasons = new ArrayList<>();
        JsonNode listed = null;
        for (JsonNode p : products) if (p.path("code").asText().equals(action.path("product_code").asText())) listed = p;
        long interest = action.path("interest_bps").asLong(), amb = action.path("amb_minor").asLong();
        boolean upi = action.path("upi").asBoolean();
        if (listed == null || listed.path("interest_bps").asLong() != interest || listed.path("amb_minor").asLong() != amb
                || listed.path("upi").asBoolean() != upi) reasons.add("product_not_in_catalogue");
        if (interest < bounds.path("min_interest_bps").asLong()) reasons.add("product_interest_below_mandate");
        if (amb > bounds.path("max_amb_minor").asLong()) reasons.add("product_amb_above_mandate");
        if (bounds.path("upi_required").asBoolean() && !upi) reasons.add("product_upi_missing");
        return reasons;
    }

    /** The catalogue entry for a code (the Fineract product the KYC workflow opens), or null. */
    public JsonNode product(String code) {
        for (JsonNode p : products) if (p.path("code").asText().equals(code)) return p;
        return null;
    }
}
