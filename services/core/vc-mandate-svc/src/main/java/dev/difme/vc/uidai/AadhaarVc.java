package dev.difme.vc.uidai;

import java.util.List;
import java.util.Set;

/**
 * The Aadhaar verifiable credential as UIDAI publishes it (docs.uidai.gov.in, "Aadhaar SD-JWT specifications" and
 * "ISO 18013-5 Aadhaar mDoc specs"; neither page carries a version or date, read 2026-12-06). Only names UIDAI publishes
 * are here. What the pages leave open (claim formats, a vct, the JWKS location, key binding, the status response format,
 * error codes) is DIFME's choice in the sandbox and marked simulated; see ADR-034 "UIDAI as published".
 */
public final class AadhaarVc {
    private AadhaarVc() {}

    /** SD-JWT protected header typ and alg, as published. */
    public static final String TYP = "vc+sd-jwt";
    public static final String ALG = "ES256";
    /** {@code _sd_alg} as UIDAI writes it. */
    public static final String SD_ALG = "SHA-256";
    /** UIDAI's production issuer; the sandbox never uses it (it is not UIDAI). */
    public static final String UIDAI_ISS = "https://uidai.gov.in";

    /** mdoc namespace and docType: UIDAI's page gives the same string for both. */
    public static final String MDOC_NAMESPACE = "in.gov.uidai.aadhaar.1";
    public static final String MDOC_DOCTYPE = "in.gov.uidai.aadhaar.1";

    /** Per-credential status values, as published. */
    public static final Set<String> STATUS = Set.of("active", "suspended", "revoked");

    /** Every selectively disclosable claim (SD-JWT spelling; the mdoc page writes {@code PinCode}). */
    public static final List<String> CLAIMS = List.of(
            "CredentialIssuingDate", "EnrolmentDate", "EnrolmentNumber", "IsNRI", "IsResidentForeigner", "AadhaarType",
            "AadhaarExpiresOn", "MaskedUID", "ResidentName", "LocalResidentName", "Dob", "Email", "MaskedEmail", "Mobile",
            "MaskedMobile", "Gender", "ResidentImage", "AgeAbove18", "AgeAbove50", "AgeAbove60", "AgeAbove75",
            "CareOf", "LocalCareOf", "Building", "LocalBuilding", "Locality", "LocalLocality", "Street", "LocalStreet",
            "Landmark", "LocalLandmark", "Vtc", "LocalVtc", "SubDistrict", "LocalSubDistrict", "District", "LocalDistrict",
            "State", "LocalState", "PoName", "LocalPoName", "Pincode", "Address", "RegionalAddress");

    /** The mdoc element identifier for an SD-JWT claim name (only the PIN code is spelt differently). */
    public static String mdocName(String claim) { return claim.equals("Pincode") ? "PinCode" : claim; }

    public static String claimName(String mdocElement) { return mdocElement.equals("PinCode") ? "Pincode" : mdocElement; }
}
