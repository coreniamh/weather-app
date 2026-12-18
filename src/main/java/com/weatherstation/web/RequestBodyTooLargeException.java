package com.weatherstation.web;

import java.io.IOException;

/**
 * Thrown mid-read when a request body passes the configured byte limit.
 *
 * <p>An {@link IOException} rather than a {@code RuntimeException} by deliberate choice: it is
 * thrown from {@code InputStream.read}, where the stream contract already permits exactly this
 * type, and a servlet container is entitled to assume that a read either returns bytes or fails
 * with an {@code IOException}. The cost is that it does not reach the exception handler as
 * itself — Spring's message converter catches {@code IOException} and rewraps it as
 * {@code HttpMessageNotReadableException}, so the handler has to unwrap the cause to recognise
 * it. That is a smaller price than an unchecked exception escaping through Tomcat's read path.
 *
 * <p>No byte count is carried, because none is known. The stream stops at the first read that
 * crosses the limit, so the body's true length was never observed. The {@code Content-Length}
 * fast path in {@code RequestSizeLimitFilter} <em>can</em> state the real size, and does;
 * reporting a fabricated number here would make the two paths look alike while one of them lied.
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
