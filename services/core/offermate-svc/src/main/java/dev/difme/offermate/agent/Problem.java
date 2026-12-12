package dev.difme.offermate.agent;

import java.util.List;

/** An answer that is not a success: an HTTP status and a sentence a shopper can act on (and, for 422, what to fix). */
public final class Problem extends RuntimeException {
    public final int status;
    public final List<String> problems;

    public Problem(int status, String message) {
        this(status, message, List.of());
    }

    public Problem(int status, String message, List<String> problems) {
        super(message, null, false, false);
        this.status = status;
        this.problems = List.copyOf(problems);
    }

    public static Problem notFound(String what) {
        return new Problem(404, "We couldn't find that " + what + ".");
    }

    public static Problem movedOn() {
        return new Problem(409, "That request has moved on. Please refresh.");
    }
}
