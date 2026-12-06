package dev.difme.vc.status;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.difme.vc.TestKeys;
import dev.difme.vc.jose.Jws;
import org.junit.jupiter.api.Test;

class StatusListTest {
    @Test
    void draftOneBitExample() {
        // draft-ietf-oauth-status-list: statuses 1,0,0,1,1,1,0,1, 1,1,0,0,0,1,0,1 -> bytes B9 A3 -> eNrbuRgAAhcBXQ
        int[] st = {1, 0, 0, 1, 1, 1, 0, 1, 1, 1, 0, 0, 0, 1, 0, 1};
        StatusList l = new StatusList(16, 1);
        for (int i = 0; i < st.length; i++) l.set(i, st[i]);
        assertEquals("eNrbuRgAAhcBXQ", l.lst());
        StatusList back = StatusList.fromLst(l.lst(), 1, 1024);
        for (int i = 0; i < st.length; i++) assertEquals(st[i], back.get(i));
    }

    @Test
    void twoBitsHoldSuspended() {
        StatusList l = new StatusList(1024, 2);
        l.set(5, StatusList.SUSPENDED);
        l.set(6, StatusList.INVALID);
        l.set(5, StatusList.INVALID);
        assertEquals(StatusList.INVALID, l.get(5));
        assertEquals(StatusList.INVALID, l.get(6));
        assertEquals(StatusList.VALID, l.get(4));
        assertThrows(IllegalArgumentException.class, () -> l.set(1024, 1));
        assertThrows(IllegalArgumentException.class, () -> new StatusList(16, 1).set(0, 2));
    }

    @Test
    void signedTokenAndInflationLimit() {
        TestKeys.Key k = TestKeys.ps256();
        StatusList l = new StatusList(131072, 2);
        l.set(77, StatusList.INVALID);
        String t = l.token("https://vc.difme.local/status/1", 1, 2, 30, k.signer());
        Jws.Parsed j = Jws.verify(t, k.pair().getPublic());
        assertEquals("statuslist+jwt", j.header().path("typ").asText());
        StatusList r = StatusList.fromLst(j.payload().path("status_list").path("lst").asText(), 2, 1 << 20);
        assertEquals(StatusList.INVALID, r.get(77));
        assertThrows(IllegalArgumentException.class, () -> StatusList.fromLst(l.lst(), 2, 1000));
    }
}
