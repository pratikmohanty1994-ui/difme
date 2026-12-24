package dev.difme.exchange.matching;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class ProjectorMainTest {
    private static final String ONE = "0=localhost:9010", THREE = "0=e-0:9010,1=e-1:9010,2=e-2:9010";

    /** Members on other hosts answer to this address; on localhost their answers never arrive (cluster run 2026-12-24). */
    @Test
    void severalMembersNeedAReachableEgress() {
        assertEquals("10.42.0.7:9021", ProjectorMain.egressEndpoint("10.42.0.7:9021", THREE));
        assertEquals("localhost:0", ProjectorMain.egressEndpoint("localhost:0", ONE));
        for (String unreachable : new String[] {"localhost:0", "127.0.0.1:9021", "[::1]:0", ":9021", ""}) {
            assertThrows(IllegalArgumentException.class, () -> ProjectorMain.egressEndpoint(unreachable, THREE), unreachable);
        }
    }
}
