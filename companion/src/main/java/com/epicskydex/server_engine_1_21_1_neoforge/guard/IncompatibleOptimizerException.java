package com.epicskydex.server_engine_1_21_1_neoforge.guard;

/**
 * Thrown from the companion mod's constructor when an unpermitted optimizer is installed.
 * <p>
 * The message is the whole report, not a summary. FML prints the message of a mod construction
 * failure, and an operator who has just watched their server refuse to boot needs the remedy in
 * front of them, not a line telling them to consult a log they are already looking at.
 */
public class IncompatibleOptimizerException extends RuntimeException {
    public IncompatibleOptimizerException(String report) {
        super(report);
    }

    /**
     * No stack trace. The throw site carries no information — the report does — and a stack trace
     * here invites whoever reads it to debug this class instead of reading the remedy.
     */
    @Override
    public synchronized Throwable fillInStackTrace() {
        return this;
    }
}
