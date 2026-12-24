package dev.difme.core.saga.kyc;

import dev.difme.core.common.process.KycApplication;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/**
 * What a full-KYC customer signs (ADR-035): key facts, the terms, and the tax self-declaration, as one plain text. The
 * phone shows this text and signs its SHA-256, so nothing is signed that was not shown. The wording is this demo bank's,
 * not a lawyer's; a bank puts its own here.
 */
public final class AccountDocuments {
    static final String VERSION = "2026-12-24";

    private AccountDocuments() {}

    public static String text(KycApplication a) {
        Catalogue.Product p = a.productCode() == null ? null : Catalogue.get().product(a.productCode());
        StringBuilder t = new StringBuilder("SAVINGS ACCOUNT: DOCUMENTS TO SIGN (demo bank, simulated)\n")
                .append("Application: ").append(a.applicationId()).append("\nApplicant: ").append(a.verifiedName())
                .append("\nText version: ").append(VERSION).append("\n\n1. KEY FACTS\n");
        if (p == null) t.append("Product: savings account, full KYC\n");
        else t.append("Product: ").append(p.name()).append(" (").append(p.code()).append(")\nInterest: ")
                .append(BigDecimal.valueOf(p.interestBps(), 2).toPlainString()).append("% a year\nAverage monthly balance to keep: INR ")
                .append(BigDecimal.valueOf(p.ambMinor(), 2).toPlainString()).append("\nUPI: ").append(p.upi() ? "yes" : "no").append("\n");
        return t.append("\n2. TERMS\nI have read the key facts and accept the bank's terms and charges for this account.\n")
                .append("The account opens for use after a bank officer has verified me in a video call.\n")
                .append("\n3. TAX DECLARATION (FATCA/CRS)\nI am a tax resident of India only. I will tell the bank within 30 days if this changes.\n")
                .append("\n4. KYC\nI agree that the bank verifies my identity from the details I shared from my wallet and in the video call.\n").toString();
    }

    /** base64url SHA-256 of the text, as the phone computes it over what it shows. */
    public static String digest(String text) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
