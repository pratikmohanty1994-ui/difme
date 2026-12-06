package dev.difme.vc.issuer;

/**
 * Pushes a pointer to an issued credential into the holder's DigiLocker. DIFME is not a registered DigiLocker issuer,
 * so the only implementation is {@link Mock}: it accepts the push and returns a reference marked simulated. The pointer
 * names the document type, a URI and the credential's digest; the credential itself and its claims never leave DIFME
 * this way.
 */
public interface DigiLockerPort {
    /** Returns the locker's reference for the pushed document. */
    String push(String docType, String uri, String credentialDigest);

    final class Mock implements DigiLockerPort {
        private final java.util.Map<String, String[]> pushed = new java.util.concurrent.ConcurrentHashMap<>();

        @Override
        public String push(String docType, String uri, String credentialDigest) {
            String ref = "simulated-dl-" + java.util.UUID.randomUUID();
            pushed.put(ref, new String[] {docType, uri, credentialDigest});
            return ref;
        }

        public String[] get(String ref) { return pushed.get(ref); }
    }
}
