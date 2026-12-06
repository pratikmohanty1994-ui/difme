package dev.difme.vc.uidai;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The sandbox's residents: made up, deterministic, and keyed by a sandbox reference. No resident has an Aadhaar number:
 * the sandbox holds only what a credential discloses, and {@code MaskedUID} carries four digits after the mask, so no
 * 12-digit number exists anywhere in DIFME (ADR-034 §8). Value formats are DIFME's (UIDAI does not publish them).
 */
public final class Residents {
    private Residents() {}

    public static final Map<String, Map<String, Object>> ALL = new LinkedHashMap<>();

    static {
        ALL.put("sbx-asha", resident("Asha Verma", "1991-04-17", "F", "xxxxxxxx4821", "Flat 12, Lake View Apartments", "Madhapur",
                "Hyderabad", "Telangana", "500081", true, false, false, false));
        ALL.put("sbx-ravi", resident("Ravi Kumar", "1958-11-02", "M", "xxxxxxxx1937", "House 7, 3rd Cross", "Jayanagar",
                "Bengaluru", "Karnataka", "560041", true, true, true, false));
        ALL.put("sbx-meera", resident("Meera Iyer", "2010-06-30", "F", "xxxxxxxx7702", "Door 21, Temple Street", "Mylapore",
                "Chennai", "Tamil Nadu", "600004", false, false, false, false));
    }

    private static Map<String, Object> resident(String name, String dob, String gender, String masked, String building, String locality,
                                                String vtc, String state, String pin, boolean over18, boolean over50, boolean over60,
                                                boolean over75) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ResidentName", name);
        m.put("Dob", dob);
        m.put("Gender", gender);
        m.put("MaskedUID", masked);
        m.put("AadhaarType", "IN");
        m.put("IsNRI", false);
        m.put("IsResidentForeigner", false);
        m.put("AgeAbove18", over18);
        m.put("AgeAbove50", over50);
        m.put("AgeAbove60", over60);
        m.put("AgeAbove75", over75);
        m.put("Building", building);
        m.put("Locality", locality);
        m.put("Vtc", vtc);
        m.put("District", vtc);
        m.put("State", state);
        m.put("Pincode", pin);
        m.put("Address", building + ", " + locality + ", " + vtc + ", " + state + " " + pin);
        m.put("MaskedMobile", "xxxxxx" + masked.substring(masked.length() - 4));
        return m;
    }
}
