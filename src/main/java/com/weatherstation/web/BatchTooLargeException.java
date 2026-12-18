package com.weatherstation.web;

/** A batch exceeded the configured cap. Carries the numbers so the client is told the limit. */
public class BatchTooLargeException extends RuntimeException {

    private final int submitted;
    private final int limit;

    public BatchTooLargeException(int submitted, int limit) {
        super("Batch of %d exceeds the maximum of %d".formatted(submitted, limit));
        this.submitted = submitted;
        this.limit = limit;
    }

    public int submitted() {
        return submitted;
    }

    public int limit() {
        return limit;
    }
}
