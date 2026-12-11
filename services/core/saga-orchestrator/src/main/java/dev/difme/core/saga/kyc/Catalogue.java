package dev.difme.core.saga.kyc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;

/**
 * The savings products of the account-open pack (verticals/account-open/catalogue.json, copied onto the classpath at
 * build; simulated demo products). The same file backs vc-mandate-svc's product match and the pack's Rego rules.
 */
public final class Catalogue {
    /** One product: the Fineract product it opens as, and its annual rate in basis points (a rate, not money). */
    public record Product(String code, String name, String fineractProduct, long interestBps, long ambMinor, boolean upi) {}

    private static final Catalogue DEFAULT = load();
    private final JsonNode products;

    Catalogue(JsonNode catalogue) {
        this.products = catalogue.path("products");
    }

    public static Catalogue get() {
        return DEFAULT;
    }

    private static Catalogue load() {
        try (InputStream in = Catalogue.class.getResourceAsStream("/packs/account-open/catalogue.json")) {
            if (in == null) throw new IllegalStateException("packs/account-open/catalogue.json not on the classpath");
            return new Catalogue(new ObjectMapper().readTree(in));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The product with this code, or null. */
    public Product product(String code) {
        for (JsonNode p : products)
            if (p.path("code").asText().equals(code))
                return new Product(code, p.path("name").asText(), p.path("fineract_product").asText(), p.path("interest_bps").asLong(),
                        p.path("amb_minor").asLong(), p.path("upi").asBoolean());
        return null;
    }
}
