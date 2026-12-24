package dev.difme.vc.esign;

import com.fasterxml.jackson.databind.JsonNode;
import dev.difme.vc.jose.B64;
import dev.difme.vc.jose.Signer;
import dev.difme.vc.mandate.Mandates;
import dev.difme.vc.store.Db;
import dev.difme.vc.surface.SurfaceEvents;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.w3c.dom.Element;

/**
 * The CCA eSign bridge (ADR-034 §4), DIFME acting as the ASP. The document signed is the open mandate: its InputHash
 * is the SHA-256 of the mandate's JCS form (RFC 8785), the same digest the human saw and confirmed on the edge trusted
 * surface. NoAutonomousESign is enforced here, before anything reaches the ESP:
 * <ol>
 *   <li>a call whose mesh identity is an agent workload (or the mandate's own agent principal) is refused;</li>
 *   <li>the request must carry a fresh trusted-surface event for action {@code esign} on this mandate, over this
 *       digest, signed by the human's holder key (which lives only in the device TEE) with an affirming device EAT;</li>
 *   <li>the event's jti is spent in the same transaction that records the eSign transaction, so it starts one at most.</li>
 * </ol>
 * A document of another service (the bank's account-opening terms, ADR-035) is signed the same way: the event is over the
 * SHA-256 of exactly the text the customer read ({@link #startDocument}).
 *
 * The mandate becomes {@code signed} only when the ESP's response verifies: the XML signature under the ESP's pinned
 * key, and the PKCS#7 over exactly this InputHash under a certificate that ESP issues.
 */
public final class Esign {
    public record Config(String aspId, String responseUrl, String documentBase, int maxWaitMinutes, Pattern agentWorkloads) {}

    public record View(String txn_id, String state, String input_hash, String pkcs7_digest, String esp, String error_code) {}

    private final Db db;
    private final Mandates mandates;
    private final SurfaceEvents surface;
    private final EspPort esp;
    private final Signer asp;
    private final Supplier<byte[]> aspCert;
    private final LongSupplier now;
    private final Config cfg;

    public Esign(Db db, Mandates mandates, SurfaceEvents surface, EspPort esp, Signer asp, Supplier<byte[]> aspCert, LongSupplier nowSeconds, Config cfg) {
        this.db = db;
        this.mandates = mandates;
        this.surface = surface;
        this.esp = esp;
        this.asp = asp;
        this.aspCert = aspCert;
        this.now = nowSeconds;
        this.cfg = cfg;
        db.tx(c -> {
            try (var s = c.createStatement()) {
                s.execute("""
                        CREATE TABLE IF NOT EXISTS vc_esign (
                          txn VARCHAR(36) PRIMARY KEY, mandate_id VARCHAR(36) NOT NULL, input_hash VARCHAR(64) NOT NULL,
                          state VARCHAR(8) NOT NULL, res_code VARCHAR(64), error_code VARCHAR(8), pkcs7 TEXT, pkcs7_digest VARCHAR(64),
                          created_at BIGINT NOT NULL, updated_at BIGINT NOT NULL)""");
                // a document that is not a mandate: its text, under the reference its service gave (in mandate_id)
                s.execute("ALTER TABLE vc_esign ADD COLUMN IF NOT EXISTS document TEXT");
            }
            return null;
        });
    }

    /**
     * Starts eSign of open mandate {@code mandateId}. {@code callers} are the SPIFFE ids the mesh reports for the
     * request (empty when it reports none).
     */
    public View start(String mandateId, String eventJws, String deviceEat, List<String> callers) {
        noAgent(callers);
        Mandates.Registered reg = mandates.registered(mandateId);
        String agent = reg.mandate().path("principals").path("agent").path("workload").asText("");
        if (!agent.isEmpty() && callers.contains(agent)) throw new Mandates.Problem(403, "NoAutonomousESign: the mandate's agent cannot start eSign");
        switch (reg.state()) {
            case "signed" -> throw new Mandates.Problem(409, "the mandate is already eSigned");
            case "revoked", "expired" -> throw new Mandates.Problem(409, "the mandate is " + reg.state());
            default -> { }
        }
        return submit(mandateId, reg.digest(), null, reg.holderJwk(), eventJws, deviceEat);
    }

    /**
     * Starts eSign of {@code document}, a text of another platform service under its own {@code reference} (a UUID that
     * is not a mandate's). The key that signed the event is the caller's to know; the ESP authenticates the signer itself.
     */
    public View startDocument(String reference, String document, JsonNode holderJwk, String eventJws, String deviceEat, List<String> callers) {
        noAgent(callers);
        return submit(reference, B64.enc(B64.sha256(document.getBytes(StandardCharsets.UTF_8))), document, holderJwk, eventJws, deviceEat);
    }

    private void noAgent(List<String> callers) {
        for (String w : callers)
            if (cfg.agentWorkloads().matcher(w).matches()) throw new Mandates.Problem(403, "NoAutonomousESign: an agent workload cannot start eSign (" + w + ")");
    }

    private View submit(String mandateId, String digest, String document, JsonNode holderJwk, String eventJws, String deviceEat) {
        long t = now.getAsLong();
        SurfaceEvents.Event ev;
        try {
            ev = surface.verify(eventJws, deviceEat, holderJwk, "esign", mandateId, digest, t);
        } catch (SurfaceEvents.Refused e) {
            throw new Mandates.Problem(403, "NoAutonomousESign: " + e.getMessage());
        }
        String txn = Mandates.uuid7();
        String hex = HexFormat.of().formatHex(B64.dec(digest));
        db.tx(c -> {
            Mandates.consume(c, ev, t);
            try (PreparedStatement p = c.prepareStatement(
                    "INSERT INTO vc_esign (txn, mandate_id, input_hash, state, created_at, updated_at, document) VALUES (?,?,?,'sent',?,?,?)")) {
                p.setString(1, txn);
                p.setString(2, mandateId);
                p.setString(3, hex);
                p.setLong(4, t);
                p.setLong(5, t);
                p.setString(6, document);
                p.executeUpdate();
            }
            return null;
        });
        View v;
        try {
            v = apply(txn, esp.submit(Xml.sign(request(txn, hex, mandateId, document != null, t), asp, aspCert.get())));
            if (v.state().equals("sent")) v = apply(txn, esp.status(Xml.sign(statusRequest(txn), asp, aspCert.get())));
        } catch (RuntimeException e) {
            // the ESP was unreachable or answered something unverifiable: the transaction stays "sent" and the ESP's
            // own callback on responseUrl (or a later status check) settles it
            v = get(mandateId, txn);
        }
        return v;
    }

    public View get(String mandateId, String txn) {
        return db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT state, input_hash, pkcs7_digest, error_code FROM vc_esign WHERE txn = ? AND mandate_id = ?")) {
                p.setString(1, txn);
                p.setString(2, mandateId);
                try (ResultSet r = p.executeQuery()) {
                    if (!r.next()) throw new Mandates.Problem(404, "no eSign transaction " + txn);
                    return new View(txn, r.getString(1), r.getString(2), r.getString(3), esp.name(), r.getString(4));
                }
            }
        });
    }

    /** The ESP's call on responseUrl: an {@code <EsignResp>} that must verify under the ESP's pinned key. */
    public View onResponse(String xml) {
        Element r;
        try {
            Xml.parse(xml); // reject garbage before fetching the ESP's key
            r = Xml.verify(xml, esp.responseKey());
        } catch (IllegalArgumentException e) {
            throw new Mandates.Problem(400, e.getMessage());
        }
        return apply(r.getAttribute("txn"), xml);
    }

    /** The bytes whose SHA-256 is the InputHash, for the ESP to show the signer (docUrl). */
    public byte[] document(String mandateId) {
        Mandates.Registered reg = mandates.registered(mandateId);
        return dev.difme.vc.jose.Jcs.canonicalize(reg.mandate()).getBytes(StandardCharsets.UTF_8);
    }

    /** The same for a document of another service. */
    public byte[] documentOf(String txn) {
        String text = db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT document FROM vc_esign WHERE txn = ?")) {
                p.setString(1, txn);
                try (ResultSet r = p.executeQuery()) {
                    return r.next() ? r.getString(1) : null;
                }
            }
        });
        if (text == null) throw new Mandates.Problem(404, "no signed document " + txn);
        return text.getBytes(StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------------------------------------------ internal

    private View apply(String txn, String xml) {
        Element r = Xml.verify(xml, esp.responseKey());
        if (!txn.equals(r.getAttribute("txn")) || !"EsignResp".equals(r.getLocalName())) throw new IllegalArgumentException("eSign response: other transaction");
        String[] row = db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement("SELECT mandate_id, input_hash, state, document FROM vc_esign WHERE txn = ?")) {
                p.setString(1, txn);
                try (ResultSet rs = p.executeQuery()) {
                    if (!rs.next()) throw new Mandates.Problem(404, "no eSign transaction " + txn);
                    return new String[] {rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)};
                }
            }
        });
        String mandateId = row[0], hex = row[1];
        if (!row[2].equals("sent")) return get(mandateId, txn);
        String status = r.getAttribute("status"), resCode = r.getAttribute("resCode");
        switch (status) {
            case "2" -> update(txn, "sent", resCode, null, null, null);
            case "0" -> update(txn, "failed", resCode, code(r.getAttribute("error"), "199"), null, null);
            case "1" -> {
                String failure = null;
                byte[] cms = null;
                try {
                    X509Certificate user = Cms.cert(Base64.getMimeDecoder().decode(text(r, "UserX509Certificate")));
                    if (!esp.issues(user)) throw new IllegalArgumentException("user certificate is not one the ESP issues");
                    Element sigs = Xml.child(r, "Signatures");
                    List<Element> ds = sigs == null ? List.of() : Xml.children(sigs, "DocSignature");
                    if (ds.size() != 1 || !"1".equals(ds.get(0).getAttribute("id"))) throw new IllegalArgumentException("one DocSignature with id 1 is expected");
                    if (!ds.get(0).getAttribute("error").isEmpty()) {
                        failure = code(ds.get(0).getAttribute("error"), "299");
                    } else {
                        if (!"SHA256".equals(ds.get(0).getAttribute("sigHashAlgorithm"))) throw new IllegalArgumentException("sigHashAlgorithm");
                        cms = Base64.getMimeDecoder().decode(ds.get(0).getTextContent().trim());
                        Cms.Verified v = Cms.verifyDetached(cms, HexFormat.of().parseHex(hex));
                        if (!v.signer().equals(user)) throw new IllegalArgumentException("PKCS#7 signer is not the user certificate");
                    }
                } catch (IllegalArgumentException e) {
                    failure = "107";
                }
                if (failure != null) update(txn, "failed", resCode, failure, null, null);
                else {
                    update(txn, "signed", resCode, null, Base64.getEncoder().encodeToString(cms), B64.enc(B64.sha256(cms)));
                    if (row[3] == null) mandates.markSigned(mandateId, txn);
                }
            }
            default -> update(txn, "failed", resCode, "199", null, null);
        }
        return get(mandateId, txn);
    }

    private void update(String txn, String state, String resCode, String error, String pkcs7, String digest) {
        long t = now.getAsLong();
        db.tx(c -> {
            try (PreparedStatement p = c.prepareStatement(
                    "UPDATE vc_esign SET state = ?, res_code = ?, error_code = ?, pkcs7 = ?, pkcs7_digest = ?, updated_at = ? WHERE txn = ? AND state = 'sent'")) {
                p.setString(1, state);
                p.setString(2, resCode == null || resCode.isBlank() ? null : resCode.length() > 64 ? resCode.substring(0, 64) : resCode);
                p.setString(3, error);
                p.setString(4, pkcs7);
                p.setString(5, digest);
                p.setLong(6, t);
                p.setString(7, txn);
                p.executeUpdate();
            }
            return null;
        });
    }

    private static String code(String c, String dflt) {
        return c != null && c.matches("[0-9]{3}") ? c : dflt;
    }

    private static String text(Element r, String name) {
        Element e = Xml.child(r, name);
        if (e == null) throw new IllegalArgumentException(name + " missing");
        return e.getTextContent().trim();
    }

    Xml.El request(String txn, String hex, String mandateId, boolean document, long t) {
        return new Xml.El("Esign").attr("ver", MockEsp.VER).attr("ts", MockEsp.ts(t)).attr("txn", txn)
                .attr("maxWaitPeriod", Integer.toString(cfg.maxWaitMinutes())).attr("aspId", cfg.aspId())
                .attr("responseUrl", cfg.responseUrl()).attr("signingAlgorithm", "ECDSA")
                .add(new Xml.El("Docs").add(new Xml.El("InputHash").attr("id", "1").attr("hashAlgorithm", "SHA256")
                        .attr("docInfo", document ? "Account opening documents" : "DIFME open mandate (JCS, RFC 8785)")
                        .attr("docUrl", cfg.documentBase() + (document ? "/v1/esign/documents/" + txn : "/v1/mandates/" + mandateId + "/document"))
                        .attr("responseSigType", "pkcs7").text(hex)));
    }

    Xml.El statusRequest(String txn) {
        return new Xml.El("EsignStatus").attr("ver", MockEsp.VER).attr("ts", MockEsp.ts(now.getAsLong())).attr("txn", txn).attr("aspId", cfg.aspId());
    }
}
