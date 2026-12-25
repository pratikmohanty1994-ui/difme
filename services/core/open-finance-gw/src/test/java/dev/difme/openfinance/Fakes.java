package dev.difme.openfinance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.exchange.rails.A2AMandateRail;
import dev.difme.openfinance.api.Wiring;
import dev.difme.openfinance.ports.Http;
import dev.difme.openfinance.ports.Ports;
import dev.difme.vc.jose.Jwk;
import dev.difme.vc.jose.Jws;
import dev.difme.vc.jose.Signer;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The platform around the gateway, for tests. With A2A_RAIL_URL set, the rail is the real simulator over HTTP. */
public class Fakes {
    record Key(KeyPair pair, Signer signer) {
        ObjectNode jwk() { return Jwk.fromKey(pair.getPublic()); }
    }

    static Key es256(String kid) {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair kp = g.generateKeyPair();
            return new Key(kp, new Signer() {
                public String alg() { return "ES256"; }
                public String kid() { return kid; }
                public byte[] sign(byte[] in) {
                    try {
                        Signature s = Signature.getInstance("SHA256withECDSA");
                        s.initSign(kp.getPrivate());
                        s.update(in);
                        return Jws.rs(s.sign());
                    } catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
                }
            });
        } catch (java.security.GeneralSecurityException e) { throw new IllegalStateException(e); }
    }

    static final Key GATEWAY = es256("of-gateway");
    static volatile boolean railDown;

    @Produces @Singleton
    Wiring.GatewayKey key() {
        return new Wiring.GatewayKey() {
            public Signer signer() { return GATEWAY.signer(); }
            public ObjectNode jwk() { return GATEWAY.jwk(); }
        };
    }

    /** Checks what vc-mandate-svc checks: the holder's signature over action, subject and digest, once. */
    @Produces @Singleton
    Ports.Surface surface() {
        java.util.Set<String> spent = java.util.concurrent.ConcurrentHashMap.newKeySet();
        return (action, subject, digest, jwk, event, eat) -> {
            JsonNode p;
            try {
                p = Jws.verify(event, Jwk.toKey(jwk)).payload();
            } catch (IllegalArgumentException e) {
                throw new Ports.Refused(403, "not confirmed: bad signature");
            }
            if (!action.equals(p.path("action").asText()) || !subject.equals(p.path("mandate_id").asText()) || !digest.equals(p.path("digest").asText()))
                throw new Ports.Refused(403, "not confirmed: for something else");
            if (!spent.add(p.path("jti").asText())) throw new Ports.Refused(403, "not confirmed: used");
            return new Ports.Confirmed(Jwk.thumbprint(jwk), p.path("jti").asText());
        };
    }

    @Produces @Singleton
    Ports.Accounts accounts() {
        return new Ports.Accounts() {
            public JsonNode balances(String account) {
                return Jwk.JSON.createArrayNode().add(Jwk.JSON.createObjectNode().put("account_ref", "acc-" + account).put("currency", "INR").put("available_spendable_minor", 500_00));
            }
            public JsonNode transactions(String account, String ref) { return ref.equals("acc-" + account) ? Jwk.JSON.createArrayNode() : null; }
        };
    }

    record Carried(String account, String verb, String grantId, String confirmation) {}

    static volatile boolean bankDown;
    static final Map<String, Carried> CARRIED = new java.util.concurrent.ConcurrentHashMap<>();

    /** The bank: acts on an id once, opens every deposit as dep-1, and has no deposit to close. */
    @Produces @Singleton
    Ports.Bank bank() {
        return (account, id, verb, request, grant, confirmation) -> {
            if (bankDown) throw new Ports.Unavailable("down", null);
            CARRIED.put(id, new Carried(account, verb, grant, confirmation));
            if (verb.equals("close_deposit")) return new Ports.Answer(false, null, "no such deposit");
            ObjectNode r = Jwk.JSON.createObjectNode();
            return new Ports.Answer(true, verb.equals("open_deposit") ? r.put("deposit_ref", "dep-1") : r, null);
        };
    }

    @Produces @Singleton
    A2AMandateRail rail() {
        String real = System.getenv("A2A_RAIL_URL");
        A2AMandateRail r = real == null ? new Memory() : new Http().rail(real);
        return (A2AMandateRail) java.lang.reflect.Proxy.newProxyInstance(Fakes.class.getClassLoader(), new Class<?>[] {A2AMandateRail.class}, (p, m, a) -> {
            if (railDown) throw new A2AMandateRail.Unavailable("down", null);
            try {
                return m.invoke(r, a);
            } catch (java.lang.reflect.InvocationTargetException e) {
                throw e.getCause();
            }
        });
    }

    /** The rail's rules as far as the gateway depends on them: holds, the per-payment limit, idempotency, revocation. */
    static final class Memory implements A2AMandateRail {
        private final Map<String, Mandate> mandates = new LinkedHashMap<>();
        private final Map<String, List<Instruction>> done = new LinkedHashMap<>();

        public synchronized Mandate create(Terms t) {
            done.putIfAbsent(t.mandateId(), new ArrayList<>());
            return mandates.computeIfAbsent(t.mandateId(), k -> new Mandate(t, State.ACTIVE, 0, 0, 0, null, true));
        }

        public synchronized Mandate get(String id) { return mandates.get(id); }

        public synchronized List<Mandate> list(String owner) { return mandates.values().stream().filter(m -> m.terms().owner().equals(owner)).toList(); }

        public synchronized Headroom headroom(String id) {
            Mandate m = need(id);
            return new Headroom(id, m.state(), m.terms().limits().perPaymentMinor(), 0, 0, m.terms().limits().totalMinor(), true);
        }

        private Mandate need(String id) {
            Mandate m = mandates.get(id);
            if (m == null) throw new NotFound(id);
            return m;
        }

        public synchronized Instruction instruct(Order o) {
            Mandate m = need(o.mandateId());
            if (!o.device().matches("[A-Za-z0-9][A-Za-z0-9:._@-]{0,127}") || !o.device().startsWith("dpop:")) throw new Invalid("device");
            for (Instruction i : done.get(o.mandateId())) if (i.order().instructionId().equals(o.instructionId())) return i;
            String limit = m.state() != State.ACTIVE ? "revoked" : o.amountMinor() > m.terms().limits().perPaymentMinor() ? "per_payment" : null;
            boolean same = o.payee().equals(m.terms().payee()) && o.category().equals(m.terms().category());
            Outcome out = limit != null ? Outcome.REFUSED : same && m.terms().mode() != Mode.AUTHORISED ? Outcome.SETTLED : Outcome.HELD;
            Instruction i = new Instruction(o, out, limit, now(), out == Outcome.HELD ? now() + 600 : null, true);
            done.get(o.mandateId()).add(i);
            return i;
        }

        private static long now() { return System.currentTimeMillis() / 1000; }

        public synchronized Instruction decide(String id, String iid, boolean approve) {
            List<Instruction> l = done.get(need(id).terms().mandateId());
            for (int k = 0; k < l.size(); k++) {
                Instruction i = l.get(k);
                if (!i.order().instructionId().equals(iid)) continue;
                if (i.outcome() != Outcome.HELD) throw new Conflict("no longer waiting");
                l.set(k, new Instruction(i.order(), approve ? Outcome.SETTLED : Outcome.REFUSED, approve ? null : "not_confirmed", now(), null, true));
                return l.get(k);
            }
            throw new NotFound(iid);
        }

        public synchronized List<Instruction> instructions(String id) { return List.copyOf(done.get(need(id).terms().mandateId())); }

        public synchronized Mandate revoke(String id) {
            Mandate m = need(id);
            Mandate r = new Mandate(m.terms(), State.REVOKED, 0, 0, 0, null, true);
            mandates.put(id, r);
            done.get(id).replaceAll(i -> i.outcome() == Outcome.HELD ? new Instruction(i.order(), Outcome.REFUSED, "revoked", now(), null, true) : i);
            return r;
        }
    }
}
