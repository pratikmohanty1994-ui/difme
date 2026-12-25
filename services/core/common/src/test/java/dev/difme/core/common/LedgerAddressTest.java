package dev.difme.core.common;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class LedgerAddressTest {
    @Test
    void namesBecomeAddresses() {
        assertArrayEquals(new String[] {"127.0.0.1:3000", "10.0.0.7:3001", "3000", "[::1]:3000"}, LedgerAddress.resolve("localhost:3000, 10.0.0.7:3001,3000,[::1]:3000"));
        assertThrows(IllegalStateException.class, () -> LedgerAddress.resolve("no-such-host.invalid:3000"));
    }
}
