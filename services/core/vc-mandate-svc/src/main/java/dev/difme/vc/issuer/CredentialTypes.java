package dev.difme.vc.issuer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.jose.Jwk;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The credentials DIFME issues (ADR-034 §6), all {@code dc+sd-jwt}. Each claim has a kind and is required or
 * optional; every subject claim is selectively disclosable, so a holder shows a verifier only what it asks for.
 * {@code ExecutedAgreementVC}'s {@code relatedResource} follows the W3C VC Data Model 2.0 shape ({@code id},
 * {@code digestSRI}) and pins the archived document's SHA-256.
 */
public final class CredentialTypes {
    public enum Kind { STRING, INTEGER, BOOLEAN, ARRAY, OBJECT }

    public record Claim(String name, Kind kind, boolean required) {}

    public record Type(String id, String display, int validityDays, List<Claim> claims) {
        public String vct(String base) { return base + "/vct/" + id; }
    }

    private static Claim req(String n, Kind k) { return new Claim(n, k, true); }
    private static Claim opt(String n, Kind k) { return new Claim(n, k, false); }

    private static final Kind S = Kind.STRING, I = Kind.INTEGER, B = Kind.BOOLEAN, A = Kind.ARRAY, O = Kind.OBJECT;

    public static final Map<String, Type> ALL;
    static {
        Map<String, Type> m = new LinkedHashMap<>();
        for (Type t : List.of(
                new Type("BankAccountVC", "Bank account", 365, List.of(req("account_ref", S), req("ifsc", S), req("account_type", S),
                        req("holder_name", S), req("opened_on", S), req("kyc_path", S), opt("bank_name", S), opt("branch", S),
                        opt("balance_cap_minor", I), opt("kyc_upgrade_due", S))),
                new Type("MutualFundFolioVC", "Mutual fund folio", 365, List.of(req("folio_ref", S), req("amc", S), req("holder_name", S),
                        req("kyc_status", S), req("rta", S), opt("scheme_codes", A), opt("nominee_registered", B))),
                new Type("SIPMandateVC", "SIP mandate", 365, List.of(req("sip_ref", S), req("folio_ref", S), req("scheme_code", S),
                        req("amount_minor", I), req("currency", S), req("frequency", S), req("debit_day", I), req("start_date", S),
                        opt("end_date", S), opt("mandate_ref", S), opt("debit_rail", S))),
                new Type("ExecutedAgreementVC", "Executed agreement", 3650, List.of(req("agreement_ref", S), req("title", S), req("parties", A),
                        req("executed_at", S), req("relatedResource", A), opt("clauses", O), opt("esign_txn", S), opt("evidence", A))),
                new Type("DeliverableVC", "Accepted deliverable", 3650, List.of(req("task_ref", S), req("deliverable_digest", S),
                        req("accepted_at", S), opt("verification_receipt", S), opt("evidence", A))),
                new Type("WorkAttestationVC", "Work attestation", 3650, List.of(req("worker_ref", S), req("task_ref", S), req("outcome", S),
                        req("attested_at", S), opt("rating", I), opt("evidence", A)))))
            m.put(t.id(), t);
        ALL = java.util.Collections.unmodifiableMap(m);
    }

    private CredentialTypes() {}

    /** The problems with {@code claims} for {@code t}: unknown, missing or mistyped claims (empty when fine). */
    public static List<String> check(Type t, JsonNode claims) {
        List<String> errs = new ArrayList<>();
        if (claims == null || !claims.isObject()) return List.of("claims: an object is required");
        Map<String, Claim> known = new LinkedHashMap<>();
        t.claims().forEach(c -> known.put(c.name(), c));
        claims.fieldNames().forEachRemaining(n -> { if (!known.containsKey(n)) errs.add("unknown claim " + n); });
        for (Claim c : t.claims()) {
            JsonNode v = claims.get(c.name());
            if (v == null || v.isNull()) {
                if (c.required()) errs.add("missing claim " + c.name());
                continue;
            }
            boolean ok = switch (c.kind()) {
                case STRING -> v.isTextual() && !v.asText().isBlank() && v.asText().length() <= 512;
                case INTEGER -> v.isIntegralNumber() && v.asLong() >= 0;
                case BOOLEAN -> v.isBoolean();
                case ARRAY -> v.isArray();
                case OBJECT -> v.isObject();
            };
            if (!ok) errs.add("claim " + c.name() + ": not a " + c.kind().name().toLowerCase(java.util.Locale.ROOT));
        }
        if (t.id().equals("ExecutedAgreementVC") && claims.path("relatedResource").isArray()) {
            for (JsonNode r : claims.path("relatedResource"))
                if (!r.path("id").isTextual() || !r.path("digestSRI").asText("").matches("sha256-[A-Za-z0-9+/]{43}="))
                    errs.add("relatedResource: each entry needs id and a sha256 digestSRI");
        }
        return errs;
    }

    /** One configuration of {@code credential_configurations_supported} (OpenID4VCI 1.0 §12.2.4, Appendix A.3.2). */
    public static ObjectNode configuration(Type t, String base) {
        ObjectNode c = Jwk.JSON.createObjectNode().put("format", "dc+sd-jwt").put("vct", t.vct(base)).put("scope", t.id());
        c.putArray("cryptographic_binding_methods_supported").add("jwk");
        c.putArray("credential_signing_alg_values_supported").add("PS256");
        c.putObject("proof_types_supported").putObject("jwt").putArray("proof_signing_alg_values_supported").add("ES256");
        ObjectNode md = c.putObject("credential_metadata");
        md.putArray("display").addObject().put("name", t.display()).put("locale", "en");
        ArrayNode cl = md.putArray("claims");
        for (Claim k : t.claims()) {
            ObjectNode o = cl.addObject();
            o.putArray("path").add(k.name());
            o.put("mandatory", k.required());
        }
        return c;
    }
}
