package com.weatherstation.config;

import com.weatherstation.web.RequestBodyTooLargeException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The byte cap itself, tested away from HTTP.
 *
 * <p>The property that matters is not "an oversized body is refused" — that is visible over the
 * wire — but "an oversized body is refused <em>without being read</em>". Only a unit test can
 * assert that, because it is a statement about how far the stream got, and the wire shows just a
 * status code.
 */
class CountingInputStreamTest {

    private static final int LIMIT = 1024;

    private static InputStream source(int bytes) {
        return new ByteArrayInputStream(new byte[bytes]);
    }

    @Test
    @DisplayName("a body exactly at the limit is delivered in full")
    void atLimitPasses() throws IOException {
        try (CountingInputStream stream = new CountingInputStream(source(LIMIT), LIMIT)) {
            assertThat(stream.readAllBytes()).hasSize(LIMIT);
            assertThat(stream.count()).isEqualTo(LIMIT);
        }
    }

    @Test
    @DisplayName("one byte over the limit is refused")
    void oneByteOverFails() {
        CountingInputStream stream = new CountingInputStream(source(LIMIT + 1), LIMIT);
        assertThatThrownBy(stream::readAllBytes)
                .isInstanceOf(RequestBodyTooLargeException.class)
                .hasMessageContaining(String.valueOf(LIMIT));
    }

    @Test
    @DisplayName("BREAK: a huge body stops within one read of the limit, not at the end")
    void stopsEarly() {
        int huge = LIMIT * 5_000;
        CountingTrackingStream underlying = new CountingTrackingStream(huge);
        CountingInputStream stream = new CountingInputStream(underlying, LIMIT);

        assertThatThrownBy(stream::readAllBytes)
                .isInstanceOf(RequestBodyTooLargeException.class);

        // The whole point of a counting stream over a Content-Length check: the bytes never
        // arrive. readAllBytes pulls in chunks, so the count overshoots the limit by at most one
        // chunk — but it must be nowhere near the 5 MB the client offered.
        assertThat(underlying.delivered())
                .as("bytes actually pulled from the connection")
                .isLessThan(huge / 10);
    }

    @Test
    @DisplayName("BREAK: single-byte reads are counted too")
    void singleByteReadsCounted() {
        CountingInputStream stream = new CountingInputStream(source(LIMIT + 10), LIMIT);
        assertThatThrownBy(() -> {
            for (int i = 0; i < LIMIT + 10; i++) {
                stream.read();
            }
        }).isInstanceOf(RequestBodyTooLargeException.class);
    }

    @Test
    @DisplayName("BREAK: skip() cannot be used to walk past the limit uncounted")
    void skipIsCounted() {
        CountingInputStream stream = new CountingInputStream(source(LIMIT * 4), LIMIT);
        assertThatThrownBy(() -> stream.skip(LIMIT * 4L))
                .isInstanceOf(RequestBodyTooLargeException.class);
    }

    @Test
    @DisplayName("BREAK: mark/reset is refused rather than silently miscounting")
    void markResetRefused() throws IOException {
        try (CountingInputStream stream = new CountingInputStream(source(LIMIT), LIMIT)) {
            assertThat(stream.markSupported()).isFalse();
            assertThat(stream.read()).isZero();
            assertThatThrownBy(stream::reset)
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("mark/reset");
        }
    }

    @Test
    @DisplayName("end of stream is not counted as a byte")
    void endOfStreamNotCounted() throws IOException {
        try (CountingInputStream stream = new CountingInputStream(source(0), LIMIT)) {
            assertThat(stream.read()).isEqualTo(-1);
            assertThat(stream.read()).isEqualTo(-1);
            assertThat(stream.count()).isZero();
        }
    }

    @Test
    @DisplayName("BREAK: the reader path is counted too, not only the stream path")
    void readerPathIsCounted() throws Exception {
        // SizeLimitedRequestWrapper wraps getReader() as well as getInputStream(), on the
        // argument that a future handler taking a String body reads the reader instead. That
        // argument is worthless without a test, and this was the one path with no coverage.
        jakarta.servlet.http.HttpServletRequest request =
                new org.springframework.mock.web.MockHttpServletRequest() {
                    @Override
                    public jakarta.servlet.ServletInputStream getInputStream() {
                        return new org.springframework.mock.web.DelegatingServletInputStream(
                                source(LIMIT * 4));
                    }
                };

        java.io.BufferedReader reader =
                new SizeLimitedRequestWrapper(request, LIMIT).getReader();

        assertThatThrownBy(() -> reader.read(new char[LIMIT * 4]))
                .isInstanceOf(RequestBodyTooLargeException.class);
    }

    @Test
    @DisplayName("an unparseable charset falls back to UTF-8 rather than failing as a 500")
    void unknownCharsetFallsBack() throws Exception {
        org.springframework.mock.web.MockHttpServletRequest request =
                new org.springframework.mock.web.MockHttpServletRequest() {
                    @Override
                    public jakarta.servlet.ServletInputStream getInputStream() {
                        return new org.springframework.mock.web.DelegatingServletInputStream(
                                new ByteArrayInputStream("hello".getBytes()));
                    }
                };
        // The charset name arrives from the client, so an invalid one must not become a 500.
        request.setCharacterEncoding("not-a-charset");

        assertThat(new SizeLimitedRequestWrapper(request, LIMIT).getReader().readLine())
                .isEqualTo("hello");
    }

    /** Reports how many bytes were genuinely pulled from it. */
    private static final class CountingTrackingStream extends InputStream {

        private final int size;
        private int position;

        CountingTrackingStream(int size) {
            this.size = size;
        }

        int delivered() {
            return position;
        }

        @Override
        public int read() {
            return position < size ? (position++ & 0x7f) : -1;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) {
            if (position >= size) {
                return -1;
            }
            int read = Math.min(length, size - position);
            position += read;
            return read;
        }
    }
}
