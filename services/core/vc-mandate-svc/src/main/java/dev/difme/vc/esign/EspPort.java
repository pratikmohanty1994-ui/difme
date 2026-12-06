package dev.difme.vc.esign;

import java.security.PublicKey;
import java.security.cert.X509Certificate;
import java.util.Map;

/**
 * An eSign Service Provider as the CCA eSign API 3.3 describes it: the ASP posts a signed {@code <Esign>} request and
 * receives {@code <EsignResp>} (status 2 "pending for completion" as the acknowledgement, then 1 or 0 on the ASP's
 * responseUrl); {@code <EsignStatus>} asks for the response again. DIFME holds no ESP licence, so the only
 * implementation is {@link MockEsp}; a licensed ESP would be an HTTPS adapter behind this same interface.
 */
public interface EspPort {
    /** "mock" for the mock ESP (the value the API returns as {@code esp}). */
    String name();

    /** The ESP's response-signing key (pinned; the KeyInfo in a response is never trusted). */
    PublicKey responseKey();

    /** Whether a signer certificate in a DocSignature is one this ESP issues (a CA chain check for a real ESP). */
    boolean issues(X509Certificate signer);

    /** Posts an {@code <Esign>} request; returns the {@code <EsignResp>} XML. */
    String submit(String esignXml);

    /** Posts an {@code <EsignStatus>} request; returns the {@code <EsignResp>} XML. */
    String status(String esignStatusXml);

    /** The published error codes (CCA eSign API 3.3 §5.1–5.3). */
    Map<String, String> ERRORS = Map.ofEntries(
            Map.entry("101", "Invalid Request Format"), Map.entry("102", "Invalid Signer ID"), Map.entry("103", "Invalid Version"),
            Map.entry("104", "XML Signature validation failed"), Map.entry("105", "Invalid transaction ID"), Map.entry("106", "Invalid ASP ID"),
            Map.entry("107", "Invalid Digital Signature"), Map.entry("108", "Minimum one document is required"),
            Map.entry("109", "Request exceeds Maximum number of documents allowed"), Map.entry("110", "Invalid Timestamp"),
            Map.entry("111", "Invalid Maximum Wait Period"), Map.entry("112", "Duplicate Transaction ID"),
            Map.entry("113", "User Timeout. Maximum Wait Time expired."), Map.entry("114", "Authentication failed. User credentials invalid."),
            Map.entry("199", "Unknown error / Custom error from ESP"),
            Map.entry("201", "Invalid Document Hash"), Map.entry("202", "Invalid response signature type"), Map.entry("203", "Invalid document URL"),
            Map.entry("204", "Invalid document information"), Map.entry("205", "Invalid hash algorithm"), Map.entry("206", "Document cancelled by user"),
            Map.entry("299", "Unknown error / Custom error from ESP"),
            Map.entry("301", "Invalid Request Format"), Map.entry("302", "Transaction number not found"), Map.entry("303", "Invalid Version"),
            Map.entry("399", "Unknown error / Custom error from ESP"));
}
