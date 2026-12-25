package dev.difme.core.cmd.api;

import dev.difme.core.cmd.device.KeyProof;
import dev.difme.core.cmd.device.OfflineReserve;
import dev.difme.core.cmd.device.PaymentDevices;
import dev.difme.core.cmd.device.PhoneLinks;
import dev.difme.core.cmd.device.SignedIntent;
import dev.difme.core.cmd.saga.AccountActivitiesImpl;
import dev.difme.core.common.LedgerAccounts;
import dev.difme.core.common.Uuid7;
import dev.difme.core.common.process.ProvisioningInput;
import io.smallrye.common.annotation.RunOnVirtualThread;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Response;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * The phones that may pay from a customer's wallet account (ADR-016). Only the bank's facade calls this, with the
 * customer its gateway signed in; the public API publishes /v1/payments and /v1/transfers and nothing else of this port.
 */
@Path("/internal/wallets/{customer}/devices")
@RunOnVirtualThread
public class WalletDeviceResource {
    private static final Pattern CUSTOMER = Pattern.compile("[A-Za-z0-9._-]{1,64}"), DEVICE = Pattern.compile("[A-Za-z0-9._-]{8,64}"),
            TOPIC = Pattern.compile("difme-[0-9a-f]{32}");

    /** @param key_proof the certificates its chip gave the key, the key's own first (DER, hex); none from a phone that has no such chip */
    public record NewDevice(String device_id, String public_key, String push_topic, List<String> key_proof) {}

    /** @param by the phone that answers; {@code signature}: its key's over the request it was shown (hex) */
    public record Said(String by, Boolean approve, String signature) {}

    public record SetAside(Long amount_minor) {}

    /** @param offline_minor what this phone may spend offline is paid from here; {@code key_held}: STRONGBOX, TEE, or null when it showed no proof */
    public record Device(String device_id, String registered_at, long offline_minor, String key_held) {}

    /** @param released_at when what is left in reserve goes back to the account; null when there is nothing */
    public record Removed(String device_id, String registered_at, String removed_at, long offline_minor, String released_at) {}

    @Inject PaymentDevices devices;
    @Inject PhoneLinks links;
    @Inject KeyProof proof;
    @Inject OfflineReserve reserve;
    @Inject AccountActivitiesImpl accounts;

    /** 201: the phone may pay. 202: a phone that is linked already has to approve it; asking again tells what became of it. */
    @POST
    public Response register(@PathParam("customer") String customer, NewDevice d) {
        if (d == null || d.device_id() == null || !DEVICE.matcher(d.device_id()).matches()) return problem(400, "device_id: 8 to 64 letters, digits, dots, dashes");
        byte[] key;
        try {
            key = HexFormat.of().parseHex(d.public_key() == null ? "" : d.public_key());
        } catch (IllegalArgumentException e) {
            key = new byte[0];
        }
        if (!SignedIntent.isKey(key)) return problem(400, "public_key: an uncompressed P-256 point in hex");
        if (d.push_topic() != null && !TOPIC.matcher(d.push_topic()).matches()) return problem(400, "push_topic: difme- and 32 hex digits");
        List<byte[]> chain;
        try {
            if (d.key_proof() != null && (d.key_proof().size() > 8 || d.key_proof().stream().anyMatch(c -> c == null || c.length() > 8192))) throw new IllegalArgumentException();
            chain = d.key_proof() == null ? List.of() : d.key_proof().stream().map(HexFormat.of()::parseHex).toList();
        } catch (IllegalArgumentException e) {
            return problem(400, "key_proof: at most 8 certificates in hex, each at most 4 KB");
        }
        UUID account = account(customer);
        if (account == null) return problem(400, "customer");
        String held = proof.holder(d.device_id(), key, chain);
        if (held == null && proof.required()) return problem(409, "this phone can't show that its key is safe in its chip");
        String standing = devices.standing(account);
        // The bank knows its customer already; core opens the wallet account the first time a phone asks to pay from it.
        if (standing == null) accounts.openWallet(new ProvisioningInput(null, customer, null, "INR", null));
        else if (!"ACTIVE".equals(standing)) return problem(409, "the account is " + standing.toLowerCase(java.util.Locale.ROOT));
        PhoneLinks.Asked a;
        try {
            a = links.ask(account, d.device_id(), key, d.push_topic(), held);
        } catch (PhoneLinks.Refused e) {
            return problem(409, e.getMessage());
        }
        if (a.linked()) return Response.status(201).entity(Map.of("account_id", account.toString())).build();
        Map<String, Object> waits = new java.util.TreeMap<String, Object>(Map.of("request_id", a.request().toString(), "code", a.code()));
        if (a.freeAt() != null) waits.put("free_at", a.freeAt().toString());
        return Response.status(202).entity(waits).build();
    }

    /** A linked phone's yes or no to a further one. */
    @POST @Path("/requests/{request}")
    public Response answer(@PathParam("customer") String customer, @PathParam("request") String request, Said s) {
        UUID account = account(customer), id;
        byte[] signature;
        try {
            id = UUID.fromString(request);
            signature = HexFormat.of().parseHex(s == null || s.signature() == null ? "" : s.signature());
        } catch (IllegalArgumentException e) {
            return problem(400, "a request's id, and a signature in hex");
        }
        if (account == null || s == null || s.approve() == null || s.by() == null || !DEVICE.matcher(s.by()).matches()) return problem(400, "by, approve and signature");
        return switch (links.answer(account, id, s.by(), s.approve(), signature)) {
            case DONE -> Response.noContent().build();
            case GONE -> problem(404, "no such request");
            case NOT_YOURS -> problem(403, "not signed by a phone that may answer");
        };
    }

    @GET
    public Response list(@PathParam("customer") String customer) {
        UUID account = account(customer);
        if (account == null) return problem(400, "customer");
        Map<String, OfflineReserve.Held> held = reserve.held(account);
        return Response.ok(Map.of(
                "waiting", links.waiting(account),
                "devices", devices.of(account).stream().map(d -> new Device(d.device_id(), d.registered_at(), held(held, d.device_id()), d.key_held())).toList(),
                "removed", devices.removed(account).stream().map(d -> new Removed(d.device_id(), d.registered_at(), d.removed_at(), held(held, d.device_id()),
                        held(held, d.device_id()) == 0 || held.get(d.device_id()).released() == null ? null : held.get(d.device_id()).released().toString())).toList())).build();
    }

    /** Sets money aside for what the phone may spend offline. The phone gets the rights to it at its next sync. */
    @POST @Path("/{device}/offline")
    public Response setAside(@PathParam("customer") String customer, @PathParam("device") String device, @HeaderParam("Idempotency-Key") String key, SetAside s) {
        if (!Uuid7.isValid(key)) return problem(422, "Idempotency-Key must be a UUIDv7");
        UUID account = account(customer);
        if (account == null || !DEVICE.matcher(device).matches()) return problem(404, "no such phone");
        if (s == null || s.amount_minor() == null) return problem(400, "amount_minor");
        String standing = devices.standing(account);
        if (!"ACTIVE".equals(standing)) return problem(409, "the account is " + (standing == null ? "not open" : standing.toLowerCase(java.util.Locale.ROOT)));
        try {
            boolean done = reserve.setAside(UUID.fromString(key), account, device, s.amount_minor());
            return Response.status(done ? 201 : 202).entity(Map.of("status", done ? "DONE" : "PENDING")).build();
        } catch (OfflineReserve.Refused e) {
            return problem(e.status, e.getMessage());
        }
    }

    private static long held(Map<String, OfflineReserve.Held> all, String device) {
        return all.containsKey(device) ? all.get(device).amount() : 0;
    }

    @DELETE @Path("/{device}")
    public Response revoke(@PathParam("customer") String customer, @PathParam("device") String device) {
        UUID account = account(customer);
        if (account == null || !DEVICE.matcher(device).matches() || !links.remove(account, device)) return problem(404, "no such phone");
        return Response.noContent().build();
    }

    private static UUID account(String customer) {
        return CUSTOMER.matcher(customer).matches() ? LedgerAccounts.idOf(customer) : null;
    }

    private static Response problem(int status, String detail) {
        return Response.status(status).type("application/problem+json").entity(Map.of("type", "about:blank", "status", status, "detail", detail)).build();
    }
}
