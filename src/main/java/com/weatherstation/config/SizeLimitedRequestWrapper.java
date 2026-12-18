package com.weatherstation.config;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.IllegalCharsetNameException;
import java.nio.charset.StandardCharsets;
import java.nio.charset.UnsupportedCharsetException;

/**
 * Hands out a request body that cannot exceed a byte limit, however it is read.
 *
 * <p>Both accessors are wrapped, not just {@link #getInputStream()}. Jackson reads the stream, so
 * wrapping only that would pass today's tests; a future handler taking a {@code @RequestBody
 * String}, or any third-party filter, reads {@link #getReader()} instead and would walk straight
 * past the limit. The guard has to hold for the body, not for one route to it.
 */
final class SizeLimitedRequestWrapper extends HttpServletRequestWrapper {

    private final long limit;
    private ServletInputStream stream;
    private BufferedReader reader;

    SizeLimitedRequestWrapper(HttpServletRequest request, long limit) {
        super(request);
        this.limit = limit;
    }

    @Override
    public ServletInputStream getInputStream() throws IOException {
        if (stream == null) {
            stream = new CountingServletInputStream(super.getInputStream(), limit);
        }
        return stream;
    }

    @Override
    public BufferedReader getReader() throws IOException {
        if (reader == null) {
            reader = new BufferedReader(new InputStreamReader(getInputStream(), charset()));
        }
        return reader;
    }

    /**
     * The declared charset, falling back to UTF-8. A charset name arriving from the client is
     * attacker-controlled, so an unparseable one must not become a 500 — it falls back, and the
     * body is then rejected downstream for not being readable JSON.
     */
    private Charset charset() {
        String encoding = getCharacterEncoding();
        if (encoding == null || encoding.isBlank()) {
            return StandardCharsets.UTF_8;
        }
        try {
            return Charset.forName(encoding);
        } catch (IllegalCharsetNameException | UnsupportedCharsetException ignored) {
            return StandardCharsets.UTF_8;
        }
    }

    /**
     * Adapts the counting stream back to the servlet contract.
     *
     * <p>{@code isFinished}, {@code isReady} and {@code setReadListener} delegate to the container's
     * own stream rather than to the counter, because they describe the connection's state and the
     * counter knows nothing about it.
     */
    private static final class CountingServletInputStream extends ServletInputStream {

        private final ServletInputStream delegate;
        private final InputStream counting;

        CountingServletInputStream(ServletInputStream delegate, long limit) {
            this.delegate = delegate;
            this.counting = new CountingInputStream(delegate, limit);
        }

        @Override
        public int read() throws IOException {
            return counting.read();
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            return counting.read(buffer, offset, length);
        }

        @Override
        public boolean isFinished() {
            return delegate.isFinished();
        }

        @Override
        public boolean isReady() {
            return delegate.isReady();
        }

        @Override
        public void setReadListener(ReadListener readListener) {
            delegate.setReadListener(readListener);
        }
    }
}
