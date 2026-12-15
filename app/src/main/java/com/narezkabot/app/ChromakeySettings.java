package com.narezkabot.app;

import android.content.SharedPreferences;
import android.graphics.Color;

import java.util.Locale;

/** Persistent chroma-key and banner placement values shared by preview and export. */
final class ChromakeySettings {
    static final int DEFAULT_COLOR = Color.rgb(0, 176, 254); // sampled from the bundled RUSTER.gg banner
    static final float DEFAULT_SIMILARITY = 0.22f;
    static final float DEFAULT_SOFTNESS = 0.08f;
    static final float DEFAULT_OVERLAY_SCALE = 0.85f;
    static final float DEFAULT_BANNER_VOLUME = 1.0f;

    int keyColor = DEFAULT_COLOR;
    float similarity = DEFAULT_SIMILARITY;
    float softness = DEFAULT_SOFTNESS;
    float overlayScale = DEFAULT_OVERLAY_SCALE;
    float overlayX = 0.5f;
    float overlayY = 0.5f;
    float bannerVolume = DEFAULT_BANNER_VOLUME;

    static ChromakeySettings load(SharedPreferences preferences) {
        ChromakeySettings settings = new ChromakeySettings();
        settings.keyColor = safeInt(preferences, "chroma_color", DEFAULT_COLOR);
        settings.similarity = clamp(safeFloat(preferences, "chroma_similarity", DEFAULT_SIMILARITY), 0.02f, 0.8f);
        settings.softness = clamp(safeFloat(preferences, "chroma_softness", DEFAULT_SOFTNESS), 0.005f, 0.4f);
        settings.overlayScale = clamp(safeFloat(preferences, "overlay_scale", DEFAULT_OVERLAY_SCALE), 0.45f, 1.0f);
        settings.overlayX = clamp(safeFloat(preferences, "overlay_x", 0.5f), 0f, 1f);
        settings.overlayY = clamp(safeFloat(preferences, "overlay_y", 0.5f), 0f, 1f);
        settings.bannerVolume = clamp(safeFloat(preferences, "banner_volume", DEFAULT_BANNER_VOLUME), 0f, 3f);
        return settings;
    }

    private static int safeInt(SharedPreferences preferences, String key, int fallback) {
        try { return preferences.getInt(key, fallback); }
        catch (ClassCastException ignored) { return fallback; }
    }

    private static float safeFloat(SharedPreferences preferences, String key, float fallback) {
        try { return preferences.getFloat(key, fallback); }
        catch (ClassCastException ignored) { return fallback; }
    }

    void save(SharedPreferences preferences) {
        preferences.edit()
                .putInt("chroma_color", keyColor)
                .putFloat("chroma_similarity", similarity)
                .putFloat("chroma_softness", softness)
                .putFloat("overlay_scale", overlayScale)
                .putFloat("overlay_x", overlayX)
                .putFloat("overlay_y", overlayY)
                .putFloat("banner_volume", bannerVolume)
                .apply();
    }

    String colorHex() {
        return String.format(Locale.US, "#%06X", keyColor & 0xFFFFFF);
    }

    String toJson() {
        return "{\n" +
                "  \"format\": \"narezka-chromakey-v2\",\n" +
                "  \"keyColor\": \"" + colorHex() + "\",\n" +
                String.format(Locale.US, "  \"similarity\": %.3f,\n", similarity) +
                String.format(Locale.US, "  \"softness\": %.3f,\n", softness) +
                String.format(Locale.US, "  \"overlayScale\": %.3f,\n", overlayScale) +
                String.format(Locale.US, "  \"position\": { \"x\": %.3f, \"y\": %.3f },\n", overlayX, overlayY) +
                String.format(Locale.US, "  \"bannerVolume\": %.2f,\n", bannerVolume) +
                "  \"adSchedule\": \"one 5-second banner in each 30-second block\"\n" +
                "}\n";
    }

    static int parseColor(String value) {
        String normalized = value == null ? "" : value.trim();
        if (!normalized.startsWith("#")) normalized = "#" + normalized;
        if (normalized.length() != 7) throw new IllegalArgumentException("Введите цвет в формате #RRGGBB");
        return Color.parseColor(normalized);
    }

    static float clamp(float value, float min, float max) {
        if (Float.isNaN(value) || Float.isInfinite(value)) return min;
        return Math.max(min, Math.min(max, value));
    }
}
