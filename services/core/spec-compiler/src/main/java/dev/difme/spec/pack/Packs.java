package dev.difme.spec.pack;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import dev.difme.spec.expr.Expr;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The packs (ADR-020) as the front door sees them, read from {@code verticals/<id>/vertical.yaml} (packaged under
 * {@code packs/}). A live mandate pack ({@code kind: mandate}) that names an {@code action_schema} is work DIFME's own
 * agents do as closed mandates; a live pack's {@code templates} are what the spec compiler can draft for the market.
 */
public final class Packs {
    public record Pack(String id, String name, boolean live, boolean mandate, String actionSchema, Map<String, Template> templates) {}

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Map<String, Pack> packs;

    public Packs(Map<String, Pack> packs) {
        this.packs = Map.copyOf(packs);
    }

    /** Loads the named packs from the class path; a pack that is listed but missing or malformed stops the service. */
    public static Packs load(List<String> ids, ClassLoader cl) {
        Map<String, Pack> out = new LinkedHashMap<>();
        for (String id : ids) {
            JsonNode v = read(YAML, cl, "packs/" + id + "/vertical.yaml");
            if (!id.equals(v.path("id").asText())) throw new IllegalStateException("packs/" + id + ": id is " + v.path("id").asText());
            Map<String, Template> templates = new LinkedHashMap<>();
            for (JsonNode t : v.path("templates")) {
                String path = t.asText();
                if (!path.matches("templates/[a-z0-9-]+\\.json")) throw new IllegalStateException(id + ": template path " + path);
                Template tpl;
                try {
                    tpl = Template.parse(id, read(JSON, cl, "packs/" + id + "/" + path));
                } catch (Expr.Invalid e) {
                    throw new IllegalStateException(id + "/" + path + ": " + e.getMessage(), e);
                }
                if (templates.put(tpl.id(), tpl) != null) throw new IllegalStateException(id + ": template " + tpl.id() + " twice");
            }
            String action = v.path("action_schema").isTextual() ? v.path("action_schema").textValue() : null;
            out.put(id, new Pack(id, v.path("name").asText(id), "live".equals(v.path("status").asText()), "mandate".equals(v.path("kind").asText()),
                    action, Map.copyOf(templates)));
        }
        return new Packs(out);
    }

    public Optional<Pack> pack(String id) {
        return Optional.ofNullable(packs.get(id));
    }

    /** {@code pack/template} for every live template, for telling a principal what can be drafted. */
    public List<String> templates() {
        List<String> out = new ArrayList<>();
        packs.values().stream().filter(Pack::live).forEach(p -> p.templates().keySet().stream().sorted().forEach(t -> out.add(p.id() + "/" + t)));
        return out;
    }

    public List<Pack> all() {
        return List.copyOf(packs.values());
    }

    private static JsonNode read(ObjectMapper m, ClassLoader cl, String path) {
        try (InputStream in = cl.getResourceAsStream(path)) {
            if (in == null) throw new IllegalStateException("missing " + path);
            return m.readTree(in);
        } catch (IOException e) {
            throw new IllegalStateException(path + ": " + e.getMessage(), e);
        }
    }
}
