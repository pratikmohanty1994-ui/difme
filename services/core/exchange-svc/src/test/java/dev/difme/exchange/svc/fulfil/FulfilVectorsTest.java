package dev.difme.exchange.svc.fulfil;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The fulfilment rules held to one set of vectors with the verifier node's Tier 3 kernels (services/verifier
 * policies/vectors.json, ADR-037): the auction service exchange checks proofs in process, a TaskSpec job through the
 * node's Rego policies, and both must reach the same answer on every vector.
 */
class FulfilVectorsTest {
    static final ObjectMapper JSON = new ObjectMapper();

    @Test
    @SuppressWarnings("unchecked")
    void inProcessRulesAgreeWithTheVerifierKernels() throws Exception {
        JsonNode doc = JSON.readTree(Files.readString(Path.of("../../verifier/policies/vectors.json")));
        List<String> disagree = new ArrayList<>();
        int n = 0;
        for (JsonNode v : doc.get("vectors")) {
            JsonNode c = v.get("context");
            List<Attestation> proof = new ArrayList<>();
            for (JsonNode a : v.get("proof"))
                proof.add(new Attestation(a.get("type").asText(), a.get("issuer").asText(), a.get("auctionId").asLong(), a.get("issuedAtMs").asLong(),
                        JSON.convertValue(a.get("claims"), Map.class), null));
            var ctx = new Verifiers.Context(v.get("pack").asText(), 7, c.get("provider").asText(), c.get("principalMinor").asLong(),
                    JSON.convertValue(c.get("spec"), Map.class), c.get("nowMs").asLong(), issuer -> null);
            List<String> problems = Verifiers.of(ctx.pack()).check(proof, ctx);
            if (problems.isEmpty() != v.get("ok").asBoolean()) disagree.add(v.get("name").asText() + " " + problems);
            n++;
        }
        assertTrue(n >= 40, "vectors read: " + n);
        assertEquals(List.of(), disagree);
        assertEquals(Verifiers.packs().size(), 8, "every pack has vectors and a Tier 3 kernel");
    }
}
