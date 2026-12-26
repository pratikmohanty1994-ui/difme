package dev.difme.railsworker;

import java.util.LinkedHashMap;
import java.util.Map;

import org.jboss.logging.Logger;

/**
 * The work of PH-EE's card flows. DifmeCardCheckout: hyperswitch-charge (authorise only), tazama-check (fraud check
 * before capture, ADR-023), then hyperswitch-capture or hyperswitch-cancel. DifmeCardRefund: hyperswitch-refund.
 * A decline is an answer (completed with chargeStatus=declined), not a failure; only an unreachable PSP or Fluxnova is a
 * failure, retried by Fluxnova.
 */
final class CardTasks implements Tasks {
    static final String CHARGE = "hyperswitch-charge", FRAUD = "tazama-check", CAPTURE = "hyperswitch-capture",
            CANCEL = "hyperswitch-cancel", REFUND = "hyperswitch-refund", HOLD = "hyperswitch-hold";
    static final java.util.List<String> TOPICS = java.util.List.of(CHARGE, FRAUD, CAPTURE, CANCEL, REFUND, HOLD);

    /** The fraud check (Tazama.evaluate); null when the fraud profile isn't installed: every payment is captured. */
    interface Fraud {
        Tazama.Evaluation evaluate(String paymentId, String payer, String merchant, long amountMinor, String currency);
    }

    private final Hyperswitch psp;
    private final CardsOnFile cards;
    private final Fraud fraud;
    private final boolean failOpen;

    CardTasks(Hyperswitch psp, CardsOnFile cards) {
        this(psp, cards, null, false);
    }

    CardTasks(Hyperswitch psp, CardsOnFile cards, Fraud fraud, boolean failOpen) {
        this.psp = psp;
        this.cards = cards;
        this.fraud = fraud;
        this.failOpen = failOpen;
    }

    @Override
    public java.util.List<String> topics() { return TOPICS; }

    @Override
    public Map<String, Object> handle(Fluxnova.Task t) {
        return switch (t.topic()) {
            case CHARGE -> charge(t);
            case FRAUD -> fraudCheck(t);
            case CAPTURE -> capture(t);
            case CANCEL -> cancel(t);
            case REFUND -> refund(t);
            case HOLD -> hold(t);
            default -> throw new IllegalArgumentException("unknown topic " + t.topic());
        };
    }

    private Map<String, Object> charge(Fluxnova.Task t) {
        Map<String, Object> out = new LinkedHashMap<>();
        Hyperswitch.Card card = cards.card(t.str("cardRef"));
        if (card == null) {
            out.put("chargeStatus", "declined");
            out.put("declineCode", "14");
            out.put("declineMessage", "no card on file for reference " + t.str("cardRef"));
            return out;
        }
        String currency = t.str("currency") == null ? "INR" : t.str("currency");
        // Authorise only: money is taken at capture, after the fraud check. A retry with the same paymentId returns the
        // first result from Hyperswitch, so a retried task never authorises twice.
        Hyperswitch.Outcome o = psp.charge(t.str("paymentId"), t.num("amountMinor"), currency, card, t.str("description"), true);
        out.put("pspPaymentId", o.id());
        if (o.authorised() || o.succeeded()) {
            out.put("chargeStatus", o.succeeded() ? "succeeded" : "authorised");
        } else {
            out.put("chargeStatus", "declined");
            // The scheme's response code when the acquirer passed it through ("51: ..."), else a generic decline.
            String msg = o.errorMessage() == null ? o.status() : o.errorMessage();
            out.put("declineCode", msg != null && msg.length() >= 2 && Character.isDigit(msg.charAt(0)) && Character.isDigit(msg.charAt(1)) ? msg.substring(0, 2) : "05");
            out.put("declineMessage", msg);
        }
        return out;
    }

    /**
     * fraudAction, decided in real time (owner 2026-11-30: card payments are real time, nothing is held for a manual
     * review): capture (no alert, or no fraud profile), cancel (interdiction, alert, or no verdict unless failOpen). The
     * cancel voids the authorisation at once, so the cardholder's funds are never left on hold.
     */
    private Map<String, Object> fraudCheck(Fluxnova.Task t) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (fraud == null) {
            out.put("fraudVerdict", "OFF");
            out.put("fraudDetail", "no fraud check configured");
            out.put("fraudAction", "capture");
            return out;
        }
        String payer = t.str("payer") == null || t.str("payer").isBlank() ? "unknown-payer" : t.str("payer");
        Tazama.Evaluation e = fraud.evaluate(t.str("paymentId"), payer, t.str("merchant"), t.num("amountMinor"),
                t.str("currency") == null ? "INR" : t.str("currency"));
        String action = switch (e.verdict()) {
            case NO_ALERT -> "capture";
            case INTERDICT, ALERT -> "cancel";
            case UNKNOWN -> failOpen ? "capture" : "cancel";
        };
        out.put("fraudVerdict", e.verdict().name());
        out.put("fraudDetail", e.detail());
        out.put("fraudAction", action);
        if ("cancel".equals(action)) {
            out.put("declineMessage", switch (e.verdict()) {
                case INTERDICT -> "fraud interdiction: ";
                case ALERT -> "fraud alert: ";
                default -> "no fraud verdict: ";
            } + e.detail());
        }
        return out;
    }

    private Map<String, Object> capture(Fluxnova.Task t) {
        Map<String, Object> out = new LinkedHashMap<>();
        Hyperswitch.Outcome o = psp.capture(t.str("paymentId"));
        out.put("chargeStatus", o.succeeded() ? "succeeded" : "failed");
        if (!o.succeeded()) out.put("declineMessage", "capture: " + o.status() + " " + o.errorMessage());
        return out;
    }

    private Map<String, Object> cancel(Fluxnova.Task t) {
        Map<String, Object> out = new LinkedHashMap<>();
        Hyperswitch.Outcome o = psp.cancel(t.str("paymentId"), "fraud");
        Logger.getLogger(CardTasks.class).warnf("payment %s not captured, no clean fraud verdict: %s", t.str("paymentId"), t.str("fraudDetail"));
        out.put("chargeStatus", "declined");
        // ISO 8583: 59 suspected fraud. No verdict in time is this side's fault, so 96: the exchange then asks the next
        // partner and takes nothing from this one's deposit (Iso8583.Outcome.RETRYABLE).
        boolean noVerdict = Tazama.Verdict.UNKNOWN.name().equals(t.str("fraudVerdict"));
        out.put("declineCode", noVerdict ? "96" : "59");
        out.put("declineMessage", (noVerdict ? "no fraud verdict: " : "FRAUD: ") + t.str("fraudDetail") + " (authorisation " + o.status() + ")");
        return out;
    }

    /**
     * DifmeCardHold: the buyer's pre-authorisation behind the exchange's escrow (ADR-018). holdAction: preauth (needs
     * cardRef, amountMinor), reauthorise (also originalPaymentId: a merchant-initiated authorisation naming it), extend, capture (amountMinor), void. Out: holdStatus (authorised | declined | extended |
     * captured | voided | failed), holdCode (the network's response code on a decline), holdMessage.
     */
    private Map<String, Object> hold(Fluxnova.Task t) {
        Map<String, Object> out = new LinkedHashMap<>();
        String id = t.str("paymentId"), action = t.str("holdAction");
        switch (action == null ? "" : action) {
            case "preauth", "reauthorise" -> {
                Hyperswitch.Card card = cards.card(t.str("cardRef"));
                if (card == null) return holdOut(out, "declined", "14", "no card on file for reference " + t.str("cardRef"));
                String currency = t.str("currency") == null ? "INR" : t.str("currency");
                Hyperswitch.Outcome o = "preauth".equals(action)
                        ? psp.preAuth(id, t.num("amountMinor"), currency, card, t.str("description"))
                        : psp.reauthorise(id, t.str("originalPaymentId"), t.num("amountMinor"), currency, card, t.str("description"));
                out.put("pspPaymentId", o.id());
                if (o.authorised()) return holdOut(out, "authorised", "00", "held");
                String msg = o.errorMessage() == null ? o.status() : o.errorMessage();
                return holdOut(out, "declined", code(o.errorCode(), msg), msg);
            }
            case "extend" -> {
                Hyperswitch.Extension e = psp.extend(id);
                if (e.extended()) return holdOut(out, "extended", "00", "extended at " + e.lastAppliedAt());
                String msg = e.errorMessage() == null ? e.status() : e.errorMessage();
                return holdOut(out, "declined", code(e.errorCode(), msg), msg);
            }
            case "capture" -> {
                Hyperswitch.Outcome o = psp.capture(id, t.num("amountMinor"));
                return o.succeeded() ? holdOut(out, "captured", "00", "captured " + o.amountMinor())
                        : holdOut(out, "failed", code(o.errorCode(), o.errorMessage()), "capture: " + o.status() + " " + o.errorMessage());
            }
            case "void" -> {
                Hyperswitch.Outcome o = psp.voidHold(id, t.str("reason") == null ? "escrow released" : t.str("reason"));
                return "cancelled".equals(o.status()) ? holdOut(out, "voided", "00", "released")
                        : holdOut(out, "failed", code(o.errorCode(), o.errorMessage()), "void: " + o.status() + " " + o.errorMessage());
            }
            default -> throw new IllegalArgumentException("holdAction must be preauth, reauthorise, extend, capture or void: " + action);
        }
    }

    private static Map<String, Object> holdOut(Map<String, Object> out, String status, String code, String message) {
        out.put("holdStatus", status);
        out.put("holdCode", code);
        out.put("holdMessage", message == null ? "" : message);
        return out;
    }

    /** The scheme's response code: the PSP's error code when it is one, else from the message ("51: ..."), else 05. */
    private static String code(String errorCode, String msg) {
        if (errorCode != null && errorCode.matches("\\d\\d")) return errorCode;
        return msg != null && msg.length() >= 2 && Character.isDigit(msg.charAt(0)) && Character.isDigit(msg.charAt(1)) ? msg.substring(0, 2) : "05";
    }

    private Map<String, Object> refund(Fluxnova.Task t) {
        Map<String, Object> out = new LinkedHashMap<>();
        Hyperswitch.Outcome o = psp.refund(t.str("refundId"), t.str("paymentId"), t.num("amountMinor"), t.str("reason"));
        boolean ok = "succeeded".equals(o.status()) || "pending".equals(o.status());
        out.put("refundStatus", ok ? "succeeded" : "failed");
        out.put("refundMessage", o.errorMessage() == null ? o.status() : o.errorMessage());
        return out;
    }
}
