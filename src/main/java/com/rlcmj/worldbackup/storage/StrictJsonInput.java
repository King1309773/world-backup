package com.rlcmj.worldbackup.storage;

import com.rlcmj.worldbackup.core.BackupCancellation;

import java.io.IOException;
import java.io.Reader;

/** Counts decoded UTF-16 units and checks string syntax without retaining input. */
final class StrictJsonInput extends Reader {
    private static final int READ_CHARS = 4096;
    private final Reader source;
    private final int limit;
    private final BackupCancellation cancellation;
    private int consumed;
    private boolean insideString;
    private boolean escaped;
    private int unicodeDigits;
    private boolean draining;
    private IOException sourceFailure;

    StrictJsonInput(Reader source, int limit, BackupCancellation cancellation) {
        if (limit < 1) throw new IllegalArgumentException("limit");
        this.source = source;
        this.limit = limit;
        this.cancellation = cancellation;
    }

    @Override public int read(char[] chars, int offset, int length) throws IOException {
        if (length == 0) return 0;
        checkCancellation();
        int count;
        try {
            count = source.read(chars, offset, Math.min(length, READ_CHARS));
        } catch (IOException failure) {
            sourceFailure = failure;
            throw failure;
        }
        checkCancellation();
        if (count == -1) {
            if (!draining && (escaped || unicodeDigits != 0)) {
                throw new SyntaxException("Incomplete JSON string escape");
            }
            return -1;
        }
        if (consumed > limit - count) throw new TooLargeException();
        consumed += count;
        if (!draining) {
            for (int index = offset; index < offset + count; index++) checkCharacter(chars[index]);
        }
        return count;
    }

    // The old reader consumed the source before parsing. After a syntax error, keep
    // only counting/reading so a later size, source I/O, or cancellation error wins.
    void drain() throws IOException {
        draining = true;
        char[] chars = new char[READ_CHARS];
        while (read(chars, 0, chars.length) != -1) { }
    }

    IOException sourceFailure() { return sourceFailure; }

    void checkCancellation() throws java.io.InterruptedIOException {
        if (cancellation != null) cancellation.check();
    }

    private void checkCharacter(char value) {
        if (!insideString) {
            if (value == '"') insideString = true;
            else if (value <= 0x1f && value != '\t' && value != '\n' && value != '\r') {
                throw new SyntaxException("Invalid control character outside JSON string");
            }
        } else if (unicodeDigits > 0) {
            if (!(value >= '0' && value <= '9' || value >= 'a' && value <= 'f'
                    || value >= 'A' && value <= 'F')) {
                throw new SyntaxException("Invalid JSON unicode escape");
            }
            unicodeDigits--;
        } else if (escaped) {
            escaped = false;
            switch (value) {
                case '"': case '\\': case '/': case 'b': case 'f': case 'n': case 'r': case 't':
                    break;
                case 'u': unicodeDigits = 4; break;
                default: throw new SyntaxException("Invalid JSON string escape");
            }
        } else if (value <= 0x1f) {
            throw new SyntaxException("Unescaped control character in JSON string");
        } else if (value == '\\') {
            escaped = true;
        } else if (value == '"') {
            insideString = false;
        }
    }

    @Override public void close() throws IOException { source.close(); }

    static final class TooLargeException extends IOException {
        TooLargeException() { super("Catalog exceeds size limit"); }
    }

    static final class SyntaxException extends RuntimeException {
        SyntaxException(String message) { super(message); }
    }
}
