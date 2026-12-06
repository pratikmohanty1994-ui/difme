package dev.difme.core.common;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Ledger (TigerBeetle) account ids: derived from a business key, so creating one twice is harmless. */
public final class LedgerAccounts {
    private LedgerAccounts() {}

    /** The account id of a business key (what cmd-svc's account provisioning creates). */
    public static UUID idOf(String businessKey) {
        return UUID.nameUUIDFromBytes(("account/" + businessKey).getBytes(StandardCharsets.UTF_8));
    }

    /** A configured account: a UUID as is, anything else a business key. */
    public static UUID resolve(String idOrBusinessKey) {
        try {
            return UUID.fromString(idOrBusinessKey);
        } catch (IllegalArgumentException e) {
            return idOf(idOrBusinessKey);
        }
    }

    /** True when the value names an account by business key (so it may still need creating). */
    public static boolean isBusinessKey(String idOrBusinessKey) {
        try {
            UUID.fromString(idOrBusinessKey);
            return false;
        } catch (IllegalArgumentException e) {
            return true;
        }
    }
}
