package dev.difme.offermate.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.offermate.agent.Model.Item;
import dev.difme.offermate.jose.Jose;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Collectors;

/**
 * The areas of spending OfferMate covers (ADR-047). Each auction says which one its purchase is in, and a buying partner
 * whose card may earn only in some has that as the first of their rules at the exchange, so it holds at every bid.
 * The app names the same areas (edge/app/src/offermate/areas.ts).
 */
final class Areas {
    static final List<String> ALL = List.of("shopping", "quick", "travel", "stay", "outing", "ride", "recharge", "bill");

    private static final java.util.Map<String, String> NAMES = java.util.Map.of("shopping", "Shopping", "quick", "Groceries and medicines", "travel", "Flights and buses", "stay", "Hotels",
            "outing", "Movies and dining", "ride", "Cabs", "recharge", "Recharges", "bill", "Bills");

    private Areas() {}

    /** The areas in words, for the card's own approval page and the network; every one when none is chosen. */
    static String names(List<String> areas) {
        return (areas == null ? ALL : areas).stream().map(NAMES::get).collect(Collectors.joining(", "));
    }

    static String of(Item p) {
        if (p.booking() != null) return switch (p.booking().sort()) {
            case "stay" -> "stay";
            case "movie", "dining" -> "outing";
            case "ride" -> "ride";
            default -> "travel";
        };
        if (p.bill() != null) return Payables.RECHARGES.contains(p.bill().sort()) ? "recharge" : "bill";
        return "grocery".equals(p.kind()) || "medicine".equals(p.kind()) ? "quick" : "shopping";
    }

    /** What is wrong with a partner's choice; null when it is fine. */
    static String problem(List<String> areas) {
        return areas == null || !areas.isEmpty() && ALL.containsAll(areas) && new HashSet<>(areas).size() == areas.size() ? null : "Pick at least one area to earn in.";
    }

    /** The partner's own rules with "only these areas" in front; their rules alone when every area is chosen. */
    static JsonNode rules(List<String> areas, JsonNode own) {
        boolean none = own == null || own.isNull();
        if (areas == null || areas.size() == ALL.size()) return none ? null : own;
        ObjectNode table = none ? Jose.JSON.createObjectNode() : own.deepCopy();
        ArrayNode fields = table.path("fields").isArray() ? (ArrayNode) table.path("fields") : table.putArray("fields");
        ArrayNode rules = table.path("rules").isArray() ? (ArrayNode) table.path("rules") : table.putArray("rules");
        if (!table.hasNonNull("defaultAction")) table.put("defaultAction", "APPROVE");
        for (JsonNode f : fields) if (FIELD.equals(f.path("key").asText())) throw new Problem(422, "Name your own field something other than " + FIELD + ".");
        fields.addObject().put("key", FIELD).put("label", "Area").put("type", "string").put("expr", "area");
        ObjectNode only = Jose.JSON.createObjectNode();
        only.putObject("tests").put(FIELD, "not(" + areas.stream().map(a -> '"' + a + '"').collect(Collectors.joining(", ")) + ")");
        only.put("action", "REJECT").put("message", "Outside the areas you chose");
        rules.insert(0, only);
        return table;
    }

    private static final String FIELD = "earnIn";
}
