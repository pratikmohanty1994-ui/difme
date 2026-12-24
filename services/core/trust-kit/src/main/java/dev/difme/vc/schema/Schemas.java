package dev.difme.vc.schema;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The api/jsonschema contracts, bundled on the classpath (jsonschema/), resolved by $id: an $id under
 * https://schemas.difme.local/ maps to the bundled file, and nothing is fetched from the network.
 */
public final class Schemas {
    public static final String BASE = "https://schemas.difme.local/";
    private final SchemaRegistry registry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12,
            b -> b.schemaIdResolvers(r -> r.mapPrefix(BASE, "classpath:jsonschema/")));
    private final Map<String, Schema> cache = new ConcurrentHashMap<>();

    /** Validation messages for {@code doc} against the schema with this $id; empty when it conforms. */
    public List<String> validate(String id, JsonNode doc) {
        if (id == null || !id.startsWith(BASE) || !id.substring(BASE.length()).matches("([a-z0-9-]+/)?[a-z0-9.-]+\\.json")) {
            throw new IllegalArgumentException("schema " + id + " is not a DIFME contract");
        }
        Schema s = cache.computeIfAbsent(id, k -> registry.getSchema(SchemaLocation.of(k)));
        return s.validate(doc).stream().map(Error::getMessage).toList();
    }

    /** Whether a contract with this $id is bundled. */
    public boolean has(String id) {
        if (id == null || !id.startsWith(BASE)) return false;
        return Schemas.class.getClassLoader().getResource("jsonschema/" + id.substring(BASE.length())) != null;
    }
}
