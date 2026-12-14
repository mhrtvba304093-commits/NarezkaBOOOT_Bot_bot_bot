package com.narezkabot.app;

/** A scored, fixed-length source-video window selected by the local analyzer. */
final class Highlight {
    final long startMs;
    final long endMs;
    final int score;

    Highlight(long startMs, long endMs, int score) {
        this.startMs = startMs;
        this.endMs = endMs;
        this.score = score;
    }
}
