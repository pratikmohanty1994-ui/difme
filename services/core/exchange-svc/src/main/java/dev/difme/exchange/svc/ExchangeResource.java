package dev.difme.exchange.svc;

import dev.difme.exchange.kernel.EvidenceChain;
import dev.difme.exchange.kernel.Risk;
import dev.difme.exchange.rules.Finding;
import dev.difme.exchange.rules.PackRules;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Response;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** HTTP edge of the exchange (ADR-020). Eligibility first (embedded DMN), then the sealed-bid auction. */
@Path("/v1/exchange")
public class ExchangeResource {
    /**
     * A buyer's intent, all amounts in minor units. The exchange derives the rest from it: A = P − d·P (card price),
     * the DMN inputs (in major units, as the rule tables are written), and the auction's maximum acceptable yield,
     * Y_max = d·P − F − 1, so the buyer always pays less than list (vertical.yaml price_basis). {@code maxYieldMinor}
     * (optional): the buyer's agent's own lower cap on Y, so the buyer keeps a share of the pool (OfferMate keeps the
     * shopper at least a quarter of d·P − F); never raises Y_max.
     */
    public record Intent(double riskScore, boolean offerSanctioned, long listMinor, int discountBps, long feeMinor,
                         long maxPriceMinor, FraudScorer.Features fraudFeatures, Order order, Map<String, Object> attributes,
                         Long maxYieldMinor) {}

    /** What the buyer's agent knows about the item, for buying partners' custom rules (all optional). */
    public record Order(String merchant, String category, String brand, String mcc, Integer quantity, String city, String pincode,
                        String area) {}

    /**
     * The buying partner's facts for bid-time eligibility (FR-01 investor_eligibility). Minor units; the rule tables
     * are written in major units, as for the buyer rules.
     */
    public record Partner(String flow, int intentAgeDays, long depositMinor, long budgetLeftMinor, boolean merchantApproved,
                          boolean goodsInScope, long maxPerOrderMinor, int validityDays, Long mandateId) {}

    public record Bid(int nodeRef, long askMinor, double reputation, long latencyMicros, Partner partner) {}

    /** A buying partner's standing mandate (FR-01 v4.1): minor units except the yield floor (percent) and counts. */
    public record Mandate(String partnerRef, long limitMinor, long maxPerOrderMinor, double minYieldPct, long depositMinor,
                          long budgetTotalMinor, int merchantCount, int goodsCount, int validityDays, String cardJurisdiction,
                          dev.difme.exchange.rules.CustomRules.Table customRules) {}

    @Inject Exchange exchange;
    @Inject BidAdmission admission;
    @Inject dev.difme.exchange.svc.fix.FixGateway fix;
    @Inject dev.difme.exchange.svc.fix.FixCredentials fixCredentials;
    @Inject FraudScorer fraudScorer;
    /** Dev and verification clusters: a simulated merchant and carrier sign the proof of delivery (SimParties). */
    @org.eclipse.microprofile.config.inject.ConfigProperty(name = "difme.exchange.sim-parties", defaultValue = "true") boolean simParties;

    /**
     * Registers a mandate after the pack's mandate_validation rules. The required security deposit is computed by the
     * exchange (vertical.yaml collateral.mandate_deposit_bps of the budget), never taken from the partner; a mandate
     * without a deposit (0) is given the required one. {@code ?status=PAUSED} registers it paused: it bids only once
     * resumed (a partner whose card mandate still waits for the cardholder's passkey).
     */
    @POST
    @Path("/{pack}/mandates")
    public Response mandate(@PathParam("pack") String packId, @jakarta.ws.rs.QueryParam("status") String status, Mandate m) {
        VerticalPack pack = exchange.pack(packId);
        if (pack == null) return Response.status(404).entity(Map.of("error", "unknown vertical pack " + packId)).build();
        if (m == null) return Response.status(400).entity(Map.of("error", "a mandate body is required")).build();
        Exchange.MandateStatus initial;
        if (status == null || status.equals("ACTIVE")) initial = Exchange.MandateStatus.ACTIVE;
        else if (status.equals("PAUSED")) initial = Exchange.MandateStatus.PAUSED;
        else return Response.status(400).entity(Map.of("error", "status must be ACTIVE or PAUSED")).build();
        if (!pack.rules().decisionIds().contains("mandate_validation")) {
            return Response.status(400).entity(Map.of("error", "this vertical takes no mandates")).build();
        }
        // Decided 2026-11-21: the deposit must cover both the v4.1 rate on the budget and the FR-14 collateral on the
        // mandate's largest allowed order at the partner's current tier. With the budget rate alone (5 %), a new
        // partner's mandate registered fine but could never win: every bid failed DEPOSIT_SHORT on that collateral.
        var c = pack.collateral();
        long onBudget = Math.round(m.budgetTotalMinor() * (exchange.settings(packId).mandateDepositBps() / 10_000.0));
        dev.difme.exchange.kernel.Risk.Tier tier = exchange.tierOf(packId, exchange.nodeRefOf(m.partnerRef() == null ? "" : m.partnerRef()));
        long onLargestOrder = m.maxPerOrderMinor() <= 0 ? 0
                : dev.difme.exchange.kernel.Risk.requiredCollateral(m.maxPerOrderMinor(), c.alpha(), c.gammaRev(), tier, c.minMinor());
        long depositRequired = Math.max(onBudget, onLargestOrder);
        if (m.depositMinor() <= 0) {
            m = new Mandate(m.partnerRef(), m.limitMinor(), m.maxPerOrderMinor(), m.minYieldPct(), depositRequired, m.budgetTotalMinor(),
                    m.merchantCount(), m.goodsCount(), m.validityDays(), m.cardJurisdiction(), m.customRules());
        }
        Map<String, Object> in = new java.util.HashMap<>();
        in.put("maxPerOrder", m.maxPerOrderMinor() / 100.0);
        in.put("limit", m.limitMinor() / 100.0);
        in.put("minYieldPct", m.minYieldPct());
        in.put("deposit", m.depositMinor() / 100.0);
        in.put("depositRequired", depositRequired / 100.0);
        in.put("budgetTotal", m.budgetTotalMinor() / 100.0);
        in.put("merchantCount", m.merchantCount());
        in.put("goodsCount", m.goodsCount());
        in.put("validityDays", m.validityDays());
        in.put("cardJurisdiction", m.cardJurisdiction());
        List<Finding> findings = pack.rules().evaluate("mandate_validation", in);
        if (!PackRules.allowed(findings)) {
            return Response.status(422).entity(Map.of("findings", findings, "depositRequiredMinor", depositRequired)).build();
        }
        if (m.customRules() != null) {
            List<String> problems = dev.difme.exchange.rules.CustomRules.check(m.customRules(), exchange.ruleNames(packId));
            if (!problems.isEmpty()) return Response.status(422).entity(Map.of("error", "custom rules not accepted", "problems", problems)).build();
        }
        long id;
        try {
            id = exchange.registerMandate(packId, m, initial);
        } catch (IllegalArgumentException e) {   // custom rules that pass the checks but don't compile
            return Response.status(422).entity(Map.of("error", "custom rules not accepted", "problems", List.of(e.getMessage()))).build();
        }
        return Response.status(201).entity(Map.of("mandateId", id, "depositRequiredMinor", depositRequired, "depositMinor", m.depositMinor(),
                "nodeRef", exchange.mandate(id).nodeRef(), "status", initial.name(), "findings", findings)).build();
    }

    @POST
    @Path("/{pack}/intents")
    public Response intent(@PathParam("pack") String packId, Intent in) {
        return acceptIntent(packId, in, null);
    }

    /**
     * CLOB (ADR-018): the same intent into the pack's order book instead of a sealed-bid window. tif=IOC (default): taken
     * at once by the cheapest standing offer that can fund the whole principal at a yield within the buyer's room, or
     * no match; tif=GTC: rests until an offer crosses it (cancel with DELETE .../book/orders/{id}). The award, evidence
     * and execution are the auction's (GET /auctions/{id}, POST /auctions/{id}/execute).
     */
    @POST
    @Path("/{pack}/book/intents")
    public Response bookIntent(@PathParam("pack") String packId, @jakarta.ws.rs.QueryParam("tif") String tif, Intent in) {
        String t = tif == null || tif.isBlank() ? "IOC" : tif.toUpperCase(java.util.Locale.ROOT);
        if (!t.equals("IOC") && !t.equals("GTC")) return Response.status(400).entity(Map.of("error", "tif must be IOC or GTC")).build();
        return acceptIntent(packId, in, t);
    }

    /** A partner's standing offer in the pack's order book, from one of its standing mandates. */
    public record BookOfferRequest(long mandateId, int yieldBps, long capacityMinor, long maxTicketMinor) {}

    @POST
    @Path("/{pack}/book/offers")
    public Response bookOffer(@PathParam("pack") String packId, BookOfferRequest in) {
        if (exchange.pack(packId) == null) return Response.status(404).entity(Map.of("error", "unknown vertical pack " + packId)).build();
        if (in == null) return Response.status(400).entity(Map.of("error", "an offer body is required")).build();
        try {
            var o = exchange.placeOffer(packId, in.mandateId(), in.yieldBps(), in.capacityMinor(), in.maxTicketMinor());
            if (o == null) return Response.status(503).entity(Map.of("error", "exchange busy, retry")).build();
            return Response.status(201).entity(Map.of("orderId", o.orderId(), "state", o.state(), "remainingMinor", o.remainingMinor())).build();
        } catch (IllegalArgumentException e) {
            return Response.status(422).entity(Map.of("error", e.getMessage())).build();
        }
    }

    @jakarta.ws.rs.DELETE
    @Path("/{pack}/book/orders/{id}")
    public Response cancelBookOrder(@PathParam("pack") String packId, @PathParam("id") long id) {
        if (!exchange.cancelBookOrder(packId, id)) return Response.status(404).entity(Map.of("error", "no resting order " + id + " here")).build();
        var o = exchange.bookOrder(id);
        return Response.ok(Map.of("orderId", id, "state", o == null ? "CANCELLED" : o.state())).build();
    }

    @GET
    @Path("/{pack}/book/orders/{id}")
    public Response bookOrder(@PathParam("pack") String packId, @PathParam("id") long id) {
        var o = exchange.bookOrder(id);
        if (o == null || !o.pack().equals(packId)) return Response.status(404).entity(Map.of("error", "no order " + id)).build();
        return Response.ok(o).build();
    }

    /** L2 depth (yield levels, best first) and this instance's live orders. */
    @GET
    @Path("/{pack}/book")
    public Response book(@PathParam("pack") String packId) {
        if (exchange.pack(packId) == null) return Response.status(404).entity(Map.of("error", "unknown vertical pack " + packId)).build();
        Map<String, Object> out = new LinkedHashMap<>(exchange.bookDepth(packId));
        out.put("orders", exchange.bookOrders(packId));
        return Response.ok(out).build();
    }

    private Response acceptIntent(String packId, Intent in, String bookTif) {
        VerticalPack pack = exchange.pack(packId);
        if (pack == null) return Response.status(404).entity(Map.of("error", "unknown vertical pack " + packId)).build();
        if (in == null) return Response.status(400).entity(Map.of("error", "an intent body is required")).build();
        if (in.listMinor() <= 0 || in.discountBps() <= 0 || in.discountBps() >= 10_000 || in.feeMinor() < 0
                || in.maxYieldMinor() != null && in.maxYieldMinor() <= 0) {
            return Response.status(400).entity(Map.of("error", "listMinor > 0, 0 < discountBps < 10000, feeMinor >= 0, maxYieldMinor > 0 when given")).build();
        }
        // §11.1 FAIL path: raw features instead of an attested edge score → the exchange scores them server-side and
        // that score replaces the client's. No score (scorer down, slow, erroring) fails closed: RISK_UNSCORED blocks.
        double riskScore = in.riskScore();
        FraudScorer.Score server = null;
        if (in.fraudFeatures() != null) {
            server = fraudScorer.score(in.fraudFeatures()).orElse(null);
            if (server == null) return Response.status(422).entity(Map.of("findings", List.of(new Finding("RISK_UNSCORED",
                    Finding.Severity.BLOCK, "The device could not be verified and the server-side risk check is unavailable; try again shortly.")))).build();
            riskScore = server.riskScore();
        }
        long discount = Math.round(in.listMinor() * (in.discountBps() / 10_000.0));
        long cardPrice = in.listMinor() - discount;
        List<Finding> findings = pack.rules().evaluate("buyer_intent_eligibility", Map.of(
                "riskScore", riskScore,
                "minRiskScore", exchange.settings(packId).minRiskScore(),
                "maxPrice", in.maxPriceMinor() / 100.0,
                "minViable", (cardPrice + in.feeMinor()) / 100.0,
                "listPrice", in.listMinor() / 100.0,
                "offerSanctioned", in.offerSanctioned()));
        if (!PackRules.allowed(findings)) return Response.status(422).entity(Map.of("findings", findings)).build();
        long maxYield = discount - in.feeMinor() - 1;
        if (in.maxYieldMinor() != null) maxYield = Math.min(maxYield, in.maxYieldMinor());
        if (maxYield <= 0) return Response.status(422).entity(Map.of("error", "the fee leaves no yield inside the discount")).build();
        Map<String, Object> evidence = new LinkedHashMap<>();       // canonical JSON: integers, strings, booleans
        evidence.put("riskScore", Math.round(riskScore));
        evidence.put("riskSource", server == null ? "edge" : "server:" + server.model());
        if (server != null) evidence.put("riskDecision", server.decision());
        evidence.put("offerSanctioned", in.offerSanctioned());
        evidence.put("listMinor", in.listMinor());
        evidence.put("discountBps", in.discountBps());
        evidence.put("feeMinor", in.feeMinor());
        evidence.put("maxPriceMinor", in.maxPriceMinor());
        evidence.put("findings", findings.stream().map(Finding::code).toList());
        evidence.put("settingsVersion", exchange.settingsVersion(packId));   // which operator settings this auction ran under
        // Order attributes for custom rules: the fixed `order` block (older clients) plus `attributes`, checked against
        // this vertical's master list (an unknown name or a wrong type is a client error, not silently ignored).
        Map<String, Object> attrs = new java.util.HashMap<>();
        if (in.attributes() != null) {
            Map<String, String> types = new java.util.HashMap<>();
            for (var a : exchange.attributes(packId)) types.put(a.key(), a.type());
            for (var e : in.attributes().entrySet()) {
                String t = types.get(e.getKey());
                if (t == null) return Response.status(400).entity(Map.of("error", "unknown attribute " + e.getKey())).build();
                Object v = e.getValue();
                boolean ok = v == null || ("number".equals(t) && v instanceof Number) || ("string".equals(t) && v instanceof String)
                        || ("boolean".equals(t) && v instanceof Boolean);
                if (!ok) return Response.status(400).entity(Map.of("error", "attribute " + e.getKey() + " must be a " + t)).build();
                attrs.put(e.getKey(), v);
            }
        }
        Map<String, Object> facts = new java.util.HashMap<>();     // the order as custom rules see it (major units)
        facts.put("listPrice", in.listMinor() / 100.0);
        facts.put("discountPct", in.discountBps() / 100.0);
        facts.put("buyerRiskScore", riskScore);
        if (in.order() != null) {
            Order o = in.order();
            facts.put("merchant", o.merchant());
            facts.put("category", o.category());
            facts.put("brand", o.brand());
            facts.put("mcc", o.mcc());
            facts.put("quantity", o.quantity());
            facts.put("city", o.city());
            facts.put("pincode", o.pincode());
            if (o.merchant() != null) evidence.put("merchant", o.merchant());
            if (o.area() != null && !o.area().isBlank()) evidence.put("area", o.area());   // decides how long the money waits (ADR-052)
        }
        attrs.forEach(facts::put);                                  // explicit attributes win over the order block
        facts.put("area", in.order() == null || in.order().area() == null ? "" : in.order().area());   // "" when not said: a rule for some areas only then refuses
        if (bookTif != null) {
            long order = exchange.openBook(packId, maxYield, new Exchange.Terms(in.listMinor(), in.discountBps(), in.feeMinor()), evidence,
                    facts, "IOC".equals(bookTif));
            if (order < 0) return Response.status(503).entity(Map.of("error", "exchange busy, retry")).build();
            var o = exchange.bookOrder(order);
            return Response.accepted(Map.of("auctionId", order, "orderId", order, "tif", bookTif, "maxYieldMinor", maxYield,
                    "state", o == null ? "PENDING" : o.state(), "findings", findings, "riskSource", evidence.get("riskSource"))).build();
        }
        int[] standing = {0};
        long auction = exchange.open(packId, maxYield, new Exchange.Terms(in.listMinor(), in.discountBps(), in.feeMinor()), evidence, facts, id -> {
            List<BidAdmission.Ready> bids = standingBids(id);
            return () -> { for (BidAdmission.Ready b : bids) if (b.publish().accepted()) standing[0]++; };
        });
        if (auction < 0) return Response.status(503).entity(Map.of("error", "exchange busy, retry")).build();
        return Response.accepted(Map.of("auctionId", auction, "maxYieldMinor", maxYield, "findings", findings, "standingBids", standing[0],
                "riskSource", evidence.get("riskSource"))).build();
    }

    /**
     * Standing mandates are resting orders (decided 2026-11-20): the half-second batch window is too short for a person or a
     * polling app, so when an intent opens the exchange bids for every standing mandate of the vertical, asking the
     * mandate's yield floor (minYieldPct of A). Each bid goes through the same investor_eligibility rules and mandate
     * records as an external bid; ineligible mandates simply don't bid. Remote partners bid over FIX (ADR-032); there is no REST bid path, since nothing inside the window is HTTP.
     * A partner logged on over FIX (ADR-032) prices each auction itself from the QuoteRequest it gets, so its mandates
     * are not bid here while its session is up.
     * The checks run before the window opens; the caller publishes what is returned inside it.
     */
    private List<BidAdmission.Ready> standingBids(long auctionId) {
        Exchange.Context ctx = exchange.context(auctionId);
        String packId = exchange.packOf(auctionId);
        if (ctx == null || packId == null) return List.of();
        List<BidAdmission.Ready> ready = new java.util.ArrayList<>();
        for (long mandateId : exchange.standingMandates(packId)) {
            Exchange.MandateState ms = exchange.mandate(mandateId);
            if (ms == null) continue;
            if (exchange.quotesForItself(ms.nodeRef())) continue;   // logged on over FIX: it gets a QuoteRequest instead (ADR-032)
            long ask = (long) Math.ceil(ctx.cardPriceMinor() * (ms.terms().minYieldPct() / 100.0));
            if (ask > ctx.yieldRoomMinor() || ms.budgetLeftMinor().get() < ctx.cardPriceMinor()) continue;
            Partner p = new Partner("A", ms.ageDays(), exchange.depositLeft(mandateId), ms.budgetLeftMinor().get(), true, true,
                    ms.terms().maxPerOrderMinor(), ms.terms().validityDays(), mandateId);
            // Co-located with the exchange: no network hop, so latency is reported as zero.
            BidAdmission.Ready r = admission.ready(auctionId, new Bid(ms.nodeRef(), ask, 0, 0, p));
            if (r != null) ready.add(r);
        }
        return ready;
    }

    /** What a buying partner sees about one mandate: what is left, what it won and earned, and its tier. */
    public record CustomCheck(dev.difme.exchange.rules.CustomRules.Table table, Map<String, Object> order, String pack) {}

    /** Validates a custom rules table and, given a sample order, shows what it would decide (the factory's preview). */
    @POST
    @Path("/custom-rules/check")
    public Response checkCustom(CustomCheck c) {
        if (c == null || c.table() == null) return Response.status(400).entity(Map.of("error", "table is required")).build();
        String packId = c.pack() == null || c.pack().isBlank() ? "fr01-buy" : c.pack();
        if (exchange.pack(packId) == null) return Response.status(404).entity(Map.of("error", "unknown vertical pack " + packId)).build();
        Map<String, String> names = exchange.ruleNames(packId);
        List<String> problems = dev.difme.exchange.rules.CustomRules.check(c.table(), names);
        if (!problems.isEmpty()) return Response.ok(Map.of("ok", false, "problems", problems)).build();
        try {
            var rules = dev.difme.exchange.rules.CustomRules.compile(c.table(), "custom_check", names);
            if (c.order() == null) return Response.ok(Map.of("ok", true)).build();
            return Response.ok(Map.of("ok", true, "outcome", rules.evaluate(c.order()))).build();
        } catch (IllegalArgumentException e) {
            return Response.ok(Map.of("ok", false, "problems", List.of(e.getMessage()))).build();
        }
    }

    public record AttributeUpload(List<dev.difme.exchange.rules.CustomRules.Attribute> attributes) {}

    /** A vertical's attribute catalog: the built-ins the exchange computes, and the order attributes (uploaded list). */
    @GET
    @Path("/{pack}/attributes")
    public Response attributes(@PathParam("pack") String packId) {
        if (exchange.pack(packId) == null) return Response.status(404).build();
        List<Map<String, String>> builtIn = new java.util.ArrayList<>();
        dev.difme.exchange.rules.CustomRules.BUILT_IN.forEach((k, t) -> builtIn.add(Map.of("key", k, "type", t)));
        return Response.ok(Map.of("pack", packId, "builtIn", builtIn, "attributes", exchange.attributes(packId))).build();
    }

    /**
     * Replaces the vertical's master list of order attributes (the operator's upload). 422 with the problems in plain
     * words; 409 when active mandates' rules read attributes the new list drops.
     */
    @PUT
    @Path("/{pack}/attributes")
    public Response replaceAttributes(@PathParam("pack") String packId, AttributeUpload up) {
        if (exchange.pack(packId) == null) return Response.status(404).build();
        List<dev.difme.exchange.rules.CustomRules.Attribute> list = up == null ? null : up.attributes();
        List<String> problems = dev.difme.exchange.rules.CustomRules.checkAttributes(list);
        if (!problems.isEmpty()) return Response.status(422).entity(Map.of("error", "attribute list not accepted", "problems", problems)).build();
        List<String> broken = exchange.replaceAttributes(packId, list);
        if (!broken.isEmpty()) return Response.status(409).entity(Map.of("error", "the new list would break active mandates", "problems", broken)).build();
        return attributes(packId);
    }

    /**
     * A buying partner runs its own agent (open loop): OME sends it the purchase orders it wins, and takes only answers
     * signed with this key. Plain http only where the simulated parties are.
     */
    @PUT
    @Path("/partners/{partnerId}/agent")
    public Response partnerAgent(@PathParam("partnerId") long partnerId, PartnerAgent a) {
        try {
            if (a == null || a.url() == null || a.publicKey() == null) throw new IllegalArgumentException("url and publicKey are required");
            java.net.URI url = java.net.URI.create(a.url().strip());
            if (!simParties && !"https".equals(url.getScheme())) throw new IllegalArgumentException("https URL required");
            exchange.registerPartnerAgent(partnerId, url, java.security.KeyFactory.getInstance("Ed25519")
                    .generatePublic(new java.security.spec.X509EncodedKeySpec(Base64.getDecoder().decode(a.publicKey()))));
            return Response.ok(Map.of("partnerId", partnerId, "agent", url.toString())).build();
        } catch (java.security.GeneralSecurityException | IllegalArgumentException e) {
            return Response.status(400).entity(Map.of("error", "url must be an https URL without sign-in, query or fragment, publicKey an Ed25519 X.509 key (base64)")).build();
        }
    }

    /** The partner's purchases go back to the agents inside DIFME. */
    @jakarta.ws.rs.DELETE
    @Path("/partners/{partnerId}/agent")
    public Response noPartnerAgent(@PathParam("partnerId") long partnerId) {
        exchange.registerPartnerAgent(partnerId, null, null);
        return Response.noContent().build();
    }

    /** The operator's order list (newest first) with totals. Optional ?pack=, ?state=, ?limit= (1..500, default 100). */
    @GET
    @Path("/orders")
    public Response orders(@jakarta.ws.rs.QueryParam("pack") String packId, @jakarta.ws.rs.QueryParam("state") String state,
                           @jakarta.ws.rs.QueryParam("limit") Integer limit) {
        if (packId != null && exchange.pack(packId) == null) return Response.status(404).entity(Map.of("error", "unknown vertical pack " + packId)).build();
        int n = limit == null ? 100 : Math.max(1, Math.min(500, limit));
        return Response.ok(Map.of("orders", exchange.orders(packId, state, n), "totals", exchange.orderTotals(packId))).build();
    }

    /** Buying partners the exchange knows through their mandates. */
    @GET
    @Path("/{pack}/partners")
    public Response partners(@PathParam("pack") String packId) {
        if (exchange.pack(packId) == null) return Response.status(404).build();
        return Response.ok(Map.of("pack", packId, "partners", exchange.partners(packId))).build();
    }

    /** The settings the exchange applies for a vertical (Auction config), with their change log. */
    @GET
    @Path("/{pack}/settings")
    public Response settings(@PathParam("pack") String packId) {
        VerticalPack p = exchange.pack(packId);
        if (p == null) return Response.status(404).build();
        return Response.ok(Map.of("pack", packId, "settings", exchange.settings(packId), "defaults", Exchange.defaultsOf(p),
                "version", exchange.settingsVersion(packId), "log", exchange.settingsLog(packId))).build();
    }

    public record SettingsUpdate(Exchange.Settings settings, String by) {}

    /** Replaces the vertical's settings (operator). 422 with the problems; applied from the next auction on. */
    @PUT
    @Path("/{pack}/settings")
    public Response updateSettings(@PathParam("pack") String packId, SettingsUpdate u) {
        if (exchange.pack(packId) == null) return Response.status(404).build();
        if (u == null || u.settings() == null) return Response.status(400).entity(Map.of("error", "settings are required")).build();
        List<String> problems = u.settings().problems();
        if (!problems.isEmpty()) return Response.status(422).entity(Map.of("error", "settings not accepted", "problems", problems)).build();
        String by = u.by() == null || u.by().isBlank() ? "operator" : u.by().strip();
        if (by.length() > 60) by = by.substring(0, 60);
        exchange.applySettings(packId, u.settings(), by);
        return settings(packId);
    }

    static final String[] REPORT_COLUMNS = {"closedAt", "auctionId", "pack", "state", "merchant", "bMinor", "aMinor", "yieldMinor", "feeMinor",
            "buyerSavesMinor", "winnerNode", "mandateId", "tier", "boughtBy", "failovers", "slashedMinor", "refundedMinor", "escrowState",
            "yieldReleaseAt", "settingsVersion", "evidenceArtifacts", "evidenceVerified", "evidenceSealHash"};

    /**
     * Orders report for a date range (IST days, inclusive), for regulators and partners as a file. CSV, or JSON with a
     * SHA-256 of the rows and the exchange operator's Ed25519 signature over it (verify with GET /v1/exchange/keys).
     * Every format carries the digest in X-Report-SHA256.
     */
    @GET
    @Path("/reports/orders")
    public Response ordersReport(@jakarta.ws.rs.QueryParam("from") String from, @jakarta.ws.rs.QueryParam("to") String to,
                                 @jakarta.ws.rs.QueryParam("pack") String packId, @jakarta.ws.rs.QueryParam("format") String format) {
        if (packId != null && exchange.pack(packId) == null) return Response.status(404).entity(Map.of("error", "unknown vertical pack " + packId)).build();
        java.time.ZoneId ist = java.time.ZoneId.of("Asia/Kolkata");
        java.time.LocalDate f, t;
        try {
            f = from == null || from.isBlank() ? java.time.LocalDate.now(ist) : java.time.LocalDate.parse(from);
            t = to == null || to.isBlank() ? f : java.time.LocalDate.parse(to);
        } catch (java.time.format.DateTimeParseException e) {
            return Response.status(400).entity(Map.of("error", "from and to are dates like 2026-11-21")).build();
        }
        if (t.isBefore(f) || f.plusDays(366).isBefore(t)) return Response.status(400).entity(Map.of("error", "to must be on or after from, within a year")).build();
        String fmt = format == null || format.isBlank() ? "csv" : format.toLowerCase(java.util.Locale.ROOT);
        if (!fmt.equals("csv") && !fmt.equals("json")) return Response.status(400).entity(Map.of("error", "format is csv or json")).build();
        long fromMs = f.atStartOfDay(ist).toInstant().toEpochMilli(), toMs = t.plusDays(1).atStartOfDay(ist).toInstant().toEpochMilli();
        List<Map<String, Object>> rows = new java.util.ArrayList<>();
        for (Map<String, Object> r : exchange.reportRows(packId, fromMs, toMs)) {
            Map<String, Object> o = new LinkedHashMap<>();
            for (String c : REPORT_COLUMNS) o.put(c, switch (c) {
                case "closedAt" -> java.time.Instant.ofEpochMilli((Long) r.get("closedAtMs")).atZone(ist).toOffsetDateTime().toString();
                case "escrowState" -> r.get("escrow") instanceof Map<?, ?> m ? m.get("state") : null;
                case "yieldReleaseAt" -> r.get("yieldReleaseAtMs") instanceof Long ms ? java.time.Instant.ofEpochMilli(ms).atZone(ist).toOffsetDateTime().toString() : null;
                default -> r.get(c);
            });
            rows.add(o);
        }
        String name = "difme-orders-" + (packId == null ? "all" : packId) + "-" + f + (t.equals(f) ? "" : "_" + t) + "." + fmt;
        byte[] body;
        String sha;
        try {
            var mapper = StateStore.JSON;
            byte[] rowsJson = mapper.writeValueAsBytes(rows);
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(rowsJson);
            sha = java.util.HexFormat.of().formatHex(digest);
            if (fmt.equals("json")) {
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("report", "orders");
                meta.put("pack", packId == null ? "all" : packId);
                meta.put("from", f.toString());
                meta.put("to", t.toString());
                meta.put("timezone", "Asia/Kolkata");
                meta.put("generatedAt", java.time.OffsetDateTime.now(ist).toString());
                meta.put("rows", rows.size());
                meta.put("rowsSha256", sha);
                meta.put("signedBy", exchange.operatorKeyName());
                meta.put("signatureEd25519", exchange.signReport(digest));
                meta.put("verify", "SHA-256 of the compact JSON of `rows` must equal rowsSha256; the signature is over those 32 bytes with the key named signedBy at GET /v1/exchange/keys.");
                Map<String, Object> doc = new LinkedHashMap<>();
                doc.put("meta", meta);
                doc.put("rows", rows);
                body = mapper.writeValueAsBytes(doc);
            } else {
                StringBuilder csv = new StringBuilder(String.join(",", REPORT_COLUMNS)).append("\r\n");
                for (Map<String, Object> r : rows) {
                    List<String> cells = new java.util.ArrayList<>();
                    for (String c : REPORT_COLUMNS) {
                        Object v = r.get(c);
                        String x = v == null ? "" : String.valueOf(v);
                        if (x.matches("^[=+\\-@].*") && !(v instanceof Number)) x = "'" + x;   // no spreadsheet formula injection
                        cells.add(x.contains(",") || x.contains("\"") || x.contains("\n") ? "\"" + x.replace("\"", "\"\"") + "\"" : x);
                    }
                    csv.append(String.join(",", cells)).append("\r\n");
                }
                body = csv.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException | java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        return Response.ok(body).type(fmt.equals("json") ? "application/json" : "text/csv; charset=utf-8")
                .header("Content-Disposition", "attachment; filename=\"" + name + "\"")
                .header("X-Report-SHA256", sha).build();
    }

    public record MandateStatusChange(String status) {}

    /** Pause (stops new bids), resume, or revoke (terminate; final) a mandate. Awards already made are unaffected. */
    @POST
    @Path("/{pack}/mandates/{id}/status")
    public Response mandateStatus(@PathParam("pack") String packId, @PathParam("id") long mandateId, MandateStatusChange req) {
        Exchange.MandateState ms = exchange.mandate(mandateId);
        if (ms == null || !ms.pack().equals(packId)) return Response.status(404).build();
        Exchange.MandateStatus next;
        try {
            next = Exchange.MandateStatus.valueOf(req == null || req.status() == null ? "" : req.status());
        } catch (IllegalArgumentException e) {
            return Response.status(400).entity(Map.of("error", "status must be ACTIVE, PAUSED or REVOKED")).build();
        }
        if (!ms.setStatus(next)) return Response.status(409).entity(Map.of("error", "a revoked mandate can't be reactivated")).build();
        exchange.mandateChanged(mandateId);
        return mandateState(packId, mandateId);
    }

    @GET
    @Path("/{pack}/mandates/{id}")
    public Response mandateState(@PathParam("pack") String packId, @PathParam("id") long mandateId) {
        Exchange.MandateState ms = exchange.mandate(mandateId);
        if (ms == null || !ms.pack().equals(packId)) return Response.status(404).build();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mandateId", mandateId);
        out.put("partnerRef", ms.terms().partnerRef());
        out.put("nodeRef", ms.nodeRef());
        out.put("standing", ms.standing());
        out.put("status", ms.status().get().name());
        out.put("yieldByDay", ms.yieldByDay().tailMap(java.time.LocalDate.now(java.time.ZoneId.of("Asia/Kolkata")).minusDays(29).toString()));
        out.put("budgetTotalMinor", ms.terms().budgetTotalMinor());
        out.put("budgetLeftMinor", ms.budgetLeftMinor().get());
        Deposits.Deposit d = exchange.deposit(mandateId);
        out.put("depositMinor", ms.terms().depositMinor());
        out.put("depositState", d == null ? "NOT_TAKEN" : d.returned() ? "RETURNED" : "HELD");
        out.put("depositLeftMinor", exchange.depositLeft(mandateId));
        out.put("depositSlashedMinor", d == null ? 0 : d.slashedMinor());
        out.put("awards", ms.awards().get());
        out.put("yieldEarnedMinor", ms.yieldEarnedMinor().get());
        out.put("minYieldPct", ms.terms().minYieldPct());
        out.put("ageDays", ms.ageDays());
        out.put("validityDays", ms.terms().validityDays());
        out.put("tier", exchange.tierOf(packId, ms.nodeRef()).name());
        return Response.ok(out).build();
    }

    /**
     * FIX logon for a buying partner (ADR-032): its SenderCompID is its partnerRef, and the password is answered once
     * (only a salted hash is kept; asking again replaces it). Operator API, like mandate registration.
     */
    @POST
    @Path("/partners/{partnerRef}/fix")
    public Response fixLogon(@PathParam("partnerRef") String partnerRef) {
        if (partnerRef == null || !partnerRef.matches("[A-Za-z0-9._-]{1,64}")) {   // the request is checked before availability
            return Response.status(400).entity(Map.of("error", "partnerRef: 1-64 letters, digits, '.', '_' or '-'")).build();
        }
        if (!fix.enabled()) return Response.status(503).entity(Map.of("error", "the FIX gateway is not running")).build();
        return Response.status(201).entity(Map.of("senderCompId", partnerRef, "targetCompId", fix.compId(), "port", fix.port(),
                "beginString", "FIX.4.4", "username", partnerRef, "password", fixCredentials.issue(partnerRef))).build();
    }

    /** The auction's B-chain (hash-linked, Ed25519-sealed at close) and a fresh verification verdict. */
    @GET
    @Path("/auctions/{id}/evidence")
    public Response evidence(@PathParam("id") long auctionId) {
        exchange.awaitSeal(auctionId, 2_000);
        EvidenceChain chain = exchange.evidence(auctionId);
        if (chain == null) return Response.status(404).build();
        Map<String, java.security.PublicKey> keys = exchange.publicKeys();
        return Response.ok(Map.of("chain", chain.id(), "artifacts", chain.artifacts(),
                "sealed", chain.seal() != null, "verdict", chain.verify(keys::get))).build();
    }

    /** Public keys for independent verification of the evidence seals (X.509 SubjectPublicKeyInfo, base64). */
    @GET
    @Path("/keys")
    public Map<String, String> keys() {
        Map<String, String> out = new LinkedHashMap<>();
        exchange.publicKeys().forEach((name, k) -> out.put(name, Base64.getEncoder().encodeToString(k.getEncoded())));
        return out;
    }

    /** The exchange's FR-16 reputation for a partner in a vertical (null until its first outcome). */
    @GET
    @Path("/{pack}/partners/{nodeRef}")
    public Response partner(@PathParam("pack") String packId, @PathParam("nodeRef") int nodeRef) {
        if (exchange.pack(packId) == null) return Response.status(404).build();
        Double tracked = exchange.trackedReputation(packId, nodeRef);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("pack", packId);
        out.put("nodeRef", nodeRef);
        out.put("reputation", tracked);
        out.put("tracked", tracked != null);
        out.put("verifiedDeliveries", exchange.verifiedDeliveries(packId, nodeRef));
        out.put("tier", exchange.tierOf(packId, nodeRef).name());
        return Response.ok(out).build();
    }

    /**
     * shipTo: the shopper's delivery address, passed only to the partner's agent that buys (optional for now).
     * buyerCard: the credential the shopper's agent brings for the card hold; without it the hold is on the buyer's card
     * the rails are set up with. items, discountCodes: what the partner's agent buys, and the store's codes its price counts on.
     * inPerson: the partner buys on their own phone, not their agent (the store has no agent protocol): the answer is then
     * 202 with the partner whose turn it is, until POST .../purchases says what they did.
     */
    public record Execute(String merchantId, dev.difme.exchange.rails.partner.PartnerAgentPort.ShipTo shipTo, BuyerCard buyerCard,
                          java.util.List<dev.difme.exchange.rails.partner.PartnerAgentPort.Basket.Item> items, java.util.List<String> discountCodes,
                          Boolean inPerson) {
        /** Null when the buyer's agent named no items. */
        dev.difme.exchange.rails.partner.PartnerAgentPort.Basket basket() {
            return items == null && discountCodes == null ? null : new dev.difme.exchange.rails.partner.PartnerAgentPort.Basket(items, discountCodes);
        }
    }

    /**
     * A single-use network credential (a network token, never a card number, and its one-time cryptogram) that the
     * shopper's agent PSP issued for this purchase under the mandate the shopper approved on the card. Never logged.
     */
    public record BuyerCard(String token, String expMonth, String expYear, String cryptogram, String eci) {
        boolean valid() {
            return token != null && token.matches("\\d{12,19}") && expMonth != null && expMonth.matches("0[1-9]|1[0-2]")
                    && expYear != null && expYear.matches("20\\d{2}") && cryptogram != null && cryptogram.matches("[\\x21-\\x7e]{4,128}")
                    && (eci == null || eci.matches("\\d{2}"));
        }

        /** As the rails take it: a card reference the rails worker charges as a network token. */
        String ref() {
            return "nt:" + token + ":" + expMonth + expYear.substring(2) + ":" + (eci == null ? "07" : eci) + ":" + cryptogram;
        }

        @Override public String toString() { return "BuyerCard[****]"; }
    }

    /** A buying partner's own agent (open loop): where it runs, and the Ed25519 key it signs its answers with (X.509, base64). */
    public record PartnerAgent(String url, String publicKey) {}

    public record Party(String name, String publicKey) {}

    /** The kinds of party whose signed statements count as proof (FR-01 and the service verticals' Verifiers). */
    static final java.util.Set<String> PARTY_ROLES = java.util.Set.of("merchant", "carrier", "ci", "qc", "depository", "provider", "consumer",
            "attestation", "custodian", "owner", "beneficiary", "oracle", "verifier");

    /** Registers a party's Ed25519 key ("<role>:<id>", e.g. merchant:42, carrier:dl, depository:nsdl; X.509 SubjectPublicKeyInfo, base64). */
    @POST
    @Path("/parties")
    public Response party(Party p) {
        int colon = p == null || p.name() == null ? -1 : p.name().indexOf(':');
        if (colon <= 0 || colon == p.name().length() - 1 || !PARTY_ROLES.contains(p.name().substring(0, colon)) || p.publicKey() == null) {
            return Response.status(400).entity(Map.of("error", "name must be <role>:<id> with role one of " + new java.util.TreeSet<>(PARTY_ROLES)
                    + ", publicKey required")).build();
        }
        try {
            var key = java.security.KeyFactory.getInstance("Ed25519")
                    .generatePublic(new java.security.spec.X509EncodedKeySpec(Base64.getDecoder().decode(p.publicKey())));
            exchange.registerPartyKey(p.name(), key);
            return Response.status(201).build();
        } catch (java.security.GeneralSecurityException | IllegalArgumentException e) {
            return Response.status(400).entity(Map.of("error", "publicKey is not an Ed25519 X.509 key")).build();
        }
    }

    /** The proof of delivery as checked (verified, problems, escrow, release times); 404 before one was submitted. */
    @GET
    @Path("/auctions/{id}/fulfilment")
    public Response fulfilmentOf(@PathParam("id") long auctionId) {
        Exchange.Fulfilment f = exchange.fulfilment(auctionId);
        return f == null ? Response.status(404).entity(Map.of("error", "no proof of delivery yet")).build() : Response.ok(f).build();
    }

    /** FR-01 proof of delivery: signed merchant invoice + carrier delivery event. */
    @POST
    @Path("/auctions/{id}/fulfilment")
    public Response fulfilment(@PathParam("id") long auctionId, ProofOfDelivery.Proof proof) {
        Exchange.Fulfilment f = exchange.fulfil(auctionId, proof);
        if (f == null) return Response.status(409).entity(Map.of("error", "auction has no successful execution")).build();
        return f.verified() ? Response.ok(f).build() : Response.status(422).entity(f).build();
    }

    /**
     * Dev only: the simulated merchant and carrier deliver an executed order and submit their signed proof, which is
     * checked exactly like a real one. 404 when simulated parties are off.
     */
    @POST
    @Path("/auctions/{id}/sim/delivery")
    public Response simDelivery(@PathParam("id") long auctionId) {
        if (!simParties) return Response.status(404).build();
        Exchange.Execution e = exchange.execution(auctionId);
        Exchange.Result r = exchange.result(auctionId);
        if (e == null || !e.fulfilled() || r == null || r.award() == null) {
            return Response.status(409).entity(Map.of("error", "auction has no successful execution")).build();
        }
        return fulfilment(auctionId, exchange.simParties().deliver(auctionId, e.merchantId(), r.award().split().a(), System.currentTimeMillis()));
    }

    public record ReturnIn(Integer fractionBps) {}

    /**
     * FR-01: the buyer asks to return an order inside the return window: full (default) or partial (fractionBps of the
     * order). Nothing is refunded until the store confirms; see Exchange.requestReturn. 409 before delivery is accepted,
     * after the window, or for a second return.
     */
    @POST
    @Path("/auctions/{id}/returns")
    public Response requestReturn(@PathParam("id") long auctionId, ReturnIn req) {
        int bps = req == null || req.fractionBps() == null ? 10_000 : req.fractionBps();
        if (bps <= 0 || bps > 10_000) return Response.status(400).entity(Map.of("error", "fractionBps must be 1..10000")).build();
        try {
            Exchange.ReturnRequest q = exchange.requestReturn(auctionId, bps, System.currentTimeMillis());
            if (q == null) return Response.status(409).entity(Map.of("error", "no accepted delivery for this order")).build();
            return Response.ok(q).build();
        } catch (IllegalStateException e) {
            return Response.status(409).entity(Map.of("error", e.getMessage())).build();
        }
    }

    /** The order's return: the newest request and, once the store confirmed it, the refund. 404 when none was asked for. */
    @GET
    @Path("/auctions/{id}/returns")
    public Response returnOf(@PathParam("id") long auctionId) {
        Exchange.ReturnRequest q = exchange.returnRequest(auctionId, System.currentTimeMillis());
        Exchange.Return done = exchange.returned(auctionId);
        if (q == null && done == null) return Response.status(404).entity(Map.of("error", "no return for this order")).build();
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("request", q);
        out.put("refund", done);
        return Response.ok(out).build();
    }

    /** The buyer keeps the goods after all; 409 when no return is open. */
    @jakarta.ws.rs.DELETE
    @Path("/auctions/{id}/returns")
    public Response withdrawReturn(@PathParam("id") long auctionId) {
        Exchange.ReturnRequest q = exchange.withdrawReturn(auctionId, System.currentTimeMillis());
        return q == null ? noOpenReturn() : Response.ok(q).build();
    }

    /** The store confirms the return with its signed credit note, and the two-leg refund runs; 422 when it doesn't check out. */
    @POST
    @Path("/auctions/{id}/returns/credit-note")
    public Response creditNote(@PathParam("id") long auctionId, ProofOfReturn.CreditNote note) {
        Exchange.ReturnOutcome o = exchange.confirmReturn(auctionId, note, System.currentTimeMillis());
        if (o == null) return noOpenReturn();
        return o.refund() == null ? Response.status(422).entity(Map.of("error", "the credit note does not check out", "problems", o.problems())).build()
                : Response.ok(o.refund()).build();
    }

    public record DisputeIn(String carrier, String trackingRef) {}

    /** The buyer sent it back and the store doesn't confirm: the money waits for the store or the operator; 409 when no return is open. */
    @POST
    @Path("/auctions/{id}/returns/dispute")
    public Response disputeReturn(@PathParam("id") long auctionId, DisputeIn in) {
        if (in == null || in.carrier() == null || !in.carrier().matches("[A-Za-z0-9][A-Za-z0-9 .&-]{1,39}")
                || in.trackingRef() == null || !in.trackingRef().matches("[A-Za-z0-9-]{6,40}")) {
            return Response.status(400).entity(Map.of("error", "carrier (2-40 letters, digits, spaces) and trackingRef (6-40 letters, digits, '-') are required")).build();
        }
        Exchange.ReturnRequest q = exchange.disputeReturn(auctionId, in.carrier(), in.trackingRef(), System.currentTimeMillis());
        return q == null ? noOpenReturn() : Response.ok(q).build();
    }

    public record DecisionIn(Boolean refund, String by, String reason) {}

    /**
     * Operator: a person decides a disputed return, for the buyer (refund) or for the store; final. 409 when none is disputed.
     * The edge admits the ops group and puts the name of the verified sign-in in {@code X-Difme-Operator}; a decision by
     * something that acts for that person ({@code X-Difme-Acting}) is refused. {@code by} counts only in development,
     * where the demo's console has no staff sign-in.
     */
    @POST
    @Path("/auctions/{id}/returns/decision")
    public Response decideReturn(@HeaderParam("X-Difme-Operator") String operator, @HeaderParam("X-Difme-Acting") String acting,
                                 @PathParam("id") long auctionId, DecisionIn in) {
        if (acting != null && !acting.isBlank()) return Response.status(403).entity(Map.of("error", "only a person decides a return")).build();
        String who = operator != null && !operator.isBlank() ? operator : simParties && in != null ? in.by() : null;
        if (who == null && !simParties) return Response.status(401).entity(Map.of("error", "an operator's sign-in is required")).build();
        if (in == null || in.refund() == null || who == null || who.isBlank() || who.length() > 80
                || in.reason() == null || in.reason().isBlank() || in.reason().length() > 300) {
            return Response.status(400).entity(Map.of("error", "refund and reason (at most 300 characters, shown to the buyer) are required")).build();
        }
        try {
            Exchange.ReturnRequest q = exchange.decideReturn(auctionId, new Exchange.ReturnDecision(in.refund(), who.strip(), in.reason().strip(), System.currentTimeMillis()));
            return q == null ? Response.status(409).entity(Map.of("error", "no return of this order is disputed")).build() : Response.ok(q).build();
        } catch (IllegalStateException e) {
            return Response.status(409).entity(Map.of("error", e.getMessage())).build();
        }
    }

    /** Operator: where the payment aggregator's books and the escrow ledger differ; 404 when no aggregator holds the money. */
    @GET
    @Path("/escrow")
    public Response escrowBooks() {
        Exchange.EscrowBooks b = exchange.escrowBooks();
        return b == null ? Response.status(404).entity(Map.of("error", "no payment aggregator holds the escrow's money")).build() : Response.ok(b).build();
    }

    public record RetryIn(String id, String by, String reason) {}

    /** Operator: a payout or refund the aggregator refused is sent again, once a person saw to why. Who may: as for a disputed return. */
    @POST
    @Path("/escrow/retries")
    public Response retryEscrow(@HeaderParam("X-Difme-Operator") String operator, @HeaderParam("X-Difme-Acting") String acting, RetryIn in) {
        if (acting != null && !acting.isBlank()) return Response.status(403).entity(Map.of("error", "only a person sends money again")).build();
        String who = operator != null && !operator.isBlank() ? operator : simParties && in != null ? in.by() : null;
        if (who == null && !simParties) return Response.status(401).entity(Map.of("error", "an operator's sign-in is required")).build();
        if (in == null || in.id() == null || in.id().isBlank() || in.id().length() > 200 || who == null || who.isBlank() || who.length() > 80
                || in.reason() == null || in.reason().isBlank() || in.reason().length() > 300) {
            return Response.status(400).entity(Map.of("error", "id and reason (at most 300 characters) are required")).build();
        }
        return exchange.retryEscrowMovement(new Exchange.EscrowRetry(in.id(), who.strip(), in.reason().strip(), System.currentTimeMillis()))
                ? Response.accepted(Map.of("id", in.id(), "state", "PENDING")).build() : Response.status(409).entity(Map.of("error", "no refused payout or refund has this id")).build();
    }

    /** Dev only: the simulated store takes the goods back and signs its credit note, checked exactly like a real one. */
    @POST
    @Path("/auctions/{id}/sim/return")
    public Response simReturn(@PathParam("id") long auctionId) {
        if (!simParties) return Response.status(404).build();
        long now = System.currentTimeMillis();
        Exchange.ReturnRequest open = exchange.openReturn(auctionId, now);
        if (open == null) return noOpenReturn();
        return creditNote(auctionId, exchange.simParties().takeBack(auctionId, exchange.execution(auctionId).merchantId(),
                exchange.returnedPrincipal(auctionId, open.fractionBps()), now));
    }

    private static Response noOpenReturn() {
        return Response.status(409).entity(Map.of("error", "no return is open for this order")).build();
    }

    /**
     * Runs the escrow pass now (it also runs on a timer, difme.exchange.card-hold.tick-ms): extends buyers' card holds
     * that are about to lapse, captures those whose dispute window has closed (or early, when an extension is declined),
     * and pays out principal and fee after capture (ADR-018). Answers what it did.
     */
    @POST
    @Path("/escrow/run")
    public Response escrowPass(@jakarta.ws.rs.QueryParam("atMs") Long atMs) {
        if (atMs != null && !escrowRunAtAllowed) {
            return Response.status(403).entity(Map.of("error", "atMs is allowed only on dev and verification clusters")).build();
        }
        return Response.ok(Map.of("steps", exchange.escrowPass(atMs != null ? atMs : System.currentTimeMillis()))).build();
    }

    /** Dev and verification clusters: the escrow pass may run "as of" a later time (atMs), to reach an extension. */
    @org.eclipse.microprofile.config.inject.ConfigProperty(name = "difme.exchange.escrow.run-at-allowed", defaultValue = "false")
    boolean escrowRunAtAllowed;

    /**
     * The merchant presented the buying partner's card (a merchant that authorises at purchase and presents at
     * shipment; a sale is presented at execution): the exchange presents the buyer's card at once (ADR-018).
     */
    @POST
    @Path("/auctions/{id}/presentment")
    public Response presentment(@PathParam("id") long auctionId) {
        var step = exchange.presented(auctionId, System.currentTimeMillis());
        if (step == null) return Response.status(409).entity(Map.of("error", "auction has no successful execution")).build();
        return "00".equals(step.code()) ? Response.ok(step).build() : Response.status(409).entity(step).build();
    }

    /** The pay-out after capture (principal and fee), or 404 while the buyer's card is not captured and paid out. */
    @GET
    @Path("/auctions/{id}/payout")
    public Response payout(@PathParam("id") long auctionId) {
        var p = exchange.payout(auctionId);
        return p == null ? Response.status(404).entity(Map.of("error", "not paid out yet")).build() : Response.ok(p).build();
    }

    /** Releases the yield Y after the return window. */
    @POST
    @Path("/auctions/{id}/settle")
    public Response settle(@PathParam("id") long auctionId) {
        try {
            var hold = exchange.settle(auctionId, System.currentTimeMillis());
            if (hold == null) return Response.status(409).entity(Map.of("error", "no accepted fulfilment")).build();
            return Response.ok(hold).build();
        } catch (IllegalStateException e) {
            return Response.status(409).entity(Map.of("error", e.getMessage())).build();
        }
    }

    /** Carries out the award over the rails (escrow hold, failover across winner and backups, principal release). */
    @POST
    @Path("/auctions/{id}/execute")
    public Response execute(@PathParam("id") long auctionId, Execute req) {
        if (req == null || req.merchantId() == null || req.merchantId().isBlank()) {
            return Response.status(400).entity(Map.of("error", "merchantId is required")).build();
        }
        if (req.shipTo() != null && !req.shipTo().valid()) {
            return Response.status(400).entity(Map.of("error", "shipTo needs recipient, addressLine, city, postalCode and a 2-letter country")).build();
        }
        if (req.buyerCard() != null && !req.buyerCard().valid()) {
            return Response.status(400).entity(Map.of("error", "buyerCard needs a network token, expMonth, expYear and its cryptogram")).build();
        }
        if (req.basket() != null && !req.basket().valid()) {
            return Response.status(400).entity(Map.of("error", "items need the store's id or an https url and a quantity; at most 5 discount codes")).build();
        }
        Exchange.Execution e = exchange.execute(auctionId, req.merchantId(), req.shipTo(), req.buyerCard() == null ? null : req.buyerCard().ref(), req.basket(),
                Boolean.TRUE.equals(req.inPerson()));
        if (e != null) return Response.ok(e).build();
        Exchange.PartnerBuys turn = exchange.awaited(auctionId);
        if (turn != null) return Response.status(202).entity(turn).build();
        return exchange.isOpen(auctionId) || exchange.result(auctionId) != null
                ? Response.status(409).entity(Map.of("error", "auction has no award yet")).build()
                : Response.status(404).build();
    }

    /** partnerId: whose turn it was; responseCode: "00" bought, else why not; reference: the store's order number. */
    public record PurchaseAnswer(Long partnerId, String responseCode, String reference) {
        boolean valid() {
            return partnerId != null && responseCode != null && responseCode.matches("[0-9]{2}") && (reference == null || reference.matches("[\\x20-\\x7e]{1,64}"));
        }
    }

    /** What a partner who buys in person did: 200 with the award's outcome, or 202 with the next partner. */
    @POST
    @Path("/auctions/{id}/purchases")
    public Response purchase(@PathParam("id") long auctionId, PurchaseAnswer a) {
        if (a == null || !a.valid()) {
            return Response.status(400).entity(Map.of("error", "partnerId, a two-digit responseCode and an optional reference of at most 64 characters")).build();
        }
        if (exchange.result(auctionId) == null) return Response.status(404).build();
        try {
            Exchange.Execution e = exchange.answer(auctionId, a.partnerId(), new Exchange.Answer(a.responseCode(), a.reference()));
            return e != null ? Response.ok(e).build() : Response.status(202).entity(exchange.awaited(auctionId)).build();
        } catch (IllegalStateException e) {
            return Response.status(409).entity(Map.of("error", e.getMessage())).build();
        }
    }

    @GET
    @Path("/auctions/{id}")
    public Response result(@PathParam("id") long auctionId) {
        Exchange.Result r = exchange.result(auctionId);
        if (r != null) return Response.ok(r).build();
        if (exchange.isOpen(auctionId)) return Response.ok(Map.of("auctionId", auctionId, "status", "OPEN")).build();
        return Response.status(404).build();
    }
}
