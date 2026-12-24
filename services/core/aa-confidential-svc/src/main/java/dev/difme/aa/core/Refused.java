package dev.difme.aa.core;

/** The caller is told no. {@code receipt} is the signed RefusalReceipt or TerminationReceipt, when one was written. */
public final class Refused extends RuntimeException {
    public final int status;
    public final String receipt;

    public Refused(int status, String message) { this(status, message, null); }

    public Refused(int status, String message, String receipt) {
        super(message);
        this.status = status;
        this.receipt = receipt;
    }
}
