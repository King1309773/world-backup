package com.rlcmj.worldbackup.core;

import java.util.zip.Deflater;

public enum CompressionProfile {
    FAST(Deflater.BEST_SPEED),
    BALANCED(Deflater.DEFAULT_COMPRESSION),
    SMALL(Deflater.BEST_COMPRESSION);

    private final int level;

    CompressionProfile(int level) {
        this.level = level;
    }

    public int getLevel() {
        return level;
    }
}
