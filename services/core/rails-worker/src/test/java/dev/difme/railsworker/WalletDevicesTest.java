package dev.difme.railsworker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The facade names the customer to core from the gateway's header alone. */
class WalletDevicesTest {
    static final String AT = "http://core/internal/wallets/cust-a/devices";
    final DelegationTest.FakePlatform core = new DelegationTest.FakePlatform();
    final BankResource bank = new BankResource();

    WalletDevicesTest() {
        bank.coreUrl = "http://core";
        bank.use(new CustomerBank(new CustomerBankTest.FakeCbs(), 1, Clock.systemUTC()));
        bank.use(core);
    }

    @Test
    void aCustomersPhoneIsRegisteredForTheirOwnAccount() {
        core.on("POST " + AT, 201, "{\"account_id\":\"x\"}");
        var phone = new BankResource.NewDevice("phone-12345678", "04ab");
        var r = bank.addDevice("cust-a", phone);
        assertEquals(201, r.getStatus());
        assertEquals("{\"account_id\":\"x\"}", r.getEntity());
        assertEquals(List.of("POST " + AT + " {\"device_id\":\"phone-12345678\",\"public_key\":\"04ab\"}"), core.calls);
        core.calls.clear();
        assertEquals(401, bank.addDevice(null, phone).getStatus());
        assertEquals(404, bank.addDevice("nobody", phone).getStatus());
        assertEquals(404, bank.addDevice("../cust-a", phone).getStatus());
        assertEquals(400, bank.addDevice("cust-a", new BankResource.NewDevice("phone-12345678", null)).getStatus());
        assertEquals(404, bank.removeDevice("cust-a", "../../cust-b/devices/x").getStatus());
        assertTrue(core.calls.isEmpty(), core.calls.toString());
    }

    @Test
    void moneyIsSetAsideForAPhone() {
        String at = AT + "/phone-12345678/offline";
        core.on("POST " + at, 202, "{\"status\":\"PENDING\"}");
        assertEquals(202, bank.setAside("cust-a", "k", "phone-12345678", new BankResource.SetAside(5_000L)).getStatus());
        assertEquals(List.of("POST " + at + " {\"amount_minor\":5000}"), core.calls);
        core.on("POST " + at, 409, "{\"detail\":\"the account doesn't hold that much\"}");
        var r = bank.setAside("cust-a", "k", "phone-12345678", new BankResource.SetAside(5_000L));
        assertEquals(409, r.getStatus());
        assertTrue(r.getEntity().toString().contains("doesn't hold that much"), r.getEntity().toString());
        core.on("POST " + at, 422, "{}");
        assertEquals(400, bank.setAside("cust-a", "k", "phone-12345678", new BankResource.SetAside(5_000L)).getStatus());
        core.calls.clear();
        assertEquals(400, bank.setAside("cust-a", null, "phone-12345678", new BankResource.SetAside(5_000L)).getStatus());
        assertEquals(400, bank.setAside("cust-a", "k", "phone-12345678", new BankResource.SetAside(0L)).getStatus());
        assertEquals(404, bank.setAside("cust-a", "k", "../x", new BankResource.SetAside(1L)).getStatus());
        assertEquals(401, bank.setAside(null, "k", "phone-12345678", new BankResource.SetAside(1L)).getStatus());
        assertTrue(core.calls.isEmpty(), core.calls.toString());
    }

    @Test
    void coresRefusalsAreTheCustomers() {
        for (int[] s : new int[][] {{400, 400}, {409, 409}, {500, 503}, {503, 503}}) {
            core.on("POST " + AT, s[0], "{}");
            assertEquals(s[1], bank.addDevice("cust-a", new BankResource.NewDevice("phone-12345678", "04ab")).getStatus());
        }
        core.on("DELETE " + AT + "/phone-12345678", 204, "");
        assertEquals(204, bank.removeDevice("cust-a", "phone-12345678").getStatus());
        assertEquals(404, bank.removeDevice("cust-a", "phone-87654321").getStatus());
    }
}
