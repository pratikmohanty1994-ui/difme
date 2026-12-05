package dev.difme.exchange.svc.fulfil;

import static org.junit.jupiter.api.Assertions.*;

import dev.difme.exchange.rails.sim.SimRails;
import dev.difme.exchange.svc.VerticalPack;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * FR-02..FR-09 end to end on the simulated rails: open (eligibility rules) -> quotes -> award at the window's close ->
 * execute (escrow hold, the winner declines, silent failover to a backup) -> fulfil with the parties' signed
 * attestations (the pack's verifier) -> the provider paid, the rest refunded, reputation learnt.
 */
class ServiceExchangeTest {
    static final String H = "a".repeat(64), R = "b".repeat(64), M = "c".repeat(96);
    final AtomicLong now = new AtomicLong(1_800_000_000_000L);
    final Map<String, KeyPair> keys = new HashMap<>();
    final SimRails rails = new SimRails();

    KeyPair key(String issuer) {
        return keys.computeIfAbsent(issuer, k -> {
            try { return KeyPairGenerator.getInstance("Ed25519").generateKeyPair(); } catch (Exception e) { throw new IllegalStateException(e); }
        });
    }

    PublicKey pub(String issuer) { KeyPair k = keys.get(issuer); return k == null ? null : k.getPublic(); }

    ServiceExchange exchange() throws Exception {
        List<VerticalPack> packs = new ArrayList<>();
        for (String id : Verifiers.packs().stream().sorted().toList())
            packs.add(VerticalPack.fromClasspath(id, getClass().getClassLoader()));
        return new ServiceExchange(packs, rails.escrow, rails.providers, this::pub, now::get);
    }

    Attestation att(String type, String issuer, long id, Map<String, Object> claims) {
        return Attestation.sign(key(issuer).getPrivate(), type, issuer, id, now.get(), claims);
    }

    static Map<String, Object> spec(String pack) {
        return switch (pack) {
            case "fr02-book" -> Map.of("passengerRef", H, "origin", "BLR", "destination", "DEL", "departDate", "2027-01-10");
            case "fr03-build" -> Map.of("kind", "software", "testSuiteSha256", H);
            case "fr04-sell" -> Map.of("listingId", "L-1", "floorMinor", 100_00, "returnWindowDays", 7);
            case "fr05-grow" -> Map.of("isin", "INE002A01018", "quantity", 10, "accountRef", H);
            case "fr06-rent" -> Map.of("resource", "gpu:a100/1", "consumer", "consumer:7", "fromMs", 1_000L, "toMs", 2_000L);
            case "fr07-run" -> Map.of("jobSha256", H, "measurements", List.of(M));
            case "fr08-hold" -> Map.of("release", "DUAL_SIGN", "signers", List.of("owner:1", "beneficiary:2"));
            case "fr09-check" -> Map.of("subjectRef", H, "checks", List.of("KYC", "SANCTIONS"));
            default -> throw new IllegalArgumentException(pack);
        };
    }

    static Map<String, Object> facts(String pack) {
        return switch (pack) {
            case "fr02-book" -> Map.of("passengerVerified", true, "daysToDeparture", 30);
            case "fr03-build" -> Map.of("specComplete", true, "deliveryDays", 14);
            case "fr04-sell" -> Map.of("sellerVerified", true, "floorPrice", 100);
            case "fr05-grow" -> Map.of("kycValid", true, "suitabilityDone", true, "riskProfileMatches", true);
            case "fr06-rent" -> Map.of("windowHours", 4, "usagePolicyAccepted", true);
            case "fr07-run" -> Map.of("measurementsGiven", true, "jobHashGiven", true);
            case "fr08-hold" -> Map.of("kycValid", true, "releaseModeValid", true);
            case "fr09-check" -> Map.of("consentGiven", true, "purposeStated", true);
            default -> throw new IllegalArgumentException(pack);
        };
    }

    /** What the parties sign when the provider has done the task. */
    List<Attestation> proof(String pack, long id, String provider, long price) {
        return switch (pack) {
            case "fr02-book" -> List.of(att("PNR", "carrier:6E", id, Map.of("pnr", "X7K2QP", "status", "TICKETED", "fareMinor", price,
                    "passengerRef", H, "bookedBy", provider)));
            case "fr03-build" -> List.of(att("TEST_SUITE", "ci:runner-1", id, Map.of("testSuiteSha256", H, "result", "PASS",
                    "artifactSha256", R, "builtBy", provider)));
            case "fr04-sell" -> List.of(att("DELIVERY", "carrier:dl", id, Map.of("status", "DELIVERED", "listingId", "L-1",
                    "deliveredAtMs", now.get() - 8 * 86_400_000L)));
            case "fr05-grow" -> List.of(att("DEPOSITORY_CONFIRMATION", "depository:nsdl", id, Map.of("isin", "INE002A01018", "quantity", 10,
                    "accountRef", H, "considerationMinor", price, "status", "CREDITED")));
            case "fr06-rent" -> List.of(
                    att("TELEMETRY", provider, id, Map.of("sessionId", "s-1", "digest", R, "fromMs", 1_000L, "toMs", 2_000L)),
                    att("TELEMETRY", "consumer:7", id, Map.of("sessionId", "s-1", "digest", R, "fromMs", 900L, "toMs", 2_100L)));
            case "fr07-run" -> List.of(
                    att("TEE_QUOTE", "attestation:trustee", id, Map.of("tee", "SEV-SNP", "measurement", M, "reportData", R)),
                    att("RESULT", provider, id, Map.of("resultSha256", R, "jobSha256", H)));
            case "fr08-hold" -> List.of(att("CUSTODY", provider.replace("provider:", "custodian:"), id, Map.of("amountMinor", price)),
                    att("RELEASE", "owner:1", id, Map.of()), att("RELEASE", "beneficiary:2", id, Map.of()));
            case "fr09-check" -> List.of(att("VERIFIABLE_PRESENTATION", provider.replace("provider:", "verifier:"), id, Map.of("subjectRef", H, "checks", List.of("KYC", "SANCTIONS", "PEP"),
                    "auditTrail", List.of("kyc:ok", "sanctions:clear"), "outcome", "VERIFIED")));
            default -> throw new IllegalArgumentException(pack);
        };
    }

    @Test
    void everyServiceVerticalRunsEndToEndWithFailover() throws Exception {
        ServiceExchange x = exchange();
        assertEquals(8, x.packs().size());
        for (String pack : x.packs()) {
            long budget = 10_000_00;
            var v = x.open(pack, new ServiceExchange.Request("requester-1", budget, "INR", spec(pack), facts(pack)));
            assertEquals(ServiceExchange.State.OPEN, v.state(), pack + " " + v.findings());
            assertTrue(x.quote(v.id(), new ServiceExchange.Quote(11, 9_000_00, 1_000)));
            assertTrue(x.quote(v.id(), new ServiceExchange.Quote(12, 9_500_00, 1_000)));
            assertTrue(x.quote(v.id(), new ServiceExchange.Quote(13, 9_800_00, 1_000)));
            assertFalse(x.quote(v.id(), new ServiceExchange.Quote(14, 10_500_00, 1_000)), "over budget");
            assertThrows(IllegalStateException.class, () -> x.award(v.id()), "window still open");
            now.addAndGet(v.closesAtMs() - now.get());
            assertFalse(x.quote(v.id(), new ServiceExchange.Quote(15, 1_00, 1_000)), "late");
            var a = x.award(v.id());
            assertEquals(ServiceExchange.State.AWARDED, a.state());
            assertEquals(3, a.ranking().size());
            assertEquals(11, a.ranking().get(0).providerId(), "cheapest wins on equal reputation and latency");
            assertTrue(a.ranking().stream().allMatch(r -> r.collateralMinor() > 0));

            rails.providers.decline(11, "51");   // the winner can't take it after all
            var e = x.execute(v.id());
            assertEquals(ServiceExchange.State.EXECUTED, e.state());
            assertEquals(12, e.providerId());
            assertEquals(budget, e.escrow().heldMinor());
            rails.providers.decline(11, null);

            String provider = "provider:12";
            // a forged proof (signed by a key nobody registered for the issuer) changes nothing
            List<Attestation> good = proof(pack, v.id(), provider, e.priceMinor());
            Attestation g = good.get(0);
            Attestation forged = new Attestation(g.type(), g.issuer(), g.auctionId(), g.issuedAtMs(), g.claims(),
                    Attestation.sign(KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPrivate(), g.type(), g.issuer(), g.auctionId(), g.issuedAtMs(), g.claims()).signature());
            List<Attestation> bad = new ArrayList<>(good);
            bad.set(0, forged);
            var f0 = x.fulfil(v.id(), bad);
            assertEquals(ServiceExchange.State.EXECUTED, f0.state(), pack);
            assertFalse(f0.problems().isEmpty());

            double before = x.reputation(pack, 12);
            var f = x.fulfil(v.id(), good);
            assertEquals(ServiceExchange.State.FULFILLED, f.state(), pack + " " + f.problems());
            assertEquals(9_500_00, f.escrow().releasedMinor());
            assertEquals(budget - 9_500_00, f.escrow().refundedMinor());
            assertEquals(0, f.escrow().remainingMinor());
            assertTrue(x.reputation(pack, 12) > before, pack + " reputation learns");
            assertTrue(x.reputation(pack, 11) < before, pack + " the decliner's reputation drops");
        }
        assertEquals(8, rails.providers.orders.size());
    }

    @Test
    void eligibilityRulesBlockRequests() throws Exception {
        ServiceExchange x = exchange();
        Map<String, String> blockers = Map.of("fr02-book", "passengerVerified", "fr04-sell", "sellerVerified", "fr05-grow", "kycValid",
                "fr06-rent", "usagePolicyAccepted", "fr07-run", "measurementsGiven", "fr08-hold", "releaseModeValid", "fr09-check", "consentGiven",
                "fr03-build", "specComplete");
        for (var b : blockers.entrySet()) {
            Map<String, Object> f = new HashMap<>(facts(b.getKey()));
            f.put(b.getValue(), false);
            var v = x.open(b.getKey(), new ServiceExchange.Request("r", 1_000_00, "INR", spec(b.getKey()), f));
            assertEquals(ServiceExchange.State.FAILED, v.state(), b.getKey());
            assertTrue(v.findings().stream().anyMatch(z -> "BLOCK".equals(z.severity().name())), b.getKey() + " " + v.findings());
            assertFalse(x.quote(v.id(), new ServiceExchange.Quote(1, 1_00, 1)));
        }
        var low = x.open("fr09-check", new ServiceExchange.Request("r", 1_000_00, "INR", spec("fr09-check"),
                Map.of("consentGiven", true, "purposeStated", true, "riskScore", 100.0)));
        assertEquals(ServiceExchange.State.FAILED, low.state());
    }

    @Test
    void allProvidersDecliningRefundsTheRequester() throws Exception {
        ServiceExchange x = exchange();
        var v = x.open("fr02-book", new ServiceExchange.Request("r", 5_000_00, "INR", spec("fr02-book"), facts("fr02-book")));
        for (long p = 21; p <= 23; p++) assertTrue(x.quote(v.id(), new ServiceExchange.Quote(p, 4_000_00, 500)));
        for (long p = 21; p <= 23; p++) rails.providers.decline(p, "05");
        now.set(v.closesAtMs());
        x.award(v.id());
        var e = x.execute(v.id());
        assertEquals(ServiceExchange.State.FAILED, e.state());
        assertEquals(5_000_00, e.escrow().refundedMinor());
        assertEquals(3, e.attempts().size());
    }

    /** Every change is kept: a new instance restored from the kept JSON carries on (restart mid-request). */
    @Test
    void requestsSurviveARestart() throws Exception {
        var json = dev.difme.exchange.svc.StateStore.JSON;
        Map<Long, String> kept = new java.util.concurrent.ConcurrentHashMap<>();
        Map<String, String> scores = new java.util.concurrent.ConcurrentHashMap<>();
        ServiceExchange.Listener keep = new ServiceExchange.Listener() {
            public void saved(ServiceExchange.Snapshot s) {
                try { kept.put(s.id(), json.writeValueAsString(s)); } catch (Exception e) { throw new IllegalStateException(e); }
            }

            public void scored(String k, double r, int d) { scores.put(k, r + "/" + d); }
        };
        ServiceExchange x = exchange();
        x.listen(keep);
        var v = x.open("fr05-grow", new ServiceExchange.Request("r", 20_000_00, "INR", spec("fr05-grow"), facts("fr05-grow")));
        x.quote(v.id(), new ServiceExchange.Quote(51, 15_000_00, 100));
        x.quote(v.id(), new ServiceExchange.Quote(52, 16_000_00, 100));
        now.set(v.closesAtMs());
        x.award(v.id());
        rails.providers.decline(51, "05");
        x.execute(v.id());
        rails.providers.decline(51, null);

        ServiceExchange y = exchange();   // the restart: same escrow (restored separately), state from the kept JSON
        for (String s : kept.values()) y.restore(json.readValue(s, ServiceExchange.Snapshot.class));
        y.listen(keep);
        var e = y.view(v.id());
        assertEquals(ServiceExchange.State.EXECUTED, e.state());
        assertEquals(52, e.providerId());
        assertEquals(2, e.attempts().size());
        var f = y.fulfil(v.id(), proof("fr05-grow", v.id(), "provider:52", e.priceMinor()));
        assertEquals(ServiceExchange.State.FULFILLED, f.state(), f.problems().toString());
        assertTrue(scores.containsKey("fr05-grow:52") && scores.get("fr05-grow:52").endsWith("/1"), scores.toString());
        assertTrue(scores.containsKey("fr05-grow:51"));
        var next = y.open("fr05-grow", new ServiceExchange.Request("r", 1_000_00, "INR", spec("fr05-grow"), facts("fr05-grow")));
        assertTrue(next.id() > v.id(), "ids keep increasing after a restore");
    }
}
