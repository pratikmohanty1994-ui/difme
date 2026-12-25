package dev.difme.offermate.agent;

import dev.difme.offermate.agent.Model.Address;
import dev.difme.offermate.agent.Model.AddressIn;
import com.fasterxml.jackson.databind.JsonNode;
import dev.difme.offermate.agent.Model.CardEnrolment;
import dev.difme.offermate.agent.Model.CardRef;
import dev.difme.offermate.agent.Model.Notice;
import dev.difme.offermate.agent.Model.Profile;
import dev.difme.offermate.jose.Jose;
import dev.difme.offermate.ports.Ports;
import dev.difme.offermate.store.Store;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The shopper's own records: profile, address book (each address sealed under the entity's AES key, bound to the
 * customer and the address id, so a row moved to another customer does not open), enrolled cards and notices.
 */
public final class People {
    public static final int MAX_ADDRESSES = 10;
    private static final Set<String> LABELS = Set.of("Home", "Work", "Other");
    private static final Pattern NAME = Pattern.compile("^[\\p{L}\\p{M} .'-]{1,60}$");
    private static final Pattern TEXT = Pattern.compile("^[\\p{L}\\p{M}\\p{N} ,./#&()'-]+$");
    private static final Pattern PINCODE = Pattern.compile("^[1-9]\\d{5}$");
    private static final Pattern MOBILE = Pattern.compile("^[6-9]\\d{9}$");
    public static final int MAX_OPEN_ENROLMENTS = 3;
    /** A card typed but its passkey never made: the page is read for a day after it expired, then forgotten. */
    static final long PASSKEY_GRACE_MS = 86_400_000L;
    private static final Pattern PSP_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Set<String> NETWORKS = Set.of("Visa", "Mastercard", "RuPay", "Amex");

    private final Context x;

    public People(Context x) {
        this.x = x;
    }

    public Profile me(String sub, String phoneMasked) {
        Store.Customer c = x.store().customer(sub, phoneMasked, x.now());
        return new Profile(c.name(), c.phoneMasked(), x.cfg().devCluster());
    }

    public Profile rename(String sub, String phoneMasked, String name) {
        String n = name == null ? "" : name.strip();
        if (!NAME.matcher(n).matches()) throw new Problem(422, "Enter your name in letters (up to 60).");
        me(sub, phoneMasked);
        x.store().setName(sub, n);
        return me(sub, phoneMasked);
    }

    // ---- addresses -------------------------------------------------------------------------------------------------

    public List<Address> addresses(String sub) {
        List<Address> out = new ArrayList<>();
        for (Store.SealedAddress s : x.store().addresses(sub)) out.add(open(sub, s));
        return out;
    }

    /** The address, unsealed: only to show it to its owner or to hand it to the winning partner's agent at execute. */
    public Address address(String sub, String id) {
        return x.store().address(sub, id).map(s -> open(sub, s)).orElseThrow(() -> Problem.notFound("address"));
    }

    public Address add(String sub, AddressIn in) {
        List<String> problems = check(in);
        if (!problems.isEmpty()) throw new Problem(422, "Please check the address.", problems);
        AddressIn a = new AddressIn(in.label(), in.name().strip(), in.line().strip(), in.city().strip(), in.pincode(), in.phone());
        String id = Ids.uuid7(x.now());
        String sealed = Jose.b64(x.keys().seal(x.json(a).getBytes(StandardCharsets.UTF_8), aad(sub, id)));
        if (!x.store().addAddress(sub, id, sealed, MAX_ADDRESSES, x.now()))
            throw new Problem(409, "You can keep up to " + MAX_ADDRESSES + " addresses. Remove one first.");
        return address(sub, id);
    }

    public void remove(String sub, String id) {
        if (!x.store().removeAddress(sub, id)) throw Problem.notFound("address");
    }

    public List<Address> makeDefault(String sub, String id) {
        if (!x.store().makeDefault(sub, id)) throw Problem.notFound("address");
        return addresses(sub);
    }

    static List<String> check(AddressIn a) {
        List<String> p = new ArrayList<>();
        if (a == null) return List.of("address: required");
        if (a.label() == null || !LABELS.contains(a.label())) p.add("label: Home, Work or Other");
        if (a.name() == null || !NAME.matcher(a.name().strip()).matches()) p.add("name: letters, up to 60");
        if (!text(a.line(), 200)) p.add("line: the house, street and area, up to 200 characters");
        if (!text(a.city(), 60)) p.add("city: up to 60 characters");
        if (a.pincode() == null || !PINCODE.matcher(a.pincode()).matches()) p.add("pincode: six digits");
        if (a.phone() == null || !MOBILE.matcher(a.phone()).matches()) p.add("phone: a 10-digit mobile number");
        return p;
    }

    private static boolean text(String s, int max) {
        if (s == null) return false;
        String t = s.strip();
        return !t.isEmpty() && t.length() <= max && TEXT.matcher(t).matches();
    }

    /** The number of a recharge or bill, sealed for this shopper and request: only its order opens it. */
    String sealAccount(String sub, String runId, String account) {
        return Jose.b64(x.keys().seal(account.getBytes(StandardCharsets.UTF_8), aad(sub, "account:" + runId)));
    }

    String account(String sub, String runId, String sealed) {
        return new String(x.keys().open(Jose.unb64(sealed), aad(sub, "account:" + runId)), StandardCharsets.UTF_8);
    }

    private Address open(String sub, Store.SealedAddress s) {
        AddressIn a = x.read(new String(x.keys().open(Jose.unb64(s.sealed()), aad(sub, s.id())), StandardCharsets.UTF_8), AddressIn.class);
        return new Address(s.id(), a.label(), a.name(), a.line(), a.city(), a.pincode(), a.phone(), s.isDefault());
    }

    private static byte[] aad(String sub, String id) {
        return ("offermate:address:" + sub + ":" + id).getBytes(StandardCharsets.UTF_8);
    }

    // ---- cards and notices -----------------------------------------------------------------------------------------

    /**
     * Cards are typed only on the agent PSP's own page (the number never reaches OfferMate): this opens one. The PSP
     * knows the shopper by a keyed pseudonym of the subject, not by who they are.
     */
    public CardEnrolment startCardEnrolment(String sub) {
        long now = x.now();
        if (x.store().enrolments(sub).stream().filter(e -> e.expiresAt() > now).count() >= MAX_OPEN_ENROLMENTS)
            throw new Problem(409, "Finish adding the card on the page that's already open, or try again in a few minutes.");
        JsonNode e;
        try {
            e = x.agentPsp().startEnrolment(cardholder(sub));
        } catch (Ports.Refused r) {
            throw new Problem(409, "Finish adding the card on the page that's already open, or try again in a few minutes.");
        }
        String id = e.path("enrolmentId").asText(""), url = e.path("consentUrl").asText("");
        long expiresAtMs = e.path("expiresAt").asLong(0) * 1000;
        if (!PSP_ID.matcher(id).matches() || !web(url) || expiresAtMs <= now) throw new Ports.Unavailable("agent PSP: an unusable card page");
        x.store().addEnrolment(sub, id, now, expiresAtMs);
        return new CardEnrolment(url, expiresAtMs);
    }

    public List<CardRef> cards(String sub) {
        return enrolledCards(sub).stream().map(c -> new CardRef(c.ref(), c.bank(), c.network(), c.last4())).toList();
    }

    /** The shopper's enrolled cards as kept (with their BINs), after taking the cards of finished card pages. */
    List<Store.Card> enrolledCards(String sub) {
        settleEnrolments(sub);
        return x.store().cards(sub);
    }

    /** Takes the cards of finished card pages (card and passkey made); forgets pages that expired. */
    private void settleEnrolments(String sub) {
        long now = x.now();
        for (Store.Enrolment e : x.store().enrolments(sub)) {
            JsonNode v;
            try {
                v = x.agentPsp().enrolment(e.id());
            } catch (Ports.Refused r) {
                if (r.status == 404) x.store().removeEnrolment(sub, e.id());
                continue;
            } catch (Ports.Unavailable u) {
                return; // read again next time; the cards already on file still show
            }
            switch (v.path("status").asText("")) {
                case "DONE" -> {
                    JsonNode c = v.path("card");
                    String ref = c.path("cardRef").asText(""), bin = c.path("bin").asText(""), last4 = c.path("last4").asText(""), net = c.path("network").asText("");
                    if (!PSP_ID.matcher(ref).matches() || !bin.matches("^[0-9]{6}$") || !last4.matches("^[0-9]{4}$") || !NETWORKS.contains(net)) {
                        x.store().removeEnrolment(sub, e.id()); // not a card the agent can use: say nothing it can't keep
                        continue;
                    }
                    String bank = x.catalogue().bankOf(bin).orElse("Other bank");
                    if (x.store().addCard(sub, new Store.Card(ref, bank, net, bin, last4), now)) x.notify(sub, Pricing.bankCard(bank) + " ending " + last4 + " added.");
                    x.store().removeEnrolment(sub, e.id());
                }
                case "EXPIRED" -> x.store().removeEnrolment(sub, e.id());
                default -> {
                    if (now > e.expiresAt() + PASSKEY_GRACE_MS) x.store().removeEnrolment(sub, e.id());
                }
            }
        }
    }

    /** The shopper's cardholder id at the agent PSP: a salted digest of who they are, never their identity. */
    String cardholder(String sub) {
        return "om-" + Jose.b64(x.keys().subjectDigest(("offermate:cardholder:" + sub).getBytes(StandardCharsets.UTF_8))).substring(0, 32);
    }

    private static boolean web(String url) {
        try {
            URI u = new URI(url);
            return ("https".equals(u.getScheme()) || "http".equals(u.getScheme())) && u.getHost() != null && u.getRawPath() != null
                    && u.getRawPath().startsWith("/consent/card/");
        } catch (URISyntaxException e) {
            return false;
        }
    }

    public void removeCard(String sub, String ref) {
        if (!x.store().removeCard(sub, ref)) throw Problem.notFound("card");
    }

    public List<Notice> notices(String sub, long afterAt) {
        return x.store().notices(sub, afterAt, 50).stream().map(n -> new Notice(n.id(), n.text(), n.at(), n.seen())).toList();
    }

    public void readNotices(String sub) {
        x.store().readNotices(sub);
    }
}
