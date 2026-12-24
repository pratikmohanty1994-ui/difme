package dev.difme.aa.core;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Receipts in the customer's words. */
final class Plain {
    private Plain() {}

    private static final Map<String, String> OUTPUT = Map.of("income_summary", "a summary of your income", "cashflow_summary", "a month-by-month summary of money in and out",
            "spending_categories", "what you spend by category", "affordability_band", "an estimate of what you can afford");
    private static final Map<String, String> WHY = Map.ofEntries(
            Map.entry("consent_revoked", "you had ended the consent"), Map.entry("consent_expired", "the consent had run out"),
            Map.entry("no_processing_allowed", "you did not allow any agent to use this data"), Map.entry("class_not_in_consent", "you did not allow this agent"),
            Map.entry("not_countersigned", "the institution does not stand behind this agent"), Map.entry("not_certified", "this agent has not passed its tests"),
            Map.entry("child_not_permitted", "this agent may not be brought in by the other one"), Map.entry("too_deep", "too many agents were bringing in others"),
            Map.entry("transform_forbidden", "you ruled this use out"), Map.entry("kind_not_allowed", "you did not allow this use"),
            Map.entry("side_effect_not_allowed", "you did not allow agents to act on this data"), Map.entry("identity_number", "it carried something that looked like an identity number"));

    private static String join(List<String> l) { return l.size() < 2 ? String.join("", l) : String.join(", ", l.subList(0, l.size() - 1)) + " and " + l.get(l.size() - 1); }

    static String summary(Consents.Consent k, String provider, String institution) {
        String what = Sql.has(k.body().path("data_scopes"), "deposit.transactions") ? "transactions" + (Sql.has(k.body().path("data_scopes"), "deposit.balance") ? " and balance" : "") : "balance";
        List<String> uses = new ArrayList<>();
        k.processing().path("kinds").forEach(n -> uses.add(OUTPUT.get(n.asText())));
        return institution + " may see your " + what + " from " + provider + ". Why: " + k.body().path("purpose").path("text").asText() + ". "
                + (uses.isEmpty() ? "No agent may use it." : "Agents may work out only " + join(uses) + ".");
    }

    static String line(JsonNode r, Map<String, String> names, String provider) {
        String who = names.getOrDefault(r.path("class").asText(), "An agent");
        return switch (r.path("type").asText()) {
            case "DeliveryReceipt" -> provider + " sent your data, locked so that only the protected environment can open it.";
            case "ReadReceipt" -> who + " opened your data inside the protected environment.";
            case "SystemReceipt" -> switch (r.path("action").asText()) {
                case "process" -> who + " worked out " + OUTPUT.get(r.path("output").asText()) + (r.has("retained_until") ? ". The institution may keep the result for a limited time." : ". The result was not kept here.");
                case "spawn" -> who + " brought in " + names.getOrDefault(r.path("child_class").asText(), "another agent") + ", with no more access than it has itself.";
                default -> who + " used the tool " + r.path("tool").path("name").asText() + (r.path("tool").path("side_effect").asText().equals(Classes.ACTS) ? ", which does something at the institution" : "")
                        + (r.path("tool").path("outcome").asText().equals("answered") ? "." : ". It gave no usable answer.");
            };
            case "RefusalReceipt" -> who + " was stopped before it did anything: " + WHY.getOrDefault(r.path("reason").asText(), "it asked for something outside the consent") + ".";
            case "TerminationReceipt" -> who + " was stopped, because " + WHY.getOrDefault(r.path("reason").asText(), "its work was ended") + "."
                    + (r.has("tool") ? " It was using the tool " + r.path("tool").path("name").asText() + " at that moment; the answer was thrown away." : "");
            case "ExpiryReceipt" -> "The consent ran out.";
            default -> r.path("deleted").asText().equals("data") ? "Your data was deleted." : "The result \"" + OUTPUT.get(r.path("output").asText()) + "\" was deleted.";
        };
    }
}
