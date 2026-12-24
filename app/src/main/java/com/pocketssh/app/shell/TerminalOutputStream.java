package com.pocketssh.app.shell;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Objects;

/** Applies the terminal's ONLCR behavior without changing non-PTY command output. */
final class TerminalOutputStream extends FilterOutputStream {
    private final boolean convertLineFeeds;
    private int previous = -1;

    TerminalOutputStream(OutputStream output, boolean convertLineFeeds) {
        super(Objects.requireNonNull(output, "output"));
        this.convertLineFeeds = convertLineFeeds;
    }

    @Override
    public synchronized void write(int value) throws IOException {
        int current = value & 0xff;
        if (convertLineFeeds && current == '\n' && previous != '\r') {
            out.write('\r');
        }
        out.write(current);
        previous = current;
    }

    @Override
    public synchronized void write(byte[] bytes, int offset, int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, bytes.length);
        if (!convertLineFeeds || length == 0) {
            out.write(bytes, offset, length);
            if (length > 0) {
                previous = bytes[offset + length - 1] & 0xff;
            }
            return;
        }

        int end = offset + length;
        int chunkStart = offset;
        for (int index = offset; index < end; index++) {
            int current = bytes[index] & 0xff;
            if (current == '\n' && previous != '\r') {
                if (index > chunkStart) {
                    out.write(bytes, chunkStart, index - chunkStart);
                }
                out.write('\r');
                chunkStart = index;
            }
            previous = current;
        }
        if (chunkStart < end) {
            out.write(bytes, chunkStart, end - chunkStart);
        }
    }
}
