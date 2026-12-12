package dev.difme.offermate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Cards come only from the agent PSP's hosted page: OfferMate holds a reference, the bank, network and last four. */
@QuarkusTest
class CardsTest {
    @Inject World world;

    @BeforeEach
    void reset() {
        world.reset();
    }

    private static String pageId(JsonNode e) {
        String url = e.path("consentUrl").asText();
        return url.substring(url.lastIndexOf('/') + 1);
    }

    @Test
    void aFinishedCardPageBecomesACardOnceWithItsBank() throws Exception {
        Shopper s = new Shopper();
        JsonNode e = s.json(s.post("/cards/enrolments", null), 201);
        String id = pageId(e);
        assertTrue(e.path("consentUrl").asText().startsWith("https://agent-psp.difme.local/consent/card/"), e.toString());
        assertEquals(World.T0 + 900_000, e.path("expiresAtMs").asLong());
        String cardholder = world.enrolments.get(id).path("cardholderId").asText();
        assertTrue(cardholder.startsWith("om-") && !cardholder.contains(s.sub), "the PSP knows a pseudonym, not the subject: " + cardholder);

        assertEquals(0, s.json(s.get("/cards"), 200).size(), "nothing until the card and passkey are made");
        world.finishEnrolment(id, "437551", "0015", "Visa");
        JsonNode cards = s.json(s.get("/cards"), 200);
        assertEquals(1, cards.size(), cards.toString());
        assertEquals("card_" + id, cards.get(0).path("ref").asText());
        assertEquals("HDFC Bank", cards.get(0).path("bank").asText(), "the operator's BIN table names the bank");
        assertEquals("Visa", cards.get(0).path("network").asText());
        assertEquals("0015", cards.get(0).path("last4").asText());
        assertEquals(1, s.json(s.get("/cards"), 200).size(), "read again: still one card");
        long told = s.json(s.get("/notices"), 200).findValues("text").stream().filter(t -> t.asText().contains("ending 0015 added")).count();
        assertEquals(1, told, "the shopper is told once");

        // another shopper sees none of it and can't remove it
        Shopper other = new Shopper();
        assertEquals(0, other.json(other.get("/cards"), 200).size());
        other.delete("/cards/card_" + id).then().statusCode(404);
        s.delete("/cards/card_" + id).then().statusCode(204);
        assertEquals(0, s.json(s.get("/cards"), 200).size());
    }

    @Test
    void aCardOfAnUnlistedBinIsKeptAsOtherBank() throws Exception {
        Shopper s = new Shopper();
        String id = pageId(s.json(s.post("/cards/enrolments", null), 201));
        world.finishEnrolment(id, "411111", "1111", "Visa");
        assertEquals("Other bank", s.json(s.get("/cards"), 200).get(0).path("bank").asText());
    }

    @Test
    void pagesExpireAndOnlyAFewMayBeOpen() throws Exception {
        Shopper s = new Shopper();
        String first = pageId(s.json(s.post("/cards/enrolments", null), 201));
        s.json(s.post("/cards/enrolments", null), 201);
        s.json(s.post("/cards/enrolments", null), 201);
        s.post("/cards/enrolments", null).then().statusCode(409);
        world.now.addAndGet(900_000);                           // all three expire unused
        assertEquals(0, s.json(s.get("/cards"), 200).size());
        assertFalse(world.enrolments.get(first).has("card"));
        String fresh = pageId(s.json(s.post("/cards/enrolments", null), 201));
        world.finishEnrolment(fresh, "437552", "0023", "Visa");
        JsonNode cards = s.json(s.get("/cards"), 200);
        assertEquals(1, cards.size());
        assertEquals("ICICI Bank", cards.get(0).path("bank").asText());
    }

    @Test
    void whenThePspIsDownTheCardsOnFileStillShow() throws Exception {
        Shopper s = new Shopper();
        String id = pageId(s.json(s.post("/cards/enrolments", null), 201));
        world.finishEnrolment(id, "437553", "0031", "Visa");
        assertEquals(1, s.json(s.get("/cards"), 200).size());
        s.json(s.post("/cards/enrolments", null), 201);
        world.pspDown = true;
        assertEquals(1, s.json(s.get("/cards"), 200).size(), "the open page is read again later");
        s.post("/cards/enrolments", null).then().statusCode(503);
    }
}
