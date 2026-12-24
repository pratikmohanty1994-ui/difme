package dev.difme.openfinance.fapi;

/** An OAuth error answer (RFC 6749 §5.2, RFC 9449, RFC 9396): the code a client acts on and a line for its developer. */
public final class OAuthError extends RuntimeException {
    public final int status;
    public final String code;

    public OAuthError(int status, String code, String description) {
        super(description);
        this.status = status;
        this.code = code;
    }

    public static OAuthError request(String d) { return new OAuthError(400, "invalid_request", d); }
    public static OAuthError grant(String d) { return new OAuthError(400, "invalid_grant", d); }
    public static OAuthError client(String d) { return new OAuthError(401, "invalid_client", d); }
    public static OAuthError token(String d) { return new OAuthError(401, "invalid_token", d); }
    public static OAuthError scope(String d) { return new OAuthError(403, "insufficient_scope", d); }
    public static OAuthError dpop(int status, String d) { return new OAuthError(status, "invalid_dpop_proof", d); }
    public static OAuthError details(String d) { return new OAuthError(400, "invalid_authorization_details", d); }
}
