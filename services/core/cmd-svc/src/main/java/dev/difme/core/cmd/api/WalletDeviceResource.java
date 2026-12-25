package dev.difme.core.cmd.api;

import dev.difme.core.cmd.device.PaymentDevices;
import dev.difme.core.cmd.device.SignedIntent;
import dev.difme.core.cmd.saga.AccountActivitiesImpl;
import dev.difme.core.common.LedgerAccounts;
import dev.difme.core.common.process.ProvisioningInput;
import io.smallrye.common.annotation.RunOnVirtualThread;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.Response;
import java.util.HexFormat;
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
    private static final Pattern CUSTOMER = Pattern.compile("[A-Za-z0-9._-]{1,64}"), DEVICE = Pattern.compile("[A-Za-z0-9._-]{8,64}");

    public record NewDevice(String device_id, String public_key) {}

    @Inject PaymentDevices devices;
    @Inject AccountActivitiesImpl accounts;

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
        UUID account = account(customer);
        if (account == null) return problem(400, "customer");
        String standing = devices.standing(account);
        // The bank knows its customer already; core opens the wallet account the first time a phone asks to pay from it.
        if (standing == null) accounts.openWallet(new ProvisioningInput(null, customer, null, "INR", null));
        else if (!"ACTIVE".equals(standing)) return problem(409, "the account is " + standing.toLowerCase(java.util.Locale.ROOT));
        devices.register(account, d.device_id(), key);
        return Response.status(201).entity(Map.of("account_id", account.toString())).build();
    }

    @GET
    public Response list(@PathParam("customer") String customer) {
        UUID account = account(customer);
        return account == null ? problem(400, "customer") : Response.ok(Map.of("devices", devices.of(account), "removed", devices.removed(account))).build();
    }

    @DELETE @Path("/{device}")
    public Response revoke(@PathParam("customer") String customer, @PathParam("device") String device) {
        UUID account = account(customer);
        if (account == null || !DEVICE.matcher(device).matches() || !devices.revoke(account, device)) return problem(404, "no such phone");
        return Response.noContent().build();
    }

    private static UUID account(String customer) {
        return CUSTOMER.matcher(customer).matches() ? LedgerAccounts.idOf(customer) : null;
    }

    private static Response problem(int status, String detail) {
        return Response.status(status).type("application/problem+json").entity(Map.of("type", "about:blank", "status", status, "detail", detail)).build();
    }
}
