package com.weatherstation.config;

import com.weatherstation.web.RequestBodyTooLargeException;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Counts bytes read through it and fails the moment the total passes a limit.
 *
 * <p>It fails on the read that crosses the limit, not after the body is buffered: a 5 GB body
 * costs one buffer beyond the limit and the heap never sees it.
 *
 * <p>{@code mark}/{@code reset} are refused. {@link FilterInputStream} forwards both, so a reset
 * would rewind the delegate while the counter kept its total — miscounting silently. Nothing in
 * the request path marks a servlet input stream.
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

    /** Bytes delivered. Exposed so a test can assert the stream stops early. */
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
