package dev.difme.offermate;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import dev.difme.offermate.agent.Model;
import dev.difme.offermate.api.OfferMateResource;
import dev.difme.offermate.jose.Jose;
import jakarta.ws.rs.HttpMethod;
import jakarta.ws.rs.Path;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

/**
 * The service and api/openapi/offermate.openapi.yaml say the same: every type of {@link Model} has the fields, kinds and
 * always-there marks of its schema, and the resource has the contract's operations. The app is held to the same file by
 * edge/app's contract.test.ts, so the two cannot drift apart unseen.
 */
class ContractTest {
    private static final JsonNode DOC = read();
    /** Model's name of each schema, where it differs. */
    private static final Map<String, String> NAMES = Map.of("AskIn", "", "Artifact", "", "Verdict", "", "OrderEvent", "", "OrderItem", "", "DeliverTo", "");

    /** The operator may leave these out of the catalogue; the service always has them (Model.Catalog, Catalogue.replace). */
    private static final Set<String> FILLED_IN = Set.of("Catalog.issuers", "Catalog.coupons", "Catalog.sample");

    private static JsonNode read() {
        try (InputStream in = Files.newInputStream(java.nio.file.Path.of("../../../api/openapi/offermate.openapi.yaml"))) {
            return Jose.JSON.valueToTree(new Yaml().<Object>load(in));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static JsonNode deref(JsonNode s) {
        if (s.has("$ref")) return deref(DOC.at(s.path("$ref").asText().substring(1)));
        return s.has("allOf") ? deref(s.path("allOf").get(0)) : s;
    }

    private static Map<String, Type> fields(Class<?> c) {
        Map<String, Type> m = new LinkedHashMap<>();
        if (c.isRecord()) for (var r : c.getRecordComponents()) m.put(r.getName(), r.getGenericType());
        else for (var f : c.getFields()) if (!Modifier.isStatic(f.getModifiers())) m.put(f.getName(), f.getGenericType());
        return m;
    }

    private static void compare(Class<?> c, JsonNode raw, String at, List<String> out) {
        JsonNode s = deref(raw);
        Set<String> required = new TreeSet<>();
        s.path("required").forEach(r -> required.add(r.asText()));
        Map<String, Type> mine = fields(c);
        // a null is left out where the type says so; elsewhere it is written, and the contract must allow it
        boolean leavesOut = c.isAnnotationPresent(JsonInclude.class);
        for (var f : mine.entrySet()) {
            String where = at + "." + f.getKey();
            JsonNode theirs = s.path("properties").path(f.getKey());
            if (theirs.isMissingNode()) {
                out.add(where + ": not in the contract");
                continue;
            }
            if (FILLED_IN.contains(where)) {
                type(f.getValue(), theirs, where, out);
                continue;
            }
            boolean primitive = f.getValue() instanceof Class<?> k && k.isPrimitive();
            if (primitive && !at.endsWith("In") && !required.contains(f.getKey())) out.add(where + ": always there, optional in the contract");
            if (!leavesOut && !primitive && !at.endsWith("In") && !required.contains(f.getKey()) && !deref(theirs).toString().contains("\"null\""))
                out.add(where + ": written as null when absent, which the contract doesn't allow");
            type(f.getValue(), theirs, where, out);
        }
        s.path("properties").fieldNames().forEachRemaining(n -> {
            if (!mine.containsKey(n) && !(at.equals("Store") && Set.of("earns", "cashback", "agentPays").contains(n))) out.add(at + "." + n + ": the service doesn't have it");
        });
    }

    private static void type(Type t, JsonNode raw, String at, List<String> out) {
        JsonNode s = deref(raw);
        Set<String> want = new TreeSet<>();
        (s.path("type").isArray() ? s.path("type") : Jose.JSON.createArrayNode().add(s.path("type"))).forEach(x -> want.add(x.asText()));
        for (JsonNode o : s.path("oneOf")) want.add(deref(o).path("type").asText());
        for (JsonNode o : s.path("anyOf")) want.add(deref(o).path("type").asText());
        want.removeAll(Set.of("null", ""));
        if (s.has("enum")) want.add("string");
        String is;
        if (t instanceof ParameterizedType p) {
            is = p.getRawType() == List.class ? "array" : "object";
            if (is.equals("array") && p.getActualTypeArguments()[0] instanceof Class<?>) type(p.getActualTypeArguments()[0], s.path("items"), at + "[]", out);
        } else if (t == String.class) is = "string";
        else if (t == boolean.class || t == Boolean.class) is = "boolean";
        else if (t == double.class || t == Double.class) is = "number";
        else if (t == int.class || t == long.class || t == Integer.class || t == Long.class) is = "integer";
        else if (t == Object.class || t instanceof Class<?> k && JsonNode.class.isAssignableFrom(k)) return;
        else {
            is = "object";
            Class<?> k = (Class<?>) t;
            if (k.getDeclaringClass() == Model.class && schema(k).isMissingNode()) compare(k, one(s), at, out);
        }
        if (!want.isEmpty() && !want.contains(is) && !(is.equals("integer") && want.contains("number"))) out.add(at + ": " + is + " here, " + want + " in the contract");
    }

    private static JsonNode one(JsonNode s) {
        for (JsonNode o : s.has("oneOf") ? s.path("oneOf") : s.path("anyOf")) if (!"null".equals(deref(o).path("type").asText())) return o;
        return s;
    }

    private static JsonNode schema(Class<?> c) {
        return DOC.path("components").path("schemas").path(NAMES.getOrDefault(c.getSimpleName(), c.getSimpleName()));
    }

    @Test
    void theTypesAreTheContracts() {
        List<String> out = new ArrayList<>();
        int compared = 0;
        for (Class<?> c : Model.class.getDeclaredClasses()) {
            JsonNode s = schema(c);
            if (s.isMissingNode()) continue;
            compared++;
            compare(c, s, c.getSimpleName(), out);
        }
        assertEquals(List.of(), out);
        assertEquals(true, compared > 35, compared + " types compared");
    }

    @Test
    void theOperationsAreTheContracts() {
        Set<String> served = new TreeSet<>(), offered = new TreeSet<>();
        String base = OfferMateResource.class.getAnnotation(Path.class).value();
        for (Method m : OfferMateResource.class.getDeclaredMethods())
            for (var a : m.getAnnotations()) {
                HttpMethod verb = a.annotationType().getAnnotation(HttpMethod.class);
                if (verb != null) served.add(verb.value() + " " + base + m.getAnnotation(Path.class).value().replaceAll("\\{\\w+}", "{}"));
            }
        DOC.path("paths").fields().forEachRemaining(p -> p.getValue().fieldNames().forEachRemaining(v -> {
            if (!v.equals("parameters") && p.getKey().startsWith(base + "/") && !"referralPostback".equals(p.getValue().path(v).path("operationId").asText()))
                offered.add(v.toUpperCase(java.util.Locale.ROOT) + " " + p.getKey().replaceAll("\\{\\w+}", "{}"));
        }));
        assertEquals(offered, served);
    }
}
