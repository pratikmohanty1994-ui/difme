package dev.difme.offermate.agent;

import dev.difme.offermate.agent.Model.Address;
import dev.difme.offermate.agent.Model.AddressIn;
import dev.difme.offermate.agent.Model.CardRef;
import dev.difme.offermate.agent.Model.Notice;
import dev.difme.offermate.agent.Model.Profile;
import dev.difme.offermate.jose.Jose;
import dev.difme.offermate.store.Store;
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

    private Address open(String sub, Store.SealedAddress s) {
        AddressIn a = x.read(new String(x.keys().open(Jose.unb64(s.sealed()), aad(sub, s.id())), StandardCharsets.UTF_8), AddressIn.class);
        return new Address(s.id(), a.label(), a.name(), a.line(), a.city(), a.pincode(), a.phone(), s.isDefault());
    }

    private static byte[] aad(String sub, String id) {
        return ("offermate:address:" + sub + ":" + id).getBytes(StandardCharsets.UTF_8);
    }

    // ---- cards and notices -----------------------------------------------------------------------------------------

    public List<CardRef> cards(String sub) {
        return x.store().cards(sub).stream().map(c -> new CardRef(c.ref(), c.bank(), c.network(), c.last4())).toList();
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
