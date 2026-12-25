package dev.difme.core.saga.kyc;

import dev.difme.core.common.process.KycActivities;
import dev.difme.core.common.process.KycApplication;
import dev.difme.core.common.process.KycOnboardingWorkflow;
import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ActivityFailure;
import io.temporal.failure.ApplicationFailure;
import io.temporal.workflow.Async;
import io.temporal.workflow.Promise;
import io.temporal.workflow.Workflow;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The KYC routes (ADR-035) as one workflow:
 * <ul>
 *   <li>FULL_KYC_VCIP — waits for the customer's eSign and the V-CIP officer's approval (both human, both signals), then
 *       opens the account and marks the BankAccountVC ready. An officer's refusal ends it; so does the window lapsing.</li>
 *   <li>CAPPED_OTP_EKYC — opens the account at once with the caps and marks the credential ready. Credits that would
 *       breach a cap are refused and freeze the account; the 365-day timer freezes it if full KYC is not done in time.
 *       eSign plus V-CIP approval at any point lifts the caps (and a freeze) and the route becomes FULL_KYC_VCIP.</li>
 *   <li>NON_F2F_EDD — refused unless V-CIP was offered first; risk is high; the account stays closed to use until a first
 *       credit arrives from the customer's own KYC-complete account (other first credits are refused) and an officer has
 *       confirmed the customer's address.</li>
 * </ul>
 * Before any route: when the customer's agent prepared the opening, its closed mandate must pass vc-mandate-svc's check
 * (the product inside the customer's AccountOpenMandate bounds and in the bank's catalogue); the name on the application must
 * match the verified identity's name; the applicant's phone proves its number by a message its SIM sends (a SIM changed in the
 * last days is refused); the PAN is checked where it was issued (unknown, inactive or another date of birth: refused); the
 * central KYC registry is searched and the person's entry read (a second OTP e-KYC account is refused); and the opening is screened on Tazama (an interdiction
 * refuses it). Another name at the PAN authority, a registry entry that differs and a fraud alert each wait for an
 * officer's review. An outside party that doesn't answer is asked again for a week, and never taken as a yes. The number
 * must still be on the same SIM when the account becomes usable; if it isn't, what was confirmed before is asked again.
 * The customer is then filed in the registry. A refused applicant's identity file is erased.
 * Every change publishes kyc.stepup.v1. No Aadhaar number enters the workflow: the customer is a salted digest.
 */
public class KycOnboardingWorkflowImpl implements KycOnboardingWorkflow {
    static final Duration LEDGER_CHECK = Duration.ofDays(1);
    private static final java.util.Set<String> DECIDED = java.util.Set.of("vcip", "fraud_screen", "pan_check", "ckycr_lookup", "address_confirmation", "upgrade_deadline");

    private final KycActivities acts = Workflow.newActivityStub(KycActivities.class, ActivityOptions.newBuilder()
            .setTaskQueue(KycActivities.TASK_QUEUE).setStartToCloseTimeout(Duration.ofSeconds(30))
            .setRetryOptions(RetryOptions.newBuilder().setInitialInterval(Duration.ofSeconds(1)).setBackoffCoefficient(2.0)
                    .setMaximumInterval(Duration.ofMinutes(5)).setMaximumAttempts(20).build()).build());

    /** The outside parties: asked for as long as an applicant can be kept waiting; {@code patient}, until they answer. */
    private final KycActivities outside = outside(ActivityOptions.newBuilder().setScheduleToCloseTimeout(Duration.ofDays(7)));
    private final KycActivities patient = outside(ActivityOptions.newBuilder());

    private static KycActivities outside(ActivityOptions.Builder o) {
        return Workflow.newActivityStub(KycActivities.class, o.setTaskQueue(KycActivities.TASK_QUEUE).setStartToCloseTimeout(Duration.ofSeconds(60))
                .setRetryOptions(RetryOptions.newBuilder().setInitialInterval(Duration.ofSeconds(2)).setBackoffCoefficient(2.0)
                        .setMaximumInterval(Duration.ofMinutes(10)).build()).build());
    }

    private KycApplication app;
    /** Whether this opening asks the outside parties; histories started before 2026-12-25 replay without them. */
    private boolean checked;
    /** The SIM that proved the applicant's number, whether they say its message is sent, and the filing still under way. */
    private String sim = "";
    private boolean sent, messageDue;
    private Promise<Void> filing;
    private String path = "", status = "STARTED", accountId = "", ckycr = "", reason = "", fy = "";
    private boolean esigned, vcipDone, vcipRefused, firstCredit, addressConfirmed;
    private String screening = "";
    private Boolean reviewCleared;
    private long balance, credits, upgradeDue;
    private String breach;
    private boolean ledgerDue;
    /** Who decided last, and the digest of the document the customer signed: both go into the events. */
    private String officer = "", signedDigest = "";
    /** Credits already seen, by source reference: a repeated signal is applied once. */
    private final java.util.Set<String> seen = new java.util.HashSet<>();

    @Override
    public State run(KycApplication a) {
        this.app = a;
        KycPolicy.Path p;
        try {
            KycPolicy.checkRef(a.customerRef());
            p = KycPolicy.path(a.path());
        } catch (IllegalArgumentException e) {
            throw ApplicationFailure.newNonRetryableFailure(e.getMessage(), "invalid-application");
        }
        path = p.name();
        fy = KycPolicy.financialYear(Workflow.currentTimeMillis());
        checked = Workflow.getVersion("kyc-outside-checks", Workflow.DEFAULT_VERSION, 1) >= 1;
        if (!checked) ckycr = acts.ckycrLookup(a.customerRef());
        // gates added after the first release; histories started before them replay without them
        if (Workflow.getVersion("kyc-gates", Workflow.DEFAULT_VERSION, 1) >= 1 && !gates()) return ended();
        switch (p) {
            case FULL_KYC_VCIP -> full();
            case CAPPED_OTP_EKYC -> capped();
            case NON_F2F_EDD -> edd();
        }
        return ended();
    }

    /** The end of the route: a refused applicant is forgotten, and a customer's filing is seen through. */
    private State ended() {
        if (checked && "REJECTED".equals(status)) {
            try {
                outside.forgetIdentity(app.applicationId());
            } catch (ActivityFailure e) {
                emit("identity_erased", "failed");
            }
        }
        filed();
        return state();
    }

    private boolean refuse(String step, String outcome, String why) {
        status = "REJECTED";
        reason = why;
        emit(step, outcome);
        return false;
    }

    /** An officer decides whether the opening goes on; false: it is refused. */
    private boolean review(String step, String why, String refused, String late) {
        status = "AWAITING_REVIEW";
        reason = why;
        reviewCleared = null;
        emit(step, "requested");
        boolean decided = Workflow.await(KycPolicy.VCIP_WINDOW, () -> reviewCleared != null);
        if (!decided || !reviewCleared) return refuse(step, decided ? "failed" : "expired", decided ? refused : late);
        status = "STARTED";
        reason = "";
        emit(step, "completed");
        return true;
    }

    /** The applicant's own phone sends a message, and the phone network says which number it came from. */
    private boolean number() {
        String text = KycPolicy.numberText(app.applicationId());
        long until = Workflow.currentTimeMillis() + KycPolicy.NUMBER_WINDOW.toMillis();
        status = "AWAITING_NUMBER";
        messageDue = true;
        emit("number_check", "requested");
        KycActivities.NumberProof p;
        while (true) {
            sent = false;
            p = outside.numberProof(app.applicationId(), text);
            if ("RECEIVED".equals(p.state())) break;
            reason = "OTHER_NUMBER".equals(p.state()) ? "the message came from another number; send it from the SIM of the number you gave" : "";
            if (Workflow.currentTimeMillis() >= until) {
                messageDue = false;
                return refuse("number_check", "expired", "the mobile number was not proved in time");
            }
            boolean early = until - Workflow.currentTimeMillis() > KycPolicy.NUMBER_WINDOW.minus(KycPolicy.NUMBER_LATER).toMillis();
            Workflow.await(early ? KycPolicy.NUMBER_SOON : KycPolicy.NUMBER_LATER, () -> sent);
        }
        messageDue = false;
        reason = "";
        if (p.simChangedAt() > Workflow.currentTimeMillis() - KycPolicy.SIM_SETTLED.toMillis())
            return refuse("number_check", "failed", "the SIM of this number was changed in the last days; apply again later");
        sim = p.sim();
        status = "STARTED";
        emit("number_check", "completed");
        return true;
    }

    private boolean pan() {
        KycActivities.PanCheck c = outside.panCheck(app);
        if ("NOT_FOUND".equals(c.status())) return refuse("pan_check", "failed", "the PAN is not known to the authority that issues them");
        if ("INACTIVE".equals(c.status())) return refuse("pan_check", "failed", "the PAN is not active");
        if (!c.dateOfBirthMatches()) return refuse("pan_check", "failed", "the date of birth is not the one the PAN was issued with");
        if (!c.nameMatches()) return review("pan_check", "the PAN was issued under another name", "the officer did not accept the PAN's other name",
                "the PAN's other name was not reviewed in time");
        emit("pan_check", "completed");
        return true;
    }

    private boolean registry() {
        KycActivities.Registry r = outside.registryLookup(app);
        ckycr = r.found() ? "found" : "";
        // one such account per person at all banks together, so its limits are the person's limits (para 25(8))
        if (r.otp() && KycPolicy.path(app.path()) == KycPolicy.Path.CAPPED_OTP_EKYC)
            return refuse("ckycr_lookup", "failed", "the KYC registry shows an account opened by OTP e-KYC already; apply with a video call instead");
        if (!r.differs().isEmpty()) return review("ckycr_lookup", "the KYC registry has another " + String.join(" and ", r.differs()),
                "the officer did not accept the KYC registry's entry", "the KYC registry's entry was not reviewed in time");
        emit("ckycr_lookup", "completed");
        return true;
    }

    /**
     * Whether the number is still on the SIM that proved it. If not, what was confirmed before the change (signature,
     * video call, address) does not count any more; confirmed again, it counts for the new SIM.
     */
    private boolean sameSim() {
        if (!checked) return true;
        String now = patient.numberSim(app.applicationId());
        if (now.equals(sim)) return true;
        sim = now;
        esigned = vcipDone = addressConfirmed = false;
        signedDigest = "";
        reason = "the SIM of the customer's number was changed: what was confirmed before is asked again";
        emit("number_check", "failed");
        return false;
    }

    /** Files the customer in the registry, beside the route: the account doesn't wait for it. */
    private void file(boolean full) {
        if (!checked) return;
        filed();
        filing = Async.procedure(outside::registryFile, app, full);
    }

    private void filed() {
        if (filing == null) return;
        try {
            filing.get();
            emit("ckycr_filing", "completed");
        } catch (ActivityFailure e) {
            emit("ckycr_filing", "failed");
        }
        filing = null;
    }

    /**
     * The agent's closed mandate (when an agent prepared the opening), the name match, then the fraud screen. False when
     * the opening is refused (status and reason set, event sent).
     */
    private boolean gates() {
        // the AccountOpenMandate product match came after the first gates; histories started before it replay without it
        if (Workflow.getVersion("kyc-account-open-mandate", Workflow.DEFAULT_VERSION, 1) >= 1 && app.openMandateId() != null) {
            KycActivities.MandateDecision d = acts.checkMandate(app);
            if (!d.allowed()) {
                status = "REJECTED";
                reason = "the agent's opening is outside the customer's mandate: " + String.join(", ", d.reasons());
                emit("mandate_check", "failed");
                return false;
            }
            emit("mandate_check", "completed");
        }
        if (!KycPolicy.namesMatch(app.holderName(), app.verifiedName())) {
            status = "REJECTED";
            reason = "the name on the application does not match the verified identity";
            emit("name_match", "failed");
            return false;
        }
        emit("name_match", "completed");
        if (checked) {
            try {
                if (!number() || !pan() || !registry()) return false;
            } catch (ActivityFailure e) {
                messageDue = false;
                return refuse("outside_checks", "failed", "an outside check could not be completed");
            }
        }
        screening = acts.screen(app);
        switch (screening) {
            case "INTERDICT" -> {
                status = "REJECTED";
                reason = "refused by the fraud screen";
                emit("fraud_screen", "failed");
                return false;
            }
            case "ALERT" -> {
                return review("fraud_screen", "", "the fraud analyst did not clear the opening", "the fraud alert was not reviewed in time");
            }
            default -> emit("fraud_screen", "completed"); // NO_ALERT, or UNKNOWN (recorded in the event)
        }
        return true;
    }

    private void full() {
        status = "AWAITING_VCIP";
        emit("vcip", "requested");
        long until = Workflow.currentTimeMillis() + KycPolicy.VCIP_WINDOW.toMillis();
        do {
            boolean done = Workflow.await(Duration.ofMillis(Math.max(1, until - Workflow.currentTimeMillis())), () -> vcipRefused || esigned && vcipDone);
            if (!done || vcipRefused) {
                refuse("vcip", done ? "failed" : "expired", done ? "V-CIP officer did not approve" : "V-CIP and eSign not completed in time");
                return;
            }
        } while (!sameSim());
        reason = "";
        accountId = acts.openAccount(app, false);
        status = "ACTIVE";
        ready(null);
        emit("vcip", "completed");
        file(true);
    }

    private void capped() {
        accountId = acts.openAccount(app, true);
        status = "CAPPED";
        upgradeDue = Workflow.currentTimeMillis() + KycPolicy.UPGRADE_WINDOW.toMillis();
        ready(Instant.ofEpochMilli(upgradeDue).atZone(KycPolicy.ZONE).toLocalDate().toString());
        emit("otp", "completed");
        emit("upgrade_deadline", "requested");
        file(false);
        // the limits are checked against the core's own books, daily and after each deposit; older histories only had
        // the credits reported to them
        boolean books = Workflow.getVersion("kyc-ledger-check", Workflow.DEFAULT_VERSION, 1) >= 1;
        while (true) {
            long left = upgradeDue - Workflow.currentTimeMillis();
            boolean checking = books && !"FROZEN".equals(status);
            Duration wait = Duration.ofMillis(checking ? Math.min(left, LEDGER_CHECK.toMillis()) : left);
            boolean woke = left > 0 && Workflow.await(wait, () -> upgraded() || !"FROZEN".equals(status) && (breach != null || books && ledgerDue));
            if (checking && !upgraded() && breach == null && Workflow.currentTimeMillis() < upgradeDue) {
                ledgerDue = false;
                KycActivities.Ledger l = acts.ledger(accountId);
                balance = l.balanceMinor();
                credits = l.creditsMinor();
                fy = l.financialYear();
                if (breach == null) breach = KycPolicy.capBreach(balance, credits, 0);
                continue;
            }
            if (upgraded()) {
                if (!sameSim()) continue;
                acts.release(accountId);
                path = KycPolicy.Path.FULL_KYC_VCIP.name();
                status = "ACTIVE";
                reason = "";
                emit("upgrade_deadline", "completed");
                file(true);
                return;
            }
            // histories started before the closing rule was read in the text only froze at the end of the year
            if (!woke && Workflow.getVersion("kyc-close-after-a-year", Workflow.DEFAULT_VERSION, 1) >= 1) {
                close();
                return;
            }
            if (!woke) {
                if ("FROZEN".equals(status)) {
                    reason = reason + "; full KYC not completed within the upgrade window";
                    emit("upgrade_deadline", "expired");
                } else {
                    freeze("full KYC not completed within the upgrade window", "upgrade_deadline", "expired");
                }
                // stays frozen until full KYC is done; no further timer
                Workflow.await(this::upgraded);
            } else if (breach != null && !"FROZEN".equals(status)) {
                freeze(breach, "cap_breach", "failed");
            }
        }
    }

    /**
     * A capped account whose year ran out without full KYC is closed at once (para 25(7)). One that still holds money is
     * blocked until staff have paid it out to the customer, and closed then; full KYC no longer revives it.
     */
    private void close() {
        reason = "full KYC not completed within a year";
        emit("upgrade_deadline", "expired");
        boolean closed = acts.close(accountId, reason);
        if (!closed) {
            status = "CLOSING";
            emit("account_closure", "requested");
            while (!closed) {
                Workflow.sleep(Duration.ofDays(1));
                closed = acts.close(accountId, reason);
            }
        }
        status = "CLOSED";
        emit("account_closure", "completed");
    }

    private void edd() {
        if (!app.vcipOffered()) {
            status = "REJECTED";
            reason = "V-CIP must be offered before a non-face-to-face opening without it";
            emit("vcip", "failed");
            return;
        }
        accountId = acts.openAccount(app, false);
        acts.freeze(accountId, "awaiting first credit from the customer's own KYC-complete account");
        status = "AWAITING_FIRST_CREDIT";
        emit("first_credit", "requested");
        boolean needsAddress = Workflow.getVersion("kyc-edd-address", Workflow.DEFAULT_VERSION, 1) >= 1;
        if (needsAddress) emit("address_confirmation", "requested");
        do Workflow.await(() -> firstCredit && (!needsAddress || addressConfirmed));
        while (!sameSim());
        reason = "";
        if (needsAddress) emit("address_confirmation", "completed");
        acts.release(accountId);
        status = "ACTIVE";
        ready(null);
        emit("first_credit", "completed");
        file(true);
    }

    private boolean upgraded() {
        return esigned && vcipDone;
    }

    private void freeze(String why, String step, String outcome) {
        acts.freeze(accountId, why);
        status = "FROZEN";
        reason = why;
        emit(step, outcome);
    }

    private void ready(String upgradeDueDate) {
        // the sign-in is linked when the account becomes usable; histories started before this replay without it
        if (Workflow.getVersion("kyc-link-sign-in", Workflow.DEFAULT_VERSION, 1) >= 1 && app.loginSubject() != null && !app.loginSubject().isBlank()) {
            try {   // the account is open either way: a link that cannot be made is reported, not undone
                acts.linkSignIn(app.loginSubject(), "kyc-" + app.applicationId());
                emit("sign_in_link", "completed");
            } catch (io.temporal.failure.ActivityFailure e) {
                emit("sign_in_link", "failed");
            }
        }
        if (app.offerId() == null || app.offerId().isBlank()) return;
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("account_ref", "XXXXXX" + (accountId.length() > 4 ? accountId.substring(accountId.length() - 4) : accountId));
        claims.put("ifsc", KycPolicy.IFSC);
        claims.put("account_type", "savings");
        claims.put("holder_name", app.holderName() == null ? "" : app.holderName());
        claims.put("opened_on", Instant.ofEpochMilli(Workflow.currentTimeMillis()).atZone(KycPolicy.ZONE).toLocalDate().toString());
        claims.put("kyc_path", path);
        if (upgradeDueDate != null) {
            claims.put("balance_cap_minor", KycPolicy.CAPPED_BALANCE_MINOR);
            claims.put("kyc_upgrade_due", upgradeDueDate);
        }
        acts.credentialReady(app.offerId(), claims);
    }

    /** kyc.stepup.v1 (api/asyncapi/difme.asyncapi.yaml KycStepUp). */
    private void emit(String step, String outcome) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("application_id", app.applicationId());
        e.put("path", path);
        e.put("step", step);
        e.put("outcome", outcome);
        e.put("subject_digest", app.customerRef());
        e.put("status", status);
        if (!accountId.isEmpty()) e.put("account_id", accountId);
        if (!reason.isEmpty()) e.put("reason", reason);
        e.put("risk", KycPolicy.Path.NON_F2F_EDD.name().equals(path) ? "HIGH" : "STANDARD");
        e.put("ckycr", ckycr.isEmpty() ? "absent" : "found");
        if (!screening.isEmpty()) e.put("fraud_screen", screening);
        if (!officer.isEmpty() && DECIDED.contains(step) && ("completed".equals(outcome) || "failed".equals(outcome))) e.put("officer", officer);
        if (!signedDigest.isEmpty()) e.put("document_digest", signedDigest);
        e.put("at", Instant.ofEpochMilli(Workflow.currentTimeMillis()).toString());
        acts.stepUp(e);
    }

    @Override
    public void vcip(Vcip o) {
        if (o == null || o.officerId() == null || o.officerId().isBlank()) return;
        officer = o.officerId();
        if (o.approved()) vcipDone = true;
        else vcipRefused = KycPolicy.Path.FULL_KYC_VCIP.name().equals(path) && !"ACTIVE".equals(status);
    }

    @Override
    public void review(Review r) {
        if (r == null || r.officerId() == null || r.officerId().isBlank() || !"AWAITING_REVIEW".equals(status) || reviewCleared != null) return;
        officer = r.officerId();
        reviewCleared = r.cleared();
    }

    @Override
    public void messageSent() { sent = true; }

    @Override
    public void address(Address a) {
        if (a == null || a.officerId() == null || a.officerId().isBlank() || !KycPolicy.ADDRESS_METHODS.contains(a.method())) return;
        if (!KycPolicy.Path.NON_F2F_EDD.name().equals(path)) return;
        officer = a.officerId();
        addressConfirmed = true;
    }

    @Override
    public void esign(String documentDigest) {
        if (documentDigest != null && documentDigest.matches("[A-Za-z0-9_-]{43}")) {
            esigned = true;
            signedDigest = documentDigest;
        }
    }

    @Override
    public void ledgerChanged() { ledgerDue = true; }

    @Override
    public void credit(Credit c) {
        if (c == null || c.amountMinor() <= 0 || c.sourceRef() == null || c.sourceRef().isBlank() || !seen.add(c.sourceRef())) return;
        String year = KycPolicy.financialYear(Workflow.currentTimeMillis());
        if (!year.equals(fy)) {
            fy = year;
            credits = 0;
        }
        switch (status) {
            case "AWAITING_FIRST_CREDIT" -> {
                if (!c.fromOwnKycAccount()) {
                    reason = "first credit must come from the customer's own KYC-complete account";
                    return;
                }
                reason = "";
                firstCredit = true;
                apply(c.amountMinor());
            }
            case "CAPPED" -> {
                String why = KycPolicy.capBreach(balance, credits, c.amountMinor());
                if (why != null) breach = why;
                else apply(c.amountMinor());
            }
            case "ACTIVE" -> apply(c.amountMinor());
            default -> { } // frozen, waiting or closed: refused
        }
    }

    private void apply(long amount) {
        balance += amount;
        credits += amount;
    }

    @Override
    public void debit(long amountMinor) {
        if (amountMinor > 0 && amountMinor <= balance && ("CAPPED".equals(status) || "ACTIVE".equals(status))) balance -= amountMinor;
    }

    @Override
    public String applicant() {
        return app == null || app.loginSubject() == null ? "" : app.loginSubject();
    }

    @Override
    public KycApplication application() { return app; }

    @Override
    public State state() {
        return new State(path, status, accountId, ckycr.isEmpty() ? "" : "found", esigned, vcipDone, balance, credits, fy, upgradeDue, reason, screening,
                addressConfirmed, messageDue ? new Message(KycPolicy.SMS_TO, KycPolicy.numberText(app.applicationId())) : null);
    }
}
