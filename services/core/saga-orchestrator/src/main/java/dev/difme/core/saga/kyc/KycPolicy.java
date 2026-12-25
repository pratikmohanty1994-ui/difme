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
 * 28 November 2025), as updated on 1 October 2026: checked against the text on 2026-12-24, paragraph by paragraph below.
 * Change them here only.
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

    /** ₹1,00,000 in paise: the aggregate balance over the customer's deposit accounts opened this way (para 25(3)). */
    public static final long CAPPED_BALANCE_MINOR = 100_000_00L;
    /** ₹2,00,000 in paise: aggregate credits in a financial year (para 25(4)). */
    public static final long CAPPED_ANNUAL_CREDITS_MINOR = 200_000_00L;
    /** ₹60,000 in paise: the term loans sanctioned to such a customer in a year; they get no other kind of loan (para 25(5)). */
    public static final long CAPPED_ANNUAL_LOANS_MINOR = 60_000_00L;
    /** How long a capped account may run without full KYC; it is then closed (para 25(6) and (7)). */
    public static final Duration UPGRADE_WINDOW = Duration.ofDays(365);
    /** The window for the officer and the customer to finish a full-KYC opening before it lapses (DIFME's). */
    public static final Duration VCIP_WINDOW = Duration.ofDays(30);

    /** The video call is at most this many working days after the identity data was obtained (para 27(2)(viii) and (ix)). */
    public static final int IDENTITY_WORKING_DAYS = 3;

    /** How long the applicant has to prove their mobile number (DIFME's), and how often the message is looked for: often in the first minutes. */
    public static final Duration NUMBER_WINDOW = Duration.ofDays(1), NUMBER_SOON = Duration.ofSeconds(30), NUMBER_LATER = Duration.ofMinutes(10);
    /** A number whose SIM is younger than this can't open an account: a new SIM is how a number is stolen (DIFME's). */
    public static final Duration SIM_SETTLED = Duration.ofDays(3);
    /** Where the applicant's phone sends the message that proves its number (simulated). */
    public static final String SMS_TO = "DIFMEBANK";

    /** That message: no secret, since only the number it comes from proves anything. */
    public static String numberText(String applicationId) {
        byte[] h = KycActivitiesImpl.sha256("kyc-number:" + applicationId);
        StringBuilder s = new StringBuilder("DIFME KYC ");
        for (int i = 0; i < 12; i++) s.append((char) ('A' + (h[i] & 0xff) % 26));
        return s.toString();
    }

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

    /**
     * How an EDD opening's address may be confirmed: a positive confirmation, such as a letter, a visit or a delivery
     * (para 44(3)). A document is proof of the address, which is asked for as well, and not its confirmation.
     */
    public static final java.util.Set<String> ADDRESS_METHODS = java.util.Set.of("officer_visit", "address_verification_letter", "delivery");

    /**
     * Whether identity data obtained on {@code obtained} may still be used in a video call on {@code call}. Every day but
     * Sunday counts as a working day, and public holidays do too: that can only shorten the time, never exceed the rule.
     */
    public static boolean identityFresh(LocalDate obtained, LocalDate call) {
        if (obtained.isAfter(call) || obtained.isBefore(call.minusDays(7))) return false;
        return obtained.plusDays(1).datesUntil(call.plusDays(1)).filter(d -> d.getDayOfWeek() != java.time.DayOfWeek.SUNDAY).count() <= IDENTITY_WORKING_DAYS;
    }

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
