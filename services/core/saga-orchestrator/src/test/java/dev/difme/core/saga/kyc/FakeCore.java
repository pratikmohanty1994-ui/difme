package dev.difme.core.saga.kyc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.core.saga.lending.FineractBook;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** As much of the core as an applicant's file needs: clients by external id and the rows of difme_kyc_identity. */
final class FakeCore implements FineractBook.Api {
    static final ObjectMapper JSON = new ObjectMapper();
    final Map<Long, ObjectNode> clients = new TreeMap<>();
    final Map<Long, JsonNode> rows = new TreeMap<>();
    final List<String> calls = new ArrayList<>();
    boolean down;

    @Override
    public JsonNode call(String method, String path, JsonNode body) throws IOException {
        if (down) throw new IOException("connection refused");
        calls.add(method + " " + path);
        String[] p = path.split("[/?]");
        switch (p[0]) {
            case "clients" -> {
                if (path.startsWith("clients/external-id/"))
                    return clients.values().stream().filter(c -> c.path("externalId").asText().equals(p[2])).findFirst().orElseThrow(() -> new IOException("HTTP 404 " + path));
                if (p.length == 1) {
                    long id = clients.size() + 7L;
                    clients.put(id, ((ObjectNode) body.deepCopy()).put("id", id));
                    return JSON.createObjectNode().put("clientId", id);
                }
                long id = Long.parseLong(p[1]);
                if (method.equals("DELETE")) clients.remove(id);
                else clients.get(id).put("active", true);
                return JSON.createObjectNode();
            }
            case "datatables" -> {
                long id = Long.parseLong(p[2]);
                if (method.equals("POST")) rows.put(id, body);
                if (method.equals("DELETE")) rows.remove(id);
                var a = JSON.createArrayNode();
                if (method.equals("GET") && rows.containsKey(id)) a.add(rows.get(id));
                return a;
            }
            default -> throw new IOException("HTTP 404 " + path);
        }
    }
}
