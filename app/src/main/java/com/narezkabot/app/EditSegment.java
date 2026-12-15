package com.narezkabot.app;

/** One source-time range in the ordered edit; segments concatenate in list order. */
final class EditSegment {
    long startMs;
    long endMs;

    EditSegment(long startMs, long endMs) {
        this.startMs = Math.max(0L, startMs);
        this.endMs = Math.max(this.startMs, endMs);
    }

    long durationMs() {
        return Math.max(0L, endMs - startMs);
    }

    EditSegment copy() {
        return new EditSegment(startMs, endMs);
    }
}
