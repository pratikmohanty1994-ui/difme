package dev.difme.offermate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.offermate.jose.Jose;
import dev.difme.offermate.ports.Ports;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The rest of DIFME, in memory, for the Quarkus tests: the front door, the exchange, vc-mandate-svc and the security
 * module. The mandate service here checks what the real one does that OfferMate depends on: the open mandate's
 * digest, the agent's ES256 signature over the closed mandate, the shopper's approval of that exact digest, the order
 * cap and the nonce. Device "signatures" are plain tokens naming what was confirmed (the real checks are vc's).
 */
@Singleton                                                  // no client proxy: the tests read its fields
public class World {
    public static final long T0 = 1_796_000_000_000L;           // 2026-11-30, India afternoon

    // ---- knobs and records the tests read ----
    public final AtomicLong now = new AtomicLong(T0);
    public volatile String route = "in_house";
    public volatile long headroom = 10_000_000_000L;
    public volatile boolean auctionOpen;
    public volatile boolean noAward;
    public volatile boolean exchangeFindings;
    public volatile boolean fulfilled = true;
    public volatile boolean vcDown;
    public volatile boolean paidOut;
    public volatile boolean pspDown;
    /** The agent PSP's card pages: id -> {enrolmentId, cardholderId, status, consentUrl, expiresAt, card?}. */
    public final Map<String, ObjectNode> enrolments = new HashMap<>();
    private int enrolmentSeq;
    public final List<ObjectNode> intents = new ArrayList<>();
    public final List<ObjectNode> frontDoorIntents = new ArrayList<>();
    public final Map<Long, ObjectNode> executions = new HashMap<>();
    public final List<String> releases = new ArrayList<>();
    public final Set<Long> delivered = new HashSet<>();
    public final Map<String, ObjectNode> openMandates = new HashMap<>();
    public final Set<String> revoked = new HashSet<>();
    public final Map<String, Long> spent = new HashMap<>();
    private final Set<String> nonces = new HashSet<>();
    private final KeyPair agent = ec();
    private final SecretKey aes = aes();
    private final byte[] hmac = new SecureRandom().generateSeed(32);

    public void reset() {
        now.set(T0);
        route = "in_house";
        headroom = 10_000_000_000L;
        auctionOpen = noAward = exchangeFindings = vcDown = paidOut = pspDown = false;
        fulfilled = true;
        synchronized (this) {                                   // auction ids stay unique: intents are kept
            frontDoorIntents.clear();
            executions.clear();
            releases.clear();
            delivered.clear();
            enrolments.clear();                                 // page ids stay unique: the sequence is kept
        }
    }

    /** The shopper finished the agent PSP's page: card typed, tokenised, passkey made. */
    public synchronized void finishEnrolment(String id, String bin, String last4, String network) {
        ObjectNode e = enrolments.get(id).put("status", "DONE");
        e.putObject("card").put("cardRef", "card_" + id).put("bin", bin).put("last4", last4).put("network", network).put("passkey", true);
    }

    @Produces
    @Singleton
    Ports.AgentPsp agentPsp() {
        return new Ports.AgentPsp() {
            @Override public JsonNode startEnrolment(String cardholderId) {
                if (pspDown) throw new Ports.Unavailable("agent PSP: HTTP 503");
                synchronized (World.this) {
                    String id = "enr_" + (++enrolmentSeq);
                    ObjectNode e = Jose.JSON.createObjectNode().put("enrolmentId", id).put("cardholderId", cardholderId).put("status", "OPEN")
                            .put("consentUrl", "https://agent-psp.difme.local/consent/card/" + id).put("expiresAt", now.get() / 1000 + 900);
                    enrolments.put(id, e);
                    return e.deepCopy();
                }
            }

            @Override public JsonNode enrolment(String id) {
                if (pspDown) throw new Ports.Unavailable("agent PSP: HTTP 503");
                synchronized (World.this) {
                    ObjectNode e = enrolments.get(id);
                    if (e == null) throw new Ports.Refused(404, Jose.JSON.createObjectNode().put("error", "not found"));
                    ObjectNode v = e.deepCopy();
                    if ("OPEN".equals(v.path("status").asText()) && now.get() >= v.path("expiresAt").asLong() * 1000) v.put("status", "EXPIRED");
                    return v;
                }
            }
        };
    }

    /** The token the test device "signs" for an action on a subject over a digest. */
    public static String confirm(String action, String subject, String digest) {
        return action + ":" + subject + ":" + (digest == null ? "" : digest);
    }

    @Produces
    @Singleton
    LongSupplier clock() {
        return now::get;
    }

    @Produces
    @Singleton
    Ports.FrontDoor frontDoor() {
        return intent -> {
            synchronized (this) { frontDoorIntents.add(intent.deepCopy()); }
            ObjectNode r = Jose.JSON.createObjectNode().put("route", route).put("status", route)
                    .put("reason", "in_house".equals(route) ? "DIFME's own agent" : "the open mandate is revoked");
            r.putArray("missing");
            if ("in_house".equals(route))
                r.putObject("in_house").put("pack", "fr01-buy").put("headroom_minor", headroom).put("currency", "INR");
            return r;
        };
    }

    @Produces
    @Singleton
    Ports.Exchange exchange() {
        return new Ports.Exchange() {
            @Override public JsonNode openIntent(String pack, ObjectNode intent) {
                if (exchangeFindings) {
                    ObjectNode b = Jose.JSON.createObjectNode();
                    b.putArray("findings").addObject().put("code", "RISK_BELOW_MIN").put("severity", "BLOCK").put("message", "The risk check didn't pass.");
                    throw new Ports.Refused(422, b);
                }
                synchronized (World.this) {
                    intents.add(intent.deepCopy());
                    return Jose.JSON.createObjectNode().put("auctionId", (long) intents.size()).put("maxYieldMinor", intent.path("maxYieldMinor").asLong())
                            .put("standingBids", 0).put("riskSource", "server").set("findings", Jose.JSON.createArrayNode());
                }
            }

            @Override public JsonNode result(long id) {
                if (auctionOpen) return Jose.JSON.createObjectNode().put("auctionId", id).put("status", "OPEN");
                ObjectNode in = intent(id);
                long list = in.path("listMinor").asLong(), d = Math.round(list * (in.path("discountBps").asInt() / 10_000.0));
                long fee = in.path("feeMinor").asLong(), y = in.path("maxYieldMinor").asLong() - 100, a = list - d, b = a + y + fee;
                ObjectNode r = Jose.JSON.createObjectNode().put("auctionId", id).put("pack", "fr01-buy").put("ranked", 2)
                        .put("closedAtMs", now.get()).put("lost", false);
                ArrayNode top = r.putArray("top");
                top.addObject().put("nodeRef", 7).put("askMinor", y).put("score", 0.91);
                top.addObject().put("nodeRef", 3).put("askMinor", y + 50).put("score", 0.8);
                if (noAward) return r.putNull("award");
                ObjectNode award = r.putObject("award");
                award.set("winner", top.get(0).deepCopy());
                award.putObject("split").put("list", list).put("discountBps", in.path("discountBps").asInt()).put("discount", d).put("a", a)
                        .put("yield", y).put("fee", fee).put("b", b).put("buyerSaves", list - b).put("payout", a + fee).put("guaranteeFund", 0);
                award.put("collateralMinor", a / 20).put("tier", "ESTABLISHED").put("mandateId", 42);
                return r;
            }

            @Override public JsonNode partner(String pack, int nodeRef) {
                return Jose.JSON.createObjectNode().put("tier", nodeRef == 7 ? "ESTABLISHED" : "COLD_START").put("reputation", 0.9);
            }

            @Override public JsonNode execute(long id, ObjectNode body) {
                synchronized (World.this) {
                    executions.putIfAbsent(id, body.deepCopy());
                }
                long b = result(id).path("award").path("split").path("b").asLong();
                ObjectNode e = Jose.JSON.createObjectNode().put("auctionId", id).put("merchantId", body.path("merchantId").asText())
                        .put("boughtBy", fulfilled ? 7 : 0).put("fulfilled", fulfilled).put("slashedMinor", fulfilled ? 0 : 500);
                e.putArray("attempts").addObject().put("partnerId", 7).put("responseCode", fulfilled ? "00" : "51").put("outcome", "X").put("slashMinor", 0);
                e.set("escrow", hold(b, fulfilled ? "HELD" : "REFUNDED"));
                return e;
            }

            @Override public JsonNode fulfilment(long id) {
                if (!delivered.contains(id)) throw new Ports.Refused(404, Jose.JSON.createObjectNode().put("error", "no proof of delivery yet"));
                long b = result(id).path("award").path("split").path("b").asLong();
                ObjectNode f = Jose.JSON.createObjectNode().put("auctionId", id).put("verified", true).put("yieldReleaseAtMs", T0 + 7 * 86_400_000L)
                        .put("payoutAtMs", T0 + 5 * 86_400_000L);
                f.putArray("problems");
                f.set("escrow", hold(b, "HELD"));
                return f;
            }

            @Override public JsonNode simDelivery(long id) {
                delivered.add(id);
                return fulfilment(id);
            }

            @Override public JsonNode returnOrder(long id, int bps) {
                long b = result(id).path("award").path("split").path("b").asLong();
                ObjectNode r = Jose.JSON.createObjectNode().put("auctionId", id).put("fractionBps", bps).put("buyerRefundMinor", b * bps / 10_000)
                        .put("merchantRefundMinor", 0).put("partnerClawbackMinor", 0).put("yieldVoidedMinor", 0).put("feeReversedMinor", 0);
                r.set("escrow", hold(b, "REFUNDED"));
                return r;
            }

            @Override public JsonNode evidence(long id) {
                ObjectNode e = Jose.JSON.createObjectNode().put("chain", "fr01-buy:" + id).put("sealed", true);
                e.putArray("artifacts").addObject().put("seq", 0).put("type", "intent").put("signal", "Deterministic").put("prevHash", "")
                        .put("hash", "h0").put("postSeal", false).putObject("payload").put("secret", "never shown");
                ObjectNode v = e.putObject("verdict").put("hashes", true).put("links", true).put("must1", true).put("seal", true).put("witnesses", true);
                v.putArray("notes");
                return e;
            }

            @Override public JsonNode payout(long id) {
                if (!paidOut) throw new Ports.Refused(404, Jose.JSON.createObjectNode().put("error", "not paid out yet"));
                return Jose.JSON.createObjectNode().put("auctionId", id);
            }
        };
    }

    private synchronized ObjectNode intent(long id) {
        return intents.get((int) id - 1);
    }

    private static ObjectNode hold(long b, String state) {
        return Jose.JSON.createObjectNode().put("holdId", "h").put("payer", "buyer").put("heldMinor", b).put("releasedMinor", 0)
                .put("refundedMinor", "REFUNDED".equals(state) ? b : 0).put("state", state);
    }

    @Produces
    @Singleton
    Ports.Mandates mandates() {
        return new Ports.Mandates() {
            @Override public synchronized JsonNode register(String jws, String ev, String eat, String key) {
                ObjectNode m = Jose.payload(jws);
                String id = m.path("mandate_id").asText();
                if (!confirm("register", id, Jose.digest(m)).equals(ev)) throw new Ports.Refused(403, Jose.JSON.createObjectNode().put("error", "surface event"));
                if (openMandates.containsKey(id)) throw new Ports.Refused(409, Jose.JSON.createObjectNode().put("error", "already registered"));
                openMandates.put(id, m);
                return m;
            }

            @Override public synchronized JsonNode revoke(String id, String ev, String eat, String key) {
                if (!confirm("revoke", id, null).equals(ev)) throw new Ports.Refused(403, Jose.JSON.createObjectNode().put("error", "surface event"));
                revoked.add(id);
                return Jose.JSON.createObjectNode().put("state", "revoked");
            }

            @Override public synchronized JsonNode closed(String id, String jws, String ev, String eat, String key) {
                if (vcDown) throw new Ports.Unavailable("mandate service: HTTP 503");
                ObjectNode open = openMandates.get(id);
                if (open == null) throw new Ports.Refused(404, Jose.JSON.createObjectNode().put("error", "no mandate"));
                ObjectNode m = Jose.payload(jws);
                List<String> reasons = new ArrayList<>();
                if (!verifies(jws, agent)) reasons.add("bad_signature");
                if (!id.equals(m.path("open_mandate_id").asText()) || !Jose.digest(open).equals(m.path("open_mandate_digest").asText())) reasons.add("other_mandate");
                if (revoked.contains(id)) reasons.add("revoked");
                if (!"exchange:fr01-buy".equals(m.path("counterparty").asText())) reasons.add("counterparty_not_allowed");
                long amount = m.path("amount_minor").asLong();
                if (amount > open.path("policy_constraints").path("max_order_minor").asLong()) reasons.add("over_order_cap");
                if (!confirm("approve", id, Jose.digest(m)).equals(ev)) reasons.add(ev == null ? "approval_required" : "approval_refused");
                if (reasons.isEmpty() && !nonces.add(m.path("nonce").asText())) reasons.add("nonce_reused");
                if (reasons.isEmpty()) spent.merge(id, amount, Long::sum);
                ObjectNode r = Jose.JSON.createObjectNode().put("allowed", reasons.isEmpty());
                ArrayNode a = r.putArray("reasons");
                reasons.forEach(a::add);
                return r;
            }

            @Override public synchronized JsonNode release(String id, String closedId, String reason, String key) {
                releases.add(closedId + ":" + reason);
                return Jose.JSON.createObjectNode().put("released", true);
            }
        };
    }

    @Produces
    @Singleton
    Ports.Keys keys() {
        return new Ports.Keys() {
            @Override public ObjectNode agentJwk() {
                return Jose.jwk(agent.getPublic());
            }

            @Override public byte[] signEs256(byte[] input) {
                try {
                    Signature s = Signature.getInstance("SHA256withECDSAinP1363Format");
                    s.initSign(agent.getPrivate());
                    s.update(input);
                    return s.sign();
                } catch (GeneralSecurityException e) {
                    throw new IllegalStateException(e);
                }
            }

            @Override public byte[] seal(byte[] plain, byte[] aad) {
                try {
                    byte[] iv = new SecureRandom().generateSeed(12);
                    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                    c.init(Cipher.ENCRYPT_MODE, aes, new GCMParameterSpec(128, iv));
                    c.updateAAD(aad);
                    byte[] ct = c.doFinal(plain);
                    byte[] out = Arrays.copyOf(iv, 12 + ct.length);
                    System.arraycopy(ct, 0, out, 12, ct.length);
                    return out;
                } catch (GeneralSecurityException e) {
                    throw new IllegalStateException(e);
                }
            }

            @Override public byte[] open(byte[] sealed, byte[] aad) {
                try {
                    Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                    c.init(Cipher.DECRYPT_MODE, aes, new GCMParameterSpec(128, sealed, 0, 12));
                    c.updateAAD(aad);
                    return c.doFinal(sealed, 12, sealed.length - 12);
                } catch (GeneralSecurityException e) {
                    throw new IllegalStateException("sealed data did not open", e);
                }
            }

            @Override public byte[] subjectDigest(byte[] data) {
                try {
                    Mac m = Mac.getInstance("HmacSHA256");
                    m.init(new SecretKeySpec(hmac, "HmacSHA256"));
                    return m.doFinal(data);
                } catch (GeneralSecurityException e) {
                    throw new IllegalStateException(e);
                }
            }
        };
    }

    static boolean verifies(String jws, KeyPair k) {
        try {
            int dot = jws.lastIndexOf('.');
            Signature s = Signature.getInstance("SHA256withECDSAinP1363Format");
            s.initVerify(k.getPublic());
            s.update(jws.substring(0, dot).getBytes(StandardCharsets.US_ASCII));
            return s.verify(Jose.unb64(jws.substring(dot + 1)));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    public static KeyPair ec() {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"));
            return g.generateKeyPair();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static SecretKey aes() {
        try {
            KeyGenerator g = KeyGenerator.getInstance("AES");
            g.init(256);
            return g.generateKey();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
