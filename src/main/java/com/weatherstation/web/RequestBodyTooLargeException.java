package com.weatherstation.web;

import java.io.IOException;

/**
 * Thrown mid-read when a request body passes the byte limit.
 *
 * <p>An {@link IOException}, not a {@code RuntimeException}: it comes from
 * {@code InputStream.read}, where the contract permits exactly this type. The cost is that
 * Spring's converter rewraps it, so the handler unwraps the cause — a smaller price than an
 * unchecked exception escaping through Tomcat's read path.
 *
 * <p>Carries no byte count, because none is known: the stream stops at the first read crossing
 * the limit. The {@code Content-Length} path can state the real size and does.
 */
public class RequestBodyTooLargeException extends IOException {

    private final long limit;

    public RequestBodyTooLargeException(long limit) {
        super("Request body exceeds the maximum of %d bytes".formatted(limit));
        this.limit = limit;
    }

    public long limit() {
        return limit;
    }
}
