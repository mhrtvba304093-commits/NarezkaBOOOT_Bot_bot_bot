package com.narezkabot.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.net.Uri;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Lightweight on-device highlight detection. It samples small video frames and ranks
 * fixed-length windows using motion, scene-change, contrast and color-richness cues.
 */
final class HighlightAnalyzer {
    interface ProgressListener {
        void onProgress(int progress, String message);
    }

    static final class Result {
        final long durationMs;
        final List<Highlight> highlights;

        Result(long durationMs, List<Highlight> highlights) {
            this.durationMs = durationMs;
            this.highlights = highlights;
        }
    }

    private static final class Sample {
        final long timeMs;
        final float score;

        Sample(long timeMs, float score) {
            this.timeMs = timeMs;
            this.score = score;
        }
    }

    private static final class Candidate {
        final long startMs;
        final float score;

        Candidate(long startMs, float score) {
            this.startMs = startMs;
            this.score = score;
        }
    }

    private HighlightAnalyzer() { }

    static Result analyze(Context context, Uri videoUri, int clipLengthSeconds, ProgressListener listener) throws Exception {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        List<Sample> samples = new ArrayList<>();
        try {
            retriever.setDataSource(context, videoUri);
            long durationMs = parseLong(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION), 0L);
            if (durationMs < clipLengthSeconds * 1000L) {
                throw new IllegalArgumentException("Видео короче выбранного фрагмента в " + clipLengthSeconds + " секунд.");
            }

            int videoWidth = (int) parseLong(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH), 16);
            int videoHeight = (int) parseLong(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT), 9);
            int sampleWidth = videoHeight > videoWidth ? 36 : 64;
            int sampleHeight = videoHeight > videoWidth ? 64 : 36;
            long intervalMs = Math.max(800L, durationMs / 900L);
            int sampleCount = (int) Math.min(1200L, Math.max(2L, durationMs / intervalMs + 1L));
            int[] previousLuma = null;

            for (int i = 0; i < sampleCount; i++) {
                long timeMs = Math.min(Math.max(0L, durationMs - 1L), i * intervalMs);
                Bitmap frame = retriever.getScaledFrameAtTime(timeMs * 1000L,
                        MediaMetadataRetriever.OPTION_CLOSEST, sampleWidth, sampleHeight);
                if (frame == null) continue;

                int[] luma = new int[frame.getWidth() * frame.getHeight()];
                float saturation = frameFeatures(frame, luma);
                frame.recycle();

                float contrast = contrast(luma);
                float motion = 0f;
                float sceneChange = 0f;
                if (previousLuma != null && previousLuma.length == luma.length) {
                    long deltaSum = 0;
                    int changed = 0;
                    for (int p = 0; p < luma.length; p++) {
                        int delta = Math.abs(luma[p] - previousLuma[p]);
                        deltaSum += delta;
                        if (delta > 38) changed++;
                    }
                    float meanDelta = deltaSum / (255f * luma.length);
                    motion = Math.min(1f, meanDelta * 3.2f);
                    sceneChange = Math.min(1f, (float) changed / luma.length * 1.8f);
                }

                // A simple visual heuristic, intentionally local and explainable (not a cloud/AI upload).
                float score = 0.48f * motion + 0.22f * contrast + 0.18f * saturation + 0.12f * sceneChange;
                samples.add(new Sample(timeMs, score));
                previousLuma = luma;

                if (listener != null && (i % 4 == 0 || i == sampleCount - 1)) {
                    int progress = 4 + (int) (78f * (i + 1) / sampleCount);
                    listener.onProgress(progress, "Сравниваем кадры " + Math.min(i + 1, sampleCount) + " / " + sampleCount);
                }
            }

            if (samples.isEmpty()) throw new IllegalStateException("Не удалось прочитать кадры этого видео.");
            long clipMs = clipLengthSeconds * 1000L;
            long lastStartMs = Math.max(0L, durationMs - clipMs);
            long candidateStepMs = Math.max(1000L, clipMs / 8L);
            List<Candidate> candidates = new ArrayList<>();

            for (long startMs = 0; startMs <= lastStartMs; startMs += candidateStepMs) {
                long endMs = startMs + clipMs;
                float sum = 0f;
                float peak = 0f;
                int count = 0;
                for (Sample sample : samples) {
                    if (sample.timeMs >= startMs && sample.timeMs < endMs) {
                        sum += sample.score;
                        peak = Math.max(peak, sample.score);
                        count++;
                    }
                }
                if (count > 0) {
                    float average = sum / count;
                    candidates.add(new Candidate(startMs, average * 0.82f + peak * 0.18f));
                }
            }
            // Include the final possible start even when it does not fall on the candidate grid.
            if (candidates.isEmpty() || candidates.get(candidates.size() - 1).startMs != lastStartMs) {
                long startMs = lastStartMs;
                long endMs = startMs + clipMs;
                float sum = 0f, peak = 0f;
                int count = 0;
                for (Sample sample : samples) {
                    if (sample.timeMs >= startMs && sample.timeMs < endMs) {
                        sum += sample.score;
                        peak = Math.max(peak, sample.score);
                        count++;
                    }
                }
                if (count > 0) candidates.add(new Candidate(startMs, (sum / count) * 0.82f + peak * 0.18f));
            }

            Collections.sort(candidates, new Comparator<Candidate>() {
                @Override public int compare(Candidate a, Candidate b) {
                    return Float.compare(b.score, a.score);
                }
            });

            int maxResults = Math.max(1, Math.min(5, (int) Math.floor(durationMs / (double) clipMs)));
            List<Highlight> result = new ArrayList<>();
            for (Candidate candidate : candidates) {
                boolean overlaps = false;
                for (Highlight existing : result) {
                    long overlap = Math.min(candidate.startMs + clipMs, existing.endMs) - Math.max(candidate.startMs, existing.startMs);
                    if (overlap > clipMs * 0.55f) {
                        overlaps = true;
                        break;
                    }
                }
                if (!overlaps) {
                    int score = Math.max(1, Math.min(99, Math.round(candidate.score * 100f)));
                    result.add(new Highlight(candidate.startMs, candidate.startMs + clipMs, score));
                    if (result.size() >= maxResults) break;
                }
            }
            if (result.isEmpty()) result.add(new Highlight(0, clipMs, 50));
            if (listener != null) listener.onProgress(100, "Готово — найдено фрагментов: " + result.size());
            return new Result(durationMs, result);
        } finally {
            retriever.release();
        }
    }

    private static float frameFeatures(Bitmap bitmap, int[] luma) {
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        int[] pixels = new int[width * height];
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
        long saturationSum = 0;
        for (int i = 0; i < pixels.length; i++) {
            int pixel = pixels[i];
            int r = (pixel >> 16) & 0xff;
            int g = (pixel >> 8) & 0xff;
            int b = pixel & 0xff;
            luma[i] = (int) (0.299f * r + 0.587f * g + 0.114f * b);
            saturationSum += Math.max(r, Math.max(g, b)) - Math.min(r, Math.min(g, b));
        }
        return saturationSum / (255f * pixels.length);
    }

    private static float contrast(int[] luma) {
        double mean = 0;
        for (int value : luma) mean += value;
        mean /= luma.length;
        double variance = 0;
        for (int value : luma) {
            double d = value - mean;
            variance += d * d;
        }
        double deviation = Math.sqrt(variance / luma.length);
        return (float) Math.min(1d, deviation / 86d);
    }

    private static long parseLong(String value, long fallback) {
        try { return value == null ? fallback : Long.parseLong(value); }
        catch (NumberFormatException ignored) { return fallback; }
    }
}
