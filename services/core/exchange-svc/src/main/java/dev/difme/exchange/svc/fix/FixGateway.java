package dev.difme.exchange.svc.fix;

import dev.difme.exchange.svc.BidAdmission;
import dev.difme.exchange.svc.Exchange;
import dev.difme.exchange.svc.ExchangeResource;
import dev.difme.fix.AuctionOutcome;
import dev.difme.fix.FixDictionaryImpl;
import dev.difme.fix.QuoteRejectReason;
import dev.difme.fix.QuoteStatus;
import dev.difme.fix.builder.QuoteRequestEncoder;
import dev.difme.fix.builder.QuoteStatusReportEncoder;
import dev.difme.fix.decoder.QuoteDecoder;
import io.aeron.logbuffer.ControlledFragmentHandler.Action;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.runtime.Startup;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToLongFunction;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.ManyToOneConcurrentLinkedQueue;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import uk.co.real_logic.artio.engine.EngineConfiguration;
import uk.co.real_logic.artio.engine.FixEngine;
import uk.co.real_logic.artio.fields.ReadOnlyDecimalFloat;
import uk.co.real_logic.artio.fields.UtcTimestampEncoder;
import uk.co.real_logic.artio.library.FixLibrary;
import uk.co.real_logic.artio.library.LibraryConfiguration;
import uk.co.real_logic.artio.library.OnMessageInfo;
import uk.co.real_logic.artio.library.SessionHandler;
import uk.co.real_logic.artio.messages.DisconnectReason;
import uk.co.real_logic.artio.messages.InitialAcceptedSessionOwner;
import uk.co.real_logic.artio.session.Session;
import uk.co.real_logic.artio.util.MutableAsciiBuffer;

/**
 * OME's FIX gateway for buying partners (ADR-032): Artio (Apache-2.0) accepts FIX 4.4 sessions on TCP; its engine and
 * this library talk over Aeron IPC through exchange-svc's media driver. A session's SenderCompID is the partner
 * (logon checked against {@link FixCredentials}), so the session, not the message, decides who bids.
 *
 * <p>Request for quote is the sealed-bid auction: when an auction opens, every logged-on partner with a standing
 * mandate in that vertical gets a QuoteRequest (35=R); its one Quote (35=S) is admitted through {@link BidAdmission}
 * (the same checks as REST) and published to the matching engine over Aeron; the answer is a QuoteStatusReport (35=AI)
 * accepted or rejected, and at close one more with the outcome (won, backup n, lost). The latency the auction scores
 * is OME's own measure, from sending the QuoteRequest to receiving the Quote. A sealed bid is final: a second quote
 * for the same auction is refused. While a partner is logged on, OME does not place resting bids for its mandates.
 *
 * <p>Threading: Artio's library, the sessions and all state here belong to one thread (the gateway agent); auction
 * events from other threads arrive on a queue.
 */
@Startup
@ApplicationScoped
public class FixGateway {
    private static final Logger LOG = Logger.getLogger(FixGateway.class);

    /** 0: no FIX gateway. */
    @ConfigProperty(name = "difme.exchange.fix.port", defaultValue = "0") int port;
    @ConfigProperty(name = "difme.exchange.fix.host", defaultValue = "0.0.0.0") String host;
    /** OME's CompID (partners' TargetCompID). */
    @ConfigProperty(name = "difme.exchange.fix.comp-id", defaultValue = "DIFME-OME") String compId;
    /** Artio's session index files (sequence numbers, session ids); FIX messages themselves are not logged yet. */
    @ConfigProperty(name = "difme.exchange.fix.log-dir", defaultValue = "/tmp/difme-fix") String logDir;
    /**
     * The FIX message log (ADR-032): when set, an Aeron Archive on this service's media driver records every inbound
     * and outbound FIX message here (Artio's own logging), kept across restarts; read with Artio's FixArchiveScanner /
     * FixArchivePrinter. Empty: no message log.
     */
    @ConfigProperty(name = "difme.exchange.fix.archive-dir") java.util.Optional<String> archiveDir;
    /** How long FIX messages stay in the message log (ADR-033 retention); older segments are pruned hourly. */
    @ConfigProperty(name = "difme.exchange.fix.log-retention-hours", defaultValue = "720") long retentionHours;
    @ConfigProperty(name = "difme.exchange.fix.log-prune-minutes", defaultValue = "60") long pruneMinutes;
    private io.aeron.archive.Archive archive;
    private FixLogRetention retention;
    private java.util.concurrent.ScheduledExecutorService pruner;
    private boolean stopped;

    @Inject Exchange exchange;
    @Inject BidAdmission admission;
    @Inject FixCredentials credentials;
    @Inject MeterRegistry metrics;

    private FixEngine engine;
    private AgentRunner runner;
    private final ManyToOneConcurrentLinkedQueue<Runnable> events = new ManyToOneConcurrentLinkedQueue<>();

    // ---- gateway thread only ----
    private record Partner(Session session, String partnerRef, int nodeRef) {}

    private static final class Rfq {
        final String pack;
        final Map<Long, Long> sentNanos = new HashMap<>();      // session id -> when its QuoteRequest went out
        final Map<Long, String> quotes = new HashMap<>();       // session id -> QuoteID of its admitted bid
        final Map<Long, Long> askMinor = new HashMap<>();

        Rfq(String pack) {
            this.pack = pack;
        }
    }

    private record Pending(Session session, ToLongFunction<Session> send, int attempts) {}

    private final Map<Long, Partner> partners = new HashMap<>();
    private final Map<Long, Rfq> rfqs = new HashMap<>();
    private final List<Pending> pending = new ArrayList<>();
    private final QuoteRequestEncoder quoteRequest = new QuoteRequestEncoder();
    private final QuoteStatusReportEncoder statusReport = new QuoteStatusReportEncoder();
    private final QuoteDecoder quote = new QuoteDecoder();
    private final MutableAsciiBuffer ascii = new MutableAsciiBuffer();
    private final UtcTimestampEncoder time = new UtcTimestampEncoder();
    private FixLibrary library;
    /** The archive's control channel: IPC on this service's media driver only (no network control endpoint). */
    public static final String ARCHIVE_CONTROL = "aeron:ipc?term-length=64k";

    @PostConstruct
    void start() {
        if (port <= 0) return;
        String aeronDir = exchange.aeronDirectory();
        EngineConfiguration ec = new EngineConfiguration()
                .bindTo(host, port)
                .libraryAeronChannel("aeron:ipc")
                .logFileDir(logDir)
                .deleteLogFileDirOnStart(true)
                .logInboundMessages(false)
                .logOutboundMessages(false)
                .acceptorfixDictionary(FixDictionaryImpl.class)
                .initialAcceptedSessionOwner(InitialAcceptedSessionOwner.SOLE_LIBRARY)
                .authenticationStrategy(logon -> {
                    String sender = logon.header().senderCompIDAsString();
                    String target = logon.header().targetCompIDAsString();
                    String user = logon.hasUsername() ? logon.usernameAsString() : sender;
                    boolean ok = compId.equals(target) && sender.equals(user)
                            && credentials.check(sender, logon.hasPassword() ? logon.passwordAsString() : null);
                    metrics.counter("difme_exchange_fix_logons_total", "result", ok ? "accepted" : "refused").increment();
                    return ok;
                });
        ec.aeronContext().aeronDirectoryName(aeronDir);
        archiveDir.filter(d -> !d.isBlank()).ifPresent(dir -> {
            archive = io.aeron.archive.Archive.launch(new io.aeron.archive.Archive.Context().aeronDirectoryName(aeronDir)
                    .archiveDir(new java.io.File(dir)).controlChannelEnabled(false).localControlChannel(ARCHIVE_CONTROL)
                    .replicationChannel("aeron:udp?endpoint=localhost:0").recordingEventsEnabled(false)
                    .threadingMode(io.aeron.archive.ArchiveThreadingMode.SHARED)
                    .archiveClientContext(new io.aeron.archive.client.AeronArchive.Context().controlResponseChannel(ARCHIVE_CONTROL))
                    .idleStrategySupplier(() -> new BackoffIdleStrategy(100, 10, 1_000, 1_000_000)));
            ec.logInboundMessages(true).logOutboundMessages(true);
            ec.aeronArchiveContext().aeronDirectoryName(aeronDir).controlRequestChannel(ARCHIVE_CONTROL)
                    .controlRequestStreamId(archive.context().localControlStreamId()).controlResponseChannel(ARCHIVE_CONTROL);
            retention = new FixLogRetention(java.nio.file.Path.of(dir, "retention-marks.json"),
                    java.util.concurrent.TimeUnit.HOURS.toMillis(retentionHours));
            LOG.infof("FIX message log: Aeron Archive in %s, kept %d h", dir, retentionHours);
        });
        engine = FixEngine.launch(ec);
        exchange.beforeStop(this::stop);
        if (retention != null && pruneMinutes > 0) {
            pruner = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> Thread.ofPlatform().daemon().name("fix-log-prune").unstarted(r));
            pruner.scheduleWithFixedDelay(() -> {
                try {
                    pruneMessageLog(System.currentTimeMillis());
                } catch (RuntimeException e) {
                    LOG.warnf("FIX message log not pruned: %s", e.toString());
                }
            }, pruneMinutes, pruneMinutes, java.util.concurrent.TimeUnit.MINUTES);
        }
        exchange.addAuctionListener(new Exchange.AuctionListener() {
            @Override
            public void opened(long auctionId, String pack, Exchange.Context context, long closesAtMillis) {
                events.offer(() -> sendRequests(auctionId, pack, context, closesAtMillis));
            }

            @Override
            public void closed(Exchange.Result result) {
                events.offer(() -> sendOutcomes(result));
            }
        });
        LibraryConfiguration lc = new LibraryConfiguration()
                .sessionAcquireHandler((session, info) -> onLogon(session))
                .libraryAeronChannels(List.of("aeron:ipc"))
                .libraryName("ome-fix");
        lc.aeronContext().aeronDirectoryName(aeronDir);
        runner = new AgentRunner(new BackoffIdleStrategy(100, 10, 1_000, 1_000_000),
                e -> {
                    LOG.warnf("FIX gateway: %s", e.toString());
                    metrics.counter("difme_exchange_fix_errors_total").increment();
                }, null, new Agent() {
                    @Override
                    public void onStart() {
                        library = FixLibrary.connect(lc);
                    }

                    @Override
                    public int doWork() {
                        return library.poll(16) + drain();
                    }

                    @Override
                    public void onClose() {
                        library.close();
                    }

                    @Override
                    public String roleName() {
                        return "ome-fix-gateway";
                    }
                });
        AgentRunner.startOnThread(runner);
        LOG.infof("FIX gateway for buying partners on %s:%d (CompID %s, FIX 4.4, request for quote)", host, port, compId);
    }

    @PreDestroy
    synchronized void stop() {   // from Exchange.beforeStop (before the media driver closes) and @PreDestroy
        if (stopped) return;
        stopped = true;
        if (pruner != null) pruner.shutdownNow();
        if (runner != null) runner.close();
        if (engine != null) engine.close();
        if (archive != null) archive.close();   // after the engine: its recordings stop first
    }

    /**
     * Samples every message-log recording's position and prunes what is older than the retention (never past what
     * Artio needs for resends). Returns the recordings' new start positions (empty when nothing was pruned).
     */
    public synchronized java.util.Map<Long, Long> pruneMessageLog(long nowMillis) {
        if (retention == null) return java.util.Map.of();
        java.util.Map<Long, Long> positions = new java.util.TreeMap<>();
        try (var a = io.aeron.archive.client.AeronArchive.connect(new io.aeron.archive.client.AeronArchive.Context()
                .aeronDirectoryName(exchange.aeronDirectory()).controlRequestChannel(ARCHIVE_CONTROL)
                .controlRequestStreamId(archive.context().localControlStreamId()).controlResponseChannel(ARCHIVE_CONTROL))) {
            a.listRecordings(0, Integer.MAX_VALUE, (cs, corr, id, startTs, stopTs, start, stop, initialTermId, segLen, termLen,
                    mtu, sessionId, streamId, channel, original, source) -> positions.put(id, stop));
            for (var e : positions.entrySet()) {
                long live = a.getRecordingPosition(e.getKey());   // active recordings: the stop position is not set yet
                if (live >= 0) e.setValue(live);
            }
        }
        retention.sample(nowMillis, positions);
        var reply = uk.co.real_logic.artio.Reply.await(engine.pruneArchive(retention.caps(nowMillis, positions.keySet())));
        if (reply.hasErrored()) throw new IllegalStateException("prune failed: " + reply.error(), reply.error());
        java.util.Map<Long, Long> out = new java.util.TreeMap<>();
        var result = reply.resultIfPresent();
        if (result != null) result.forEach(out::put);
        if (!out.isEmpty()) LOG.infof("FIX message log pruned: %s", out);
        return out;
    }

    /** The archive directory when the FIX message log is on. */
    public java.util.Optional<String> messageLogDir() {
        return archive == null ? java.util.Optional.empty() : archiveDir;
    }

    public boolean enabled() {
        return port > 0;
    }

    public String compId() {
        return compId;
    }

    public int port() {
        return port;
    }

    private int drain() {
        int work = 0;
        Runnable r;
        while ((r = events.poll()) != null) {
            r.run();
            work++;
        }
        if (!pending.isEmpty()) {
            List<Pending> again = new ArrayList<>(pending);
            pending.clear();
            for (Pending p : again) send(p.session(), p.send(), p.attempts() + 1);
            work += again.size();
        }
        return work;
    }

    private SessionHandler onLogon(Session session) {
        String partnerRef = session.compositeKey().remoteCompId();
        int nodeRef = exchange.nodeRefOf(partnerRef);
        partners.put(session.id(), new Partner(session, partnerRef, nodeRef));
        exchange.quoting(nodeRef, true);
        LOG.infof("FIX: buying partner %s logged on (node %d)", partnerRef, nodeRef);
        return new SessionHandler() {
            @Override
            public Action onMessage(DirectBuffer buffer, int offset, int length, int libraryId, Session s, int sequenceIndex,
                                    long messageType, long timestampInNs, long position, OnMessageInfo info) {
                if (messageType == QuoteDecoder.MESSAGE_TYPE) {
                    ascii.wrap(buffer, offset, length);
                    quote.reset();
                    quote.decode(ascii, 0, length);
                    onQuote(s);
                }
                return Action.CONTINUE;
            }

            @Override
            public void onTimeout(int libraryId, Session s) {}

            @Override
            public void onSlowStatus(int libraryId, Session s, boolean slow) {}

            @Override
            public Action onDisconnect(int libraryId, Session s, DisconnectReason reason) {
                Partner p = partners.remove(s.id());
                if (p != null && partners.values().stream().noneMatch(o -> o.nodeRef() == p.nodeRef())) exchange.quoting(p.nodeRef(), false);
                LOG.infof("FIX: buying partner %s disconnected (%s)", p == null ? "?" : p.partnerRef(), reason);
                return Action.CONTINUE;
            }

            @Override
            public void onSessionStart(Session s) {}
        };
    }

    /** QuoteRequest to every logged-on partner with a standing mandate in the vertical. */
    private void sendRequests(long auctionId, String pack, Exchange.Context ctx, long closesAtMillis) {
        if (ctx == null || partners.isEmpty()) return;
        Set<Integer> nodes = new HashSet<>();
        for (long id : exchange.standingMandates(pack)) {
            Exchange.MandateState ms = exchange.mandate(id);
            if (ms != null) nodes.add(ms.nodeRef());
        }
        Rfq rfq = new Rfq(pack);
        String reqId = Long.toString(auctionId);
        for (Partner p : partners.values()) {
            if (!nodes.contains(p.nodeRef())) continue;
            rfq.sentNanos.put(p.session().id(), System.nanoTime());
            send(p.session(), s -> {
                quoteRequest.reset();
                quoteRequest.quoteReqID(reqId).symbol(pack).currency("INR")
                        .cardPrice(ctx.cardPriceMinor(), 2).maxYieldAmt(ctx.yieldRoomMinor(), 2);
                int n = time.encode(closesAtMillis);
                quoteRequest.expireTimeAsCopy(time.buffer(), 0, n);
                n = time.encode(System.currentTimeMillis());
                quoteRequest.transactTimeAsCopy(time.buffer(), 0, n);
                Object merchant = ctx.facts().get("merchant"), category = ctx.facts().get("category"), city = ctx.facts().get("city");
                if (merchant != null) quoteRequest.orderMerchant(merchant.toString());
                if (category != null) quoteRequest.orderCategory(category.toString());
                if (city != null) quoteRequest.orderCity(city.toString());
                return s.trySend(quoteRequest);
            }, 0);
        }
        if (!rfq.sentNanos.isEmpty()) {
            rfqs.put(auctionId, rfq);
            metrics.counter("difme_exchange_fix_quote_requests_total", "pack", pack).increment(rfq.sentNanos.size());
        }
    }

    private void onQuote(Session s) {
        long received = System.nanoTime();
        Partner p = partners.get(s.id());
        String reqId = quote.quoteReqIDAsString(), quoteId = quote.quoteIDAsString();
        long auctionId;
        try {
            auctionId = Long.parseLong(reqId);
        } catch (NumberFormatException e) {
            reject(s, reqId, quoteId, QuoteRejectReason.UNKNOWN_QUOTE, "unknown QuoteReqID");
            return;
        }
        Rfq rfq = rfqs.get(auctionId);
        Long sent = rfq == null ? null : rfq.sentNanos.get(s.id());
        if (p == null || sent == null) {
            reject(s, reqId, quoteId, rfq == null ? QuoteRejectReason.EXCHANGE_CLOSED : QuoteRejectReason.NOT_AUTHORIZED_TO_QUOTE_SECURITY,
                    rfq == null ? "auction not open" : "no QuoteRequest was sent to this session");
            return;
        }
        if (rfq.quotes.containsKey(s.id())) {
            reject(s, reqId, quoteId, QuoteRejectReason.DUPLICATE_QUOTE, "a sealed bid is final: one quote per auction");
            return;
        }
        long ask = minor(quote.offerPx());
        if (ask <= 0) {
            reject(s, reqId, quoteId, QuoteRejectReason.INVALID_PRICE, "OfferPx must be a positive amount with at most 2 decimals");
            return;
        }
        long mandateId = quote.mandateID();
        Exchange.MandateState ms = exchange.mandate(mandateId);
        if (ms == null || ms.nodeRef() != p.nodeRef()) {
            reject(s, reqId, quoteId, QuoteRejectReason.NOT_AUTHORIZED_TO_QUOTE_SECURITY, ms == null
                    ? "unknown mandate " + mandateId : "mandate " + mandateId + " is not this partner's");
            return;
        }
        boolean merchantOk = !quote.hasMerchantApproved() || quote.merchantApproved();
        boolean goodsOk = !quote.hasGoodsInScope() || quote.goodsInScope();
        var partner = new ExchangeResource.Partner("A", 0, 0, 0, merchantOk, goodsOk, 0, 0, mandateId);
        long latencyMicros = (received - sent) / 1_000L;
        BidAdmission.Outcome o = admission.admit(auctionId, new ExchangeResource.Bid(p.nodeRef(), ask, 0, latencyMicros, partner));
        if (!o.accepted()) {
            QuoteRejectReason reason = o.status() == 409 && "auction not open".equals(o.body().get("error"))
                    ? QuoteRejectReason.EXCHANGE_CLOSED : QuoteRejectReason.OTHER;
            reject(s, reqId, quoteId, reason, describe(o));
            return;
        }
        rfq.quotes.put(s.id(), quoteId);
        rfq.askMinor.put(s.id(), ask);
        metrics.counter("difme_exchange_fix_quotes_total", "result", "accepted").increment();
        report(s, reqId, quoteId, QuoteStatus.ACCEPTED, null, null, 0, ask, null);
    }

    /** At close: each partner that quoted learns whether it won, is a hot backup (rank n) or lost. */
    private void sendOutcomes(Exchange.Result r) {
        Rfq rfq = rfqs.remove(r.auctionId());
        if (rfq == null) return;
        String reqId = Long.toString(r.auctionId());
        for (Map.Entry<Long, String> q : rfq.quotes.entrySet()) {
            Partner p = partners.get(q.getKey());
            if (p == null) continue;
            int rank = -1;
            for (int i = 0; i < r.top().size(); i++) {
                if (r.top().get(i).nodeRef() == p.nodeRef()) {
                    rank = i;
                    break;
                }
            }
            AuctionOutcome outcome = rank == 0 ? AuctionOutcome.WON : rank > 0 ? AuctionOutcome.BACKUP : AuctionOutcome.LOST;
            report(p.session(), reqId, q.getValue(), QuoteStatus.EXPIRED, null, outcome, rank + 1, rfq.askMinor.get(q.getKey()), null);
        }
    }

    private void reject(Session s, String reqId, String quoteId, QuoteRejectReason reason, String text) {
        metrics.counter("difme_exchange_fix_quotes_total", "result", "rejected").increment();
        report(s, reqId, quoteId, QuoteStatus.REJECTED, reason, null, 0, 0, text);
    }

    private void report(Session s, String reqId, String quoteId, QuoteStatus status, QuoteRejectReason reason,
                        AuctionOutcome outcome, int rank, long askMinor, String text) {
        send(s, x -> {
            statusReport.reset();
            statusReport.quoteReqID(reqId == null || reqId.isEmpty() ? "?" : reqId).quoteStatus(status);
            if (quoteId != null && !quoteId.isEmpty()) statusReport.quoteID(quoteId);
            if (reason != null) statusReport.quoteRejectReason(reason);
            if (outcome != null) statusReport.auctionOutcome(outcome);
            if (rank > 0) statusReport.auctionRank(rank);
            if (askMinor > 0) statusReport.offerPx(askMinor, 2);
            if (text != null) statusReport.text(text);
            int n = time.encode(System.currentTimeMillis());
            statusReport.transactTimeAsCopy(time.buffer(), 0, n);
            return x.trySend(statusReport);
        }, 0);
    }

    /** Sends now; on back pressure tries again on the next duty cycles (up to 1000 times) while the session is up. */
    private void send(Session s, ToLongFunction<Session> encodeAndSend, int attempts) {
        if (!s.isActive()) return;
        long position = encodeAndSend.applyAsLong(s);
        if (position < 0) {
            if (attempts < 1000) pending.add(new Pending(s, encodeAndSend, attempts));
            else metrics.counter("difme_exchange_fix_send_dropped_total").increment();
        }
    }

    /** Minor units (paise) of a FIX amount; -1 if negative or finer than 2 decimals. */
    static long minor(ReadOnlyDecimalFloat d) {
        long v = d.value();
        int scale = d.scale();
        if (v < 0 || scale < 0 || scale > 18) return -1;
        if (scale <= 2) return Math.multiplyExact(v, scale == 2 ? 1 : scale == 1 ? 10 : 100);
        long div = 1;
        for (int i = 2; i < scale; i++) div *= 10;
        return v % div == 0 ? v / div : -1;
    }

    private static String describe(BidAdmission.Outcome o) {
        Object findings = o.body().get("findings");
        if (findings instanceof List<?> l) {
            StringBuilder b = new StringBuilder();
            for (Object f : l) {
                if (b.length() > 0) b.append("; ");
                b.append(f instanceof dev.difme.exchange.rules.Finding x ? x.code() + ": " + x.message() : String.valueOf(f));
            }
            return b.toString();
        }
        Object e = o.body().get("error");
        return e == null ? "refused (" + o.status() + ")" : e.toString();
    }
}
