package dev.difme.vc.ovse;

import dev.difme.vc.jose.Jws;
import dev.difme.vc.uidai.Sandbox;
import java.security.PublicKey;
import java.util.List;

/**
 * Trust in the UIDAI sandbox when it runs in this service: its key straight from the security module's certificate,
 * and its status answers verified as a relying party would (signature, typ, issuer and credential id).
 */
public final class SandboxTrust implements IssuerTrust {
    private final Sandbox sandbox;

    public SandboxTrust(Sandbox sandbox) { this.sandbox = sandbox; }

    @Override
    public boolean knows(String iss) { return sandbox.issuer().equals(iss); }

    @Override
    public PublicKey key(String iss, String kid) { return sandbox.issuer().equals(iss) ? sandbox.publicKey() : null; }

    @Override
    public List<PublicKey> mdocKeys() { return List.of(sandbox.publicKey()); }

    @Override
    public String status(String iss, String statusUrl) {
        String prefix = sandbox.statusUrl("");
        if (!sandbox.issuer().equals(iss) || statusUrl == null || !statusUrl.startsWith(prefix)) throw new IllegalArgumentException("status URL not the issuer's");
        String id = statusUrl.substring(prefix.length());
        Jws.Parsed j = Jws.verify(sandbox.status(id), sandbox.publicKey());
        if (!Sandbox.STATUS_TYP.equals(j.header().path("typ").asText()) || !iss.equals(j.payload().path("iss").asText())
                || !id.equals(j.payload().path("id").asText())) throw new IllegalArgumentException("status answer does not match");
        return j.payload().path("status").asText();
    }

    @Override
    public boolean simulated(String iss) { return true; }
}
