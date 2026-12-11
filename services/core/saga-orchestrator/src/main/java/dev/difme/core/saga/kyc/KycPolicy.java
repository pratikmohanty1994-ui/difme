package dev.difme.core.saga.kyc;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.regex.Pattern;

/**
 * The three KYC routes (ADR-035) and the limits of an account opened by Aadhaar OTP e-KYC in non-face-to-face mode.
 *
 * <p>Source: Reserve Bank of India (Commercial Banks – Know Your Customer) Directions, 2025 (RBI/DOR/2025-26/169,
 * 28 November 2025). The figures below (aggregate balance ₹1 lakh, aggregate credits ₹2 lakh in a financial year, one
 * year to complete customer due diligence) come from secondary summaries of that text and are <b>not checked against
 * the text</b>: the published PDF could not be read from the build environment. Change them here only.
 */
public final class KycPolicy {
    private KycPolicy() {}

    /** The routes. */
    public enum Path {
        /** Full KYC by video-based customer identification (V-CIP) and the customer's eSign before the account is usable. */
        FULL_KYC_VCIP,
        /** Aadhaar OTP e-KYC, non-face-to-face: usable at once within the caps, upgraded within a year or frozen. */
        CAPPED_OTP_EKYC,
        /** Non-face-to-face without V-CIP, only after V-CIP was offered: high risk, first credit from the customer's own KYC'd account. */
        NON_F2F_EDD
    }

    /** ₹1,00,000 in paise: the aggregate balance of a capped account (not checked against the text). */
    public static final long CAPPED_BALANCE_MINOR = 100_000_00L;
    /** ₹2,00,000 in paise: aggregate credits in a financial year (not checked against the text). */
    public static final long CAPPED_ANNUAL_CREDITS_MINOR = 200_000_00L;
    /** The window to complete full KYC on a capped account (not checked against the text). */
    public static final Duration UPGRADE_WINDOW = Duration.ofDays(365);
    /** The window for the officer and the customer to finish a full-KYC opening before it lapses. */
    public static final Duration VCIP_WINDOW = Duration.ofDays(30);

    public static final ZoneId ZONE = ZoneId.of("Asia/Kolkata");
    /** Simulated bank IFSC for the demo bank. */
    public static final String IFSC = "DIFM0000001";

    private static final Pattern REF = Pattern.compile("[A-Za-z0-9_-]{8,64}");
    /** The platform's Aadhaar-number pattern (ADR-034): a customer reference must never look like one. */
    private static final Pattern AADHAAR = Pattern.compile("(^|\\D)[2-9]\\d{3}[ -]?\\d{4}[ -]?\\d{4}(\\D|$)");

    public static Path path(String s) {
        try {
            return Path.valueOf(s);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new IllegalArgumentException("path: one of FULL_KYC_VCIP, CAPPED_OTP_EKYC, NON_F2F_EDD");
        }
    }

    /** A customer reference is an opaque salted digest, never an Aadhaar number. */
    public static void checkRef(String customerRef) {
        if (customerRef == null || !REF.matcher(customerRef).matches()) throw new IllegalArgumentException("customerRef: 8-64 of A-Z a-z 0-9 _ -");
        if (AADHAAR.matcher(customerRef).find()) throw new IllegalArgumentException("customerRef looks like an Aadhaar number; send the salted digest");
    }

    /** The Indian financial year (April to March) of an instant, as "2026-27". */
    public static String financialYear(long epochMs) {
        LocalDate d = Instant.ofEpochMilli(epochMs).atZone(ZONE).toLocalDate();
        int start = d.getMonthValue() >= 4 ? d.getYear() : d.getYear() - 1;
        return start + "-" + String.format("%02d", (start + 1) % 100);
    }

    /** How an EDD opening's address may be confirmed (DIFME's list; not checked against the text). */
    public static final java.util.Set<String> ADDRESS_METHODS = java.util.Set.of("officer_visit", "officially_valid_document", "digilocker_address");

    private static final java.util.Set<String> HONORIFICS = java.util.Set.of("MR", "MRS", "MS", "MISS", "DR", "SHRI", "SMT", "KUMARI", "KM");

    /**
     * Whether the name on the application is the verified one (from the holder's Aadhaar VC claims). DIFME's rule, not
     * a regulatory text: case, punctuation, spacing, order and honorifics are ignored, and a single letter matches a
     * name starting with it (an initial); every part of both names must be paired.
     */
    public static boolean namesMatch(String applied, String verified) {
        java.util.List<String> a = new java.util.ArrayList<>(tokens(applied)), b = new java.util.ArrayList<>(tokens(verified));
        if (a.isEmpty() || a.size() != b.size()) return false;
        for (java.util.Iterator<String> it = a.iterator(); it.hasNext(); ) if (b.remove(it.next())) it.remove();   // exact pairs
        for (String t : a) {   // what is left pairs only as an initial with a longer name starting with it, either way
            String hit = b.stream().filter(u -> t.length() != u.length() && (t.length() == 1 ? u.startsWith(t) : u.length() == 1 && t.startsWith(u)))
                    .findFirst().orElse(null);
            if (hit == null) return false;
            b.remove(hit);
        }
        return b.isEmpty();
    }

    private static java.util.List<String> tokens(String name) {
        if (name == null) return java.util.List.of();
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String t : name.toUpperCase(java.util.Locale.ROOT).replaceAll("[^\\p{L}]+", " ").trim().split(" "))
            if (!t.isEmpty() && !HONORIFICS.contains(t)) out.add(t);
        return out;
    }

    /** Why a credit is refused on a capped account, or null when it fits. */
    public static String capBreach(long balanceMinor, long creditsThisYearMinor, long amountMinor) {
        if (balanceMinor + amountMinor > CAPPED_BALANCE_MINOR) return "balance would exceed the OTP e-KYC limit";
        if (creditsThisYearMinor + amountMinor > CAPPED_ANNUAL_CREDITS_MINOR) return "credits this financial year would exceed the OTP e-KYC limit";
        return null;
    }
}
