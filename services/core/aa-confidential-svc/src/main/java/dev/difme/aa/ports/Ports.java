package dev.difme.aa.ports;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.vc.jose.Signer;
import java.security.PublicKey;

/** What the enclave needs from around it. */
public final class Ports {
    private Ports() {}

    /** The enclave's two keys. The private halves stay in its security module. */
    public interface Keys {
        /** Signs receipts and agent class credentials. */
        Signer signer();
        PublicKey signingKey();
        String dataKid();
        /** Providers encrypt to it. */
        PublicKey dataKey();
        byte[] unwrap(byte[] wrapped);
        /** The verifier node's receipt key (ADR-037), or null where this enclave knows no verifier and takes the certifier's word. */
        PublicKey verifier();
    }

    /** The customer's confirmation, checked and spent by vc-mandate-svc; returns the signer's key thumbprint. */
    @FunctionalInterface
    public interface Surface {
        String confirm(String action, String subjectId, String digest, JsonNode holderJwk, String eventJws, String deviceEat);
    }

    /** One {@code tools/call} at a registered MCP server. Throws {@link Unavailable} when no answer came back. */
    @FunctionalInterface
    public interface Tools {
        Answer call(String url, String callId, String tool, ObjectNode arguments);
    }

    public record Answer(boolean error, JsonNode result) {}

    /** No answer from the other side: nothing is known to have happened. */
    public static final class Unavailable extends RuntimeException {
        public Unavailable(String m, Throwable cause) { super(m, cause); }
    }
}
