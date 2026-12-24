package dev.difme.aa.core;

import com.fasterxml.jackson.databind.JsonNode;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import java.security.PublicKey;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * The proof that a class passed the conformance suite: the receipt of the ADR-037 verifier node, whose kernel
 * {@code conformance-aa} judged the receipt chains of the class's trial consents (services/verifier,
 * src/kernels/conformance.rs). The evidence is {@code spec}, the TaskSpec; {@code problem}, what it pinned; {@code bundle}, the
 * node's evidence; and {@code receipt}, the node's signature over all three by digest. The certifier hands them in, and
 * nothing here is taken on the certifier's word.
 */
final class Conformance {
    static final String KERNEL = "conformance-aa", TYP = "difme.verification.receipt.v1+jws";

    private Conformance() {}

    /** The consents the class was tried on. {@code Refused} (422) when the evidence is not for this class at this enclave. */
    static Set<String> tried(JsonNode evidence, String suite, String level, String hash, JsonNode manifest, String issuer, PublicKey enclave, PublicKey verifier) {
        JsonNode spec = evidence.path("spec"), problem = evidence.path("problem"), bundle = evidence.path("bundle"), r;
        for (JsonNode n : List.of(spec, problem, bundle)) need(n.isObject(), "spec, problem and bundle are objects");
        try {
            Jws.Parsed p = Jws.verify(evidence.path("receipt").asText(), verifier);
            need(TYP.equals(p.header().path("typ").asText()), "receipt: not a verification receipt");
            r = p.payload();
        } catch (IllegalArgumentException e) {
            throw new Refused(422, "evidence: receipt: not signed by the verifier node");
        }
        need("affirmed".equals(r.path("verdict").asText()), "the verifier did not affirm it");
        need(Sql.digest(spec).equals(r.path("spec_digest").asText()), "spec: not the one the receipt is for");
        need(Sql.digest(bundle).equals(r.path("evidence_bundle_digest").asText()), "bundle: not the one the receipt is for");
        need(Sql.digest(problem).equals(spec.path("verification").path("problem_digest").asText()), "problem: not the one the spec pins");
        JsonNode kernel = bundle.path("kernel");
        need(KERNEL.equals(kernel.path("kernel").asText()) && suite.equals(kernel.path("suite").asText()) && suite.equals(problem.path("suite").asText()), "not judged by " + KERNEL + " with " + suite);
        need(hash.equals(problem.path("manifest_hash").asText()), "problem: about another class");
        need(issuer.equals(problem.path("issuer").asText()) && sameKey(problem.path("key"), enclave), "problem: the receipts of another enclave");
        need(level.equals(manifest.path("side_effects").asText()), "level: the suite was run for " + manifest.path("side_effects").asText());
        Set<String> handles = new TreeSet<>();
        problem.path("scenarios").forEach(h -> handles.add(h.asText()));
        return handles;
    }

    private static boolean sameKey(JsonNode jwk, PublicKey key) {
        try {
            return Jwk.thumbprint(jwk).equals(Jwk.thumbprint(Jwk.fromKey(key)));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static void need(boolean ok, String why) {
        if (!ok) throw new Refused(422, "evidence: " + why);
    }
}
