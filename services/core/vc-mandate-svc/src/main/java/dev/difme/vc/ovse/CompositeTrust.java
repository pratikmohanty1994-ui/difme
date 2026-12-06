package dev.difme.vc.ovse;

import java.security.PublicKey;
import java.util.ArrayList;
import java.util.List;

/** The first trust that knows the issuer answers for it. */
public final class CompositeTrust implements IssuerTrust {
    private final List<IssuerTrust> all;

    public CompositeTrust(IssuerTrust... all) { this.all = List.of(all); }

    private IssuerTrust of(String iss) {
        for (IssuerTrust t : all) if (t.knows(iss)) return t;
        return null;
    }

    @Override
    public boolean knows(String iss) { return of(iss) != null; }

    @Override
    public PublicKey key(String iss, String kid) {
        IssuerTrust t = of(iss);
        return t == null ? null : t.key(iss, kid);
    }

    @Override
    public List<PublicKey> mdocKeys() {
        List<PublicKey> out = new ArrayList<>();
        for (IssuerTrust t : all) out.addAll(t.mdocKeys());
        return out;
    }

    @Override
    public String status(String iss, String statusUrl) {
        IssuerTrust t = of(iss);
        if (t == null) throw new IllegalArgumentException("status: unknown issuer");
        return t.status(iss, statusUrl);
    }

    @Override
    public boolean simulated(String iss) {
        IssuerTrust t = of(iss);
        return t != null && t.simulated(iss);
    }
}
