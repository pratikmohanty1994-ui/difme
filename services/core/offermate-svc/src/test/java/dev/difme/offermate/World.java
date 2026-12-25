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
    public volatile boolean storeDown;
    public volatile boolean storeDeclines;
    /** What the agent last sent the store for a checkout. */
    public volatile JsonNode lastCheckout;
    /** Added to the store's total: a price that changed after the shopper approved. */
    public volatile long storePriceChange;
    /** The agent PSP asks the cardholder to approve the purchase itself (its approval of the mandate has lapsed). */
    public volatile boolean pspAsksPurchaseApproval;
    /** The agent PSP's mandates on shoppers' cards: id -> {mandateId, status, consentUrl, cardholderId, cardRef, merchant, limit, …}. */
    public final Map<String, ObjectNode> cardMandates = new HashMap<>();
    /** Purchase approvals the PSP asked of cardholders: id -> status. */
    public final Map<String, String> purchaseApprovals = new HashMap<>();
    /** The agent PSP's credentials for exchange holds, by the order they were asked for; and how each payment ended. */
    public final Map<String, ObjectNode> holdCredentials = new HashMap<>();
    public final Map<String, String> confirmed = new HashMap<>();
    /** The UCP store: checkout bodies by idempotency key, completes by key, and the orders it took. */
    public final Map<String, ObjectNode> checkouts = new HashMap<>();
    public final Map<String, ObjectNode> completes = new HashMap<>();
    public final List<String> storeOrders = new ArrayList<>();
    /** The agent PSP's card pages: id -> {enrolmentId, cardholderId, status, consentUrl, expiresAt, card?}. */
    public final Map<String, ObjectNode> enrolments = new HashMap<>();
    private int enrolmentSeq;
    public final List<ObjectNode> intents = new ArrayList<>();
    public final List<ObjectNode> frontDoorIntents = new ArrayList<>();
    public final Map<Long, ObjectNode> executions = new HashMap<>();
    /** Partners who buy in person: auction -> node -> what they answered. */
    public final Map<Long, Map<Integer, String>> inPerson = new java.util.concurrent.ConcurrentHashMap<>();
    public volatile boolean exchangeDown;
    public final List<String> releases = new ArrayList<>();
    public final Set<Long> delivered = new HashSet<>();
    public final java.util.Map<Long, ObjectNode> returning = new java.util.concurrent.ConcurrentHashMap<>();
    public final Map<String, ObjectNode> openMandates = new HashMap<>();
    public final Set<String> revoked = new HashSet<>();
    public final Map<String, Long> spent = new HashMap<>();
    public final Map<String, Integer> bought = new HashMap<>();
    public final java.util.Set<String> paused = new java.util.HashSet<>();
    public final List<ObjectNode> closedMandates = new ArrayList<>();
    private final Set<String> nonces = new HashSet<>();
    /** The exchange's partner mandates: id -> {mandateId, partnerRef, nodeRef, status, budget…, awards, yieldEarnedMinor, request}. */
    public final Map<Long, ObjectNode> exchangeMandates = new HashMap<>();
    private final Map<String, Integer> partnerNodes = new HashMap<>();
    private long mandateSeq;
    /** The verifier's OpenID4VP requests: id -> {status, result?, collected?}. */
    public final Map<String, ObjectNode> kycRequests = new HashMap<>();
    private int kycSeq;
    /** The partner agents' standing card mandates by node: {mandateId, status, consentUrl, cardholderId, cardRef, merchants, limit, validDays}. */
    public final Map<Integer, ObjectNode> partnerCardMandates = new HashMap<>();
    public final Set<Integer> partnerAgentsEnrolled = new HashSet<>();
    private int partnerMandateSeq;
    public volatile boolean partnerAgentDown;
    private final KeyPair agent = ec();
    private final KeyPair web = ed25519();
    private final SecretKey aes = aes();
    private final byte[] hmac = new SecureRandom().generateSeed(32);

    public void reset() {
        bought.clear();
        closedMandates.clear();
        now.set(T0);
        route = "in_house";
        headroom = 10_000_000_000L;
        auctionOpen = noAward = exchangeFindings = vcDown = paidOut = pspDown = storeDown = storeDeclines = pspAsksPurchaseApproval = partnerAgentDown = false;
        storePriceChange = 0;
        fulfilled = true;
        billsDown = false;
        railDown = lostAnswer = false;
        railSays = 0;
        railPaid.clear();
        billAmount = 45_000;
        billState = "DUE";
        billerRefuses = false;
        billUsed.clear();
        bankSays = "SETTLED";
        billPeriod = "2026-11";
        bankAsked.clear();
        bankGrants.clear();
        bankPaid.clear();
        billAccounts.clear();
        synchronized (this) {                                   // auction ids stay unique: intents are kept
            frontDoorIntents.clear();
            executions.clear();
            inPerson.clear();
            exchangeDown = false;
            releases.clear();
            delivered.clear();
            returning.clear();
            enrolments.clear();                                 // page ids stay unique: the sequence is kept
            cardMandates.clear();
            purchaseApprovals.clear();
            holdCredentials.clear();
            browserJobs.clear();
            browserOutcomes.clear();
            networkCharged.clear();
            browserDown = false;
            confirmed.clear();
            checkouts.clear();
            completes.clear();
            storeOrders.clear();
            exchangeMandates.clear();                           // ids and nodes stay unique: the sequences are kept
            kycRequests.clear();
            partnerCardMandates.clear();
            partnerAgentsEnrolled.clear();
        }
    }

    private static boolean sells(ObjectNode m, String merchant) {
        boolean ok = m.path("merchant").asText().equals(merchant);
        for (JsonNode n : m.path("merchants")) ok |= n.asText().equals(merchant);
        return ok;
    }

    /** The holder's wallet answered the request: a verified presentation with this subject digest. */
    public synchronized void walletAnswers(String requestId, String subjectDigest, boolean adult) {
        ObjectNode res = kycRequests.get(requestId).put("status", "verified").putObject("result").put("verified", true).put("subject_digest", subjectDigest);
        res.putObject("claims").put("AgeAbove18", adult).put("MaskedUID", "XXXX XXXX 1234");
    }

    /** The partner approved its standing card mandate with the card's passkey on the agent PSP's page. */
    public synchronized void approvePartnerCard(int node) {
        partnerCardMandates.get(node).put("status", "ACTIVE");
    }

    /** The exchange awarded the mandate an order with this yield. */
    public synchronized void award(long mandateId, long yieldMinor) {
        ObjectNode m = exchangeMandates.get(mandateId);
        m.put("awards", m.path("awards").asInt() + 1).put("yieldEarnedMinor", m.path("yieldEarnedMinor").asLong() + yieldMinor);
        ((ObjectNode) m.path("yieldByDay")).put("2026-11-30", m.path("yieldEarnedMinor").asLong());
    }

    /** The cardholder approved the agent PSP's mandate (or, with an approval id, the purchase) with the card's passkey. */
    public synchronized void approveOnCard(String id) {
        if (purchaseApprovals.containsKey(id)) purchaseApprovals.put(id, "APPROVED");
        else cardMandates.get(id).put("status", "ACTIVE").put("covers", true);
    }

    /** DIFME shop's prices and bank offers, as in the sample catalogue (the shop is run from the same document). */
    private static final Map<String, Long> SHOP_PRICES = Map.of("p11", 499_900L, "p12", 1_299_900L);

    private static long shopDiscount(String bin, long subtotal) {
        return switch (bin) {
            case "437551" -> subtotal >= 300_000 ? Math.min(subtotal / 10, 100_000) : 0;    // HDFC 10%, up to ₹1,000, from ₹3,000
            case "437552" -> subtotal >= 200_000 ? Math.min(subtotal * 5 / 100, 75_000) : 0; // ICICI 5%, up to ₹750, from ₹2,000
            default -> 0;
        };
    }

    @Produces
    @Singleton
    Ports.CardAgent cardAgent() {
        return new Ports.CardAgent() {
            private int seq;

            @Override public String agentId() { return "agt_offermate"; }

            @Override public synchronized JsonNode requestMandate(ObjectNode q) {
                if (pspDown) throw new Ports.Unavailable("agent PSP: HTTP 503");
                String cardRef = q.path("cardRef").asText();
                boolean known = enrolmentsHave(q.path("cardholderId").asText(), cardRef);
                if (!known) throw new Ports.Refused(403, Jose.JSON.createObjectNode().put("error", "forbidden"));
                String id = "mdt_" + (++seq);
                ObjectNode m = q.deepCopy().put("mandateId", id).put("status", "PENDING_APPROVAL").put("consentUrl", "https://agent-psp.difme.local/consent/mandate/" + id);
                cardMandates.put(id, m);
                return m.deepCopy();
            }

            @Override public synchronized JsonNode mandate(String id) {
                if (pspDown) throw new Ports.Unavailable("agent PSP: HTTP 503");
                ObjectNode m = cardMandates.get(id);
                if (m == null) throw new Ports.Refused(404, Jose.JSON.createObjectNode().put("error", "not found"));
                return m.deepCopy();
            }

            @Override public synchronized void cancel(String id) {
                ObjectNode m = cardMandates.get(id);
                if (m != null) m.put("status", "CANCELLED");
            }

            @Override public synchronized JsonNode approval(String id) {
                if (pspDown) throw new Ports.Unavailable("agent PSP: HTTP 503");
                return Jose.JSON.createObjectNode().put("approvalId", id).put("status", purchaseApprovals.getOrDefault(id, "PENDING"));
            }

            @Override public synchronized JsonNode ucpCredential(String id, JsonNode co, String approvalId) {
                if (pspDown) throw new Ports.Unavailable("agent PSP: HTTP 503");
                ObjectNode m = cardMandates.get(id);
                if (m == null || !"ACTIVE".equals(m.path("status").asText())) throw new Ports.Refused(409, Jose.JSON.createObjectNode().put("error", "wrong state"));
                long total = -1;
                for (JsonNode t : co.path("totals")) if ("total".equals(t.path("type").asText())) total = t.path("amount").asLong();
                long limit = Math.round(Double.parseDouble(m.path("limit").asText()) * 100);
                if (total <= 0 || total > limit || !sells(m, co.path("merchant").path("name").asText()))
                    throw new Ports.Refused(403, Jose.JSON.createObjectNode().put("code", "mandate_limit").put("error", "over the mandate"));
                boolean approved = approvalId != null && "APPROVED".equals(purchaseApprovals.get(approvalId));
                if (!approved && (pspAsksPurchaseApproval || !m.path("covers").asBoolean() && !m.path("autonomous").asBoolean())) {
                    String a = approvalId != null && purchaseApprovals.containsKey(approvalId) ? approvalId : "apr_" + (++seq);
                    purchaseApprovals.putIfAbsent(a, "PENDING");
                    pspAsksPurchaseApproval = false;
                    return Jose.JSON.createObjectNode().put("status", "APPROVAL_REQUIRED").put("approvalId", a)
                            .put("approvalUrl", "https://agent-psp.difme.local/consent/purchase/" + a);
                }
                if (approved) purchaseApprovals.put(approvalId, "USED");
                m.put("covers", false);
                String bin = enrolments.values().stream().filter(e -> m.path("cardRef").asText().equals(e.path("card").path("cardRef").asText()))
                        .map(e -> e.path("card").path("bin").asText()).findFirst().orElse("");
                ObjectNode r = Jose.JSON.createObjectNode().put("handler_id", "dev.difme.agentpay").put("credentialRef", "cr_" + (++seq));
                r.putObject("credential").put("type", "network_token").put("token", "4895370000000001").put("exp_month", "12").put("exp_year", "2030")
                        .put("cryptogram", "TAVV:x").put("eci", "07").put("reference", r.path("credentialRef").asText()).put("issuer_bin", bin);
                return r;
            }

            @Override public synchronized JsonNode credential(String id, String merchant, String merchantId, long amountMinor, String reference, String approvalId) {
                if (pspDown) throw new Ports.Unavailable("agent PSP: HTTP 503");
                ObjectNode had = holdCredentials.get(reference);
                if (had != null) return had.deepCopy();
                ObjectNode m = cardMandates.get(id);
                if (m == null || !"ACTIVE".equals(m.path("status").asText())) throw new Ports.Refused(409, Jose.JSON.createObjectNode().put("error", "wrong state"));
                if (!sells(m, merchant)) throw new Ports.Refused(403, Jose.JSON.createObjectNode().put("code", "merchant_not_in_mandate"));
                if (pspAsksPurchaseApproval && !"APPROVED".equals(purchaseApprovals.get(approvalId == null ? "" : approvalId))) {
                    String a = approvalId != null ? approvalId : "apr_" + (++seq);
                    purchaseApprovals.putIfAbsent(a, "PENDING");
                    return Jose.JSON.createObjectNode().put("status", "APPROVAL_REQUIRED").put("approvalId", a)
                            .put("approvalUrl", "https://agent-psp.difme.local/consent/purchase/" + a);
                }
                ObjectNode c = Jose.JSON.createObjectNode().put("credentialRef", "crd_" + (++seq)).put("token", "4895370000000001").put("tokenExpirationMonth", "12")
                        .put("tokenExpirationYear", "2030").put("cryptogram", "TAVV:" + seq).put("eci", "07").put("mandateId", id).put("merchantId", merchantId)
                        .put("amountMinor", amountMinor);
                holdCredentials.put(reference, c);
                return c.deepCopy();
            }

            @Override public synchronized JsonNode cardForm(String id, String merchant, String merchantId, long amountMinor, String reference, String approvalId) {
                JsonNode c = credential(id, merchant, merchantId, amountMinor, reference, approvalId);
                if (c.has("token")) ((ObjectNode) c).put("oneTimeCode", "123").remove("cryptogram");
                return c;
            }

            @Override public synchronized boolean charged(String mandateId, String ref) {
                if (pspDown) throw new Ports.Unavailable("agent PSP: HTTP 503");
                return networkCharged.contains(ref);
            }

            @Override public synchronized void confirm(String ref, String status) {
                if (pspDown) throw new Ports.Unavailable("agent PSP: HTTP 503");
                confirmed.put(ref, status);
            }
        };
    }

    private boolean enrolmentsHave(String cardholderId, String cardRef) {
        return enrolments.values().stream().anyMatch(e -> cardholderId.equals(e.path("cardholderId").asText()) && cardRef.equals(e.path("card").path("cardRef").asText()));
    }

    /** The agent's browser: what it was asked to buy and, by reference, how that ended (none: it doesn't know the job). */
    public final Map<String, ObjectNode> browserJobs = new java.util.concurrent.ConcurrentHashMap<>();
    public final Map<String, ObjectNode> browserOutcomes = new java.util.concurrent.ConcurrentHashMap<>();
    public final java.util.Set<String> networkCharged = java.util.concurrent.ConcurrentHashMap.newKeySet();
    public volatile boolean browserDown;

    @Produces
    @Singleton
    Ports.Browser browser() {
        return new Ports.Browser() {
            @Override public void start(ObjectNode job) {
                if (browserJobs.put(job.path("reference").asText(), job.deepCopy()) != null) throw new AssertionError("asked to pay twice");
                if (browserDown) throw new Ports.Unavailable("checkout browser: connection reset");
            }

            @Override public JsonNode outcome(String reference) {
                if (browserDown) throw new Ports.Unavailable("checkout browser: connection refused");
                ObjectNode o = browserOutcomes.get(reference);
                if (o == null) throw new Ports.Refused(404, Jose.JSON.createObjectNode());
                return o.deepCopy();
            }
        };
    }

    @Produces
    @Singleton
    Ports.Stores stores() {
        return new Ports.Stores() {
            private int seq;

            @Override public void identify() { }

            @Override public synchronized JsonNode checkout(String endpoint, ObjectNode q, String key) {
                if (storeDown) throw new Ports.Unavailable("store: connection refused");
                if (!"http://shop.merchant.svc:8080/ucp".equals(endpoint)) throw new Ports.Refused(404, Jose.JSON.createObjectNode());
                lastCheckout = q.deepCopy();
                ObjectNode was = checkouts.get(key);
                if (was != null) return was.path("session").deepCopy();          // replayed per key
                JsonNode li = q.path("line_items").path(0);
                Long price = SHOP_PRICES.get(li.path("item").path("id").asText());
                if (price == null || li.path("quantity").asInt() != 1) throw new Ports.Refused(400, Jose.JSON.createObjectNode().put("error", "unknown item"));
                String bin = q.path("card_offer").path("issuer_bin").asText("");
                boolean watch = "p12".equals(li.path("item").path("id").asText());
                long coupon = watch && q.path("discounts").path("codes").path(0).asText().equals("WEAR500") ? 50_000 : 0, delivery = watch ? 9_900 : 0;
                long d = coupon + shopDiscount(bin, price - coupon);
                ObjectNode se = Jose.JSON.createObjectNode().put("id", "cs_" + (++seq)).put("currency", "INR")
                        .put("status", q.path("shipping_address").path("postal_code").isTextual() ? "ready_for_complete" : "incomplete");
                se.putObject("merchant").put("name", "DIFME shop");
                ArrayNode t = se.putArray("totals");
                t.addObject().put("type", "subtotal").put("amount", price);
                if (d > 0) t.addObject().put("type", "discount").put("amount", d);
                if (delivery > 0) t.addObject().put("type", "fulfillment").put("amount", delivery);
                t.addObject().put("type", "total").put("amount", price - d + delivery + storePriceChange);
                ObjectNode rec = Jose.JSON.createObjectNode().put("bin", bin).put("discount", d);
                rec.set("request", q.deepCopy());
                rec.set("session", se.deepCopy());
                checkouts.put(key, rec);
                return se;
            }

            @Override public synchronized JsonNode complete(String endpoint, String id, ObjectNode pay, String key) {
                if (storeDown) throw new Ports.Unavailable("store: connection refused");
                ObjectNode was = completes.get(key);
                if (was != null) return was.deepCopy();
                ObjectNode rec = checkouts.values().stream().filter(c -> id.equals(c.path("session").path("id").asText())).findFirst()
                        .orElseThrow(() -> new Ports.Refused(404, Jose.JSON.createObjectNode()));
                JsonNode cred = pay.path("payment_data").path("credential");
                if (rec.path("discount").asLong() > 0 && !rec.path("bin").asText().equals(cred.path("issuer_bin").asText()))
                    throw new Ports.Refused(409, Jose.JSON.createObjectNode().put("error", "card_offer_mismatch"));
                if (storeDeclines) throw new Ports.Refused(402, Jose.JSON.createObjectNode().put("error", "declined"));
                String order = "ord_" + (++seq);
                storeOrders.add(order);
                ObjectNode r = Jose.JSON.createObjectNode().put("id", id).put("status", "completed");
                r.putObject("order").put("id", order).put("payment_id", "pay_" + seq);
                completes.put(key, r);
                return r.deepCopy();
            }
        };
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
                if (body.path("inPerson").asBoolean() || inPerson.containsKey(id)) return turn(id);
                return executed(id, body, fulfilled ? 7 : 0);
            }

            /** The exchange's turns: partner 7, then 3; the first "00" buys it. */
            private JsonNode turn(long id) {
                Map<Integer, String> said = inPerson.computeIfAbsent(id, k -> new java.util.LinkedHashMap<>());
                for (int node : new int[] {7, 3}) {
                    if ("00".equals(said.get(node))) return executed(id, executions.get(id), node);
                    if (!said.containsKey(node))
                        return Jose.JSON.createObjectNode().put("status", "PARTNER_BUYS").put("auctionId", id).put("partnerId", node).put("amountMinor", 6_500_000);
                }
                return executed(id, executions.get(id), 0);
            }

            @Override public JsonNode purchased(long id, int partner, String code, String reference) {
                if (exchangeDown) throw new Ports.Unavailable("exchange: down");
                inPerson.get(id).putIfAbsent(partner, code);
                return turn(id);
            }

            private JsonNode executed(long id, ObjectNode body, int by) {
                boolean fulfilled = by != 0;
                long b = result(id).path("award").path("split").path("b").asLong();
                ObjectNode e = Jose.JSON.createObjectNode().put("auctionId", id).put("merchantId", body.path("merchantId").asText())
                        .put("boughtBy", by).put("fulfilled", fulfilled).put("slashedMinor", fulfilled ? 0 : 500).put("compensationMinor", fulfilled ? 0 : 400);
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

            private JsonNode asked(long id) {
                ObjectNode q = returning.get(id);
                if (q == null) throw new Ports.Refused(404, Jose.JSON.createObjectNode().put("error", "no return for this order"));
                return q;
            }

            @Override public JsonNode requestReturn(long id, int bps) {
                returning.put(id, Jose.JSON.createObjectNode().put("auctionId", id).put("fractionBps", bps).put("openedAtMs", now.get())
                        .put("confirmByMs", now.get() + 14 * 86_400_000L).put("state", "OPEN"));
                return asked(id);
            }

            @Override public JsonNode withdrawReturn(long id) {
                asked(id);
                returning.get(id).put("state", "WITHDRAWN");
                return asked(id);
            }

            @Override public JsonNode disputeReturn(long id, String carrier, String trackingRef) {
                asked(id);
                returning.get(id).put("state", "DISPUTED").putObject("dispute").put("carrier", carrier).put("trackingRef", trackingRef).put("openedAtMs", now.get());
                return asked(id);
            }

            @Override public JsonNode simReturn(long id) {
                asked(id);
                returning.get(id).put("state", "CONFIRMED");
                return returned(id).path("refund");
            }

            @Override public JsonNode returned(long id) {
                JsonNode q = asked(id);
                ObjectNode out = Jose.JSON.createObjectNode();
                out.set("request", q);
                if (!"CONFIRMED".equals(q.path("state").asText())) return out.putNull("refund");
                long b = result(id).path("award").path("split").path("b").asLong();
                int bps = q.path("fractionBps").asInt();
                ObjectNode r = out.putObject("refund").put("auctionId", id).put("fractionBps", bps).put("buyerRefundMinor", b * bps / 10_000)
                        .put("merchantRefundMinor", 0).put("partnerClawbackMinor", 0).put("yieldVoidedMinor", 0).put("feeReversedMinor", 0);
                r.set("escrow", hold(b, "REFUNDED"));
                return out;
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

            @Override public JsonNode registerMandate(String pack, ObjectNode m, boolean paused) {
                if (m.path("maxPerOrderMinor").asLong() > 2_500_000 || m.path("validityDays").asInt() > 7) {
                    ObjectNode b = Jose.JSON.createObjectNode();
                    b.putArray("findings").addObject().put("code", "MAX_ABOVE_ORDER_CAP").put("severity", "BLOCK")
                            .put("message", "Max per order is above the ₹25,000 per-order cap (DiscountAI policy).");
                    throw new Ports.Refused(422, b);
                }
                synchronized (World.this) {
                    long id = ++mandateSeq;
                    int node = partnerNodes.computeIfAbsent(m.path("partnerRef").asText(), k -> 1_000_000 + partnerNodes.size() + 1);
                    long deposit = m.path("budgetTotalMinor").asLong() / 20;
                    ObjectNode s = Jose.JSON.createObjectNode().put("mandateId", id).put("partnerRef", m.path("partnerRef").asText()).put("nodeRef", node)
                            .put("status", paused ? "PAUSED" : "ACTIVE").put("budgetTotalMinor", m.path("budgetTotalMinor").asLong())
                            .put("budgetLeftMinor", m.path("budgetTotalMinor").asLong()).put("awards", 0).put("yieldEarnedMinor", 0)
                            .put("minYieldPct", m.path("minYieldPct").asDouble()).put("ageDays", 0).put("validityDays", m.path("validityDays").asInt())
                            .put("tier", "COLD_START");
                    s.putObject("yieldByDay");
                    s.set("request", m.deepCopy());
                    exchangeMandates.put(id, s);
                    ObjectNode r = Jose.JSON.createObjectNode().put("mandateId", id).put("depositRequiredMinor", deposit).put("depositMinor", deposit)
                            .put("nodeRef", node).put("status", paused ? "PAUSED" : "ACTIVE");
                    r.putArray("findings");
                    return r;
                }
            }

            @Override public JsonNode mandate(String pack, long id) {
                synchronized (World.this) {
                    ObjectNode m = exchangeMandates.get(id);
                    if (m == null) throw new Ports.Refused(404, Jose.JSON.createObjectNode());
                    ObjectNode v = m.deepCopy();
                    v.remove("request");
                    v.put("depositLeftMinor", "ACTIVE".equals(m.path("status").asText()) ? m.path("budgetTotalMinor").asLong() / 20 : 0);
                    return v;
                }
            }

            @Override public JsonNode mandateStatus(String pack, long id, String status) {
                synchronized (World.this) {
                    ObjectNode m = exchangeMandates.get(id);
                    if (m == null) throw new Ports.Refused(404, Jose.JSON.createObjectNode());
                    if ("REVOKED".equals(m.path("status").asText()) && !"REVOKED".equals(status))
                        throw new Ports.Refused(409, Jose.JSON.createObjectNode().put("error", "a revoked mandate can't be reactivated"));
                    m.put("status", status);
                    return mandate(pack, id);
                }
            }

            @Override public JsonNode checkRules(String pack, JsonNode table, JsonNode order) {
                ObjectNode r = Jose.JSON.createObjectNode();
                if (!table.path("defaultAction").isTextual()) {
                    r.put("ok", false).putArray("problems").add("defaultAction must be APPROVE, REJECT or FLAG");
                    return r;
                }
                r.put("ok", true);
                if (order != null) {
                    boolean big = order.path("amount").asDouble() > 20_000;
                    r.putObject("outcome").put("action", big ? "REJECT" : table.path("defaultAction").asText()).put("message", big ? "Too big" : "").put("rule", big ? 1 : 0);
                }
                return r;
            }
        };
    }

    // ---- household bills: the commerce engine's tools and the bank ----
    public volatile boolean billsDown;
    public volatile long billAmount = 45_000;
    public volatile boolean billerRefuses;
    private final java.util.concurrent.atomic.AtomicInteger grants = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.Set<String> billUsed = java.util.concurrent.ConcurrentHashMap.newKeySet();
    public volatile String billState = "DUE", bankSays = "SETTLED", billPeriod = "2026-11";
    /** What the bank was asked: state -> {payee, per_period_minor, …, verifier}. */
    public final Map<String, ObjectNode> bankAsked = new java.util.concurrent.ConcurrentHashMap<>();
    /** Permissions by refresh token: {grant_id, mandate_id, payee, limit}; and every payment by its idempotency key. */
    public final Map<String, ObjectNode> bankGrants = new java.util.concurrent.ConcurrentHashMap<>();
    public final Map<String, ObjectNode> bankPaid = new java.util.concurrent.ConcurrentHashMap<>();
    public final List<String> billAccounts = java.util.Collections.synchronizedList(new ArrayList<>());

    private ObjectNode bill(String account) {
        return Jose.JSON.createObjectNode().put("bill_id", "bill_" + account.toLowerCase(java.util.Locale.ROOT) + billPeriod).put("biller_id", "sim-power").put("period", billPeriod).put("amount_minor", billAmount)
                .put("due_on", billPeriod + "-28").put("state", billState).put("payee", "bill:" + account.toLowerCase(java.util.Locale.ROOT)).put("simulated", true);
    }

    private static Ports.Refused refused(int status, String error) {
        return new Ports.Refused(status, Jose.JSON.createObjectNode().put("error", error));
    }

    /** The payment rail: up, down (it may have paid: {@code lostAnswer}), or answering with this status. */
    public volatile boolean railDown, lostAnswer;
    public volatile int railSays;
    public final Map<String, String> railPaid = new java.util.concurrent.ConcurrentHashMap<>();

    @Produces
    @Singleton
    Ports.Payouts payouts() {
        return (id, upi, amount) -> {
            if (railDown) throw new Ports.Unavailable("payment rail");
            if (railSays != 0) throw refused(railSays, "no");
            String before = railPaid.putIfAbsent(id, upi + " " + amount);
            if (before != null && !before.equals(upi + " " + amount)) throw refused(409, "conflict");
            if (lostAnswer) throw new Ports.Unavailable("payment rail: timeout");
        };
    }

    @Produces
    @Singleton
    Ports.Billing billing() {
        return new Ports.Billing() {
            private void up() { if (billsDown) throw new Ports.Unavailable("commerce engine"); }

            @Override public JsonNode billers() {
                up();
                ArrayNode l = Jose.JSON.createArrayNode();
                l.addObject().put("biller_id", "sim-power").put("name", "Sample Power").put("category", "electricity").put("account_format", "PW and 5 digits");
                return l;
            }

            @Override public JsonNode fetch(String biller, String account) {
                up();
                if (!account.startsWith("PW")) throw refused(422, "invalid_account");
                if (account.endsWith("00")) throw refused(422, "nothing_due");
                billAccounts.add(account);
                return bill(account);
            }

            @Override public JsonNode pay(String bill, String mandate, String payment) {
                up();
                ObjectNode p = bankPaid.values().stream().filter(x -> x.path("payment_id").asText().equals(payment)).findFirst().orElseThrow(() -> refused(422, "payment_not_for_bill"));
                if (p.path("amount_minor").asLong() != billAmount) throw refused(422, "payment_returned");
                if (!billUsed.add(payment)) return bill(bill.substring(5, bill.length() - billPeriod.length()));   // repeated: what became of the bill
                billState = billerRefuses ? "REFUSED" : "PAID";
                ObjectNode r = bill(bill.substring(5, bill.length() - billPeriod.length()));
                if (billerRefuses) billState = "DUE";                         // reading it again makes it due
                if (billerRefuses) return r;
                return bill(bill.substring(5, bill.length() - billPeriod.length())).put("receipt", "R-1");
            }
        };
    }

    /** What the bank's app sends the shopper back with, once they agreed. */
    public String approve(String state) {
        String code = "code-for-" + state;
        ObjectNode a = bankAsked.get(state);
        a.put("code", code);
        return code;
    }

    @Produces
    @Singleton
    Ports.Bank bank() {
        return new Ports.Bank() {
            @Override public String issuer() { return "https://bank.example"; }
            @Override public JsonNode client() { return Jose.JSON.createObjectNode().put("client_id", "offermate"); }
            @Override public Asked ask(ObjectNode payment, String state, String verifier) {
                bankAsked.put(state, payment.deepCopy().put("verifier", verifier));
                return new Asked("https://bank.example/of/oauth/authorize?client_id=offermate&request_uri=" + state, now.get() + 300_000);
            }
            @Override public Granted redeem(String code, String verifier) {
                ObjectNode a = bankAsked.values().stream().filter(x -> code.equals(x.path("code").asText()) && verifier.equals(x.path("verifier").asText())).findFirst().orElseThrow(() -> refused(400, "invalid_grant"));
                a.remove("code");
                String id = "g" + grants.incrementAndGet();          // never again: another test's bills are still kept
                bankGrants.put("refresh-" + id, a.deepCopy().put("grant_id", id).put("mandate_id", "m-" + id));
                return new Granted(id, "refresh-" + id, "refresh-" + id);
            }
            @Override public String session(String refresh) {
                if (!bankGrants.containsKey(refresh)) throw refused(400, "invalid_grant");
                return refresh;
            }
            @Override public JsonNode mandates(String access) { return Jose.JSON.createArrayNode().add(bankGrants.get(access)); }
            @Override public JsonNode pay(String access, String key, ObjectNode p) {
                ObjectNode g = bankGrants.get(access);
                if (p.path("amount_minor").asLong() > g.path("per_period_minor").asLong() || !p.path("payee").equals(g.path("payee"))) throw refused(422, "limit");
                return bankPaid.computeIfAbsent(key, k -> p.deepCopy().put("payment_id", "p" + bankPaid.size())).put("state", bankSays);
            }
            @Override public void end(String access, String grantId) { bankGrants.remove(access); }
        };
    }

    @Produces
    @Singleton
    Ports.Verifier verifier() {
        return new Ports.Verifier() {
            @Override public JsonNode request(String purpose, String key) {
                if (vcDown) throw new Ports.Unavailable("verifier: down");
                // as vc-mandate-svc (Idempotency.UUID7): anything else is a 400 there
                if (key == null || !key.matches("^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$"))
                    throw new Ports.Refused(400, Jose.JSON.createObjectNode().put("error", "Idempotency-Key: a UUIDv7 is required"));
                synchronized (World.this) {
                    String id = "0190d5b0-0000-7000-8000-" + String.format("%012d", ++kycSeq);
                    kycRequests.put(id, Jose.JSON.createObjectNode().put("status", "pending").put("purpose", purpose));
                    return Jose.JSON.createObjectNode().put("request_id", id).put("client_id", "decentralized_identifier:did:web:vc.difme.local")
                            .put("authorization_request", "openid4vp://?client_id=decentralized_identifier%3Adid%3Aweb%3Avc.difme.local&request_uri=https%3A%2F%2Fvc.difme.local%2Foid4vp%2Frequest%2F" + id)
                            .put("expires_at", now.get() / 1000 + 600);
                }
            }

            @Override public JsonNode result(String id) {
                synchronized (World.this) {
                    ObjectNode r = kycRequests.get(id);
                    if (r == null) throw new Ports.Refused(404, Jose.JSON.createObjectNode().put("detail", "unknown request"));
                    if (r.path("collected").asBoolean()) throw new Ports.Refused(410, Jose.JSON.createObjectNode().put("detail", "already collected"));
                    if ("verified".equals(r.path("status").asText())) r.put("collected", true);
                    return r.deepCopy();
                }
            }
        };
    }

    @Produces
    @Singleton
    Ports.PartnerAgents partnerAgents() {
        return new Ports.PartnerAgents() {
            @Override public JsonNode enrol(int node, String name) {
                if (partnerAgentDown) throw new Ports.Unavailable("partner agent: down");
                synchronized (World.this) {
                    partnerAgentsEnrolled.add(node);
                    return Jose.JSON.createObjectNode().put("partnerId", String.valueOf(node)).put("agentId", "agt_p" + node);
                }
            }

            @Override public JsonNode requestMandate(int node, ObjectNode q) {
                if (partnerAgentDown) throw new Ports.Unavailable("partner agent: down");
                synchronized (World.this) {
                    if (!partnerAgentsEnrolled.contains(node)) throw new Ports.Refused(404, Jose.JSON.createObjectNode().put("code", "no_partner_agent"));
                    String id = "mdt_p" + ++partnerMandateSeq;
                    ObjectNode m = q.deepCopy().put("mandateId", id).put("status", "PENDING").put("purchaseType", "PURCHASE_AUTONOMOUS")
                            .put("consentUrl", "https://agent-psp.difme.local/consent/mandate/" + id);
                    partnerCardMandates.put(node, m);
                    return m.deepCopy();
                }
            }

            @Override public JsonNode mandate(int node) {
                if (partnerAgentDown) throw new Ports.Unavailable("partner agent: down");
                synchronized (World.this) {
                    if (!partnerAgentsEnrolled.contains(node)) throw new Ports.Refused(404, Jose.JSON.createObjectNode().put("code", "no_partner_agent"));
                    ObjectNode m = partnerCardMandates.get(node);
                    if (m == null) throw new Ports.Refused(409, Jose.JSON.createObjectNode().put("code", "no_mandate"));
                    return m.deepCopy();
                }
            }

            @Override public void cancelMandate(int node) {
                if (partnerAgentDown) throw new Ports.Unavailable("partner agent: down");
                synchronized (World.this) {
                    ObjectNode m = partnerCardMandates.get(node);
                    if (m == null) throw new Ports.Refused(409, Jose.JSON.createObjectNode().put("code", "no_mandate"));
                    m.put("status", "CANCELLED");
                }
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

            @Override public synchronized JsonNode pause(String id, boolean pause, String ev, String eat, String key) {
                if (!confirm(pause ? "pause" : "resume", id, null).equals(ev)) throw new Ports.Refused(403, Jose.JSON.createObjectNode().put("error", "surface event"));
                if (pause) paused.add(id); else paused.remove(id);
                return Jose.JSON.createObjectNode().put("state", pause ? "paused" : "registered");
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
                if (paused.contains(id)) reasons.add("paused");
                boolean allowed = false;
                for (JsonNode c : open.path("policy_constraints").path("allowed_counterparties")) allowed |= c.asText().equals(m.path("counterparty").asText());
                if (!allowed) reasons.add("counterparty_not_allowed");
                long amount = m.path("amount_minor").asLong();
                if (amount > open.path("policy_constraints").path("max_order_minor").asLong()) reasons.add("over_order_cap");
                boolean asks = false;
                for (JsonNode u : open.path("step_up_triggers")) asks |= "passkey".equals(u.asText());
                JsonNode shipTo = open.path("policy_constraints").path("ship_to");
                if (!shipTo.isMissingNode()) asks |= !shipTo.equals(m.path("document_hashes").path("ship_to"));
                JsonNode only = open.path("policy_constraints").path("allowed_merchants"), often = open.path("policy_constraints").path("recurrence");
                boolean named = only.isMissingNode();
                for (JsonNode s : only) named |= s.equals(m.path("action").path("merchant"));
                boolean tooOften = often.isObject() && bought.getOrDefault(id, 0) >= often.path("purchases").asInt();
                if (ev == null && !named) reasons.add("merchant_not_allowed");
                if (ev == null && tooOften) reasons.add("too_often");
                asks |= !named || tooOften;
                if ((asks || ev != null) && !confirm("approve", id, Jose.digest(m)).equals(ev)) reasons.add(ev == null ? "approval_required" : "approval_refused");
                if (reasons.isEmpty() && !nonces.add(m.path("nonce").asText())) reasons.add("nonce_reused");
                if (reasons.isEmpty()) {
                    spent.merge(id, amount, Long::sum);
                    bought.merge(id, 1, Integer::sum);
                    closedMandates.add(m);
                }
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

            @Override public byte[] webPublicKey() {
                return web.getPublic().getEncoded();
            }

            @Override public byte[] signEd25519(byte[] input) {
                try {
                    Signature s = Signature.getInstance("Ed25519");
                    s.initSign(web.getPrivate());
                    s.update(input);
                    return s.sign();
                } catch (GeneralSecurityException e) {
                    throw new IllegalStateException(e);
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

    public static KeyPair ed25519() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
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
