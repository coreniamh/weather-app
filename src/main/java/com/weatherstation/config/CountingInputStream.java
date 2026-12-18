package com.weatherstation.config;

import com.weatherstation.web.RequestBodyTooLargeException;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Counts the bytes read through it and fails the moment the total passes a limit.
 *
 * <p>The point is <em>where</em> it fails: on the read that crosses the limit, not after the
 * body has been buffered. A 5 GB body costs one buffer-sized read beyond the limit, so the heap
 * never sees it. That is the difference between a byte cap and a byte check.
 *
 * <p>{@code mark}/{@code reset} are refused outright. {@link FilterInputStream} forwards both to
 * the delegate, and a {@code reset} would rewind the delegate while this counter kept its total,
 * making the count describe bytes that were replayed rather than bytes that were delivered.
 * Refusing is honest; silently miscounting is not. Nothing in the request path marks a servlet
 * input stream, so this costs nothing.
 */
final class CountingInputStream extends FilterInputStream {

    private final long limit;
    private long count;

    CountingInputStream(InputStream in, long limit) {
        super(in);
        this.limit = limit;
    }

    @Override
    public int read() throws IOException {
        int value = in.read();
        if (value != -1) {
            tally(1);
        }
        return value;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        int read = in.read(buffer, offset, length);
        if (read > 0) {
            tally(read);
        }
        return read;
    }

    @Override
    public long skip(long requested) throws IOException {
        long skipped = in.skip(requested);
        if (skipped > 0) {
            tally(skipped);
        }
        return skipped;
    }

    @Override
    public boolean markSupported() {
        return false;
    }

    @Override
    public synchronized void mark(int readlimit) {
        // no-op, consistent with markSupported() == false
    }

    @Override
    public synchronized void reset() throws IOException {
        throw new IOException("mark/reset is not supported on a size-limited request body");
    }

    /** Bytes delivered so far. Exposed for tests, which assert the stream stops early. */
    long count() {
        return count;
    }

    private void tally(long delivered) throws IOException {
        count += delivered;
        if (count > limit) {
            throw new RequestBodyTooLargeException(limit);
        }
    }
}
