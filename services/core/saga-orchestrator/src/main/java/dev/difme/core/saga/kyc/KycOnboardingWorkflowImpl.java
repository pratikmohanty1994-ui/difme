package dev.difme.core.saga.kyc;

import dev.difme.core.common.process.KycActivities;
import dev.difme.core.common.process.KycApplication;
import dev.difme.core.common.process.KycOnboardingWorkflow;
import io.temporal.activity.ActivityOptions;
import io.temporal.common.RetryOptions;
import io.temporal.failure.ApplicationFailure;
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
 * (the product inside the customer's AccountOpenMandate bounds and in the bank's catalogue); the name on the application must match the verified identity's name, and the opening is screened on
 * Tazama (an alert waits for a fraud analyst's review; an interdiction refuses it).
 * Every change publishes kyc.stepup.v1. No Aadhaar number enters the workflow: the customer is a salted digest.
 */
public class KycOnboardingWorkflowImpl implements KycOnboardingWorkflow {
    static final Duration LEDGER_CHECK = Duration.ofDays(1);
    private static final java.util.Set<String> DECIDED = java.util.Set.of("vcip", "fraud_screen", "address_confirmation", "upgrade_deadline");

    private final KycActivities acts = Workflow.newActivityStub(KycActivities.class, ActivityOptions.newBuilder()
            .setTaskQueue(KycActivities.TASK_QUEUE).setStartToCloseTimeout(Duration.ofSeconds(30))
            .setRetryOptions(RetryOptions.newBuilder().setInitialInterval(Duration.ofSeconds(1)).setBackoffCoefficient(2.0)
                    .setMaximumInterval(Duration.ofMinutes(5)).setMaximumAttempts(20).build()).build());

    private KycApplication app;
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
        ckycr = acts.ckycrLookup(a.customerRef());
        // gates added after the first release; histories started before them replay without them
        if (Workflow.getVersion("kyc-gates", Workflow.DEFAULT_VERSION, 1) >= 1 && !gates()) return state();
        switch (p) {
            case FULL_KYC_VCIP -> full();
            case CAPPED_OTP_EKYC -> capped();
            case NON_F2F_EDD -> edd();
        }
        return state();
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
        screening = acts.screen(app);
        switch (screening) {
            case "INTERDICT" -> {
                status = "REJECTED";
                reason = "refused by the fraud screen";
                emit("fraud_screen", "failed");
                return false;
            }
            case "ALERT" -> {
                status = "AWAITING_REVIEW";
                emit("fraud_screen", "requested");
                boolean decided = Workflow.await(KycPolicy.VCIP_WINDOW, () -> reviewCleared != null);
                if (!decided || !reviewCleared) {
                    status = "REJECTED";
                    reason = decided ? "the fraud analyst did not clear the opening" : "the fraud alert was not reviewed in time";
                    emit("fraud_screen", decided ? "failed" : "expired");
                    return false;
                }
                status = "STARTED";
                emit("fraud_screen", "completed");
            }
            default -> emit("fraud_screen", "completed"); // NO_ALERT, or UNKNOWN (recorded in the event)
        }
        return true;
    }

    private void full() {
        status = "AWAITING_VCIP";
        emit("vcip", "requested");
        boolean done = Workflow.await(KycPolicy.VCIP_WINDOW, () -> vcipRefused || esigned && vcipDone);
        if (!done || vcipRefused) {
            status = "REJECTED";
            reason = done ? "V-CIP officer did not approve" : "V-CIP and eSign not completed in time";
            emit("vcip", done ? "failed" : "expired");
            return;
        }
        accountId = acts.openAccount(app, false);
        status = "ACTIVE";
        ready(null);
        emit("vcip", "completed");
    }

    private void capped() {
        accountId = acts.openAccount(app, true);
        status = "CAPPED";
        upgradeDue = Workflow.currentTimeMillis() + KycPolicy.UPGRADE_WINDOW.toMillis();
        ready(Instant.ofEpochMilli(upgradeDue).atZone(KycPolicy.ZONE).toLocalDate().toString());
        emit("otp", "completed");
        emit("upgrade_deadline", "requested");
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
                acts.release(accountId);
                path = KycPolicy.Path.FULL_KYC_VCIP.name();
                status = "ACTIVE";
                reason = "";
                emit("upgrade_deadline", "completed");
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
        Workflow.await(() -> firstCredit && (!needsAddress || addressConfirmed));
        if (needsAddress) emit("address_confirmation", "completed");
        acts.release(accountId);
        status = "ACTIVE";
        ready(null);
        emit("first_credit", "completed");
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
                addressConfirmed);
    }
}
