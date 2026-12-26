package dev.difme.exchange.svc;

import dev.difme.exchange.rails.AgentCredentialPort;
import dev.difme.exchange.rails.EscrowPort;
import dev.difme.exchange.rails.Failover;
import dev.difme.exchange.rails.MerchantCheckoutPort;
import dev.difme.exchange.rails.sim.SimRails;
import dev.difme.exchange.kernel.BidBook;
import dev.difme.exchange.kernel.CommerceSplit;
import dev.difme.exchange.kernel.EvidenceChain;
import dev.difme.exchange.kernel.Reputation;
import dev.difme.exchange.kernel.Risk;
import dev.difme.exchange.kernel.Weights;
import dev.difme.exchange.matching.MatchingEngine;
import dev.difme.exchange.matching.AeronBridge;
import dev.difme.exchange.matching.AeronIntake;
import dev.difme.exchange.matching.Intake;
import dev.difme.exchange.matching.MatchingIntake;
import dev.difme.exchange.matching.ClusterConnection;
import dev.difme.exchange.matching.ClusterEgress;
import dev.difme.exchange.matching.ClusterIntake;
import dev.difme.exchange.matching.Ranking;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.runtime.Startup;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.CompositeAgent;
import org.agrona.concurrent.SystemNanoClock;
import org.agrona.concurrent.ringbuffer.ManyToOneRingBuffer;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Hosts one matching engine per vertical pack. Request threads publish into the pack's off-heap ring (lock-free);
 * the engine agent runs on its own thread with a backoff idle strategy (no pinned busy-spin on small hosts) and hands
 * closed auctions to {@link #onClosed}, which copies the top of the ranking into an immutable result.
 */
@Startup
@ApplicationScoped
public class Exchange {
    public record Ranked(int nodeRef, long askMinor, double score) {}

    /** Commercial terms of the intent, needed to settle the award (all minor units). */
    public record Terms(long listMinor, int discountBps, long feeMinor) {}

    /**
     * The award: the winner's split under the conservation identity (A, Y, F, B, buyer saving; FR-01 v4.1) and the
     * collateral the winner must lock before execution (FR-14, D_req = max(D_min, V·α·γ·φ)). V is A (what the partner
     * pays the merchant); φ comes from the winner's tier, which the exchange derives from its own history (decided
     * 2026-11-20): COLD_START until enough verified deliveries, then ESTABLISHED.
     */
    /** mandateId: the standing/registered mandate that won, if any (null for agent bids; also in records stored before it). */
    public record Award(Ranked winner, CommerceSplit split, long collateralMinor, Risk.Tier tier, Long mandateId) {}

    /** What the exchange (not the bidder) knows about an open auction; the facts bid-time rules are checked against. */
    public record Context(long cardPriceMinor, long yieldRoomMinor, Map<String, Object> facts) {}

    /** closedAtMs: when the auction closed (0 in records stored before it was kept). */
    /** {@code lost}: the engine never had the open (lost in an election, ADR-018); closed here with no award. */
    public record Result(long auctionId, String pack, int ranked, List<Ranked> top, Award award, long closedAtMs, boolean lost) {}

    /**
     * The award carried out over the rails: the buyer's B pre-authorised on the buyer's card and recorded in escrow as
     * pending capture (ADR-018, owner 2026-12-05), the winner and hot backups tried in rank order (silent failover, FR-15
     * slashing). Nothing is paid out yet: the card is captured once the merchant dispute window after delivery has closed,
     * and only then are principal A and fee F released (yield Y after the return window). With nobody able to buy, or the
     * buyer's card declining the hold, the hold is voided and B refunded. compensationMinor is what the buyer is paid out of
     * the slashed deposits then.
     */
    public record Execution(long auctionId, String merchantId, long boughtBy, boolean fulfilled, List<Failover.Attempt> attempts,
                            long slashedMinor, long compensationMinor, EscrowPort.Hold escrow) {}

    /** What a partner who buys in person answered: an ISO 8583 field 39 code ("00" bought) and the store's order number. */
    public record Answer(String responseCode, String reference) {}

    /**
     * An award whose partners buy in person, on their own phone, because the store has no agent protocol and the card's
     * bank wants its cardholder (ADR-042, decision 16, routes 3 and 4). The buyer's money is held; the exchange waits for
     * the answer of one partner at a time, the winner first. Kept after the execution as the record of the answers.
     */
    public record Purchase(long auctionId, String merchantId, long amountMinor, Map<Long, Answer> answers) {
        Purchase with(long partnerId, Answer a) {
            Map<Long, Answer> all = new LinkedHashMap<>(answers);
            all.put(partnerId, a);
            return new Purchase(auctionId, merchantId, amountMinor, Map.copyOf(all));
        }
    }

    /** The partner whose turn it is to buy, and the exact amount to pay at the store. */
    public record PartnerBuys(String status, long auctionId, long partnerId, long amountMinor) {}

    private final Map<Long, Purchase> purchases = new ConcurrentHashMap<>();

    /** Dev and verification clusters run a simulator on every rail (ADR-018); real providers register the same ports. */
    private final SimRails rails = new SimRails();
    /** The buying partners' agents (consumer domain): inside DIFME by default, a partner's own URL once registered. */
    private final dev.difme.exchange.rails.partner.HttpPartnerAgents partnerAgents =
            new dev.difme.exchange.rails.partner.HttpPartnerAgents(new dev.difme.exchange.rails.partner.InDifmePartnerAgents(rails),
                    () -> new dev.difme.exchange.rails.partner.HttpPartnerAgents.OrderSigner() {
                        public PublicKey publicKey() { return operator.publicKey(); }

                        public byte[] sign(byte[] message) throws java.io.IOException {
                            try {
                                return operator.sign(message);
                            } catch (java.io.IOException e) {
                                throw e;
                            } catch (Exception e) {
                                throw new java.io.IOException("the operator key did not sign", e);
                            }
                        }
                    });
    private final AtomicLong stan = new AtomicLong();
    private Map<Long, Execution> executions;

    /**
     * Proof of delivery accepted: the dispute window runs until payoutAtMs (pack dispute_tat_days from delivery), when
     * A and F are paid out of escrow (the buyer's card was captured when the merchant presented the partner's); yield Y
     * is released at yieldReleaseAtMs (pack return window).
     */
    public record Fulfilment(long auctionId, boolean verified, List<String> problems, EscrowPort.Hold escrow, long yieldReleaseAtMs,
                             long payoutAtMs) {}

    /** The pay-out after capture: principal A to the partner and fee F to the exchange, less what came back before it. */
    public record Payout(long auctionId, long capturedMinor, long principalMinor, long feeMinor, long atMs) {}

    private final Map<Long, Payout> payouts = new ConcurrentHashMap<>();
    /** Overrides every pack's dispute window when >= 0 (tests can't wait days). */
    @ConfigProperty(name = "difme.exchange.dispute-tat-override-ms", defaultValue = "-1") long disputeTatOverrideMs;
    /** How long the issuer keeps a pre-authorisation (the simulated scheme: 30 days, card-issuer CARD_PREAUTH_VALIDITY). */
    @ConfigProperty(name = "difme.exchange.card-hold.validity-ms", defaultValue = "2592000000") long cardHoldValidityMs;
    /** A hold is extended this long before it would lapse while the dispute window is still open. */
    @ConfigProperty(name = "difme.exchange.card-hold.extend-margin-ms", defaultValue = "172800000") long cardHoldExtendMarginMs;
    /**
     * How long a Visa issuer keeps the buyer's authorisation (re-authorised before it lapses): India domestic
     * card-absent, 2 days for a PAN, 4 for a token (Visa Core Rules, public edition 24 Oct 2026, Table 5-12).
     */
    @ConfigProperty(name = "difme.exchange.card-hold.visa-validity-ms", defaultValue = "172800000") long cardHoldVisaValidityMs;
    /** How often the escrow pass runs (extend, capture, pay out); 0: only on demand (POST /v1/exchange/escrow/run). */
    @ConfigProperty(name = "difme.exchange.card-hold.tick-ms", defaultValue = "60000") long cardHoldTickMs;

    /** Merchant and carrier signing keys ("merchant:<id>", "carrier:<name>"), registered at /v1/exchange/parties. */
    private final Map<String, PublicKey> partyKeys = new ConcurrentHashMap<>();
    private final Map<String, String> keyPrincipals = new ConcurrentHashMap<>();
    private final Map<String, String> taskPrincipals = new ConcurrentHashMap<>();
    /** FR-16 reputation the exchange has learned per partner ("pack:nodeRef"), from execution and fulfilment outcomes. */
    private final Map<String, Double> reputation = new ConcurrentHashMap<>();
    /** Verified deliveries per partner ("pack:nodeRef"): accepted proofs of delivery, the basis of the tier. */
    private final Map<String, Integer> deliveries = new ConcurrentHashMap<>();
    private Map<Long, Fulfilment> fulfilments;
    /** Overrides every pack's return window when >= 0 (tests can't wait days). */
    @ConfigProperty(name = "difme.exchange.return-window-override-ms", defaultValue = "-1") long returnWindowOverrideMs;

    @ConfigProperty(name = "difme.exchange.packs") List<String> packIds;
    /** The service verticals (FR-02..FR-09) on the request-for-quotes exchange (fulfil/ServiceExchange); empty: none. */
    @ConfigProperty(name = "difme.exchange.service-packs") java.util.Optional<List<String>> servicePackIds;
    private dev.difme.exchange.svc.fulfil.ServiceExchange services;
    /** The buying partners' agents inside DIFME (partner-agent module, ADR-031): OME asks them for credentials. */
    @ConfigProperty(name = "difme.exchange.partner-agent.url") java.util.Optional<String> partnerAgentUrl;
    @ConfigProperty(name = "difme.exchange.max-auctions") int maxAuctions;
    @ConfigProperty(name = "difme.exchange.bids-per-auction") int bidsPerAuction;
    @ConfigProperty(name = "difme.exchange.ring-bytes") int ringBytes;
    @ConfigProperty(name = "difme.exchange.results-kept") int resultsKept;
    /**
     * How opens and bids reach the matching engines: "aeron" (an Aeron stream per pack into an engine in this process;
     * ADR-032), "ring" (in-process), or "cluster" (the clustered engine, ADR-032 step 3: a Raft-replicated log on its
     * own members, this service a client over UDP).
     */
    @ConfigProperty(name = "difme.exchange.transport", defaultValue = "aeron") String transport;
    /** CLOB (ADR-018): resting orders per pack's book, and the highest yield a price may name (bps). */
    @ConfigProperty(name = "difme.exchange.clob.orders", defaultValue = "4096") int clobOrders;
    @ConfigProperty(name = "difme.exchange.clob.max-bps", defaultValue = "10000") int clobMaxBps;
    /** The Aeron channel: IPC to the media driver embedded here; a UDP channel once the engines run elsewhere (cluster). */
    @ConfigProperty(name = "difme.exchange.aeron.channel", defaultValue = "aeron:ipc?term-length=128k") String aeronChannel;
    /** First stream id; pack i uses base + i. */
    @ConfigProperty(name = "difme.exchange.aeron.stream-base", defaultValue = "1001") int aeronStreamBase;
    /** The media driver's directory (shared memory); empty: Aeron's default under /dev/shm, made unique per start. */
    @ConfigProperty(name = "difme.exchange.aeron.dir") java.util.Optional<String> aeronDir;
    /** cluster: the members' ingress endpoints, "0=host:port,1=host:port,2=host:port". */
    @ConfigProperty(name = "difme.exchange.cluster.ingress-endpoints") java.util.Optional<String> clusterIngress;
    /** cluster: this service's egress endpoint as the members reach it (host:port; port 0 picks one). */
    @ConfigProperty(name = "difme.exchange.cluster.egress-endpoint", defaultValue = "localhost:0") String clusterEgress;
    /** cluster: an auction still open this long after its close time was lost by the engine (ADR-018, {@link LostOpens}). */
    @ConfigProperty(name = "difme.exchange.cluster.lost-after-ms", defaultValue = "60000") long clusterLostAfterMs;
    /** Overrides every pack's auction window when > 0 (tests: HTTP round trips on a cold JVM exceed the window). */
    @ConfigProperty(name = "difme.exchange.window-override-ms", defaultValue = "0") long windowOverrideMs;
    /** ADR-036 TaskSpec market: how long sealed commitments are taken after a task opens. */
    @ConfigProperty(name = "difme.tasks.bid-window-ms", defaultValue = "60000") long taskBidWindowMs;
    /** How often expired tasks are refunded (0: only on POST /v1/tasks/{id}/refund). Expiry is never hookable. */
    @ConfigProperty(name = "difme.tasks.expiry-tick-ms", defaultValue = "10000") long taskExpiryTickMs;
    /** The compliance hook's deny list (SPIFFE IDs): it vetoes their submissions and settlements, never expiry or slashing. */
    @ConfigProperty(name = "difme.tasks.denied-providers") java.util.Optional<List<String>> taskDeniedProviders;
    /** The reputation hook vetoes a provider below this reputation (0..100). */
    @ConfigProperty(name = "difme.tasks.min-reputation", defaultValue = "50") double taskMinReputation;
    private dev.difme.exchange.svc.task.TaskMarket tasks;
    /** V_ref of the reputation EWMA (minor units): a task worth this moves a score by α·ln 2. */
    @ConfigProperty(name = "difme.tasks.reputation-reference-minor", defaultValue = "100000") long taskReputationReference;
    /** Kafka for tasks.events.v1; absent → events are kept in the outbox and sent once a broker is configured. */
    @ConfigProperty(name = "difme.tasks.events.bootstrap") java.util.Optional<String> taskEventsBootstrap;
    @ConfigProperty(name = "difme.tasks.events.topic", defaultValue = "tasks.events.v1") String taskEventsTopic;
    /** Tazama TMS for agent integrity (ADR-037 §1, rule D04): each award is sent as a pain.013; absent → not sent. */
    @ConfigProperty(name = "difme.tasks.integrity.tms-url") java.util.Optional<String> taskIntegrityTms;
    /** The market's own SPIFFE trust domain: shared by every operator, so it links no buyer to a provider. */
    @ConfigProperty(name = "difme.tasks.integrity.market-domain", defaultValue = "difme.local") String taskIntegrityDomain;
    /** The verifier node (ADR-037): off, receipts are refused and nothing is sent to a node. */
    @ConfigProperty(name = "difme.tasks.verifier.enabled", defaultValue = "false") boolean taskVerifierEnabled;
    /** The node's security module, which publishes the receipt and EAT certificates the appraisal pins. */
    @ConfigProperty(name = "difme.tasks.verifier.security-module", defaultValue = "http://hsm-verifier.verifier.svc:8700") String taskVerifierModule;
    @ConfigProperty(name = "difme.tasks.verifier.receipt-key", defaultValue = "verifier-receipt") String taskVerifierReceiptKey;
    @ConfigProperty(name = "difme.tasks.verifier.eat-key", defaultValue = "verifier-eat") String taskVerifierEatKey;
    /** Tier 2: the node's RSA encryption key buyers wrap their holdout keys to, published at GET /v1/tasks/holdout-key. */
    @ConfigProperty(name = "difme.tasks.verifier.holdout-key", defaultValue = "verifier-holdout") String taskVerifierHoldoutKey;
    /** Reference kernel digests (sha256:<hex>); unset takes any kernel the TaskSpec pins. */
    @ConfigProperty(name = "difme.tasks.verifier.kernels") java.util.Optional<List<String>> taskVerifierKernels;
    /** Reference image digest of the node, matched against the EAT's image claim; unset does not pin one. */
    @ConfigProperty(name = "difme.tasks.verifier.image") java.util.Optional<String> taskVerifierImage;
    @io.quarkus.grpc.GrpcClient("verifier") dev.difme.grpc.verifier.v1.VerifierServiceGrpc.VerifierServiceBlockingStub verifierStub;
    private dev.difme.exchange.svc.task.Registries registries;
    private volatile dev.difme.exchange.svc.task.VerifierDispatch verifierDispatch;
    private volatile dev.difme.exchange.svc.task.HoldoutKey holdoutKey;
    private volatile dev.difme.exchange.svc.task.VerifierKernels verifierKernels;
    private dev.difme.exchange.svc.task.TaskEvents taskEvents;
    @Inject MeterRegistry metrics;
    @Inject dev.difme.exchange.svc.fix.FixCredentials fixCredentials;

    private final Map<String, VerticalPack> packs = new ConcurrentHashMap<>();
    private final Map<String, Intake> intakes = new ConcurrentHashMap<>();
    private io.aeron.driver.MediaDriver aeronDriver;
    private io.aeron.Aeron aeron;
    private ClusterConnection cluster;
    private LostOpens lostOpens;   // cluster transport only
    private final Map<Integer, String> packByIndex = new ConcurrentHashMap<>();
    private final List<AgentRunner> runners = new ArrayList<>();
    private final Map<Long, String> openAuctions = new ConcurrentHashMap<>();
    private final Map<Long, Terms> terms = new ConcurrentHashMap<>();
    private final Map<Long, Context> contexts = new ConcurrentHashMap<>();
    private Map<Long, EvidenceChain> chains;

    // Evidence signing (B-chain per auction, ADR-020), decided 2026-11-20: the operator key lives in OpenBao transit
    // (non-exportable) and the witness is an independent notary service. Dev and tests: generated in-process keys.
    // Public keys are published at GET /v1/exchange/keys.
    private static final org.jboss.logging.Logger LOG = org.jboss.logging.Logger.getLogger(Exchange.class);
    static final String OPERATOR = "exchange-svc", WITNESS = "exchange-witness";
    @ConfigProperty(name = "difme.evidence.operator", defaultValue = "local") String operatorMode;
    @ConfigProperty(name = "difme.evidence.openbao-addr", defaultValue = "http://openbao.security:8200") String openbaoAddr;
    /** A static token file (tests, break-glass); when it doesn't exist the exchange logs in with Kubernetes auth. */
    @ConfigProperty(name = "difme.evidence.openbao-token-file", defaultValue = "/var/run/secrets/openbao/token") String openbaoTokenFile;
    @ConfigProperty(name = "difme.evidence.openbao-role", defaultValue = "exchange-evidence") String openbaoRole;
    @ConfigProperty(name = "difme.evidence.openbao-jwt-file", defaultValue = "/var/run/secrets/openbao-sa/token") String openbaoJwtFile;
    @ConfigProperty(name = "difme.evidence.transit-mount", defaultValue = "transit") String transitMount;
    @ConfigProperty(name = "difme.evidence.transit-key", defaultValue = "evidence-operator") String transitKey;
    @ConfigProperty(name = "difme.evidence.notary-url") java.util.Optional<String> notaryUrl;
    private EvidenceSigners.Published operator, witness;
    /** Remote signers take milliseconds, so seals are made off the matching thread; local keys seal inline. */
    private boolean sealAsync;
    private final java.util.concurrent.ExecutorService sealer = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
    private final Map<Long, java.util.concurrent.Future<?>> pendingSeals = new ConcurrentHashMap<>();
    // Ids stay below 2^53 so JSON clients (JavaScript, the PWAs) read them exactly; millis x 1000 also keeps them
    // increasing across restarts. (millis << 16 exceeded 2^53 and the bids went to a rounded id; found by the test.)
    private final AtomicLong ids = new AtomicLong(System.currentTimeMillis() * 1000L);
    private Map<Long, Result> results;

    // Durable state (StateStore): off unless a JDBC URL is configured (tests and local runs keep everything in memory).
    @ConfigProperty(name = "difme.exchange.store.url") java.util.Optional<String> storeUrl;
    @ConfigProperty(name = "difme.exchange.store.user", defaultValue = "difme") String storeUser;
    @ConfigProperty(name = "difme.exchange.store.password") java.util.Optional<String> storePassword;   // dev YugabyteDB: none
    @ConfigProperty(name = "difme.exchange.store.flush-ms", defaultValue = "50") long storeFlushMs;
    // ADR-033: the trade journal (awards and fills, journal-first in an Aeron Archive recording) and its projector
    @ConfigProperty(name = "difme.exchange.journal.dir") java.util.Optional<String> journalDir;
    @ConfigProperty(name = "difme.exchange.journal.keep-mb", defaultValue = "256") long journalKeepMb;
    @ConfigProperty(name = "difme.exchange.journal.prune-minutes", defaultValue = "10") long journalPruneMinutes;
    /** Report day partitions kept (exchange_report_trade); 0 keeps every day (the default: regulators decide). */
    @ConfigProperty(name = "difme.exchange.report.keep-days", defaultValue = "0") int reportKeepDays;
    private dev.difme.exchange.matching.TradeJournal journal;
    private dev.difme.exchange.matching.TradeProjector tradeProjector;
    /** How long a start waits for the journal's projection before restoring state from it. */
    @ConfigProperty(name = "difme.exchange.state.catch-up-ms", defaultValue = "120000") long stateCatchUpMs;
    /** (kind, auction) -> the record last journaled, so a re-save of an unchanged record is not journaled again. */
    private final Map<String, Object> journaled = Collections.synchronizedMap(new LinkedHashMap<>(1024, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Object> e) {
            return size() > 50_000;
        }
    });

    // Real rails (owner 2026-11-21): card payments and escrow bookings through the payment hub. Off (simulator) unless
    // a hub URL is set. Partner cards: "partnerNode:PAN:MMYY", comma-separated (test cards on the scheme simulator).
    @ConfigProperty(name = "difme.exchange.hub.partner-cards") java.util.Optional<List<String>> hubPartnerCards;
    /** Parties with a settlement account on the core banking system, "identity=account": the bank for its customers' tasks. */
    @ConfigProperty(name = "difme.exchange.hub.party-accounts") java.util.Optional<List<String>> hubPartyAccounts;
    // ADR-042: the payment aggregator that keeps the escrow's money, a simulator until one is contracted; none when unset
    @ConfigProperty(name = "difme.exchange.aggregator.url") java.util.Optional<String> aggregatorUrl;
    @ConfigProperty(name = "difme.exchange.aggregator.reconcile-seconds", defaultValue = "300") long aggregatorReconcileSeconds;
    private volatile AggregatorEscrow aggregator;
    // D3: escrow movements through Mifos PH-EE (PhEePaymentHub) instead of the hub when the channel URL is set; card
    // payments stay on the hub. Channel calls carry a Keycloak token (client difme-exchange); status from Fluxnova history.
    @ConfigProperty(name = "difme.exchange.phee.channel-url") java.util.Optional<String> pheeChannelUrl;
    @ConfigProperty(name = "difme.exchange.phee.token-url") java.util.Optional<String> pheeTokenUrl;
    @ConfigProperty(name = "difme.exchange.phee.client-id") java.util.Optional<String> pheeClientId;
    @ConfigProperty(name = "difme.exchange.phee.client-secret") java.util.Optional<String> pheeClientSecret;
    @ConfigProperty(name = "difme.exchange.phee.fluxnova-url") java.util.Optional<String> pheeFluxnovaUrl;
    @ConfigProperty(name = "difme.exchange.phee.fluxnova-basic") java.util.Optional<String> pheeFluxnovaBasic;   // user:password
    @ConfigProperty(name = "difme.exchange.phee.settlement-account", defaultValue = "card-settlement") String pheeSettlementAccount;
    /** Dev only: keep the in-process evidence keys here so chains sealed before a restart still verify after it. */
    @ConfigProperty(name = "difme.evidence.local-keys-dir") java.util.Optional<String> localKeysDir;
    private StateStore store = StateStore.none();

    record MandateRecord(long id, String pack, ExchangeResource.Mandate terms, long registeredAtMillis, long budgetLeftMinor,
                         int nodeRef, int awards, long yieldEarnedMinor, MandateStatus status, Map<String, Long> yieldByDay) {}
    record ChainRecord(long auctionId, String id, EvidenceChain.Kind kind, List<EvidenceChain.Artifact> artifacts, EvidenceChain.Seal seal) {}
    record KeyRecord(String name, String x509) {}

    /** A partner's own agent; url null: the agents inside DIFME again. */
    record PartnerAgentRecord(long partnerId, String url, String x509, long atMs) {}

    private final Map<Long, PartnerAgentRecord> ownAgents = new ConcurrentHashMap<>();

    /** A buyer's intent resting in a book, with what its award needs; order only, once it is over. */
    record BookIntent(ClobDesk.Order order, Terms terms, Context context, ChainRecord chain) {}

    /** A principal's key registered by a delegating buyer: {@code <buyer>#<thumbprint>}, the principal's opaque ref. */
    record PrincipalKeyRecord(String name, String x509, String principal) {}

    /** The principal a task was opened for (its TaskSpec signed by that principal's key). */
    record TaskPrincipalRecord(String taskId, String principal) {}
    record SettingsRecord(String pack, Settings settings, int version, List<SettingsChange> log) {}

    /**
     * The settings the exchange applies per vertical, editable by the operator at runtime (Auction config). Defaults
     * come from the pack's vertical.yaml (and the eligibility table's former literal 850).
     */
    public record Settings(double priceWeight, double reputationWeight, double latencyWeight, int windowMs, int latencyMaxMs,
                           int backups, int minRiskScore, int slashIso51Bps, int slashOtherBps, int mandateDepositBps,
                           int returnWindowDays) {
        /** Problems in plain words; empty means valid. */
        public List<String> problems() {
            List<String> p = new ArrayList<>();
            for (double w : new double[] {priceWeight, reputationWeight, latencyWeight}) if (!Weights.inRange(w)) { p.add("Each weight must be between 0 and 1."); break; }
            if (!Weights.sumToOne(priceWeight, reputationWeight, latencyWeight)) p.add("The three weights must add up to 1.");
            if (windowMs < 100 || windowMs > 1000) p.add("The batch window must be 100–1000 ms.");
            if (latencyMaxMs < 1 || latencyMaxMs > 1000) p.add("The latency cap must be 1–1000 ms.");
            if (backups < 0 || backups > 5) p.add("Hot backups must be 0–5.");
            if (minRiskScore < 0 || minRiskScore > 1000) p.add("The minimum risk score must be 0–1000.");
            if (slashIso51Bps < 0 || slashIso51Bps > 2000 || slashOtherBps < 0 || slashOtherBps > 2000) p.add("Slashing rates must be 0–20 % (0–2000 bps).");
            if (mandateDepositBps < 0 || mandateDepositBps > 5000) p.add("The deposit rate must be 0–50 % (0–5000 bps).");
            if (returnWindowDays < 0 || returnWindowDays > 60) p.add("The return window must be 0–60 days.");
            return p;
        }
    }

    public record SettingsChange(long atMs, String by, String field, String from, String to, int version) {}

    private record PackSettings(Settings settings, int version, List<SettingsChange> log) {}
    private final Map<String, PackSettings> settings = new ConcurrentHashMap<>();
    private final Map<String, MatchingEngine> engines = new ConcurrentHashMap<>();

    static Settings defaultsOf(VerticalPack p) {
        return new Settings(p.weights().price(), p.weights().reputation(), p.weights().latency(), (int) (p.windowNanos() / 1_000_000L),
                (int) Math.max(1, p.latencyMaxMicros() / 1000), p.backups(), 850, p.slashing().fundsBps(), p.slashing().otherDeclineBps(),
                p.collateral().mandateDepositBps(), p.returnWindowDays());
    }

    public Settings settings(String pack) {
        PackSettings s = settings.get(pack);
        return s != null ? s.settings() : defaultsOf(packs.get(pack));
    }

    public int settingsVersion(String pack) {
        PackSettings s = settings.get(pack);
        return s == null ? 0 : s.version();
    }

    public List<SettingsChange> settingsLog(String pack) {
        PackSettings s = settings.get(pack);
        return s == null ? List.of() : s.log();
    }

    /** Applies new settings (validated by the caller): engine retuned now, the rest read per request. Returns changes. */
    public synchronized List<SettingsChange> applySettings(String pack, Settings next, String by) {
        Settings cur = settings(pack);
        int version = settingsVersion(pack) + 1;
        List<SettingsChange> changes = new ArrayList<>();
        var a = cur.getClass().getRecordComponents();
        for (var c : a) {
            try {
                Object from = c.getAccessor().invoke(cur), to = c.getAccessor().invoke(next);
                if (!from.equals(to)) changes.add(new SettingsChange(System.currentTimeMillis(), by, c.getName(), String.valueOf(from), String.valueOf(to), version));
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
        if (changes.isEmpty()) return changes;
        List<SettingsChange> log = new ArrayList<>(settingsLog(pack));
        log.addAll(changes);
        if (log.size() > 500) log = new ArrayList<>(log.subList(log.size() - 500, log.size()));
        settings.put(pack, new PackSettings(next, version, List.copyOf(log)));
        retune(pack, next);
        SettingsRecord rec = new SettingsRecord(pack, next, version, List.copyOf(log));
        store.put("settings", pack, rec);
        publishState(STATE_SETTINGS, pack, rec);
        return changes;
    }

    private void retune(String pack, Settings s) {
        var w = new dev.difme.exchange.kernel.Weights(s.priceWeight(), s.reputationWeight(), s.latencyWeight());
        MatchingEngine e = engines.get(pack);
        if (e != null) e.retune(w, s.latencyMaxMs() * 1000L);
        if (intakes.get(pack) instanceof ClusterIntake ci) {
            // through the log, so every member applies it at the same position; an election can refuse it for a moment
            long until = System.nanoTime() + 5_000_000_000L;
            while (!ci.retune(w, s.latencyMaxMs() * 1000L)) {
                if (System.nanoTime() > until) throw new IllegalStateException("the matching cluster refused the retune of " + pack);
                Thread.onSpinWait();
            }
        }
    }
    record AttributesRecord(String pack, List<dev.difme.exchange.rules.CustomRules.Attribute> attributes) {}
    record ScoreRecord(String key, double value) {}
    record CountRecord(String key, int count) {}

    @PostConstruct
    void start() {
        rails.cardHolds.validity(cardHoldValidityMs);
        rails.cardHolds.reauthValidity(cardHoldVisaValidityMs);
        if (cardHoldTickMs > 0) {
            var ticker = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                    t -> Thread.ofPlatform().daemon().name("escrow-card-holds").unstarted(t));
            ticker.scheduleWithFixedDelay(() -> {
                try {
                    escrowPass(System.currentTimeMillis());
                } catch (RuntimeException e) {
                    LOG.warnf("escrow pass: %s", e.toString());
                }
            }, cardHoldTickMs, cardHoldTickMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            beforeStop(ticker::shutdownNow);
        }
        try {
            operator = "transit".equals(operatorMode)
                    ? EvidenceSigners.transit(OPERATOR, openbaoAddr, java.nio.file.Files.exists(java.nio.file.Path.of(openbaoTokenFile))
                            ? () -> java.nio.file.Files.readString(java.nio.file.Path.of(openbaoTokenFile)).strip()
                            : EvidenceSigners.kubernetesLogin(openbaoAddr, "kubernetes", openbaoRole, java.nio.file.Path.of(openbaoJwtFile)),
                            transitMount, transitKey)
                    : localSigner(OPERATOR);
            witness = notaryUrl.filter(u -> !u.isBlank()).isPresent()
                    ? EvidenceSigners.notary(notaryUrl.get()) : localSigner(WITNESS);
        } catch (IOException | GeneralSecurityException e) {
            // Fail the start: sealing evidence with a stand-in key would make chains that verify against the wrong party.
            throw new IllegalStateException("evidence signers unavailable (" + operatorMode + ", notary "
                    + notaryUrl.orElse("local") + "): " + e.getMessage(), e);
        }
        if (operator.name().equals(witness.name())) throw new IllegalStateException("the witness must not be the operator");
        sealAsync = "transit".equals(operatorMode) || notaryUrl.filter(u -> !u.isBlank()).isPresent();
        int keep = resultsKept;
        results = Collections.synchronizedMap(new LinkedHashMap<>(1024, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, Result> e) {
                return size() > keep;
            }
        });
        chains = Collections.synchronizedMap(new LinkedHashMap<>(1024, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, EvidenceChain> e) {
                return size() > keep;
            }
        });
        executions = Collections.synchronizedMap(new LinkedHashMap<>(1024, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, Execution> e) {
                return size() > keep;
            }
        });
        fulfilments = Collections.synchronizedMap(new LinkedHashMap<>(1024, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, Fulfilment> e) {
                return size() > keep;
            }
        });
        returns = Collections.synchronizedMap(new LinkedHashMap<>(1024, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, Return> e) {
                return size() > keep;
            }
        });
        returnRequests = Collections.synchronizedMap(new LinkedHashMap<>(1024, 0.75f, false) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, ReturnRequest> e) {
                return size() > keep;
            }
        });
        journalDir.filter(d -> !d.isBlank()).ifPresent(this::startJournal);
        if (storeUrl.filter(u -> !u.isBlank()).isPresent()) {
            try {
                if (journal != null && tradeProjector != null) {
                    // ADR-033: journal-first, no write-behind. The state is restored from the journal's projection
                    // once it holds every record the journal has (a crash between the two loses nothing).
                    store = StateStore.journalFirst(journal, storeUrl.get(), storeUser, storePassword.orElse(""));
                    int moved = store.migrateLegacy();
                    if (moved > 0) LOG.infof("exchange state: %d records moved from exchange.state into the journal", moved);
                    if (!tradeProjector.awaitCaughtUp(stateCatchUpMs)) {
                        throw new IllegalStateException("the trade journal's projection did not catch up in " + stateCatchUpMs + " ms");
                    }
                } else {
                    store = new StateStore(storeUrl.get(), storeUser, storePassword.orElse(""), storeFlushMs);
                }
            } catch (java.sql.SQLException e) {
                throw new IllegalStateException("exchange state store unavailable: " + e.getMessage(), e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while the journal caught up", e);
            }
            restore();
            List<dev.difme.exchange.svc.fix.FixCredentials.Stored> fixKept = new ArrayList<>();
            try {
                for (var n : store.load("fix-credential")) fixKept.add(StateStore.JSON.treeToValue(n, dev.difme.exchange.svc.fix.FixCredentials.Stored.class));
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException("cannot read stored FIX credentials: " + e.getMessage(), e);
            }
            StateStore kept = store;
            fixCredentials.attach(fixKept, (partner, s) -> kept.put("fix-credential", partner, s));
            metrics.gauge("difme_exchange_state_pending", store, StateStore::pending);
        }
        List<VerticalPack> servicePacks = new ArrayList<>();
        for (String id : servicePackIds.orElse(List.of())) {
            try {
                VerticalPack sp = VerticalPack.fromClasspath(id, Thread.currentThread().getContextClassLoader());
                rails.registry.requireAll(id, sp.rails());
                servicePacks.add(sp);
            } catch (IOException e) {
                throw new UncheckedIOException("cannot load vertical pack " + id, e);
            }
        }
        services = new dev.difme.exchange.svc.fulfil.ServiceExchange(servicePacks, rails.escrow, rails.providers, partyKeys::get,
                System::currentTimeMillis, windowOverrideMs);
        if (store.enabled()) restoreServices();
        startTasks();
        clob = new ClobDesk(new ClobDesk.Fills() {
            public void filled(String pack, long intentId, long offerId, int partnerNode, Long mandateId, int priceBps, long amountMinor) {
                onBookFill(pack, intentId, offerId, partnerNode, mandateId, priceBps, amountMinor);
            }
            public void unfilled(String pack, long intentId, String reason) {
                onBookUnfilled(pack, intentId, reason);
            }
        }, clobOrders, clobMaxBps, clusterLostAfterMs, System::currentTimeMillis);
        if (store.enabled()) {
            try {
                long maxOrder = 0;
                for (var n : store.load("cloborder")) {
                    ClobDesk.Order o = StateStore.JSON.treeToValue(n, ClobDesk.Order.class);
                    clob.restore(o);
                    maxOrder = Math.max(maxOrder, o.orderId());
                }
                for (var n : store.load("bookintent")) {
                    BookIntent b = StateStore.JSON.treeToValue(n, BookIntent.class);
                    long id = b.order().orderId();
                    maxOrder = Math.max(maxOrder, id);
                    if (b.chain() == null || results.containsKey(id)) continue;      // over, or awarded just before the stop
                    terms.put(id, b.terms());
                    contexts.put(id, b.context());
                    chains.put(id, EvidenceChain.restore(b.chain().id(), b.chain().kind(), b.chain().artifacts(), b.chain().seal()));
                    openAuctions.put(id, b.order().pack());
                    clob.restore(b.order());
                }
                ids.accumulateAndGet(maxOrder, Math::max);      // order ids share the auction id counter
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException("stored CLOB orders are unreadable: " + e.getMessage(), e);
            }
            clob.journal(o -> {
                long id = o.orderId();
                if ("OFFER".equals(o.side())) {
                    store.put("cloborder", id, o);
                    return;
                }
                Terms t = terms.get(id);
                Context c = contexts.get(id);
                EvidenceChain e = chains.get(id);
                boolean open = t != null && c != null && e != null && ("PENDING".equals(o.state()) || "RESTING".equals(o.state()));
                store.put("bookintent", id, open ? new BookIntent(o, t, c, new ChainRecord(id, e.id(), e.kind(), e.artifacts(), e.seal())) : new BookIntent(o, null, null, null));
            });
        }
        for (String id : packIds) {
            VerticalPack pack;
            try {
                pack = VerticalPack.fromClasspath(id, Thread.currentThread().getContextClassLoader());
            } catch (IOException e) {
                throw new UncheckedIOException("cannot load vertical pack " + id, e);
            }
            rails.registry.requireAll(id, pack.rails());   // a pack can't go live with a rail nobody implements
            if ("cluster".equals(transport)) {
                int index = packByIndex.size();
                packByIndex.put(index, id);
                packs.put(id, pack);
                ClusterIntake ci = new ClusterIntake(cluster(), index);
                intakes.put(id, ci);
                clob.clustered(id, ci);
                retune(id, settings.containsKey(id) ? settings.get(id).settings() : settings(id));
                continue;
            }
            ManyToOneRingBuffer ring = MatchingIntake.newRing(ringBytes);
            MatchingEngine engine = new MatchingEngine(pack.weights(), pack.latencyMaxMicros(), maxAuctions,
                    bidsPerAuction, ring, new MatchingEngine.ResultSink() {
                        final Ranking.OfBook view = new Ranking.OfBook();   // engine thread only
                        public void onClosed(long auction, BidBook book, int ranked) {
                            Exchange.this.onClosed(id, settings(id).backups(), auction, view.wrap(book, ranked));
                        }
                    },
                    new SystemNanoClock(), 4096);
            org.agrona.concurrent.Agent agent = engine;
            Intake intake = new MatchingIntake(ring);
            if ("aeron".equals(transport)) {
                // ADR-032: opens and bids travel on an Aeron stream (one per pack); the bridge runs on the engine's
                // thread and moves them onto its ring, so the engine keeps a single writer.
                int stream = aeronStreamBase + engines.size();
                var sub = aeron().addSubscription(aeronChannel, stream);
                AeronIntake ai = new AeronIntake(aeron().addPublication(aeronChannel, stream));
                AeronBridge bridge = new AeronBridge(sub, ring, 256);
                agent = new CompositeAgent(bridge, engine);
                intake = ai;
                long until = System.nanoTime() + 10_000_000_000L;
                while (!ai.connected()) {
                    if (System.nanoTime() > until) throw new IllegalStateException("Aeron stream " + stream + " for " + id + " never connected");
                    Thread.onSpinWait();
                }
                metrics.gauge("difme_exchange_aeron_malformed", java.util.List.of(io.micrometer.core.instrument.Tag.of("pack", id)), bridge, AeronBridge::malformed);
            } else if (!"ring".equals(transport)) {
                throw new IllegalStateException("difme.exchange.transport must be aeron, ring or cluster, not " + transport);
            }
            AgentRunner runner = new AgentRunner(new BackoffIdleStrategy(100, 10, 1_000, 1_000_000),
                    e -> metrics.counter("difme_exchange_engine_errors_total", "pack", id).increment(), null, agent);
            AgentRunner.startOnThread(runner);
            runners.add(runner);
            packs.put(id, pack);
            engines.put(id, engine);
            clob.inProcess(id);
            if (settings.containsKey(id)) retune(id, settings.get(id).settings());   // restored operator settings
            intakes.put(id, intake);
        }
        // ADR-033 L2: once every pack is known, ask the cluster for the mandates and settings in its log (newest each;
        // the closes it resends with them are for auctions this process does not have, and are dropped)
        if (clusterEgressAgent != null) clusterEgressAgent.requestCatchUp(0);
        connectAggregator();
        connectRails();   // after restore(): restored holds were booked when they were made, not again now
        clob.reopen();
    }

    /**
     * The Aeron client, with a media driver embedded in this process (shared threading, small IPC terms: a 4-core host
     * and a 256 MiB pod). Started on first use.
     */
    /**
     * Cluster ingress / egress: 1 MiB terms (3 MiB of log buffer each way). Aeron's default network term is 16 MiB, so
     * the two buffers alone took 96 MiB of a pod's 64 MiB /dev/shm and the driver died with SIGBUS on restart
     * (cluster-verify 2026-12-05). Closes and bids are a few hundred bytes.
     */
    static final String CLUSTER_CHANNEL = "aeron:udp?term-length=1m";

    private io.aeron.Aeron aeron() {
        if (aeron == null) {
            var ctx = new io.aeron.driver.MediaDriver.Context()
                    .threadingMode(io.aeron.driver.ThreadingMode.SHARED)
                    .sharedIdleStrategy(new BackoffIdleStrategy(100, 10, 1_000, 1_000_000))
                    .ipcTermBufferLength(128 * 1024)
                    .dirDeleteOnStart(true).dirDeleteOnShutdown(true);
            if (aeronDir.filter(d -> !d.isBlank()).isPresent()) {
                aeronDriver = io.aeron.driver.MediaDriver.launch(ctx.aeronDirectoryName(aeronDir.get()));
            } else {
                aeronDriver = io.aeron.driver.MediaDriver.launchEmbedded(ctx);
            }
            aeron = io.aeron.Aeron.connect(new io.aeron.Aeron.Context().aeronDirectoryName(aeronDriver.aeronDirectoryName()));
            LOG.infof("matching transport: Aeron %s, media driver at %s", aeronChannel, aeronDriver.aeronDirectoryName());
        }
        return aeron;
    }

    /**
     * cluster: the client of the clustered engine (ADR-032 step 3), with a shared ingress so every request thread claims
     * its own space, and an agent that polls the egress (closes), keeps the session alive and, when the session is gone
     * (every member restarted, or a timeout), opens a new one and asks for the closes it missed (ADR-018).
     */
    private ClusterConnection cluster() {
        if (cluster == null) {
            String endpoints = clusterIngress.filter(e -> !e.isBlank())
                    .orElseThrow(() -> new IllegalStateException("difme.exchange.cluster.ingress-endpoints is required for the cluster transport"));
            // a close can arrive twice (CatchUp after a gap or a new leader, ADR-033 L2), and every client gets every
            // close: apply it only for an auction this instance still has open
            ClusterEgress egress = new ClusterEgress(new ClusterEgress.Sink() {
                public void onClosed(int index, long auction, Ranking ranking) {
                    String pack = packByIndex.get(index);
                    if (pack != null && openAuctions.containsKey(auction)) Exchange.this.onClosed(pack, settings(pack).backups(), auction, ranking);
                }
                public void onState(int kind, String key, String body) {
                    Exchange.this.onState(kind, key, body);
                }
                public void onBookEvent(int index, long seq, long at, int kind, long orderId, int side, int owner, long counterOrderId,
                                        int counterOwner, int priceBps, long quantityMinor, long remainingMinor, int reason) {
                    String pack = packByIndex.get(index);
                    if (pack != null) clob.onBookEvent(pack, kind, orderId, side, owner, counterOrderId, counterOwner, priceBps,
                            quantityMinor, remainingMinor, reason);
                }
            }, new org.agrona.concurrent.SystemEpochClock());
            metrics.gauge("difme_exchange_engine_close_gaps", egress, ClusterEgress::gaps);
            metrics.gauge("difme_exchange_engine_catchups", egress, ClusterEgress::catchUps);
            metrics.gauge("difme_exchange_engine_close_seq", egress, ClusterEgress::lastSeq);
            String aeronDir = aeron().context().aeronDirectoryName();
            cluster = ClusterConnection.reconnecting(() -> new io.aeron.cluster.client.AeronCluster.Context()
                    .aeronDirectoryName(aeronDir).egressListener(egress).isIngressExclusive(false)
                    .ingressChannel(CLUSTER_CHANNEL).ingressEndpoints(endpoints).egressChannel(CLUSTER_CHANNEL + "|endpoint=" + clusterEgress),
                    new org.agrona.concurrent.SystemEpochClock(), m -> LOG.info(m));
            egress.attach(cluster);
            metrics.gauge("difme_exchange_engine_sessions", cluster, ClusterConnection::sessions);
            metrics.gauge("difme_exchange_engine_connect_failures", cluster, ClusterConnection::failures);
            clusterEgressAgent = egress;
            metrics.gauge("difme_exchange_state_published", statePublished, AtomicLong::get);
            metrics.gauge("difme_exchange_state_applied", stateApplied, AtomicLong::get);
            metrics.gauge("difme_exchange_state_refused", stateRefused, AtomicLong::get);
            LostOpens lost = new LostOpens(clusterLostAfterMs);
            lostOpens = lost;
            metrics.gauge("difme_exchange_engine_awaiting_close", lost, LostOpens::tracked);
            org.agrona.concurrent.Agent closes = new org.agrona.concurrent.Agent() {
                private long nextSweep;

                @Override
                public int doWork() {
                    int work = egress.doWork();
                    long now = System.currentTimeMillis();
                    if (now >= nextSweep) {
                        nextSweep = now + 1_000;
                        closeLost(now);
                        int orders = clob.endLost(now);
                        if (orders > 0) {
                            LOG.warnf("%d book orders lost by the matching cluster (no answer in %d ms): ended", orders, clusterLostAfterMs);
                            metrics.counter("difme_exchange_book_orders_lost_total").increment(orders);
                        }
                    }
                    return work;
                }

                @Override
                public String roleName() {
                    return egress.roleName();
                }
            };
            AgentRunner runner = new AgentRunner(new BackoffIdleStrategy(100, 10, 1_000, 1_000_000),
                    e -> metrics.counter("difme_exchange_engine_errors_total", "pack", "cluster").increment(), null, closes);
            AgentRunner.startOnThread(runner);
            runners.add(runner);
            // the packs go live only with a session (as a blocking connect did); a pod with none restarts and retries
            long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
            while (cluster.current() == null) {
                if (System.nanoTime() > until) throw new IllegalStateException("no matching cluster leader answered at " + endpoints + " within 30 s");
                java.util.concurrent.locks.LockSupport.parkNanos(10_000_000L);
            }
            LOG.infof("matching transport: Aeron Cluster at %s", endpoints);
        }
        return cluster;
    }

    /** Rebuilds the durable state at start (before the matching engines run). */
    private void restore() {
        var json = StateStore.JSON;
        try {
            for (var n : store.load("partykey")) {
                KeyRecord k = json.treeToValue(n, KeyRecord.class);
                partyKeys.put(k.name(), java.security.KeyFactory.getInstance("Ed25519")
                        .generatePublic(new java.security.spec.X509EncodedKeySpec(java.util.Base64.getDecoder().decode(k.x509()))));
            }
            for (var n : store.load("partneragent")) applyPartnerAgent(json.treeToValue(n, PartnerAgentRecord.class));
            for (var n : store.load("principalkey")) {
                PrincipalKeyRecord k = json.treeToValue(n, PrincipalKeyRecord.class);
                partyKeys.put(k.name(), java.security.KeyFactory.getInstance("EC")
                        .generatePublic(new java.security.spec.X509EncodedKeySpec(java.util.Base64.getDecoder().decode(k.x509()))));
                keyPrincipals.put(k.name(), k.principal());
            }
            for (var n : store.load("taskprincipal")) {
                TaskPrincipalRecord t = json.treeToValue(n, TaskPrincipalRecord.class);
                taskPrincipals.put(t.taskId(), t.principal());
            }
            for (var n : store.load("settings")) {
                SettingsRecord r = json.treeToValue(n, SettingsRecord.class);
                settings.put(r.pack(), new PackSettings(r.settings(), r.version(), r.log() == null ? List.of() : r.log()));
            }
            for (var n : store.load("attributes")) { AttributesRecord a = json.treeToValue(n, AttributesRecord.class); attributeCatalogs.put(a.pack(), a.attributes()); }
            for (var n : store.load("reputation")) { ScoreRecord r = json.treeToValue(n, ScoreRecord.class); reputation.put(r.key(), r.value()); }
            for (var n : store.load("deliveries")) { CountRecord c = json.treeToValue(n, CountRecord.class); deliveries.put(c.key(), c.count()); }
            long maxMandate = 0, maxAuction = 0;
            for (var n : store.load("mandate")) {
                MandateRecord m = json.treeToValue(n, MandateRecord.class);
                applyMandate(m);
                maxMandate = Math.max(maxMandate, m.id());
            }
            mandateIds.accumulateAndGet(maxMandate, Math::max);
            for (var n : store.load("result")) { Result r = json.treeToValue(n, Result.class); results.put(r.auctionId(), r); maxAuction = Math.max(maxAuction, r.auctionId()); }
            for (var n : store.load("chain")) {
                ChainRecord c = json.treeToValue(n, ChainRecord.class);
                chains.put(c.auctionId(), EvidenceChain.restore(c.id(), c.kind(), c.artifacts(), c.seal()));
            }
            for (var n : store.load("execution")) { Execution e = json.treeToValue(n, Execution.class); executions.put(e.auctionId(), e); }
            for (var n : store.load("purchase")) { Purchase p = json.treeToValue(n, Purchase.class); purchases.put(p.auctionId(), p); }
            for (var n : store.load("fulfilment")) { Fulfilment f = json.treeToValue(n, Fulfilment.class); fulfilments.put(f.auctionId(), f); }
            for (var n : store.load("return")) { Return r = json.treeToValue(n, Return.class); returns.put(r.auctionId(), r); }
            for (var n : store.load("returnrequest")) { ReturnRequest q = json.treeToValue(n, ReturnRequest.class); returnRequests.put(q.auctionId(), q); }
            for (var n : store.load("escrow")) rails.escrow.restore(json.treeToValue(n, EscrowPort.Hold.class));
            for (var n : store.load("cardhold")) rails.cardHolds.restore(json.treeToValue(n, dev.difme.exchange.rails.CardHoldPort.CardHold.class));
            for (var n : store.load("deposit")) deposits.restore(json.treeToValue(n, Deposits.Deposit.class));
            for (var n : store.load("awaiting")) {
                AwaitingPurchase a = json.treeToValue(n, AwaitingPurchase.class);
                if (!a.mandates().isEmpty()) awaitingPurchase.put(a.auctionId(), a);
            }
            for (var n : store.load("payout")) { Payout p = json.treeToValue(n, Payout.class); payouts.put(p.auctionId(), p); }
            ids.accumulateAndGet(maxAuction, Math::max);
            LOG.infof("exchange state restored: %d mandates, %d results, %d executions, %d deliveries, %d returns",
                    mandates.size(), results.size(), executions.size(), fulfilments.size(), returns.size());
        } catch (com.fasterxml.jackson.core.JsonProcessingException | GeneralSecurityException e) {
            throw new IllegalStateException("stored exchange state is unreadable: " + e.getMessage(), e);
        }
    }

    static String istDay() {
        return java.time.LocalDate.now(java.time.ZoneId.of("Asia/Kolkata")).toString();
    }

    private void saveMandate(long id) {
        MandateState m = mandates.get(id);
        if (m == null) return;
        MandateRecord r = new MandateRecord(id, m.pack(), m.terms(), m.registeredAtMillis(),
                m.budgetLeftMinor().get(), m.nodeRef(), m.awards().get(), m.yieldEarnedMinor().get(), m.status().get(),
                Map.copyOf(m.yieldByDay()));
        store.put("mandate", id, r);
        publishState(STATE_MANDATE, String.valueOf(id), r);
    }

    /** A mandate's newest record (restart, or another replica's change from the log): made, or updated in place. */
    private void applyMandate(MandateRecord m) {
        MandateState cur = mandates.get(m.id());
        if (cur != null) {
            cur.budgetLeftMinor().set(m.budgetLeftMinor());
            cur.awards().set(m.awards());
            cur.yieldEarnedMinor().set(m.yieldEarnedMinor());
            cur.status().set(m.status());
            if (m.yieldByDay() != null) cur.yieldByDay().putAll(m.yieldByDay());
            return;
        }
        mandates.put(m.id(), new MandateState(m.pack(), m.terms(), m.registeredAtMillis(), new AtomicLong(m.budgetLeftMinor()),
                m.nodeRef(), new java.util.concurrent.atomic.AtomicInteger(m.awards()), new AtomicLong(m.yieldEarnedMinor()),
                new java.util.concurrent.atomic.AtomicReference<>(m.status()),
                new java.util.concurrent.ConcurrentSkipListMap<>(m.yieldByDay() == null ? Map.of() : m.yieldByDay())));
        partnerNodes.put(m.terms().partnerRef(), m.nodeRef());
        if (m.terms().customRules() != null) {
            customRules.put(m.id(), dev.difme.exchange.rules.CustomRules.compile(m.terms().customRules(), "mandate_custom_" + m.id(), ruleNames(m.pack())));
        }
        nextPartnerNode.accumulateAndGet(m.nodeRef(), Math::max);
        mandateIds.accumulateAndGet(m.id(), Math::max);
    }

    // ADR-033 L2: mandates, settings and partners' own agents as state records in the matching cluster's log (cluster transport only)
    static final int STATE_MANDATE = 1, STATE_SETTINGS = 2, STATE_PARTNER_AGENT = 3;
    private ClusterEgress clusterEgressAgent;
    /** This process's writer id: its own records coming back from the log are already applied. */
    private final String origin = java.util.UUID.randomUUID().toString();
    private final java.util.concurrent.atomic.AtomicLong statePublished = new java.util.concurrent.atomic.AtomicLong(),
            stateApplied = new java.util.concurrent.atomic.AtomicLong(), stateRefused = new java.util.concurrent.atomic.AtomicLong();

    record StateEnvelope(String origin, com.fasterxml.jackson.databind.JsonNode record) {}

    /** Sends a record's newest version through the log (an election can refuse it for a moment: retried briefly). */
    private void publishState(int kind, String key, Object record) {
        if (cluster == null) return;
        ClusterIntake ci = null;
        for (Intake i : intakes.values()) if (i instanceof ClusterIntake c) { ci = c; break; }
        if (ci == null) return;
        String body;
        try {
            body = StateStore.JSON.writeValueAsString(new StateEnvelope(origin, StateStore.JSON.valueToTree(record)));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            stateRefused.incrementAndGet();
            LOG.warnf("state record %d/%s not serialised: %s", kind, key, e.getMessage());
            return;
        }
        long until = System.nanoTime() + 2_000_000_000L;
        while (!ci.state(kind, key, body)) {
            if (System.nanoTime() > until) {
                stateRefused.incrementAndGet();
                LOG.warnf("state record %d/%s not in the log (back pressure)", kind, key);
                return;
            }
            Thread.onSpinWait();
        }
        statePublished.incrementAndGet();
    }

    /** A state record from the log: another replica's change, or (after a restart) this exchange's own history. */
    private void onState(int kind, String key, String body) {
        try {
            StateEnvelope env = StateStore.JSON.readValue(body, StateEnvelope.class);
            if (origin.equals(env.origin())) return;               // this process applied it when it wrote it
            switch (kind) {
                case STATE_MANDATE -> applyMandate(StateStore.JSON.treeToValue(env.record(), MandateRecord.class));
                case STATE_SETTINGS -> {
                    SettingsRecord r = StateStore.JSON.treeToValue(env.record(), SettingsRecord.class);
                    if (!packs.containsKey(r.pack())) return;
                    PackSettings cur = settings.get(r.pack());
                    if (cur != null && cur.version() >= r.version()) return;
                    settings.put(r.pack(), new PackSettings(r.settings(), r.version(), r.log() == null ? List.of() : r.log()));
                }
                case STATE_PARTNER_AGENT -> applyPartnerAgent(StateStore.JSON.treeToValue(env.record(), PartnerAgentRecord.class));
                default -> { return; }
            }
            stateApplied.incrementAndGet();
        } catch (Exception e) {
            stateRefused.incrementAndGet();
            LOG.warnf("state record %d/%s not applied: %s", kind, key, e.toString());
        }
    }

    private void startJournal(String dir) {
        journal = dev.difme.exchange.matching.TradeJournal.launch(aeronDirectory(), new java.io.File(dir));
        metrics.gauge("difme_exchange_journal_appended", journal, dev.difme.exchange.matching.TradeJournal::appended);
        metrics.gauge("difme_exchange_journal_refused", journal, dev.difme.exchange.matching.TradeJournal::refused);
        LOG.infof("trade journal: Aeron Archive in %s (recording %d)", dir, journal.recordingId());
        org.agrona.concurrent.AgentRunner runner = null;
        if (storeUrl.filter(u -> !u.isBlank()).isPresent()) {
            try {
                var archive = dev.difme.exchange.matching.TradeJournal.connect(aeronDirectory());
                var sink = new dev.difme.exchange.matching.JdbcTradeProjection(storeUrl.get(), storeUser, storePassword.orElse(""), 256);
                var projector = new dev.difme.exchange.matching.TradeProjector(archive, sink, "aeron:ipc?term-length=1m", 4002);
                tradeProjector = projector;
                metrics.gauge("difme_exchange_trade_projected", projector, dev.difme.exchange.matching.TradeProjector::applied);
                metrics.gauge("difme_exchange_trade_projection_failures", projector, dev.difme.exchange.matching.TradeProjector::failures);
                runner = new org.agrona.concurrent.AgentRunner(new BackoffIdleStrategy(100, 10, 1_000, 10_000_000),
                        e -> LOG.warnf("trade projector: %s", e.toString()), null, projector);
                org.agrona.concurrent.AgentRunner.startOnThread(runner);
                var r = runner;
                beforeStop(() -> { r.close(); try { sink.close(); } catch (java.sql.SQLException ignored) { } archive.close(); });
                // retention: only what the database already holds, keeping a tail (difme.exchange.journal.keep-mb)
                var pruner = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                        t -> Thread.ofPlatform().daemon().name("trade-journal-prune").unstarted(t));
                pruner.scheduleWithFixedDelay(() -> {
                    long[] stored = sink.committed();
                    if (stored[0] < 0) return;
                    try (var a = dev.difme.exchange.matching.TradeJournal.connect(aeronDirectory())) {
                        int freed = dev.difme.exchange.matching.TradeJournal.purge(a, stored[0], stored[1], journalKeepMb << 20);
                        if (freed > 0) LOG.infof("trade journal: %d segment(s)/recording(s) purged below %d/%d", freed, stored[0], stored[1]);
                    } catch (RuntimeException e) {
                        LOG.warnf("trade journal not pruned: %s", e.toString());
                    }
                    if (reportKeepDays > 0 && sink.days() != null) {
                        try {
                            int n = sink.days().dropBefore(java.time.LocalDate.now(dev.difme.exchange.matching.ReportDays.IST).minusDays(reportKeepDays));
                            if (n > 0) LOG.infof("trade report: %d day partition(s) dropped", n);
                        } catch (java.sql.SQLException e) {
                            LOG.warnf("trade report days not dropped: %s", e.getMessage());
                        }
                    }
                }, journalPruneMinutes, journalPruneMinutes, java.util.concurrent.TimeUnit.MINUTES);
                beforeStop(pruner::shutdownNow);
            } catch (java.sql.SQLException e) {
                LOG.warnf("trade projector not started (the journal keeps every record): %s", e.getMessage());
            }
        }
        var j = journal;
        beforeStop(j::close);   // stops run in reverse: the projector stops before the journal
    }

    /** Journals a record once per version (records are immutable: a change is a new instance). */
    private void journal(String kind, long auctionId, Object record) {
        if (journal == null || record == null) return;
        Object before = journaled.put(kind + ":" + auctionId, record);
        if (before == record) return;
        try {
            journal.append(kind, auctionId, System.currentTimeMillis(), StateStore.JSON.writeValueAsString(record));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            LOG.warnf("not journaled: %s %d: %s", kind, auctionId, e.getMessage());
        }
    }

    /** Saves everything the exchange holds for one auction (coalesced: only the newest version is written). */
    private void saveAuction(long auctionId) {
        Result jr = results.get(auctionId);
        if (jr != null) journal(jr.award() == null ? "no-match" : "award", auctionId, jr);
        journal("execution", auctionId, executions.get(auctionId));
        journal("fulfilment", auctionId, fulfilments.get(auctionId));
        journal("return", auctionId, returns.get(auctionId));
        if (!store.enabled()) return;
        Result r = results.get(auctionId);
        if (r != null) store.put("result", auctionId, r);
        EvidenceChain c = chains.get(auctionId);
        if (c != null) store.put("chain", auctionId, new ChainRecord(auctionId, c.id(), c.kind(), c.artifacts(), c.seal()));
        Execution e = executions.get(auctionId);
        if (e != null) store.put("execution", auctionId, e);
        Purchase bought = purchases.get(auctionId);
        if (bought != null) store.put("purchase", auctionId, bought);
        Fulfilment f = fulfilments.get(auctionId);
        if (f != null) store.put("fulfilment", auctionId, f);
        Return ret = returns.get(auctionId);
        if (ret != null) store.put("return", auctionId, ret);
        ReturnRequest asked = returnRequests.get(auctionId);
        if (asked != null) store.put("returnrequest", auctionId, asked);
        var card = rails.cardHolds.get(cardHoldId(auctionId));
        if (card != null) store.put("cardhold", card.holdId(), card);
        Payout po = payouts.get(auctionId);
        if (po != null) store.put("payout", auctionId, po);
        try {
            store.put("escrow", "auction-" + auctionId, rails.escrow.get("auction-" + auctionId));
        } catch (IllegalArgumentException noHold) {
            // no escrow hold yet (not executed)
        }
    }

    /** Persists a mandate change made outside the exchange's own methods (status changes via the API). */
    public void mandateChanged(long id) {
        saveMandate(id);
        depositLeft(id);
        MandateState ms = mandates.get(id);
        if (ms != null && !ms.standing()) {
            // a paused or revoked mandate stops quoting: its resting offers leave the book
            for (ClobDesk.Order o : clob.offersOf(id)) clob.cancel(o.pack(), o.orderId());
        }
    }

    public VerticalPack pack(String id) {
        return packs.get(id);
    }

    /** Opens an auction; returns its id, or -1 when the pack's ring is full (backpressure). */
    public long open(String pack, long maxAcceptableMinor, Terms t, Map<String, Object> intentEvidence) {
        return open(pack, maxAcceptableMinor, t, intentEvidence, Map.of());
    }

    public long open(String pack, long maxAcceptableMinor, Terms t, Map<String, Object> intentEvidence, Map<String, Object> facts) {
        return open(pack, maxAcceptableMinor, t, intentEvidence, facts, id -> () -> {});
    }

    /** {@code resting}: given the auction's id, checks the resting bids before the window opens and returns what publishes them in it. */
    public long open(String pack, long maxAcceptableMinor, Terms t, Map<String, Object> intentEvidence, Map<String, Object> facts,
                     java.util.function.LongFunction<Runnable> resting) {
        long id = ids.incrementAndGet();
        VerticalPack p = packs.get(pack);
        EvidenceChain chain = new EvidenceChain("auction-" + id, EvidenceChain.Kind.B);
        Map<String, Object> intent = new LinkedHashMap<>(intentEvidence);
        intent.put("pack", pack);
        intent.put("auctionId", id);
        intent.put("maxYieldMinor", maxAcceptableMinor);
        chain.append(EvidenceChain.Type.intent, EvidenceChain.Signal.Deterministic, intent);
        chains.put(id, chain);
        long cardPrice = t.listMinor() - Math.round(t.listMinor() * (t.discountBps() / 10_000.0));
        contexts.put(id, new Context(cardPrice, maxAcceptableMinor, facts));
        openAuctions.put(id, pack);
        terms.put(id, t);
        Runnable restingBids;
        try {
            restingBids = resting.apply(id);
        } catch (RuntimeException e) {
            LOG.warnf(e, "auction %d opens without the resting bids", id);
            restingBids = () -> {};
        }
        long window = windowOverrideMs > 0 ? windowOverrideMs * 1_000_000L : settings(pack).windowMs() * 1_000_000L;
        long closesAt = System.currentTimeMillis() + window / 1_000_000L;
        if (lostOpens != null) lostOpens.track(id, closesAt);   // before the open: its close may come back at once
        if (!intakes.get(pack).open(id, maxAcceptableMinor, window)) {
            if (lostOpens != null) lostOpens.forget(id);
            openAuctions.remove(id);
            terms.remove(id);
            contexts.remove(id);
            return -1;
        }
        restingBids.run();
        Context opened = contexts.get(id);
        for (AuctionListener l : listeners) {
            try {
                l.opened(id, pack, opened, closesAt);
            } catch (RuntimeException e) {
                LOG.warnf("auction listener failed on open %d: %s", id, e.toString());
            }
        }
        return id;
    }

    private ClobDesk clob;

    /**
     * A buyer's intent into the pack's order book (ADR-018 CLOB) instead of a sealed-bid window: taken at once by the
     * cheapest standing offer that can fund the whole principal A at a yield within the buyer's room, at that offer's
     * yield; otherwise no match (immediate-or-cancel) or it rests until an offer crosses it. The award, evidence and
     * execution are the auction's. Returns the order's id (also its auction id), or -1 under back pressure.
     */
    public long openBook(String pack, long maxAcceptableMinor, Terms t, Map<String, Object> intentEvidence, Map<String, Object> facts,
                         boolean immediateOrCancel) {
        long id = ids.incrementAndGet();
        EvidenceChain chain = new EvidenceChain("auction-" + id, EvidenceChain.Kind.B);
        Map<String, Object> intent = new LinkedHashMap<>(intentEvidence);
        intent.put("pack", pack);
        intent.put("auctionId", id);
        intent.put("maxYieldMinor", maxAcceptableMinor);
        intent.put("venue", immediateOrCancel ? "clob-ioc" : "clob-gtc");
        chain.append(EvidenceChain.Type.intent, EvidenceChain.Signal.Deterministic, intent);
        chains.put(id, chain);
        long cardPrice = t.listMinor() - Math.round(t.listMinor() * (t.discountBps() / 10_000.0));
        contexts.put(id, new Context(cardPrice, maxAcceptableMinor, facts));
        openAuctions.put(id, pack);
        terms.put(id, t);
        // the most yield the buyer gives, in bps of A (rounded down, so a fill's yield never passes the room)
        int limit = (int) Math.min(clob.maxBps(), maxAcceptableMinor * 10_000 / Math.max(1, cardPrice));
        if (!clob.intent(pack, id, limit, cardPrice, immediateOrCancel)) {
            openAuctions.remove(id);
            terms.remove(id);
            contexts.remove(id);
            chains.remove(id);
            return -1;
        }
        return id;
    }

    /** A partner's standing offer from a standing mandate: its yield (bps of A), capital and largest ticket. */
    public record BookOffer(long orderId, String state, long remainingMinor) {}

    public BookOffer placeOffer(String pack, long mandateId, int yieldBps, long capacityMinor, long maxTicketMinor) {
        MandateState ms = mandates.get(mandateId);
        if (ms == null || !ms.pack().equals(pack) || !ms.standing()) throw new IllegalArgumentException("mandate " + mandateId + " is not standing in " + pack);
        if (yieldBps < Math.ceil(ms.terms().minYieldPct() * 100)) {
            throw new IllegalArgumentException("yieldBps " + yieldBps + " is under the mandate's floor of " + ms.terms().minYieldPct() + "%");
        }
        if (capacityMinor <= 0 || capacityMinor > ms.budgetLeftMinor().get()) {
            throw new IllegalArgumentException("capacity must be 1.." + ms.budgetLeftMinor().get() + " (the mandate's budget left)");
        }
        long ticket = maxTicketMinor > 0 ? maxTicketMinor : ms.terms().maxPerOrderMinor();
        if (ms.terms().maxPerOrderMinor() > 0) ticket = Math.min(ticket, ms.terms().maxPerOrderMinor());
        long id = ids.incrementAndGet();
        if (!clob.offer(pack, id, ms.nodeRef(), yieldBps, capacityMinor, ticket, mandateId)) return null;
        var o = clob.order(id);
        return new BookOffer(id, o == null ? "PENDING" : o.state(), o == null ? capacityMinor : o.remainingMinor());
    }

    /** Cancels one of this instance's resting CLOB orders (offer or intent). */
    public boolean cancelBookOrder(String pack, long orderId) {
        return clob.cancel(pack, orderId);
    }

    public Map<String, Object> bookDepth(String pack) {
        return clob.depth(pack);
    }

    public List<ClobDesk.Order> bookOrders(String pack) {
        return clob.resting(pack);
    }

    public ClobDesk.Order bookOrder(long orderId) {
        return clob.order(orderId);
    }

    /** A fill of one of this instance's intents: the offer's partner wins at the offer's yield, as an auction close. */
    private void onBookFill(String pack, long intentId, long offerId, int partnerNode, Long mandateId, int priceBps, long amountMinor) {
        if (!openAuctions.containsKey(intentId)) return;
        MandateState ms = mandateId == null ? null : mandates.get(mandateId);
        if (ms == null || !ms.standing()) {
            // an offer with no mandate behind it (unknown here) or one no longer standing (paused, revoked, spent,
            // expired) can't be awarded: nobody would be accountable for A. No match; the offer is withdrawn.
            LOG.warnf("clob %s: intent %d matched offer %d of mandate %s, which is not standing: no award", pack, intentId, offerId, mandateId);
            clob.cancel(pack, offerId);
            onClosed(pack, 0, intentId, single(0, -1));
            return;
        }
        if (mandateId != null) bindBidMandate(intentId, partnerNode, mandateId);
        long ask = Math.multiplyExact(amountMinor, (long) priceBps) / 10_000;   // rounded down: never above the buyer's room
        LOG.debugf("clob %s: intent %d filled by offer %d (node %d) at %d bps", pack, intentId, offerId, partnerNode, priceBps);
        onClosed(pack, 0, intentId, single(partnerNode, ask));
    }

    private void onBookUnfilled(String pack, long intentId, String reason) {
        if (!openAuctions.containsKey(intentId)) return;
        onClosed(pack, 0, intentId, single(0, -1));
    }

    private static Ranking single(int node, long ask) {
        return new Ranking() {
            public int ranked() { return ask < 0 ? 0 : 1; }
            public int node(int rank) { return node; }
            public long ask(int rank) { return ask; }
            public double score(int rank) { return 1.0; }
        };
    }

    /**
     * Told when an auction opens (on the opening request's thread) and when it closes (on the matching engine's
     * thread): the FIX gateway (ADR-032) sends QuoteRequests and outcomes from these. Must return quickly.
     */
    public interface AuctionListener {
        void opened(long auctionId, String pack, Context context, long closesAtMillis);

        void closed(Result result);
    }

    private final List<AuctionListener> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();

    public void addAuctionListener(AuctionListener l) {
        listeners.add(l);
    }

    /** Partners (nodes) logged on over FIX: they quote each auction themselves, so OME doesn't bid their mandates. */
    private final java.util.Set<Integer> quotingNodes = ConcurrentHashMap.newKeySet();

    public void quoting(int nodeRef, boolean live) {
        if (live) quotingNodes.add(nodeRef); else quotingNodes.remove(nodeRef);
    }

    public boolean quotesForItself(int nodeRef) {
        return quotingNodes.contains(nodeRef);
    }

    /** The media driver's directory, for other Aeron clients in this process (the FIX gateway's engine). */
    public String aeronDirectory() {
        return aeron().context().aeronDirectoryName();
    }

    /** The node a partner bids as (made on first use). */
    public java.util.Optional<Integer> knownNode(String partnerRef) {
        return java.util.Optional.ofNullable(partnerNodes.get(partnerRef));
    }

    /** Publishes a bid; false when the auction is unknown/closed or the ring is full. */
    public boolean bid(long auctionId, int nodeRef, long askMinor, double reputation, long latencyMicros) {
        String pack = openAuctions.get(auctionId);
        return pack != null && intakes.get(pack).bid(auctionId, nodeRef, askMinor, reputation, latencyMicros);
    }

    /** Registered mandates (in memory for now; persistence and budget draw-down come with settlement). */
    /** A registered mandate and what the exchange tracks for it (the partner cannot misstate these). */
    /** ACTIVE bids; PAUSED stops new bids until resumed; REVOKED (the partner terminated it) is final. */
    public enum MandateStatus { ACTIVE, PAUSED, REVOKED }

    public record MandateState(String pack, ExchangeResource.Mandate terms, long registeredAtMillis, AtomicLong budgetLeftMinor,
                               int nodeRef, java.util.concurrent.atomic.AtomicInteger awards, AtomicLong yieldEarnedMinor,
                               java.util.concurrent.atomic.AtomicReference<MandateStatus> status,
                               /** Yield per IST day (yyyy-MM-dd): + on each award, − when a return voids it. */
                               java.util.concurrent.ConcurrentSkipListMap<String, Long> yieldByDay) {
        public int ageDays() {
            return (int) ((System.currentTimeMillis() - registeredAtMillis) / 86_400_000L);
        }

        /** Still a standing order: active, within its validity and with budget left. */
        public boolean standing() {
            return status.get() == MandateStatus.ACTIVE && ageDays() < terms.validityDays() && budgetLeftMinor.get() > 0;
        }

        /** Pause, resume or revoke. Revoked is final; returns false when the change isn't allowed. */
        public boolean setStatus(MandateStatus next) {
            MandateStatus cur;
            do {
                cur = status.get();
                if (cur == MandateStatus.REVOKED && next != MandateStatus.REVOKED) return false;
            } while (!status.compareAndSet(cur, next));
            return true;
        }
    }

    /** Stable bidder node per partner (standing mandates bid as their partner's node; above the range agents use). */
    private final Map<String, Integer> partnerNodes = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger nextPartnerNode = new java.util.concurrent.atomic.AtomicInteger(1_000_000);

    public int nodeRefOf(String partnerRef) {
        return partnerNodes.computeIfAbsent(partnerRef, k -> nextPartnerNode.incrementAndGet());
    }

    /** Ids of the pack's mandates that are standing orders right now. */
    public List<Long> standingMandates(String pack) {
        List<Long> out = new ArrayList<>();
        mandates.forEach((id, m) -> { if (m.pack().equals(pack) && m.standing()) out.add(id); });
        return out;
    }

    private final Map<Long, MandateState> mandates = new ConcurrentHashMap<>();
    /**
     * Order attributes per vertical (the operator's uploaded master list; the defaults until then). Custom rules may name
     * these plus the built-ins; intents may carry values for them (type-checked).
     */
    private final Map<String, List<dev.difme.exchange.rules.CustomRules.Attribute>> attributeCatalogs = new ConcurrentHashMap<>();

    public List<dev.difme.exchange.rules.CustomRules.Attribute> attributes(String pack) {
        return attributeCatalogs.getOrDefault(pack, defaultAttributes());
    }

    private static List<dev.difme.exchange.rules.CustomRules.Attribute> defaultAttributes() {
        List<dev.difme.exchange.rules.CustomRules.Attribute> out = new ArrayList<>();
        dev.difme.exchange.rules.CustomRules.DEFAULT_ORDER_ATTRIBUTES.forEach((k, t) -> out.add(new dev.difme.exchange.rules.CustomRules.Attribute(k, t, null, null)));
        return out;
    }

    /** name → type for rule validation: built-ins plus this vertical's attributes. */
    public Map<String, String> ruleNames(String pack) {
        Map<String, String> m = new LinkedHashMap<>();
        for (var a : attributes(pack)) m.put(a.key(), a.type());
        return dev.difme.exchange.rules.CustomRules.merged(m);
    }

    /**
     * Replaces a vertical's master list. Refused (with the mandates named) when an active mandate's rules read an
     * attribute the new list drops: those rules would silently see nothing.
     */
    public List<String> replaceAttributes(String pack, List<dev.difme.exchange.rules.CustomRules.Attribute> list) {
        List<dev.difme.exchange.rules.CustomRules.Attribute> clean = new ArrayList<>();
        for (var a : list) clean.add(new dev.difme.exchange.rules.CustomRules.Attribute(a.key().trim(), a.type().trim().toLowerCase(java.util.Locale.ROOT),
                a.label() == null || a.label().isBlank() ? null : a.label().trim(), a.example() == null || a.example().isBlank() ? null : a.example().trim()));
        java.util.Set<String> keep = new java.util.HashSet<>(dev.difme.exchange.rules.CustomRules.BUILT_IN.keySet());
        clean.forEach(a -> keep.add(a.key()));
        List<String> broken = new ArrayList<>();
        mandates.forEach((id, m) -> {
            if (!m.pack().equals(pack) || m.status().get() == MandateStatus.REVOKED || m.terms().customRules() == null) return;
            for (String n : dev.difme.exchange.rules.CustomRules.namesUsed(m.terms().customRules())) {
                if (!keep.contains(n)) broken.add("Mandate " + id + " uses “" + n + "”, which the new list drops.");
            }
        });
        if (!broken.isEmpty()) return broken;
        attributeCatalogs.put(pack, List.copyOf(clean));
        store.put("attributes", pack, new AttributesRecord(pack, List.copyOf(clean)));
        return List.of();
    }

    /** Compiled custom rules per mandate (from the mandate's terms; recompiled on restore). */
    private final Map<Long, dev.difme.exchange.rules.CustomRules> customRules = new ConcurrentHashMap<>();

    /**
     * What a mandate's custom rules decide for this auction's order at this ask; null when the mandate has none.
     * amount = A, yieldPct = the ask as % of A, hour/weekday in IST at bid time.
     */
    private static final java.time.ZoneId IST = java.time.ZoneId.of("Asia/Kolkata");
    private static final String[] WEEKDAYS = {"Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"};

    public dev.difme.exchange.rules.CustomRules.Outcome customOutcome(long auctionId, long mandateId, long askMinor) {
        dev.difme.exchange.rules.CustomRules r = customRules.get(mandateId);
        Context ctx = contexts.get(auctionId);
        if (r == null || ctx == null) return null;
        Map<String, Object> order = new java.util.HashMap<>(ctx.facts());
        order.put("amount", ctx.cardPriceMinor() / 100.0);
        order.put("yieldPct", ctx.cardPriceMinor() == 0 ? 0.0 : askMinor * 100.0 / ctx.cardPriceMinor());
        var ist = java.time.ZonedDateTime.now(IST);
        order.put("hour", ist.getHour());
        order.put("weekday", WEEKDAYS[ist.getDayOfWeek().getValue() - 1]);
        return r.evaluate(order);
    }

    /** A FLAG outcome: the mandate bids, and the flag is recorded in the auction's evidence for the partner's review. */
    public void noteFlag(long auctionId, long mandateId, dev.difme.exchange.rules.CustomRules.Outcome o) {
        EvidenceChain chain = chains.get(auctionId);
        if (chain == null) return;
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("mandateId", mandateId);
        p.put("customRule", o.rule());
        p.put("outcome", "FLAG");
        p.put("message", o.message());
        chain.append(EvidenceChain.Type.policy, EvidenceChain.Signal.Deterministic, p);
    }
    private final AtomicLong mandateIds = new AtomicLong(System.currentTimeMillis() * 1000L);
    /** auction id -> (bidder nodeRef -> mandate id), so the award can draw down the winner's budget. */
    private final Map<Long, Map<Integer, Long>> bidMandates = new ConcurrentHashMap<>();

    public long registerMandate(String pack, ExchangeResource.Mandate m) {
        return registerMandate(pack, m, MandateStatus.ACTIVE);
    }

    /** {@code status}: ACTIVE, or PAUSED for a mandate that must not bid until its owner's other approvals are in. */
    public long registerMandate(String pack, ExchangeResource.Mandate m, MandateStatus status) {
        if (status == MandateStatus.REVOKED) throw new IllegalArgumentException("a mandate starts ACTIVE or PAUSED");
        long id = mandateIds.incrementAndGet();
        if (m.customRules() != null) customRules.put(id, dev.difme.exchange.rules.CustomRules.compile(m.customRules(), "mandate_custom_" + id, ruleNames(pack)));
        mandates.put(id, new MandateState(pack, m, System.currentTimeMillis(), new AtomicLong(m.budgetTotalMinor()),
                nodeRefOf(m.partnerRef()), new java.util.concurrent.atomic.AtomicInteger(), new AtomicLong(),
                new java.util.concurrent.atomic.AtomicReference<>(status), new java.util.concurrent.ConcurrentSkipListMap<>()));
        saveMandate(id);
        depositLeft(id);                                  // active: its deposit goes into escrow before its first bid
        return id;
    }

    public MandateState mandate(long id) {
        return mandates.get(id);
    }

    /** Partners' deposits, in the same escrow as the buyers' money. */
    private final Deposits deposits = new Deposits(() -> rails.escrow, (d, hold) -> {
        store.put("deposit", d.mandateId(), d);
        if (hold != null) store.put("escrow", hold.holdId(), hold);
    });

    /** The mandates behind an award's winner and backups until it is bought: their deposits stay until then. */
    record AwaitingPurchase(long auctionId, Map<Integer, Long> mandates, long closedAtMs) {}

    private final Map<Long, AwaitingPurchase> awaitingPurchase = new ConcurrentHashMap<>();
    /** An award nobody executed by then is dead: its partners' deposits no longer wait for it. */
    private static final long AWARD_WAIT_MS = 86_400_000L;

    /** A mandate's deposit as it stands, or null while none was taken (it has never been active). */
    Deposits.Deposit deposit(long mandateId) {
        return deposits.get(mandateId);
    }

    /** What a bid under this mandate can answer with: what is left of its deposit, taken now if it is active. */
    long depositLeft(long mandateId) {
        MandateState m = mandates.get(mandateId);
        if (m == null) return 0;
        Deposits.Deposit d = m.status().get() == MandateStatus.ACTIVE ? deposits.take(mandateId, m.nodeRef(), m.terms().depositMinor())
                : deposits.get(mandateId);
        AggregatorEscrow a = aggregator;
        if (a != null && a.uncollected(Deposits.holdId(mandateId))) return 0;   // the partner's bank refused it: nothing to answer with
        return d == null ? 0 : d.leftMinor();
    }

    /** Gives back the deposits of mandates that ended (revoked or past their days) with no order left to answer for. */
    int returnDeposits(long nowMs) {
        awaitingPurchase.values().removeIf(a -> nowMs - a.closedAtMs() > AWARD_WAIT_MS);
        int back = 0;
        for (Deposits.Deposit d : deposits.open()) {
            long id = d.mandateId();
            MandateState m = mandates.get(id);
            boolean ended = m == null || m.status().get() == MandateStatus.REVOKED
                    || nowMs - m.registeredAtMillis() >= m.terms().validityDays() * 86_400_000L;
            if (!ended || bidMandates.values().stream().anyMatch(b -> b.containsValue(id))
                    || awaitingPurchase.values().stream().anyMatch(a -> a.mandates().containsValue(id))) continue;
            try {
                deposits.giveBack(id);
                back++;
            } catch (RuntimeException e) {
                LOG.warnf("deposit of mandate %d not given back (next pass): %s", id, e.toString());
            }
        }
        return back;
    }

    /**
     * Pays the slashes of an execution (FR-15) from the deposits of the partners who owe them to whoever lost by it: the
     * backup that bought instead, at the winner's price, or the buyer when nobody could buy. The exchange keeps none, so
     * it never gains by a decline. Answers what was paid.
     */
    private long paySlashes(long auctionId, Failover.Result f) {
        AwaitingPurchase a = awaitingPurchase.get(auctionId);
        String payee = f.fulfilled() ? "partner-" + f.winner() : "buyer-" + auctionId;
        long paid = 0;
        for (Failover.Attempt at : f.attempts()) {
            if (at.slashMinor() <= 0) continue;
            Long mandateId = a == null ? null : a.mandates().get((int) at.partnerId());
            long taken = 0;
            try {
                if (mandateId != null) taken = deposits.slash(mandateId, auctionId, payee, at.slashMinor());
            } catch (RuntimeException e) {
                LOG.errorf("slash of partner %d for auction %d not taken from its deposit: %s", at.partnerId(), auctionId, e.toString());
            }
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("partner", at.partnerId());
            p.put("code", at.responseCode());
            p.put("owed", at.slashMinor());
            p.put("taken", taken);
            p.put("paidTo", payee);
            p.put("currency", "INR");
            evidence(auctionId, "slash from deposit", p);
            paid += taken;
        }
        return paid;
    }

    private void purchased(long auctionId) {
        AwaitingPurchase a = awaitingPurchase.remove(auctionId);
        if (a != null) store.put("awaiting", auctionId, new AwaitingPurchase(auctionId, Map.of(), a.closedAtMs()));
    }

    public void bindBidMandate(long auctionId, int nodeRef, long mandateId) {
        bidMandates.computeIfAbsent(auctionId, k -> new ConcurrentHashMap<>()).put(nodeRef, mandateId);
    }

    public Context context(long auctionId) {
        return contexts.get(auctionId);
    }

    /** FR-14 collateral this partner would have to lock for this auction, at the partner's own tier; -1 if not open. */
    public long depositNeeded(long auctionId, int nodeRef) {
        Context c = contexts.get(auctionId);
        String pack = openAuctions.get(auctionId);
        if (c == null || pack == null) return -1;
        VerticalPack p = packs.get(pack);
        return Risk.requiredCollateral(c.cardPriceMinor(), p.collateral().alpha(), p.collateral().gammaRev(),
                tierOf(pack, nodeRef), p.collateral().minMinor());
    }

    /** The partner's tier from the exchange's own records, never from the intent or the bid. */
    public Risk.Tier tierOf(String pack, long nodeRef) {
        VerticalPack p = packs.get(pack);
        String k = pack + ":" + nodeRef;
        return tierFor(deliveries.getOrDefault(k, 0), reputation.get(k), p == null ? Integer.MAX_VALUE : p.establishedAfterDeliveries());
    }

    /**
     * COLD_START (φ 2.0) until the partner has {@code threshold} verified deliveries and a tracked reputation no lower
     * than the cold-start prior; then ESTABLISHED (φ 1.0). ENTERPRISE (φ 0.6) needs a signed enterprise agreement and is
     * never reached from history alone.
     */
    static Risk.Tier tierFor(int verifiedDeliveries, Double trackedReputation, int threshold) {
        return verifiedDeliveries >= threshold && trackedReputation != null && trackedReputation >= Reputation.PRIOR_UNVERIFIED
                ? Risk.Tier.ESTABLISHED : Risk.Tier.COLD_START;
    }

    public int verifiedDeliveries(String pack, int nodeRef) {
        return deliveries.getOrDefault(pack + ":" + nodeRef, 0);
    }

    public String packOf(long auctionId) {
        return openAuctions.get(auctionId);
    }

    public EvidenceChain evidence(long auctionId) {
        return chains.get(auctionId);
    }

    /**
     * Order rows for a regulator/partner report (decided 2026-11-21: reporting is file based): every order closed in
     * [fromMs, toMs) with its money, outcome and evidence status. Oldest first.
     */
    public List<Map<String, Object>> reportRows(String pack, long fromMs, long toMs) {
        List<Result> all;
        synchronized (results) { all = new ArrayList<>(results.values()); }
        List<Map<String, Object>> out = new ArrayList<>();
        Map<String, PublicKey> keys = publicKeys();
        for (Result r : all) {
            if (pack != null && !pack.equals(r.pack())) continue;
            if (r.closedAtMs() < fromMs || r.closedAtMs() >= toMs) continue;
            Map<String, Object> row = orderRow(r);
            if (r.award() != null) row.put("buyerSavesMinor", r.award().split().buyerSaves());
            EvidenceChain chain = chains.get(r.auctionId());
            if (chain != null) {
                var seal = chain.seal();
                var verdict = chain.verify(keys::get);
                row.put("evidenceArtifacts", chain.artifacts().size());
                row.put("evidenceSealHash", seal == null ? null : seal.hash());
                row.put("evidenceVerified", verdict.ok());
                Object sv = chain.artifacts().isEmpty() ? null : chain.artifacts().getFirst().payload().get("settingsVersion");
                if (sv != null) row.put("settingsVersion", sv);
            }
            out.add(row);
        }
        out.sort(java.util.Comparator.comparingLong(m -> (Long) m.get("closedAtMs")));
        return out;
    }

    /** Signs a report digest with the exchange operator key (OpenBao transit in the cluster; dev keys locally). */
    public String signReport(byte[] digest) {
        try {
            return java.util.Base64.getEncoder().encodeToString(operator.sign(digest));
        } catch (Exception e) {
            throw new IllegalStateException("report could not be signed: " + e.getMessage(), e);
        }
    }

    public String operatorKeyName() {
        return operator.name();
    }

    public Map<String, PublicKey> publicKeys() {
        return Map.of(operator.name(), operator.publicKey(), witness.name(), witness.publicKey());
    }

    /** Waits briefly for a seal still being made by a remote signer, so a reader right after the award sees it. */
    public void awaitSeal(long auctionId, long timeoutMs) {
        java.util.concurrent.Future<?> f = pendingSeals.get(auctionId);
        if (f == null) return;
        try {
            f.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            // unsealed: the verdict reports it
        }
    }

    /**
     * Dev keys: fresh per start, or kept as PKCS#8/X.509 files in {@code difme.evidence.local-keys-dir} when set, so
     * stored chains still verify after a restart. Production signs with OpenBao transit and the notary instead.
     */
    private KeyPair localKeys(String name) throws GeneralSecurityException, IOException {
        if (localKeysDir.filter(d -> !d.isBlank()).isEmpty()) return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        java.nio.file.Path dir = java.nio.file.Path.of(localKeysDir.get());
        java.nio.file.Path priv = dir.resolve(name + ".key"), pub = dir.resolve(name + ".pub");
        var kf = java.security.KeyFactory.getInstance("Ed25519");
        if (java.nio.file.Files.exists(priv) && java.nio.file.Files.exists(pub)) {
            return new KeyPair(kf.generatePublic(new java.security.spec.X509EncodedKeySpec(java.nio.file.Files.readAllBytes(pub))),
                    kf.generatePrivate(new java.security.spec.PKCS8EncodedKeySpec(java.nio.file.Files.readAllBytes(priv))));
        }
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        java.nio.file.Files.createDirectories(dir);
        java.nio.file.Files.write(pub, kp.getPublic().getEncoded());
        java.nio.file.Files.write(priv, kp.getPrivate().getEncoded());
        try {
            java.nio.file.Files.setPosixFilePermissions(priv, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {
            // non-POSIX filesystem
        }
        return kp;
    }

    private EvidenceSigners.Published localSigner(String name) throws GeneralSecurityException, IOException {
        KeyPair kp = localKeys(name);
        EvidenceChain.Signer s = EvidenceChain.local(name, kp.getPrivate());
        return new EvidenceSigners.Published() {
            public String name() { return name; }

            public PublicKey publicKey() { return kp.getPublic(); }

            public byte[] sign(byte[] message) throws Exception { return s.sign(message); }
        };
    }

    private void seal(String pack, long auctionId, EvidenceChain chain) {
        try {
            chain.seal(operator, List.of(witness));
            saveAuction(auctionId);
        } catch (RuntimeException e) {
            metrics.counter("difme_exchange_seal_failures_total", "pack", pack).increment();
            LOG.warnf("evidence chain %s left unsealed: %s", chain.id(), e.getMessage());
        }
    }

    /** The rail implementations (a method, not a field: callers usually hold a CDI client proxy, whose fields are its own). */
    SimRails rails() {
        return rails;
    }

    /** A partner's own agent (open loop) at this URL, signing with this key; null url hands the partner back to the agents inside DIFME. */
    public void registerPartnerAgent(long partnerId, java.net.URI url, PublicKey key) {
        PartnerAgentRecord now = ownAgents.get(partnerId);
        PartnerAgentRecord r = new PartnerAgentRecord(partnerId, url == null ? null : url.toString(),
                url == null || key == null ? null : java.util.Base64.getEncoder().encodeToString(key.getEncoded()),
                Math.max(System.currentTimeMillis(), now == null ? 0 : now.atMs() + 1));
        applyPartnerAgent(r);
        store.put("partneragent", partnerId, r);
        publishState(STATE_PARTNER_AGENT, "partneragent-" + partnerId, r);
        LOG.infof("partner %d: buying agent %s", partnerId, url == null ? "inside DIFME" : url);
    }

    /** A partner's own agent as registered here, kept from before a restart, or registered at another replica: the newest counts. */
    private synchronized void applyPartnerAgent(PartnerAgentRecord r) {
        PartnerAgentRecord now = ownAgents.get(r.partnerId());
        if (now != null && now.atMs() >= r.atMs()) return;
        if (r.url() == null) {
            partnerAgents.unregister(r.partnerId());
        } else {
            if (r.x509() == null) throw new IllegalArgumentException("Ed25519 key required");
            try {
                partnerAgents.register(r.partnerId(), java.net.URI.create(r.url()), java.security.KeyFactory.getInstance("Ed25519")
                        .generatePublic(new java.security.spec.X509EncodedKeySpec(java.util.Base64.getDecoder().decode(r.x509()))));
            } catch (GeneralSecurityException e) {
                throw new IllegalArgumentException("Ed25519 key required", e);
            }
        }
        ownAgents.put(r.partnerId(), r);
    }

    /** Where the partner's own agent runs; null: the agents inside DIFME buy. */
    String partnerAgentUrl(long partnerId) {
        PartnerAgentRecord r = ownAgents.get(partnerId);
        return r == null ? null : r.url();
    }

    public Execution execute(long auctionId, String merchantId) { return execute(auctionId, merchantId, null, null, null); }

    public Execution execute(long auctionId, String merchantId, dev.difme.exchange.rails.partner.PartnerAgentPort.ShipTo shipTo) {
        return execute(auctionId, merchantId, shipTo, null, null);
    }

    /**
     * Carries out an awarded auction once; repeated calls return the first outcome. Null when there is no award yet.
     * The winning partner's agent (then each backup, on failover) gets the purchase order with the shopper's address,
     * which the buyer's agent gives here; OME keeps it only for the call (not in the execution record or the evidence).
     * buyerCardRef: the credential the buyer's agent brings for the hold (ADR-042: the budget's card mandate), kept no
     * longer than the address; null: the buyer's card the rails are set up with. basket: the items and the discount codes
     * the price counts on, for the partner's agent, kept as briefly.
     */
    public Execution execute(long auctionId, String merchantId, dev.difme.exchange.rails.partner.PartnerAgentPort.ShipTo shipTo, String buyerCardRef,
                             dev.difme.exchange.rails.partner.PartnerAgentPort.Basket basket) {
        return execute(auctionId, merchantId, shipTo, buyerCardRef, basket, false);
    }

    /**
     * inPerson: the partners buy themselves, not their agents. Null then also while a partner's answer is awaited
     * ({@link #awaited}); {@link #answer} carries the award on.
     */
    public Execution execute(long auctionId, String merchantId, dev.difme.exchange.rails.partner.PartnerAgentPort.ShipTo shipTo, String buyerCardRef,
                             dev.difme.exchange.rails.partner.PartnerAgentPort.Basket basket, boolean inPerson) {
        Execution e = executeOnce(auctionId, merchantId, shipTo, buyerCardRef, basket, inPerson);
        // A sale: the merchant presented the partner's card with the approval, so the buyer's card is presented now too.
        // A purchase in person is outside these rails: no presentment is ever reported for it, so the partner's word that it
        // is bought counts as one. The money still waits in escrow for the proof of delivery and the dispute window.
        if (e != null && e.fulfilled() && (rails.cardCheckout().presentsWithAuthorisation() || purchases.containsKey(auctionId))
                && rails.cardHolds.get(cardHoldId(auctionId)).authorised()) {
            presented(auctionId, System.currentTimeMillis());
            synchronized (executions) {
                e = new Execution(e.auctionId(), e.merchantId(), e.boughtBy(), true, e.attempts(), e.slashedMinor(), e.compensationMinor(),
                        rails.escrow.get("auction-" + auctionId));
                executions.put(auctionId, e);
                saveAuction(auctionId);
            }
        }
        return e;
    }

    private Execution executeOnce(long auctionId, String merchantId, dev.difme.exchange.rails.partner.PartnerAgentPort.ShipTo shipTo, String buyerCardRef,
                             dev.difme.exchange.rails.partner.PartnerAgentPort.Basket basket, boolean inPerson) {
        Result r = results.get(auctionId);
        if (r == null || r.award() == null) return null;
        synchronized (executions) {
            Execution done = executions.get(auctionId);
            if (done != null) return done;
            VerticalPack p = packs.get(r.pack());
            CommerceSplit s = r.award().split();
            String holdId = "auction-" + auctionId;
            long now = System.currentTimeMillis();
            Purchase waiting = purchases.get(auctionId);         // its hold is placed already
            if (waiting == null) {
                // The buyer's B is held on the buyer's card (a pre-authorisation), captured when the merchant presents the
                // partner's card; the money then waits in escrow until the dispute window closes (ADR-018)
                var card = rails.cardHolds.preAuth(cardHoldId(auctionId), "buyer-" + auctionId, s.b(), now, buyerCardRef);
                rails.escrow.holdPending(holdId, "buyer-" + auctionId, s.b());
                if (!card.authorised()) {
                    EscrowPort.Hold refunded = rails.escrow.refund(holdId);
                    EvidenceChain chain = chains.get(auctionId);
                    if (chain != null) {
                        Map<String, Object> refund = new LinkedHashMap<>();
                        refund.put("reason", "the buyer's card declined the hold (" + card.code() + ": " + card.detail() + ")");
                        refund.put("amount", refunded.refundedMinor());
                        refund.put("currency", "INR");
                        chain.append(EvidenceChain.Type.refund, EvidenceChain.Signal.Deterministic, refund);
                    }
                    metrics.counter("difme_exchange_executions_total", "pack", r.pack(), "fulfilled", "card-declined").increment();
                    purchased(auctionId);
                    Execution e = new Execution(auctionId, merchantId, 0, false, List.of(), 0, 0, refunded);
                    executions.put(auctionId, e);
                    saveAuction(auctionId);
                    return e;
                }
            }
            if (inPerson && waiting == null) {
                waiting = new Purchase(auctionId, merchantId, s.a(), Map.of());
                purchases.put(auctionId, waiting);
                saveAuction(auctionId);
            }
            if (turn(waiting, r) != null) return null;
            Map<Long, Answer> answers = waiting == null ? null : waiting.answers();
            UUID instruction = new UUID(auctionId, 0L);          // the buyer's delegated purchase instruction
            List<Failover.Candidate> ranked = r.top().stream()
                    .map(t -> new Failover.Candidate(t.nodeRef(), r.award().collateralMinor())).toList();
            Failover.Result f = Failover.run(ranked, s.a(),
                    new Failover.SlashingBps(settings(r.pack()).slashIso51Bps(), settings(r.pack()).slashOtherBps()), partner -> answers != null ? answers.get(partner).responseCode() : partnerAgents.buy(
                            new dev.difme.exchange.rails.partner.PartnerAgentPort.PurchaseOrder(instruction, auctionId, partner, merchantId, s.a(), "INR", shipTo, basket), now)
                            .responseCode());
            for (Failover.Attempt at : f.attempts()) {
                if (at.slashMinor() > 0) {        // a decline the partner answers for (FR-15) is a failed task (FR-16)
                    learn(r.pack(), at.partnerId(), 0, s.a(), Reputation.PRIOR_UNVERIFIED);
                }
            }
            long paid = paySlashes(auctionId, f);
            purchased(auctionId);
            // Bought: nothing is paid out before the dispute window closes (escrowPass). Nobody could buy: release the card.
            if (!f.fulfilled()) rails.cardHolds.voidHold(cardHoldId(auctionId), "no partner could buy");
            EscrowPort.Hold hold = f.fulfilled() ? rails.escrow.get(holdId) : rails.escrow.refund(holdId);
            if (!f.fulfilled()) {
                EvidenceChain chain = chains.get(auctionId);
                if (chain != null) {
                    Map<String, Object> refund = new LinkedHashMap<>();
                    refund.put("reason", "no partner could buy");
                    refund.put("amount", hold.refundedMinor());
                    refund.put("currency", "INR");
                    chain.append(EvidenceChain.Type.refund, EvidenceChain.Signal.Deterministic, refund);
                }
            }
            metrics.counter("difme_exchange_executions_total", "pack", r.pack(), "fulfilled", f.fulfilled() ? "yes" : "no").increment();
            Execution e = new Execution(auctionId, merchantId, f.winner(), f.fulfilled(), f.attempts(), f.totalSlashMinor(), f.fulfilled() ? 0 : paid, hold);
            executions.put(auctionId, e);
            saveAuction(auctionId);
            return e;
        }
    }

    /** The next partner to buy in person: the best ranked one without an answer, unless one has bought already. */
    private static PartnerBuys turn(Purchase p, Result r) {
        if (p == null) return null;
        for (Ranked t : r.top()) {
            Answer a = p.answers().get((long) t.nodeRef());
            if (a == null) return new PartnerBuys("PARTNER_BUYS", p.auctionId(), t.nodeRef(), p.amountMinor());
            if (dev.difme.exchange.rails.Iso8583.APPROVED.equals(a.responseCode())) return null;
        }
        return null;
    }

    /** Whose answer the exchange waits for, or null when it waits for none. */
    public PartnerBuys awaited(long auctionId) {
        Purchase p = purchases.get(auctionId);
        return p == null || executions.containsKey(auctionId) ? null : turn(p, results.get(auctionId));
    }

    /**
     * What the partner whose turn it is did: bought it ("00"), or why not, and the award goes on (the next partner's turn,
     * or its outcome). The same answer again changes nothing.
     *
     * @throws IllegalStateException when it isn't this partner's turn, or it answered otherwise before
     */
    public Execution answer(long auctionId, long partnerId, Answer answer) {
        Purchase p;
        synchronized (executions) {
            p = purchases.get(auctionId);
            if (p == null) throw new IllegalStateException("no partner of this auction buys in person");
            Answer before = p.answers().get(partnerId);
            if (before != null && !before.responseCode().equals(answer.responseCode())) throw new IllegalStateException("this partner has answered already");
            if (before == null) {
                PartnerBuys t = executions.containsKey(auctionId) ? null : turn(p, results.get(auctionId));
                if (t == null || t.partnerId() != partnerId) throw new IllegalStateException("it isn't this partner's turn");
                p = p.with(partnerId, answer);
                purchases.put(auctionId, p);
                evidence(auctionId, "partner's own purchase", Map.of("partner", partnerId, "code", answer.responseCode(),
                        "reference", answer.reference() == null ? "" : answer.reference()));
                saveAuction(auctionId);
            }
        }
        return execute(auctionId, p.merchantId(), null, null, null, true);
    }

    /**
     * The reputation used to rank a bid: the exchange's own number once the partner has an outcome on record; until
     * then the fixed cold-start prior (80). A self-reported score is ignored: it would be trivially gameable
     * (decided 2026-11-20).
     */
    public double reputationOf(String pack, int nodeRef, double selfReported) {
        return reputation.getOrDefault(pack + ":" + nodeRef, Reputation.PRIOR_UNVERIFIED);
    }

    /** The tracked value, or null when the partner has no outcome on record yet. */
    public Double trackedReputation(String pack, int nodeRef) {
        return reputation.get(pack + ":" + nodeRef);
    }

    private void learn(String pack, long nodeRef, double taskScore, long valueMinor, double coldStart) {
        VerticalPack p = packs.get(pack);
        reputation.compute(pack + ":" + nodeRef, (k, prev) -> Reputation.update(prev == null ? coldStart : prev, taskScore,
                valueMinor, p.reputationReferenceMinor(), p.reputationAlphaBase()));
        String key = pack + ":" + nodeRef;
        store.put("reputation", key, new ScoreRecord(key, reputation.get(key)));
    }

    record ServiceScoreRecord(String key, double reputation, int deliveries) {}

    /** Service requests and provider scores come back from the store; every later change is written to it. */
    private void restoreServices() {
        var json = StateStore.JSON;
        try {
            for (var n : store.load("service-request"))
                services.restore(json.treeToValue(n, dev.difme.exchange.svc.fulfil.ServiceExchange.Snapshot.class));
            for (var n : store.load("service-score")) {
                ServiceScoreRecord r = json.treeToValue(n, ServiceScoreRecord.class);
                services.restoreScore(r.key(), r.reputation(), r.deliveries());
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("service exchange state unreadable: " + e.getMessage(), e);
        }
        services.listen(new dev.difme.exchange.svc.fulfil.ServiceExchange.Listener() {
            public void saved(dev.difme.exchange.svc.fulfil.ServiceExchange.Snapshot s) {
                store.put("service-request", s.id(), s);
                if (s.held()) store.put("escrow", "request-" + s.id(), rails.escrow.get("request-" + s.id()));
            }

            public void scored(String key, double reputation, int deliveries) {
                store.put("service-score", key, new ServiceScoreRecord(key, reputation, deliveries));
            }
        });
    }

    /** The kernels the verifier node serves, or null without a verifier node. */
    public dev.difme.exchange.svc.task.VerifierKernels verifierKernels() {
        return verifierKernels;
    }

    /** The verifier node's holdout key for buyers, or null without a verifier node. */
    public dev.difme.exchange.svc.task.HoldoutKey holdoutKey() {
        return holdoutKey;
    }

    /** The TaskSpec job machine (ADR-036). */
    public dev.difme.exchange.svc.task.TaskMarket tasks() {
        return tasks;
    }

    /**
     * ADR-036: the TaskSpec market on the same escrow rails. Receipts are refused until the verifier and its appraisal
     * are wired (ReceiptCheck.NONE), so nothing settles without one; the expiry refund runs on its own timer.
     */
    private void startTasks() {
        java.util.Set<String> denied = java.util.Set.copyOf(taskDeniedProviders.orElse(List.of()));
        var reg = new dev.difme.exchange.svc.task.Registries(System::currentTimeMillis, taskReputationReference);
        registries = reg;
        java.util.function.ToDoubleFunction<String> rep = reg::score;
        Map<String, dev.difme.exchange.svc.task.TaskMarket.Hook> hooks = Map.of(
                "compliance", (t, task) -> task.provider() != null && denied.contains(task.provider()) ? "provider is on the deny list" : null,
                "reputation", (t, task) -> task.provider() != null && rep.applyAsDouble(task.provider()) < taskMinReputation
                        ? "provider reputation below " + taskMinReputation : null);
        dev.difme.exchange.svc.task.TaskMarket.ReceiptCheck receiptCheck = taskVerifierEnabled
                ? new dev.difme.exchange.svc.task.ReceiptAppraiser(dev.difme.exchange.svc.task.ReceiptAppraiser.securityModule(taskVerifierModule),
                        taskVerifierReceiptKey, taskVerifierEatKey, java.util.Set.copyOf(taskVerifierKernels.orElse(List.of())),
                        taskVerifierImage.orElse(null), System::currentTimeMillis)
                : dev.difme.exchange.svc.task.TaskMarket.ReceiptCheck.NONE;
        if (!taskVerifierEnabled) LOG.warn("tasks: no verifier node configured; every receipt is refused (difme.tasks.verifier.enabled)");
        tasks = new dev.difme.exchange.svc.task.TaskMarket(rails.escrow, partyKeys::get, receiptCheck,
                hooks, rep, System::currentTimeMillis, taskBidWindowMs);
        tasks.settledBy(rails::settled);
        taskIntegrityTms.filter(u -> !u.isBlank()).ifPresentOrElse(
                u -> tasks.watchAwards(new dev.difme.exchange.svc.task.TazamaIntegrity(u, java.time.InstantSource.system()), taskIntegrityDomain),
                () -> LOG.info("tasks: no Tazama TMS configured; awards are not scored for agent integrity (difme.tasks.integrity.tms-url)"));
        var node = new dev.difme.exchange.svc.task.GrpcVerifierPort(verifierStub);
        verifierDispatch = taskVerifierEnabled ? new dev.difme.exchange.svc.task.VerifierDispatch(tasks, node) : null;
        verifierKernels = taskVerifierEnabled ? new dev.difme.exchange.svc.task.VerifierKernels(node::kernels, System::currentTimeMillis) : null;
        holdoutKey = taskVerifierEnabled ? new dev.difme.exchange.svc.task.HoldoutKey(
                dev.difme.exchange.svc.task.HoldoutKey.securityModule(taskVerifierModule), taskVerifierHoldoutKey, System::currentTimeMillis) : null;
        java.util.List<dev.difme.exchange.svc.task.TaskEvents.Pending> unsent = new java.util.ArrayList<>();
        if (store.enabled()) {
            try {
                for (var n : store.load("task")) tasks.restore(StateStore.JSON.treeToValue(n, dev.difme.exchange.svc.task.TaskMarket.Snapshot.class));
                for (var n : store.load("agent")) reg.restore(StateStore.JSON.treeToValue(n, dev.difme.exchange.svc.task.Registries.AgentCard.class));
                for (var n : store.load("standing")) reg.restore(StateStore.JSON.treeToValue(n, dev.difme.exchange.svc.task.Registries.Standing.class));
                for (var n : store.load("validation")) reg.restore(StateStore.JSON.treeToValue(n, dev.difme.exchange.svc.task.Registries.Validation.class));
                for (var n : store.load("taskevents")) unsent.add(StateStore.JSON.treeToValue(n, dev.difme.exchange.svc.task.TaskEvents.Pending.class));
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException("stored tasks or registries are unreadable: " + e.getMessage(), e);
            }
        }
        reg.journal(new dev.difme.exchange.svc.task.Registries.Journal() {
            public void agent(dev.difme.exchange.svc.task.Registries.AgentCard c) { store.put("agent", c.agentId(), c); }

            public void standing(dev.difme.exchange.svc.task.Registries.Standing st) { store.put("standing", st.spiffeId(), st); }

            public void validation(String key, dev.difme.exchange.svc.task.Registries.Validation v) { store.put("validation", key, v); }
        });
        java.util.Optional<String> broker = taskEventsBootstrap.filter(b -> !b.isBlank());
        if (broker.isEmpty()) LOG.warn("tasks.events.v1: no broker configured; task events stay in the outbox until one is");
        dev.difme.exchange.svc.task.TaskEvents.Sink sink = broker.map(dev.difme.exchange.svc.task.TaskEvents::kafka)
                .orElse((topic, e, h) -> { throw new IllegalStateException("no broker configured (difme.tasks.events.bootstrap)"); });
        var events = new dev.difme.exchange.svc.task.TaskEvents(sink, taskEventsTopic, "/difme/exchange-svc/tasks",
                p -> store.put("taskevents", p.taskId(), p));
        taskEvents = events;
        events.resend(unsent);
        beforeStop(events::close);
        metrics.gauge("difme_task_events_queued", events, dev.difme.exchange.svc.task.TaskEvents::queued);
        tasks.listen(new dev.difme.exchange.svc.task.TaskMarket.Listener() {
            public void saved(dev.difme.exchange.svc.task.TaskMarket.Snapshot s) {
                store.put("task", s.taskId(), s);
                for (String hold : s.holds()) {
                    try {
                        store.put("escrow", hold, rails.escrow.get(hold));
                    } catch (RuntimeException absent) {
                        // not held (yet)
                    }
                }
            }

            public void transitioned(dev.difme.exchange.svc.task.TaskMarket.Transition t) {
                LOG.infof("task %s: %s -> %s%s", t.taskId(), t.from(), t.to(), t.hookVeto() == null ? "" : " (veto: " + t.hookVeto() + ")");
                var v = tasks.view(t.taskId());
                reg.outcome(t, v.maxFeeMinor(), v.collateralBondMinor());
                events.transitioned(t);
            }

            public void validated(dev.difme.exchange.svc.task.Registries.Validation v) {
                reg.validated(v);
            }
        });
        if (taskExpiryTickMs > 0) {
            var ticker = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                    t -> Thread.ofPlatform().daemon().name("task-expiry").unstarted(t));
            ticker.scheduleWithFixedDelay(() -> {
                try {
                    tasks.expireDue();
                } catch (RuntimeException e) {
                    LOG.warnf("task expiry: %s", e.toString());
                }
                if (verifierDispatch != null) verifierDispatch.sweep();
            }, taskExpiryTickMs, taskExpiryTickMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            beforeStop(ticker::shutdownNow);
        }
    }

    /** A task was submitted: send it to the verifier node now, off the request thread (the sweep catches a miss). */
    public void taskSubmitted(String taskId) {
        var d = verifierDispatch;
        if (d == null) return;
        Thread.ofVirtual().name("verifier-dispatch").start(() -> {
            try {
                d.dispatch(taskId);
            } catch (RuntimeException e) {
                LOG.warnf("task %s: not sent to the verifier node yet: %s", taskId, e.toString());
            }
        });
    }

    /** Identity, reputation and validation registries (ADR-036). */
    public dev.difme.exchange.svc.task.Registries registries() {
        return registries;
    }

    /** The tasks.events.v1 outbox. */
    public dev.difme.exchange.svc.task.TaskEvents taskEvents() {
        return taskEvents;
    }

    /** The service verticals' request-for-quotes exchange (FR-02..FR-09). */
    public dev.difme.exchange.svc.fulfil.ServiceExchange services() {
        return services;
    }

    /**
     * Registers a principal's P-256 key under {@code name} ({@code <buyer>#<thumbprint>}); false when the name is
     * already registered for another principal. The name is derived from the key, so a repeat is the same key.
     */
    public synchronized boolean registerPrincipalKey(String name, PublicKey key, String principal) {
        String prior = keyPrincipals.get(name);
        if (prior != null) return prior.equals(principal);
        partyKeys.put(name, key);
        keyPrincipals.put(name, principal);
        store.put("principalkey", name, new PrincipalKeyRecord(name, java.util.Base64.getEncoder().encodeToString(key.getEncoded()), principal));
        return true;
    }

    /** The principal a registered key belongs to, or null. */
    public String principalOfKey(String name) {
        return keyPrincipals.get(name);
    }

    /** Records the principal a task was opened for (once). */
    public void taskOpenedFor(String taskId, String principal) {
        if (taskPrincipals.putIfAbsent(taskId, principal) == null) store.put("taskprincipal", taskId, new TaskPrincipalRecord(taskId, principal));
    }

    /** The principal a task was opened for, or null when its buyer signed it itself. */
    public String taskPrincipal(String taskId) {
        return taskPrincipals.get(taskId);
    }

    public void registerPartyKey(String name, PublicKey key) {
        partyKeys.put(name, key);
        store.put("partykey", name, new KeyRecord(name, java.util.Base64.getEncoder().encodeToString(key.getEncoded())));
    }

    /**
     * Checks the fulfilment proof of an executed auction. On success the fee F goes to the exchange, the yield Y is
     * scheduled after the return window (the pack's, or that of the order's area), and a fulfillment artifact joins the evidence chain. Null when the
     * auction has no successful execution; a failed check returns the problems and changes nothing.
     */
    public Fulfilment fulfil(long auctionId, ProofOfDelivery.Proof proof) {
        Execution e = executions.get(auctionId);
        Result r = results.get(auctionId);
        if (e == null || !e.fulfilled() || r == null || r.award() == null) return null;
        synchronized (fulfilments) {
            Fulfilment done = fulfilments.get(auctionId);
            if (done != null) return done;
            CommerceSplit s = r.award().split();
            String holdId = "auction-" + auctionId;
            List<String> problems = ProofOfDelivery.check(proof, auctionId, e.merchantId(), s.a(), partyKeys);
            if (!problems.isEmpty()) return new Fulfilment(auctionId, false, problems, rails.escrow.get(holdId), 0, 0);
            EscrowPort.Hold hold = rails.escrow.get(holdId);   // fee F is paid with principal A, after capture
            VerticalPack.Waits waits = waits(auctionId, r.pack());
            long window = returnWindowOverrideMs >= 0 ? returnWindowOverrideMs : waits.returnWindowDays() * 86_400_000L;
            long tat = disputeTatOverrideMs >= 0 ? disputeTatOverrideMs : waits.disputeTatDays() * 86_400_000L;
            long payoutAt = proof.delivery().deliveredAtMs() + tat;
            long yieldAt = Math.max(proof.delivery().deliveredAtMs() + window, payoutAt);
            EvidenceChain chain = chains.get(auctionId);
            if (chain != null) {
                Map<String, Object> f = new LinkedHashMap<>();
                f.put("invoiceId", proof.invoice().invoiceId());
                f.put("merchantId", proof.invoice().merchantId());
                f.put("amount", proof.invoice().amountMinor());
                f.put("currency", "INR");
                f.put("carrier", proof.delivery().carrier());
                f.put("trackingId", proof.delivery().trackingId());
                f.put("deliveredAtMs", proof.delivery().deliveredAtMs());
                f.put("yieldReleaseAtMs", yieldAt);
                f.put("payoutAtMs", payoutAt);
                chain.append(EvidenceChain.Type.fulfillment, EvidenceChain.Signal.Attested, f);
            }
            learn(r.pack(), e.boughtBy(), 100, s.a(), Reputation.PRIOR_UNVERIFIED);   // delivered: a successful task
            int delivered = deliveries.merge(r.pack() + ":" + e.boughtBy(), 1, Integer::sum);
            store.put("deliveries", r.pack() + ":" + e.boughtBy(), new CountRecord(r.pack() + ":" + e.boughtBy(), delivered));
            Fulfilment ok = new Fulfilment(auctionId, true, List.of(), hold, yieldAt, payoutAt);
            fulfilments.put(auctionId, ok);
            saveAuction(auctionId);
            metrics.counter("difme_exchange_fulfilments_total", "pack", r.pack()).increment();
            return ok;
        }
    }

    /**
     * How long an order's money waits after its proof: as its area says (pay it for me, ADR-052), else as the pack says.
     * The area is the one in the recorded intent, so it can't change after the auction opened and outlives a restart.
     */
    VerticalPack.Waits waits(long auctionId, String pack) {
        EvidenceChain chain = chains.get(auctionId);
        Object area = chain == null || chain.artifacts().isEmpty() ? null : chain.artifacts().getFirst().payload().get("area");
        VerticalPack.Waits own = packs.get(pack).waits(area);
        return own != null ? own : new VerticalPack.Waits(settings(pack).returnWindowDays(), packs.get(pack).disputeTatDays());
    }

    /**
     * A completed return. Two legs, as in FR-01: the merchant refunds A·r to the buying partner's card, which the
     * exchange claws back once the partner was paid; the buyer gets B·r at once, made of that A·r, the frozen yield Y·r
     * (refunded from escrow) and the fee F·r (reversed). The partner is made whole and loses only the yield on what came
     * back.
     */
    public record Return(long auctionId, int fractionBps, long buyerRefundMinor, long merchantRefundMinor, long partnerClawbackMinor,
                         long yieldVoidedMinor, long feeReversedMinor, EscrowPort.Hold escrow) {}

    private Map<Long, Return> returns;

    /**
     * Where a buyer's request to return an order stands. A request nobody confirms in time lapses by itself, unless the
     * buyer said it was sent back (DISPUTED): then the money waits until the store confirms or a person at the exchange
     * decides (DECIDED_REFUND, DECIDED_KEEP).
     */
    public enum ReturnState { OPEN, DISPUTED, CONFIRMED, WITHDRAWN, LAPSED, DECIDED_REFUND, DECIDED_KEEP }

    /** The buyer sent it back and the store doesn't confirm: the courier and its tracking number, for whoever decides. */
    public record ReturnDispute(String carrier, String trackingRef, long openedAtMs) {}

    /** A person's decision on a dispute. The reason is shown to the buyer; {@code by} is not. */
    public record ReturnDecision(boolean refund, String by, String reason, long atMs) {}

    /**
     * The buyer wants to send an order back, in full or in part. Nothing is refunded yet: the pay-out and the yield wait
     * until the store confirms (its signed credit note, {@link #confirmReturn}), the buyer withdraws, or confirmByMs passes.
     */
    public record ReturnRequest(long auctionId, int fractionBps, long openedAtMs, long confirmByMs, ReturnState state,
                                ReturnDispute dispute, ReturnDecision decision) {
        ReturnRequest in(ReturnState s) {
            return new ReturnRequest(auctionId, fractionBps, openedAtMs, confirmByMs, s, dispute, decision);
        }

        ReturnRequest disputed(ReturnDispute d) {
            return new ReturnRequest(auctionId, fractionBps, openedAtMs, confirmByMs, ReturnState.DISPUTED, d, null);
        }

        ReturnRequest decided(ReturnDecision d) {
            return new ReturnRequest(auctionId, fractionBps, openedAtMs, confirmByMs,
                    d.refund() ? ReturnState.DECIDED_REFUND : ReturnState.DECIDED_KEEP, dispute, d);
        }

        /** The request as it stands at a time: an open one past its time has lapsed. */
        ReturnRequest at(long nowMs) {
            return state == ReturnState.OPEN && nowMs >= confirmByMs ? in(ReturnState.LAPSED) : this;
        }
    }

    /** What the store's credit note came to: the refund, or why it was not accepted (nothing changed). */
    public record ReturnOutcome(List<String> problems, Return refund) {}

    private Map<Long, ReturnRequest> returnRequests;

    /** How long the store has to confirm a return before the partner is paid after all. */
    @ConfigProperty(name = "difme.exchange.return-confirm-days", defaultValue = "14") int returnConfirmDays;

    /**
     * Opens a return inside the pack's return window, after an accepted proof of delivery. Repeating an open request is
     * answered with it. Null before delivery; refused after the window, for a second return, or while another is open.
     */
    public ReturnRequest requestReturn(long auctionId, int fractionBps, long nowMs) {
        if (fractionBps <= 0 || fractionBps > 10_000) throw new IllegalArgumentException("fractionBps must be 1..10000");
        synchronized (fulfilments) {
            Fulfilment f = fulfilments.get(auctionId);
            if (f == null) return null;
            if (returns.containsKey(auctionId)) throw new IllegalStateException("this order already has a return");
            ReturnRequest open = openReturn(auctionId, nowMs);
            if (open != null) {
                if (open.fractionBps() == fractionBps) return open;
                throw new IllegalStateException("a return of " + open.fractionBps() + " basis points is already open");
            }
            if (nowMs >= f.yieldReleaseAtMs()) throw new IllegalStateException("the return window has closed");
            ReturnRequest q = new ReturnRequest(auctionId, fractionBps, nowMs, nowMs + returnConfirmDays * 86_400_000L, ReturnState.OPEN, null, null);
            returnRequests.put(auctionId, q);
            evidence(auctionId, "return requested", Map.of("fractionBps", fractionBps, "confirmByMs", q.confirmByMs()));
            saveAuction(auctionId);
            return q;
        }
    }

    /** The buyer keeps the goods after all: the pay-out goes on. Null when no return is open. */
    public ReturnRequest withdrawReturn(long auctionId, long nowMs) {
        synchronized (fulfilments) {
            ReturnRequest open = openReturn(auctionId, nowMs);
            if (open == null) return null;
            ReturnRequest q = open.in(ReturnState.WITHDRAWN);
            returnRequests.put(auctionId, q);
            evidence(auctionId, "return withdrawn", Map.of("atMs", nowMs));
            saveAuction(auctionId);
            return q;
        }
    }

    /**
     * The store has the goods back: checks its signed credit note and refunds. The window may have closed since the
     * request was opened. Null when no return is open.
     */
    public ReturnOutcome confirmReturn(long auctionId, ProofOfReturn.CreditNote note, long nowMs) {
        synchronized (fulfilments) {
            ReturnRequest open = openReturn(auctionId, nowMs);
            if (open == null) return null;
            List<String> problems = ProofOfReturn.check(note, auctionId, executions.get(auctionId).merchantId(),
                    returnedPrincipal(auctionId, open.fractionBps()), partyKeys);
            if (!problems.isEmpty()) return new ReturnOutcome(problems, null);
            Map<String, Object> basis = new LinkedHashMap<>();
            basis.put("creditNoteId", note.creditNoteId());
            basis.put("merchantId", note.merchantId());
            basis.put("receivedAtMs", note.receivedAtMs());
            return new ReturnOutcome(List.of(), refundReturn(auctionId, open.in(ReturnState.CONFIRMED), basis));
        }
    }

    /**
     * The buyer sent the goods back and the store hasn't confirmed: the request no longer lapses, and a person at the
     * exchange decides unless the store confirms first. Repeating it is answered with the dispute as it stands. Null when
     * no return is open.
     */
    public ReturnRequest disputeReturn(long auctionId, String carrier, String trackingRef, long nowMs) {
        synchronized (fulfilments) {
            ReturnRequest open = openReturn(auctionId, nowMs);
            if (open == null || open.state() == ReturnState.DISPUTED) return open;
            ReturnRequest q = open.disputed(new ReturnDispute(carrier, trackingRef, nowMs));
            returnRequests.put(auctionId, q);
            evidence(auctionId, "return disputed", Map.of("carrier", carrier, "trackingRef", trackingRef));
            saveAuction(auctionId);
            metrics.counter("difme_exchange_return_disputes_total", "pack", results.get(auctionId).pack()).increment();
            return q;
        }
    }

    /**
     * A person decides a dispute: refund the buyer out of escrow, or keep the sale and let the pay-out go on. The store's
     * refund to the partner's card is then still owed (the evidence says so): the partner claims it from the store or its
     * own bank. Null when nothing is disputed.
     */
    public ReturnRequest decideReturn(long auctionId, ReturnDecision d) {
        synchronized (fulfilments) {
            ReturnRequest open = openReturn(auctionId, d.atMs());
            if (open == null || open.state() != ReturnState.DISPUTED) return null;
            if (d.refund() && payouts.containsKey(auctionId)) throw new IllegalStateException("the partner is already paid: escrow can't refund this");
            ReturnRequest q = open.decided(d);
            Map<String, Object> basis = new LinkedHashMap<>();
            basis.put("decidedBy", d.by());
            basis.put("reason", d.reason());
            if (d.refund()) {
                basis.put("merchantStillOwesPartner", returnedPrincipal(auctionId, open.fractionBps()));
                refundReturn(auctionId, q, basis);
            } else {
                returnRequests.put(auctionId, q);
                evidence(auctionId, "return refused", basis);
                saveAuction(auctionId);
            }
            return q;
        }
    }

    /** The share of the principal A the store refunds for a return of fractionBps. */
    long returnedPrincipal(long auctionId, int fractionBps) {
        return Math.round(results.get(auctionId).award().split().a() * (fractionBps / 10_000.0));
    }

    /** The return that still waits, for the store or for a decision, or null. */
    ReturnRequest openReturn(long auctionId, long nowMs) {
        ReturnRequest q = returnRequest(auctionId, nowMs);
        return q != null && (q.state() == ReturnState.OPEN || q.state() == ReturnState.DISPUTED) ? q : null;
    }

    /** The newest return request of an order as it stands now, or null. */
    public ReturnRequest returnRequest(long auctionId, long nowMs) {
        ReturnRequest q = returnRequests.get(auctionId);
        return q == null ? null : q.at(nowMs);
    }

    /** Refunds a return; {@code request} is its final state and {@code basis} what the refund rests on, for the evidence. */
    private Return refundReturn(long auctionId, ReturnRequest request, Map<String, Object> basis) {
        int fractionBps = request.fractionBps();
        Result r = results.get(auctionId);
        synchronized (returns) {
            if (returns.containsKey(auctionId)) throw new IllegalStateException("this order already has a return");
            CommerceSplit s = r.award().split();
            long merchant = returnedPrincipal(auctionId, fractionBps);
            long yieldBack = Math.round(s.yield() * (fractionBps / 10_000.0));
            long feeBack = Math.round(s.fee() * (fractionBps / 10_000.0));
            String holdId = "auction-" + auctionId;
            // Before the pay-out (ADR-018) the buyer's whole share B·r comes back out of escrow (before capture: the card
            // is captured for less), and the partner keeps the merchant's refund in place of that part of A: no clawback.
            // After the pay-out, as before: the yield from escrow, A·r clawed back from the partner, F·r reversed.
            boolean beforePayout = !payouts.containsKey(auctionId);
            long fromEscrow = beforePayout ? merchant + yieldBack + feeBack : yieldBack;
            EscrowPort.Hold hold = fromEscrow > 0 ? rails.escrow.refund(holdId, "return", fromEscrow) : rails.escrow.get(holdId);
            Return ret = new Return(auctionId, fractionBps, merchant + yieldBack + feeBack, merchant, beforePayout ? 0 : merchant, yieldBack, feeBack, hold);
            EvidenceChain chain = chains.get(auctionId);
            if (chain != null) {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("fractionBps", fractionBps);
                p.put("buyerRefund", ret.buyerRefundMinor());
                p.put("merchantRefundToPartner", merchant);
                p.put("partnerClawback", ret.partnerClawbackMinor());
                p.put("yieldVoided", yieldBack);
                p.put("feeReversed", feeBack);
                p.put("currency", "INR");
                p.putAll(basis);
                chain.append(EvidenceChain.Type.refund, EvidenceChain.Signal.Attested, p);
            }
            returns.put(auctionId, ret);
            returnRequests.put(auctionId, request);
            // The partner earns no yield on what came back: the winning mandate's tally and history go down too.
            Long winnerMandate = r.award().mandateId();
            MandateState wm = winnerMandate == null ? null : mandates.get(winnerMandate);
            if (wm != null && yieldBack > 0) {
                wm.yieldEarnedMinor().addAndGet(-yieldBack);
                wm.yieldByDay().merge(istDay(), -yieldBack, Long::sum);
                saveMandate(winnerMandate);
            }
            saveAuction(auctionId);
            metrics.counter("difme_exchange_returns_total", "pack", r.pack()).increment();
            return ret;
        }
    }

    /** The checked proof of delivery of an auction's order, or null before one was submitted. */
    public Fulfilment fulfilment(long auctionId) {
        return fulfilments.get(auctionId);
    }

    public Return returned(long auctionId) {
        return returns.get(auctionId);
    }

    /** Releases the yield Y once the return window has passed. Null when there is no accepted fulfilment. */
    public EscrowPort.Hold settle(long auctionId, long nowMs) {
        synchronized (fulfilments) { return settleNow(auctionId, nowMs); }
    }

    private EscrowPort.Hold settleNow(long auctionId, long nowMs) {
        Fulfilment f = fulfilments.get(auctionId);
        Result r = results.get(auctionId);
        Execution e = executions.get(auctionId);
        if (f == null || r == null || e == null) return null;
        if (nowMs < f.yieldReleaseAtMs()) throw new IllegalStateException("return window open for another " + (f.yieldReleaseAtMs() - nowMs) + " ms");
        if (openReturn(auctionId, nowMs) != null) throw new IllegalStateException("a return is open: neither confirmed by the store nor decided");
        if (!payouts.containsKey(auctionId)) {
            EscrowPort.Hold h = rails.escrow.get("auction-" + auctionId);
            if (h.state() != EscrowPort.State.REFUNDED) throw new IllegalStateException("not paid out yet (the dispute window is open or the buyer's card is not presented)");
            return h;                                    // all of it came back before capture: nothing to settle
        }
        Return ret = returns.get(auctionId);
        long y = r.award().split().yield() - (ret == null ? 0 : ret.yieldVoidedMinor());   // only the yield on what was kept
        String holdId = "auction-" + auctionId;
        EscrowPort.Hold h = y > 0 ? rails.escrow.release(holdId, "yield", "partner-" + e.boughtBy(), y) : rails.escrow.get(holdId);
        saveAuction(auctionId);
        return h;
    }

    /**
     * The operator's order list: the newest closed auctions of a pack (all packs when null) with where each order
     * stands, from the exchange's own records. State: NO_MATCH, AWARDED (not bought yet), FAILED (nobody could buy;
     * buyer refunded), BOUGHT, DELIVERED, RETURN_DISPUTED (waits for the operator), RETURNED / PARTLY_RETURNED, SETTLED (yield released).
     */
    public List<Map<String, Object>> orders(String pack, String state, int limit) {
        List<Result> all;
        synchronized (results) { all = new ArrayList<>(results.values()); }
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = all.size() - 1; i >= 0 && out.size() < limit; i--) {
            Result r = all.get(i);
            if (pack != null && !pack.equals(r.pack())) continue;
            Map<String, Object> row = orderRow(r);
            if (state == null || state.equals(row.get("state"))) out.add(row);
        }
        return out;
    }

    /** Counts and money totals over every order the exchange still holds (minor units). */
    public Map<String, Object> orderTotals(String pack) {
        List<Result> all;
        synchronized (results) { all = new ArrayList<>(results.values()); }
        Map<String, Long> byState = new java.util.TreeMap<>();
        long gmv = 0, fees = 0, yields = 0, refunds = 0, saved = 0;
        for (Result r : all) {
            if (pack != null && !pack.equals(r.pack())) continue;
            Map<String, Object> row = orderRow(r);
            byState.merge((String) row.get("state"), 1L, Long::sum);
            Execution e = executions.get(r.auctionId());
            if (e != null && e.fulfilled() && r.award() != null) {
                CommerceSplit s = r.award().split();
                gmv += s.b(); fees += s.fee(); yields += s.yield(); saved += s.buyerSaves();
            }
            Return ret = returns.get(r.auctionId());
            if (ret != null) { refunds += ret.buyerRefundMinor(); fees -= ret.feeReversedMinor(); yields -= ret.yieldVoidedMinor(); }
        }
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("orders", byState.values().stream().mapToLong(Long::longValue).sum());
        t.put("byState", byState);
        t.put("boughtMinor", gmv);
        t.put("buyersSavedMinor", saved);
        t.put("feesMinor", fees);
        t.put("partnerYieldMinor", yields);
        t.put("refundedMinor", refunds);
        return t;
    }

    private Map<String, Object> orderRow(Result r) {
        Map<String, Object> row = new LinkedHashMap<>();
        long id = r.auctionId();
        Execution e = executions.get(id);
        Fulfilment f = fulfilments.get(id);
        Return ret = returns.get(id);
        ReturnRequest waiting = openReturn(id, System.currentTimeMillis());
        EscrowPort.Hold hold = null;
        try { hold = rails.escrow.get("auction-" + id); } catch (IllegalArgumentException none) { /* not executed */ }
        String state = r.award() == null ? "NO_MATCH" : e == null ? "AWARDED" : !e.fulfilled() ? "FAILED" : f == null || !f.verified() ? "BOUGHT"
                : ret != null ? (ret.fractionBps() >= 10_000 ? "RETURNED" : "PARTLY_RETURNED")
                : waiting != null && waiting.state() == ReturnState.DISPUTED ? "RETURN_DISPUTED"
                : hold != null && hold.state() == EscrowPort.State.SETTLED ? "SETTLED" : "DELIVERED";
        row.put("auctionId", id);
        row.put("pack", r.pack());
        row.put("closedAtMs", r.closedAtMs());
        row.put("state", state);
        if (waiting != null) row.put("return", waiting);
        row.put("ranked", r.ranked());
        EvidenceChain chain = chains.get(id);
        if (chain != null && !chain.artifacts().isEmpty()) {
            Object merchant = chain.artifacts().getFirst().payload().get("merchant");
            if (merchant != null) row.put("merchant", merchant);
        }
        if (r.award() != null) {
            CommerceSplit s = r.award().split();
            row.put("winnerNode", r.award().winner().nodeRef());
            if (r.award().mandateId() != null) row.put("mandateId", r.award().mandateId());
            row.put("tier", r.award().tier().name());
            row.put("aMinor", s.a()); row.put("yieldMinor", s.yield()); row.put("feeMinor", s.fee()); row.put("bMinor", s.b());
        }
        if (e != null) {
            row.put("boughtBy", e.boughtBy());
            row.put("failovers", Math.max(0, e.attempts().size() - 1));
            row.put("slashedMinor", e.slashedMinor());
            row.put("compensationMinor", e.compensationMinor());
        }
        if (f != null && f.verified()) { row.put("yieldReleaseAtMs", f.yieldReleaseAtMs()); row.put("payoutAtMs", f.payoutAtMs()); }
        var card = rails.cardHolds.get(cardHoldId(id));
        if (card != null) row.put("cardHold", Map.of("state", card.state().name(), "amountMinor", card.amountMinor(),
                "capturedMinor", card.capturedMinor(), "validUntilMs", card.validUntilMs(), "extensions", card.extensions(), "code", card.code()));
        if (ret != null) row.put("refundedMinor", ret.buyerRefundMinor());
        if (hold != null) row.put("escrow", Map.of("state", hold.state().name(), "heldMinor", hold.heldMinor(),
                "releasedMinor", hold.releasedMinor(), "refundedMinor", hold.refundedMinor()));
        return row;
    }

    /** Buying partners the exchange knows (through their mandates): tier, deliveries, reputation, mandates, yield. */
    public List<Map<String, Object>> partners(String pack) {
        Map<Integer, Map<String, Object>> byNode = new java.util.TreeMap<>();
        mandates.forEach((id, m) -> {
            if (!m.pack().equals(pack)) return;
            Map<String, Object> p = byNode.computeIfAbsent(m.nodeRef(), n -> {
                Map<String, Object> x = new LinkedHashMap<>();
                x.put("nodeRef", n);
                x.put("partnerRef", m.terms().partnerRef());
                x.put("tier", tierOf(pack, n).name());
                x.put("verifiedDeliveries", verifiedDeliveries(pack, n));
                x.put("reputation", trackedReputation(pack, n));
                x.put("mandates", 0); x.put("activeMandates", 0); x.put("awards", 0);
                x.put("yieldEarnedMinor", 0L); x.put("budgetLeftMinor", 0L); x.put("depositMinor", 0L);
                return x;
            });
            p.merge("mandates", 1, (a, b) -> (Integer) a + (Integer) b);
            if (m.standing()) p.merge("activeMandates", 1, (a, b) -> (Integer) a + (Integer) b);
            p.merge("awards", m.awards().get(), (a, b) -> (Integer) a + (Integer) b);
            p.merge("yieldEarnedMinor", m.yieldEarnedMinor().get(), (a, b) -> (Long) a + (Long) b);
            if (m.status().get() != MandateStatus.REVOKED) {
                p.merge("budgetLeftMinor", m.budgetLeftMinor().get(), (a, b) -> (Long) a + (Long) b);
                Deposits.Deposit d = deposits.get(id);
                p.merge("depositMinor", d == null ? 0L : d.leftMinor(), (a, b) -> (Long) a + (Long) b);
            }
        });
        return new ArrayList<>(byNode.values());
    }

    public Result result(long auctionId) {
        return results.get(auctionId);
    }

    public Execution execution(long auctionId) {
        return executions.get(auctionId);
    }

    static String cardHoldId(long auctionId) { return "escrow-auction-" + auctionId; }

    /** What one escrow pass did to one order (for the operator and the cluster check). */
    public record EscrowStep(long auctionId, String action, String code, String detail) {}

    /**
     * The buyers' card holds behind the escrow (ADR-018, owner 2026-12-05/06), once per pass for every bought order.
     * The hold is captured when the merchant presents the partner's card ({@link #presented}), not here, except:
     * <ol>
     * <li>not presented yet and the hold about to lapse: the scheme's zero-amount extension (Mastercard; Visa has none,
     *     see ADR-018); if the issuer declines it, capture now while the hold is still valid;</li>
     * <li>everything came back before capture (a full return): void the hold;</li>
     * <li>captured and the dispute window closed (payoutAtMs after delivery): pay principal A (less any merchant refund
     *     the partner kept) to the partner and fee F to the exchange out of escrow. An open return holds this back;</li>
     * <li>paid out and the return window closed too: release the yield Y to the partner.</li>
     * </ol>
     * A step the card network or the hub cannot answer now is tried again on the next pass.
     */
    public List<EscrowStep> escrowPass(long nowMs) {
        List<EscrowStep> done = new ArrayList<>();
        returnDeposits(nowMs);
        for (Execution e : List.copyOf(executions.values())) {
            if (!e.fulfilled()) continue;
            long id = e.auctionId();
            var card = rails.cardHolds.get(cardHoldId(id));
            if (card == null) continue;
            try {
                synchronized (fulfilments) {
                    if (!payouts.containsKey(id)) escrowStep(e, card, nowMs, done);
                    if (payouts.containsKey(id)) releaseYield(id, nowMs, done);
                }
            } catch (RuntimeException ex) {
                done.add(new EscrowStep(id, "retry", "91", ex.getMessage()));
                LOG.warnf("escrow %d: %s (next pass)", id, ex.toString());
            }
        }
        return done;
    }

    /** The partner's yield Y leaves escrow once the return window has closed and no return is open; once. */
    private void releaseYield(long id, long nowMs, List<EscrowStep> done) {
        Fulfilment f = fulfilments.get(id);
        if (f == null || !f.verified() || nowMs < f.yieldReleaseAtMs() || openReturn(id, nowMs) != null) return;
        EscrowPort.Hold before = rails.escrow.get("auction-" + id);
        if (before.remainingMinor() == 0) return;
        long paid = settleNow(id, nowMs).releasedMinor() - before.releasedMinor();
        if (paid <= 0) return;
        done.add(new EscrowStep(id, "yield", "00", "yield " + paid + " to partner-" + executions.get(id).boughtBy()));
        evidence(id, "yield released", Map.of("yield", paid, "partner", executions.get(id).boughtBy(), "currency", "INR"));
        saveAuction(id);
    }

    private void escrowStep(Execution e, dev.difme.exchange.rails.CardHoldPort.CardHold card, long nowMs, List<EscrowStep> done) {
        long id = e.auctionId();
        String holdId = "auction-" + id, cardId = cardHoldId(id);
        Fulfilment f = fulfilments.get(id);
        Result r = results.get(id);
        boolean windowClosed = f != null && f.verified() && nowMs >= f.payoutAtMs();
        boolean returning = openReturn(id, nowMs) != null;                // the pay-out waits for the store
        EscrowPort.Hold escrow = rails.escrow.get(holdId);
        if (card.authorised() && escrow.remainingMinor() == 0) {          // all of B came back before capture
            var v = rails.cardHolds.voidHold(cardId, "returned before capture");
            done.add(new EscrowStep(id, "void", v.code(), v.detail()));
            saveAuction(id);
            return;
        }
        long margin = Math.min(cardHoldExtendMarginMs, rails.cardHolds.validityMs() / 2);
        if (card.authorised() && nowMs > card.validUntilMs()) {               // missed its renewal: the issuer released it
            capture(id, cardId, escrow, nowMs, true, done);
            return;
        }
        if (card.authorised() && nowMs >= card.validUntilMs() - margin) {
            boolean visa = rails.cardHolds.reauthorises();
            var x = rails.cardHolds.extend(cardId, nowMs);
            done.add(new EscrowStep(id, visa ? "reauthorise" : "extend", x.code(), x.detail()));
            evidence(id, visa ? "card hold re-authorised" : "card hold extension", Map.of("approved", x.approved(), "code", x.code(),
                    "extensions", x.extensions(), "validUntilMs", x.validUntilMs(), "networkRef", x.ref()));
            // Mastercard, extension declined: capture early, keep it in escrow (owner). Visa, re-authorisation declined:
            // no capture before the goods are presented (Core Rules 1.5.6.1); the old hold stands and the next pass tries
            // again until it lapses, which is then an operator case.
            if (!x.approved() && !visa) capture(id, cardId, escrow, nowMs, true, done);
            else saveAuction(id);
        }
        card = rails.cardHolds.get(cardId);
        if (card.state() == dev.difme.exchange.rails.CardHoldPort.State.CAPTURED && windowClosed && !returning) payOut(e, r, card, nowMs, done);
    }

    /**
     * The merchant presented the buying partner's card (with the approval for a sale, or later at shipment): the
     * exchange presents the buyer's at once, capturing what is left of B into escrow (ADR-018, owner 2026-12-06). Pay-out
     * still waits for the dispute window. Idempotent; null when the auction has no successful execution.
     */
    public EscrowStep presented(long auctionId, long nowMs) {
        Execution e = executions.get(auctionId);
        String cardId = cardHoldId(auctionId);
        if (e == null || !e.fulfilled() || rails.cardHolds.get(cardId) == null) return null;
        List<EscrowStep> done = new ArrayList<>();
        synchronized (fulfilments) {
            var card = rails.cardHolds.get(cardId);
            if (card.state() == dev.difme.exchange.rails.CardHoldPort.State.CAPTURED) {
                return new EscrowStep(auctionId, "capture", "00", "already captured");
            }
            if (!card.authorised()) return new EscrowStep(auctionId, "capture", card.code(), "the buyer's hold is " + card.state());
            EscrowPort.Hold escrow = rails.escrow.get("auction-" + auctionId);
            evidence(auctionId, "merchant presented the partner's card", Map.of("atMs", nowMs));
            if (escrow.remainingMinor() == 0) {                     // all of B came back first: nothing to present
                var v = rails.cardHolds.voidHold(cardId, "returned before presentment");
                saveAuction(auctionId);
                return new EscrowStep(auctionId, "void", v.code(), v.detail());
            }
            capture(auctionId, cardId, escrow, nowMs, false, done);
        }
        return done.get(done.size() - 1);
    }

    private void capture(long id, String cardId, EscrowPort.Hold escrow, long nowMs, boolean early, List<EscrowStep> done) {
        var c = rails.cardHolds.capture(cardId, escrow.remainingMinor(), nowMs);
        done.add(new EscrowStep(id, early ? "capture-early" : "capture", c.code(), c.detail()));
        switch (c.state()) {
            case CAPTURED -> {
                rails.escrow.fund("auction-" + id);
                evidence(id, "card hold captured", Map.of("amount", c.capturedMinor(), "early", early, "currency", "INR"));
                metrics.counter("difme_exchange_card_holds_total", "outcome", early ? "captured-early" : "captured").increment();
            }
            case VOIDED -> {   // lapsed at the issuer before capture: the buyer was never charged; an operator must look
                rails.escrow.refund("auction-" + id);
                evidence(id, "card hold lapsed", Map.of("code", c.code(), "detail", c.detail()));
                metrics.counter("difme_exchange_card_holds_total", "outcome", "lapsed").increment();
                LOG.errorf("escrow %d: the buyer's card hold lapsed before capture; the partner is unpaid: operator action", id);
            }
            default -> metrics.counter("difme_exchange_card_holds_total", "outcome", "capture-declined").increment();
        }
        saveAuction(id);
    }

    private void payOut(Execution e, Result r, dev.difme.exchange.rails.CardHoldPort.CardHold card, long nowMs, List<EscrowStep> done) {
        long id = e.auctionId();
        String holdId = "auction-" + id;
        CommerceSplit s = r.award().split();
        Return ret = returns.get(id);
        long principal = s.a() - (ret == null ? 0 : ret.merchantRefundMinor());     // the partner kept the merchant's refund
        long fee = s.fee() - (ret == null ? 0 : ret.feeReversedMinor());
        if (principal > 0) rails.escrow.release(holdId, "principal", "partner-" + e.boughtBy(), principal);
        if (fee > 0) rails.escrow.release(holdId, "fee", "exchange", fee);
        Payout p = new Payout(id, card.capturedMinor(), principal, fee, nowMs);
        payouts.put(id, p);
        done.add(new EscrowStep(id, "payout", "00", "principal " + principal + " to partner-" + e.boughtBy() + ", fee " + fee));
        evidence(id, "pay-out after capture", Map.of("principal", principal, "fee", fee, "partner", e.boughtBy(), "currency", "INR"));
        saveAuction(id);
    }

    public Payout payout(long auctionId) { return payouts.get(auctionId); }

    private void evidence(long auctionId, String what, Map<String, Object> details) {
        EvidenceChain chain = chains.get(auctionId);
        if (chain == null) return;
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("event", what);
        p.putAll(details);
        chain.append(EvidenceChain.Type.settlement, EvidenceChain.Signal.Deterministic, p);
    }

    private final SimParties simParties = new SimParties(this);

    /** The simulated merchant and carrier (dev and verification clusters only; see ExchangeResource.simDelivery). */
    SimParties simParties() {
        return simParties;
    }

    public boolean isOpen(long auctionId) {
        return openAuctions.containsKey(auctionId);
    }

    /** Engine thread: copy the winner plus hot backups (PRD: silent failover) out of the reusable book. */
    private void onClosed(String pack, int backups, long auctionId, Ranking closed) {
        onClosed(pack, backups, auctionId, closed, false);
    }

    private static final Ranking NO_BIDS = new Ranking() {
        @Override public int ranked() { return 0; }
        @Override public int node(int rank) { throw new IndexOutOfBoundsException(rank); }
        @Override public long ask(int rank) { throw new IndexOutOfBoundsException(rank); }
        @Override public double score(int rank) { throw new IndexOutOfBoundsException(rank); }
    };

    /**
     * ADR-018: closes, with no award, every auction the engine lost (see {@link LostOpens}). On the egress agent's
     * thread, the one that applies the engine's closes, so a lost auction and its close are never applied at once.
     */
    private void closeLost(long nowMs) {
        lostOpens.due(nowMs, id -> {
            String pack = openAuctions.get(id);
            if (pack == null) return;                 // closed meanwhile (or a book order): nothing lost
            LOG.warnf("auction %d (%s) lost by the matching cluster (no close %d ms after its window): closed with no award",
                    id, pack, clusterLostAfterMs);
            metrics.counter("difme_exchange_auctions_lost_total", "pack", pack).increment();
            onClosed(pack, settings(pack).backups(), id, NO_BIDS, true);
        });
    }

    private void onClosed(String pack, int backups, long auctionId, Ranking closed, boolean lost) {
        int ranked = closed.ranked();
        List<Ranked> top = new ArrayList<>(1 + backups);
        for (int r = 0; r < ranked && top.size() <= backups; r++) {
            int node = closed.node(r);         // a partner counts once, by its best bid: it can't be its own backup
            if (top.stream().noneMatch(t -> t.nodeRef() == node)) top.add(new Ranked(node, closed.ask(r), closed.score(r)));
        }
        Terms t = terms.remove(auctionId);
        contexts.remove(auctionId);
        Map<Integer, Long> bound = bidMandates.get(auctionId);
        if (bound != null && !top.isEmpty() && t != null) {        // before the bids are let go: a deposit is never free between
            Map<Integer, Long> answering = new LinkedHashMap<>();
            for (Ranked r : top) if (bound.containsKey(r.nodeRef())) answering.put(r.nodeRef(), bound.get(r.nodeRef()));
            if (!answering.isEmpty()) {
                AwaitingPurchase a = new AwaitingPurchase(auctionId, answering, System.currentTimeMillis());
                awaitingPurchase.put(auctionId, a);
                store.put("awaiting", auctionId, a);
            }
        }
        bidMandates.remove(auctionId);
        Award award = null;
        if (!top.isEmpty() && t != null) {
            VerticalPack p = packs.get(pack);
            Ranked w = top.get(0);
            CommerceSplit split = CommerceSplit.of(t.listMinor(), t.discountBps(), w.askMinor(), t.feeMinor(), p.guaranteeFundBps());
            Risk.Tier tier = tierOf(pack, w.nodeRef());
            long collateral = Risk.requiredCollateral(split.a(), p.collateral().alpha(), p.collateral().gammaRev(),
                    tier, p.collateral().minMinor());
            // Draw the card price A from the winner's mandate budget (it was checked against the budget at bid time;
            // a concurrent award on the same mandate can still race, so never let it go negative).
            Long mandateId = bound == null ? null : bound.get(w.nodeRef());
            MandateState ms = mandateId == null ? null : mandates.get(mandateId);
            award = new Award(w, split, collateral, tier, ms == null ? null : mandateId);
            if (ms != null) {
                ms.budgetLeftMinor().updateAndGet(left -> Math.max(0, left - split.a()));
                ms.awards().incrementAndGet();
                ms.yieldEarnedMinor().addAndGet(split.yield());
                ms.yieldByDay().merge(istDay(), split.yield(), Long::sum);
                saveMandate(mandateId);
            }
        }
        EvidenceChain chain = chains.get(auctionId);
        if (chain != null) {
            Map<String, Object> auth = new LinkedHashMap<>();
            auth.put("ranked", ranked);
            List<Object> ranking = new ArrayList<>();
            for (Ranked r : top) ranking.add(Map.of("nodeRef", r.nodeRef(), "askMinor", r.askMinor(),
                    "scoreMicros", Math.round(r.score() * 1_000_000)));          // canonical JSON is integers only
            auth.put("ranking", ranking);
            if (award != null) {
                auth.put("winnerNode", award.winner().nodeRef());
                auth.put("a", award.split().a());
                auth.put("yield", award.split().yield());
                auth.put("fee", award.split().fee());
                auth.put("amount", award.split().b());                          // B, what the buyer authorises
                auth.put("currency", "INR");
                auth.put("buyerSaves", award.split().buyerSaves());
                auth.put("collateralMinor", award.collateralMinor());
                auth.put("winnerTier", award.tier().name());
            }
            chain.append(EvidenceChain.Type.authorization, EvidenceChain.Signal.Deterministic, auth);
            if (sealAsync) {
                var f = java.util.concurrent.CompletableFuture.runAsync(() -> seal(pack, auctionId, chain), sealer);
                pendingSeals.put(auctionId, f);
                f.whenComplete((v, e) -> pendingSeals.remove(auctionId));      // runs at once if already done
            } else {
                seal(pack, auctionId, chain);
            }
        }
        Result result = new Result(auctionId, pack, ranked, List.copyOf(top), award, System.currentTimeMillis(), lost);
        results.put(auctionId, result);
        for (AuctionListener l : listeners) {
            try {
                l.closed(result);
            } catch (RuntimeException e) {
                LOG.warnf("auction listener failed on close %d: %s", auctionId, e.toString());
            }
        }
        openAuctions.remove(auctionId);
        if (lostOpens != null) lostOpens.forget(auctionId);
        saveAuction(auctionId);
        metrics.counter("difme_exchange_auctions_closed_total", "pack", pack, "matched", ranked > 0 ? "yes" : "no").increment();
    }

    /** Parses "partner:PAN:MMYY" entries; a malformed one fails the start rather than silently dropping a card. */
    static Map<Long, dev.difme.exchange.rails.PaymentHub.CardOnFile> partnerCards(List<String> entries) {
        Map<Long, dev.difme.exchange.rails.PaymentHub.CardOnFile> cards = new LinkedHashMap<>();
        for (String e : entries) {
            String[] f = e.strip().split(":");
            if (f.length != 3 || !f[0].matches("\\d+|\\*") || !f[1].matches("\\d{12,19}") || !f[2].matches("\\d{4}")) {
                throw new IllegalStateException("difme.exchange.hub.partner-cards: expected partner:PAN:MMYY, got an entry for partner "
                        + (f.length > 0 ? f[0] : "?"));
            }
            // "*": the card for partners without their own. Standing mandates bid as partner nodes from 1000001, assigned at
            // registration, so a fixed node list can't name them (cluster-verify 2026-11-23: every hub-mode buy got 14).
            long key = f[0].equals("*") ? dev.difme.exchange.rails.hub.HubCheckout.ANY_PARTNER : Long.parseLong(f[0]);
            cards.put(key, new dev.difme.exchange.rails.PaymentHub.CardOnFile(f[1], f[2].substring(0, 2), "20" + f[2].substring(2), "123", f[0]));
        }
        return cards;
    }

    /** "identity=account" entries; a malformed one fails the start. */
    static Map<String, String> partyAccounts(List<String> entries) {
        Map<String, String> accounts = new LinkedHashMap<>();
        for (String e : entries) {
            String[] f = e.strip().split("=");
            if (f.length != 2 || f[0].isBlank() || !f[1].matches("[a-z0-9][a-z0-9-]{0,47}"))
                throw new IllegalStateException("difme.exchange.hub.party-accounts: expected identity=account, got " + e);
            accounts.put(f[0], f[1]);
        }
        return accounts;
    }

    /** What the aggregator's books and ours differ on, for the operator; null when no aggregator holds the money. */
    record EscrowBooks(long comparedSecondsAgo, int pending, List<AggregatorEscrow.Shown> mismatches) {}

    EscrowBooks escrowBooks() {
        AggregatorEscrow a = aggregator;
        return a == null ? null : new EscrowBooks((long) a.comparedSecondsAgo(), rails.aggregator().pending(), a.shown());
    }

    record EscrowRetry(String id, String by, String reason, long atMs) {}

    /** A person has a refused payout or refund sent again; false when none with this id is refused. */
    boolean retryEscrowMovement(EscrowRetry r) {
        AggregatorEscrow a = aggregator;
        var m = a == null ? null : a.refusedPayment(r.id());
        if (m == null || !rails.aggregator().retry(m)) return false;
        a.sentAgain(r.id());
        store.put("paretry", r.id() + "@" + r.atMs(), r);
        LOG.infof("escrow movement %s sent again by %s: %s", r.id(), r.by(), r.reason());
        return true;
    }

    /** The escrow's money at the payment aggregator, and the comparison of its settlement reports with our ledger. */
    private void connectAggregator() {
        String url = aggregatorUrl.filter(u -> !u.isBlank()).orElse(null);
        if (url == null) return;
        AggregatorEscrow a = new AggregatorEscrow(url, java.time.Clock.systemUTC(), new AggregatorEscrow.Journal() {
            public void line(AggregatorEscrow.Line l) { store.put("pamove", l.id(), l); }

            public void mismatch(AggregatorEscrow.Mismatch m) { store.put("pamismatch", m.id(), m); }
        }, m -> LOG.warn(m));
        try {
            List<AggregatorEscrow.Line> lines = new ArrayList<>();
            List<AggregatorEscrow.Mismatch> mismatches = new ArrayList<>();
            for (var n : store.load("pamove")) lines.add(StateStore.JSON.treeToValue(n, AggregatorEscrow.Line.class));
            for (var n : store.load("pamismatch")) mismatches.add(StateStore.JSON.treeToValue(n, AggregatorEscrow.Mismatch.class));
            boolean first = lines.isEmpty();
            a.restore(lines, mismatches);
            aggregator = a;
            rails.useAggregator(a, m -> LOG.warn(m));
            rails.aggregator().journalTo(a::record);
            rails.aggregator().refusedBefore(a.refused());
            rails.aggregator().resume(a.unsent());
            // holds from before there was an aggregator: what is left of each is collected now
            if (first) for (EscrowPort.Hold h : rails.escrow.all())
                if (h.state() != EscrowPort.State.PENDING_CAPTURE && h.remainingMinor() > 0) rails.aggregator().hold(h.holdId(), h.payer(), h.remainingMinor());
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("stored aggregator movements are unreadable: " + e.getMessage(), e);
        }
        metrics.gauge("difme_exchange_aggregator_pending", rails, r -> r.aggregator().pending());
        metrics.gauge("difme_exchange_aggregator_mismatches", a, x -> x.mismatches().size());
        metrics.gauge("difme_exchange_aggregator_compared_seconds_ago", a, AggregatorEscrow::comparedSecondsAgo);
        var ticker = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                t -> Thread.ofPlatform().daemon().name("aggregator-reconciliation").unstarted(t));
        ticker.scheduleWithFixedDelay(() -> {
            try {
                a.reconcile();
            } catch (RuntimeException e) {
                LOG.warnf("aggregator reconciliation: %s", e.getMessage());
            }
        }, aggregatorReconcileSeconds, aggregatorReconcileSeconds, java.util.concurrent.TimeUnit.SECONDS);
        beforeStop(ticker::shutdownNow);
        LOG.info("escrow: money at the payment aggregator, simulated (" + url + ")");
    }

    private void connectRails() {
        // Real rails = Mifos PH-EE (D3; the interim Temporal payment hub was retired): escrow movements as on-us transfers,
        // card payments through DifmeCardCheckout (rails-worker -> Hyperswitch, Tazama), accounts opened through
        // DifmeOpenAccount. Without the channel URL (no rails profile) the exchange keeps its simulated rails.
        if (pheeChannelUrl.filter(u -> !u.isBlank()).isEmpty()) return;
        Map<Long, dev.difme.exchange.rails.PaymentHub.CardOnFile> cards = partnerCards(hubPartnerCards.orElse(List.of()));
        var token = new ClientCredentials(pheeTokenUrl.orElseThrow(), pheeClientId.orElseThrow(), pheeClientSecret.orElseThrow());
        String basic = "Basic " + java.util.Base64.getEncoder().encodeToString(pheeFluxnovaBasic.orElseThrow().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        dev.difme.exchange.rails.PaymentHub hub = new PhEePaymentHub(null, pheeChannelUrl.get(), token::header, pheeFluxnovaUrl.orElseThrow(),
                () -> basic, pheeSettlementAccount, java.time.Duration.ofSeconds(20), true).openAccounts(true);
        LOG.info("rails: Mifos PH-EE (" + pheeChannelUrl.get() + "): escrow as on-us transfers, card payments through DifmeCardCheckout, "
                + "accounts through DifmeOpenAccount");
        rails.useHub(hub, cards, partyAccounts(hubPartyAccounts.orElse(List.of())), m -> LOG.warn(m));
        // ADR-031: each buying partner's own agent gets the purchase credential from its agent PSP; OME holds no agent key
        if (partnerAgentUrl.filter(u -> !u.isBlank()).isPresent()) {
            rails.useAgentPsp(new dev.difme.exchange.rails.PartnerAgentCredential(partnerAgentUrl.get(), "DIFME marketplace", "HYPERSWITCH", rails.credentials));
            LOG.info("rails: purchase credentials from the buying partners' agents (" + partnerAgentUrl.get() + "); the simulator for partners without a mandate");
        }
        // Journal every CBS booking in the durable state; those still PENDING from before a restart go out again.
        List<dev.difme.exchange.rails.hub.HubMirror.Move> pending = new ArrayList<>();
        List<String> refused = new ArrayList<>();
        for (var n : store.load("cbsmove")) {
            if ("REFUSED".equals(n.path("state").asText())) refused.add(n.path("id").asText());
            if ("PENDING".equals(n.path("state").asText())) {
                pending.add(new dev.difme.exchange.rails.hub.HubMirror.Move(n.path("id").asText(), n.path("hold").asText(null),
                        n.path("from").isNull() || n.path("from").isMissingNode() ? null : n.path("from").asText(),
                        n.path("to").asText(), n.path("amountMinor").asLong(), n.path("note").asText()));
            }
        }
        rails.cbsMirror().journalTo((m, state) -> {
            Map<String, Object> rec = new LinkedHashMap<>();
            rec.put("id", m.id()); rec.put("hold", m.hold()); rec.put("from", m.from()); rec.put("to", m.to());
            rec.put("amountMinor", m.amountMinor()); rec.put("note", m.note()); rec.put("state", state);
            store.put("cbsmove", m.id(), rec);
        });
        if (!pending.isEmpty()) LOG.infof("rails: %d escrow bookings pending from before the restart, sending again", pending.size());
        rails.cbsMirror().refusedBefore(refused);
        rails.cbsMirror().resume(pending);
        metrics.gauge("difme_exchange_cbs_pending", rails, r -> r.cbsMirror() == null ? 0 : r.cbsMirror().pending());
        metrics.gauge("difme_exchange_cbs_refused", rails, r -> r.cbsMirror() == null ? 0 : r.cbsMirror().refused());
        LOG.infof("rails: %d partner cards on file", cards.size());
    }

    private final List<Runnable> beforeStop = new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * Runs {@code r} at shutdown before this service closes its media driver: components on the driver (the FIX
     * engine and its message-log archive) must stop first, whatever order the container destroys beans in.
     */
    public void beforeStop(Runnable r) {
        beforeStop.add(r);
    }

    @PreDestroy
    void stop() {
        for (int i = beforeStop.size() - 1; i >= 0; i--) {
            try {
                beforeStop.get(i).run();
            } catch (RuntimeException e) {
                LOG.warnf("shutdown step failed: %s", e.toString());
            }
        }
        for (var books : new dev.difme.exchange.rails.hub.HubMirror[] {rails.aggregator(), rails.cbsMirror()}) {
            if (books == null) continue;
            books.drain(5_000);
            books.close();
        }
        runners.forEach(AgentRunner::close);
        if (cluster != null) cluster.close();
        if (aeron != null) aeron.close();
        if (aeronDriver != null) aeronDriver.close();
        store.close();   // flushes what's pending
    }
}
