package dev.difme.exchange.svc.task;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Currency;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import org.jboss.logging.Logger;

/**
 * Sends each award to Tazama as a creditor payment activation request (pain.013.001.09: creditor the winning provider,
 * debtor the buyer, amount the winning fee) with the {@link Integrity.Context} as
 * {@code CdtTrfTxInf.SplmtryData.Envlp.Doc.DifmeAgentCtx}. The network map routes pain.013 to rule D04 only
 * ({@code deploy/platform/fraud/tazama/difme-network-map.sql}).
 *
 * <p>Fire and forget: the award never waits for Tazama, and an award Tazama does not take is logged and counted, not
 * retried (the alert is for review; the verifier's receipt still decides payment). At most {@link #MAX_IN_FLIGHT}
 * requests are outstanding; beyond that an award is dropped and counted.
 *
 * <p>The parties are workloads, not people: they are identified by SPIFFE ID, and the personal fields the TMS schema
 * requires (birth date and place, mobile number, geolocation) carry fixed placeholders, never anyone's data. No
 * {@code TenantId} is sent: TMS sets it.
 */
public final class TazamaIntegrity implements Integrity.Port {

    private static final Logger LOG = Logger.getLogger(TazamaIntegrity.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    public static final String PATH = "v1/evaluate/iso20022/pain.013.001.09";
    public static final int MAX_IN_FLIGHT = 32;
    /** Placeholders for the schema's personal fields (ISO 3166 user-assigned ZZ, no real number). */
    private static final String PLACEHOLDER_BIRTH = "1970-01-01", PLACEHOLDER_CITY = "Unknown", PLACEHOLDER_COUNTRY = "ZZ",
            PLACEHOLDER_MOBILE = "+00-000000000", MEMBER = "difme-exchange";

    private final URI endpoint;
    private final HttpClient http;
    private final InstantSource clock;
    private final Semaphore inFlight = new Semaphore(MAX_IN_FLIGHT);
    private final AtomicLong sent = new AtomicLong(), failed = new AtomicLong(), dropped = new AtomicLong();

    public TazamaIntegrity(String tmsUrl, InstantSource clock) {
        this.endpoint = URI.create(tmsUrl.endsWith("/") ? tmsUrl : tmsUrl + "/").resolve(PATH);
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build();
        this.clock = clock;
    }

    @Override
    public void awarded(Integrity.Award a, Integrity.Context c) {
        if (!inFlight.tryAcquire()) {
            dropped.incrementAndGet();
            LOG.warnf("tasks: Tazama busy, award of %s not scored", a.taskId());
            return;
        }
        HttpRequest req;
        try {
            req = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(5)).header("content-type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(pain013(a, c, clock.instant())))).build();
        } catch (Exception e) {
            inFlight.release();
            failed.incrementAndGet();
            LOG.warnf("tasks: award of %s not sent to Tazama: %s", a.taskId(), e.toString());
            return;
        }
        http.sendAsync(req, HttpResponse.BodyHandlers.discarding()).whenComplete((r, e) -> {
            inFlight.release();
            if (e == null && r.statusCode() / 100 == 2) {
                sent.incrementAndGet();
            } else {
                failed.incrementAndGet();
                LOG.warnf("tasks: Tazama did not take the award of %s: %s", a.taskId(), e != null ? e.toString() : "HTTP " + r.statusCode());
            }
        });
    }

    public long sent() { return sent.get(); }

    public long failed() { return failed.get(); }

    public long dropped() { return dropped.get(); }

    /** The pain.013 for one award; the message id is derived from the task id, so a resend is the same message. */
    static ObjectNode pain013(Integrity.Award a, Integrity.Context c, Instant now) {
        String msgId = id("msg", a.taskId()), ccy = a.currency();
        BigDecimal amount = BigDecimal.valueOf(a.feeMinor()).movePointLeft(fractionDigits(ccy));
        String ts = now.toString();

        ObjectNode root = JSON.createObjectNode();
        root.put("TxTp", "pain.013.001.09");
        ObjectNode req = root.putObject("CdtrPmtActvtnReq");
        ObjectNode hdr = req.putObject("GrpHdr");
        hdr.put("MsgId", msgId);
        hdr.put("CreDtTm", ts);
        hdr.put("NbOfTxs", 1);
        party(hdr.putObject("InitgPty"), a.buyer());

        ObjectNode inf = req.putObject("PmtInf");
        inf.put("PmtInfId", id("inf", a.taskId()));
        inf.put("PmtMtd", "TRA");
        inf.putObject("ReqdAdvcTp").putObject("DbtAdvc").put("Cd", "ADWD").put("Prtry", "Advice with transaction details");
        inf.putObject("ReqdExctnDt").put("DtTm", ts);
        inf.putObject("XpryDt").put("DtTm", ts);
        party(inf.putObject("Dbtr"), a.buyer());
        account(inf.putObject("DbtrAcct"), a.buyer());
        inf.putObject("DbtrAgt").putObject("FinInstnId").putObject("ClrSysMmbId").put("MmbId", MEMBER);

        ObjectNode tx = inf.putObject("CdtTrfTxInf");
        tx.putObject("PmtId").put("EndToEndId", id("e2e", a.taskId()));
        tx.putObject("PmtTpInf").putObject("CtgyPurp").put("Prtry", "TASK-AWARD");
        ObjectNode amt = tx.putObject("Amt");
        amt.putObject("InstdAmt").putObject("Amt").put("Amt", amount).put("Ccy", ccy);
        ObjectNode eqvt = amt.putObject("EqvtAmt");
        eqvt.putObject("Amt").put("Amt", amount).put("Ccy", ccy);
        eqvt.put("CcyOfTrf", ccy);
        tx.put("ChrgBr", "DEBT");
        tx.putObject("CdtrAgt").putObject("FinInstnId").putObject("ClrSysMmbId").put("MmbId", MEMBER);
        party(tx.putObject("Cdtr"), a.winner());
        account(tx.putObject("CdtrAcct"), a.winner());
        tx.putObject("Purp").put("Cd", "SCVE");
        tx.putObject("RgltryRptg").putObject("Dtls").put("Tp", "TASK MARKET").put("Cd", "100");
        tx.putObject("RmtInf").put("Ustrd", "Task " + a.taskId() + " awarded");
        ObjectNode doc = tx.putObject("SplmtryData").putObject("Envlp").putObject("Doc");
        doc.putObject("PyeeRcvAmt").putObject("Amt").put("Amt", amount).put("Ccy", ccy);
        doc.putObject("PyeeFinSvcsPrvdrFee").putObject("Amt").put("Amt", 0).put("Ccy", ccy);
        doc.putObject("PyeeFinSvcsPrvdrComssn").putObject("Amt").put("Amt", 0).put("Ccy", ccy);
        ObjectNode ctx = doc.putObject("DifmeAgentCtx");
        ctx.put("channel", c.channel());
        ctx.put("selfAward", c.selfAward());
        ctx.put("linked", c.linked());
        ctx.put("linkedBids", c.linkedBids());
        ctx.put("buyerAwards30d", c.buyerAwards30d());
        ctx.put("winnerShare30d", c.winnerShare30d());
        ctx.put("providerAwards24h", c.providerAwards24h());
        ctx.put("affirmZ", c.affirmZ());

        req.putObject("SplmtryData").putObject("Envlp").putObject("Doc").putObject("InitgPty").putObject("Glctn").put("Lat", "0").put("Long", "0");
        return root;
    }

    private static void party(ObjectNode p, String spiffe) {
        p.put("Nm", spiffe);
        ObjectNode prvt = p.putObject("Id").putObject("PrvtId");
        prvt.putObject("DtAndPlcOfBirth").put("BirthDt", PLACEHOLDER_BIRTH).put("CityOfBirth", PLACEHOLDER_CITY).put("CtryOfBirth", PLACEHOLDER_COUNTRY);
        othr(prvt.putArray("Othr"), spiffe);
        p.putObject("CtctDtls").put("MobNb", PLACEHOLDER_MOBILE);
    }

    private static void account(ObjectNode acct, String spiffe) {
        othr(acct.putObject("Id").putArray("Othr"), spiffe);
        acct.put("Nm", spiffe);
    }

    private static void othr(ArrayNode a, String spiffe) {
        a.addObject().put("Id", spiffe).putObject("SchmeNm").put("Prtry", "SPIFFE");
    }

    private static String id(String kind, String taskId) {
        return UUID.nameUUIDFromBytes(("difme-task-award:" + kind + ":" + taskId).getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
    }

    private static int fractionDigits(String ccy) {
        try {
            int d = Currency.getInstance(ccy).getDefaultFractionDigits();
            return d < 0 ? 0 : d;
        } catch (IllegalArgumentException | NullPointerException e) {
            return 2;
        }
    }
}
