package dev.difme.process.api;

import dev.difme.core.common.Caller;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;

class CallerTest {
    private static String bearer(String payloadJson) {
        Base64.Encoder e = Base64.getUrlEncoder().withoutPadding();
        return "Bearer " + e.encodeToString("{}".getBytes(StandardCharsets.UTF_8)) + "."
                + e.encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8)) + ".sig";
    }

    @Test
    void readsUserAndGroupsFromVerifiedToken() {
        Caller c = Caller.from(bearer("{\"preferred_username\":\"asha\",\"groups\":[\"/compliance\",\"process-designers\"]}"));
        assertEquals("asha", c.user());
        assertEquals(List.of("compliance", "process-designers"), c.groups());
        c.require("process-designers");
    }

    @Test
    void aDecisionIsAPersonsOwn() {
        assertEquals("asha", Caller.from(bearer("{\"preferred_username\":\"asha\",\"groups\":[\"kyc-officers\"]}")).person("kyc-officers", "ops"));
        for (String t : new String[] {"{\"preferred_username\":\"asha\",\"groups\":[\"compliance\"]}", "{\"groups\":[\"ops\"]}",
                "{\"preferred_username\":\"asha\",\"groups\":[\"ops\"],\"act\":{\"sub\":\"agent\"}}"})
            assertThrows(jakarta.ws.rs.ForbiddenException.class, () -> Caller.from(bearer(t)).person("kyc-officers", "ops"), t);
    }

    @Test
    void anonymousWithoutToken() {
        assertThrows(jakarta.ws.rs.ForbiddenException.class, () -> Caller.from(null).require("ops"));
    }
}
