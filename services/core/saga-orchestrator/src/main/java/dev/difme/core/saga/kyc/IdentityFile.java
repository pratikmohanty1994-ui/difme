package dev.difme.core.saga.kyc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.difme.core.saga.lending.FineractBook;
import java.io.IOException;
import java.time.LocalDate;
import java.time.Period;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * An applicant's PAN, date of birth and mobile number, kept where a bank keeps them: with the customer in the core
 * (Fineract: a pending client {@code kyc-<application>} and its row in the datatable difme_kyc_identity). The workflow
 * and its events only ever carry the application id, so none of it reaches Temporal's history, Kafka or a log. A refused
 * application's file is erased. There is no way to change the number: an account's messages and passcodes go to the
 * number it was opened with, and another one takes a new due-diligence check (para 44).
 */
public final class IdentityFile {
    /** {@code mobile}: the ten digits, without the country code. */
    public record Identity(String pan, String dateOfBirth, String mobile) {
        @Override
        public String toString() { return "Identity[" + masked() + "]"; }   // a record would print all three

        /** As it may be shown: the first two and the last letter. */
        String masked() { return pan == null || pan.length() != 10 ? "?" : pan.substring(0, 2) + "XXXXXXX" + pan.charAt(9); }
    }

    static final String TABLE = "difme_kyc_identity";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter D = DateTimeFormatter.ofPattern("dd MMMM yyyy", Locale.ENGLISH);
    private static final Pattern PAN = Pattern.compile("[A-Z]{3}P[A-Z][0-9]{4}[A-Z]"), MOBILE = Pattern.compile("[6-9][0-9]{9}");   // P: a person's PAN

    private final FineractBook.Api core;

    public IdentityFile(FineractBook.Api core) { this.core = core; }

    /** The three, checked for their shape; the message of a refusal names the field and never its value. */
    public static Identity checked(String pan, String dateOfBirth, String mobile) {
        if (pan == null || !PAN.matcher(pan.trim().toUpperCase(Locale.ROOT)).matches()) throw new IllegalArgumentException("pan: a person's PAN, as on the card");
        LocalDate born;
        try {
            born = LocalDate.parse(dateOfBirth == null ? "" : dateOfBirth.trim());
        } catch (java.time.format.DateTimeParseException e) {
            throw new IllegalArgumentException("dateOfBirth: yyyy-mm-dd");
        }
        int age = Period.between(born, LocalDate.now(KycPolicy.ZONE)).getYears();
        if (age < 18 || age > 120) throw new IllegalArgumentException("dateOfBirth: this account is for adults");
        if (mobile == null || !MOBILE.matcher(mobile.trim()).matches()) throw new IllegalArgumentException("mobile: ten digits, without +91");
        return new Identity(pan.trim().toUpperCase(Locale.ROOT), born.toString(), mobile.trim());
    }

    /** The core's own error text can repeat a value it was sent, so only its status goes on. */
    private JsonNode call(String method, String path, JsonNode body) throws InterruptedException {
        try {
            return core.call(method, path, body);
        } catch (IOException e) {
            var status = Pattern.compile("HTTP \\d{3}").matcher(String.valueOf(e.getMessage()));
            boolean answered = status.find();
            if (answered && "HTTP 404".equals(status.group())) return null;
            throw new IllegalStateException("identity file: " + (answered ? status.group() : "the core is not reachable"));
        }
    }

    private JsonNode client(String applicationId) throws InterruptedException {
        JsonNode c = call("GET", "clients/external-id/kyc-" + applicationId, null);
        return c == null || !c.path("id").isNumber() ? null : c;
    }

    private Identity row(long client) throws InterruptedException {
        JsonNode r = call("GET", "datatables/" + TABLE + "/" + client, null);
        if (r == null || r.isEmpty()) return null;
        r = r.path(0);
        return new Identity(r.path("pan").asText(), r.path("date_of_birth").asText(), r.path("mobile").asText());
    }

    /** Whether the core has this application already; throws when it can't say, before anything of the customer's is used up. */
    public boolean has(String applicationId) {
        try {
            return client(applicationId) != null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Keeps the applicant's file. Again with the same details is fine; with others it is refused (false). */
    public boolean keep(String applicationId, String holderName, Identity who) {
        try {
            JsonNode c = client(applicationId);
            long id;
            if (c != null) id = c.path("id").asLong();
            else id = call("POST", "clients", JSON.createObjectNode().put("dateFormat", "dd MMMM yyyy").put("locale", "en").put("officeId", 1).put("legalFormId", 1)
                    .put("externalId", "kyc-" + applicationId).put("active", false).put("submittedOnDate", LocalDate.now(KycPolicy.ZONE).format(D))
                    .put("firstname", "DIFME").put("lastname", holderName)).path("clientId").asLong();
            Identity known = row(id);
            if (known != null) return known.equals(who);
            call("POST", "datatables/" + TABLE + "/" + id, JSON.createObjectNode().put("locale", "en").put("pan", who.pan())
                    .put("date_of_birth", who.dateOfBirth()).put("mobile", who.mobile()));
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** The applicant's file; an application without one can't be checked, which no retry changes. */
    public Identity read(String applicationId) throws InterruptedException {
        JsonNode c = client(applicationId);
        Identity who = c == null ? null : row(c.path("id").asLong());
        if (who == null) throw io.temporal.failure.ApplicationFailure.newNonRetryableFailure("no identity file for the application", "identity-file");
        return who;
    }

    /** Erases the file of an application that never became an account; one that did keeps it, as the law asks. */
    public void erase(String applicationId) throws InterruptedException {
        JsonNode c = client(applicationId);
        if (c == null) return;
        long id = c.path("id").asLong();
        ObjectNode none = JSON.createObjectNode();
        if (c.path("active").asBoolean()) return;
        if (row(id) != null) call("DELETE", "datatables/" + TABLE + "/" + id, none);
        call("DELETE", "clients/" + id, none);
    }
}
