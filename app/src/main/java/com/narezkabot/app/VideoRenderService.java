package com.narezkabot.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.provider.DocumentsContract;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** User-initiated foreground worker so rendering survives leaving the app. */
public final class VideoRenderService extends Service {
    static final String ACTION_PROGRESS = "com.narezkabot.app.RENDER_PROGRESS";
    static final String EXTRA_MODE = "mode";
    static final String EXTRA_SOURCE = "source";
    static final String EXTRA_BANNER = "banner";
    static final String EXTRA_OUTPUT = "output";
    static final String EXTRA_TREE = "tree";
    static final String EXTRA_STARTS = "starts";
    static final String EXTRA_SCORES = "scores";
    static final String EXTRA_ENDS = "ends";
    static final String EXTRA_LENGTH = "length";
    static final String EXTRA_ASPECT = "aspect";
    static final String EXTRA_KEY_COLOR = "key_color";
    static final String EXTRA_SIMILARITY = "similarity";
    static final String EXTRA_SOFTNESS = "softness";
    static final String EXTRA_SCALE = "scale";
    static final String EXTRA_X = "position_x";
    static final String EXTRA_Y = "position_y";
    static final String EXTRA_VOLUME = "banner_volume";

    private static final String MODE_SINGLE = "single";
    private static final String MODE_BATCH = "batch";
    private static final String CHANNEL_ID = "video-render";
    private static final int NOTIFICATION_ID = 4201;
    private static final String PREFS_NAME = "narezka-settings";

    private ExecutorService executor;
    private boolean running;
    private PowerManager.WakeLock wakeLock;
    private long lastNotificationAt;

    static Intent singleIntent(Context context, Uri source, Uri banner, Uri output,
                               List<EditSegment> segments, int aspectMode, ChromakeySettings settings) {
        Intent intent = baseIntent(context, MODE_SINGLE, source, banner, 0, aspectMode, settings);
        intent.putExtra(EXTRA_OUTPUT, output.toString());
        long[] starts = new long[segments.size()];
        long[] ends = new long[segments.size()];
        for (int i = 0; i < segments.size(); i++) {
            starts[i] = segments.get(i).startMs;
            ends[i] = segments.get(i).endMs;
        }
        intent.putExtra(EXTRA_STARTS, starts);
        intent.putExtra(EXTRA_ENDS, ends);
        return intent;
    }

    static Intent batchIntent(Context context, Uri source, Uri banner, Uri tree,
                              List<Highlight> highlights, int length, ChromakeySettings settings) {
        return batchIntent(context, source, banner, tree, highlights, length, VideoExporter.ASPECT_SOURCE, settings);
    }

    static Intent batchIntent(Context context, Uri source, Uri banner, Uri tree,
                              List<Highlight> highlights, int length, int aspectMode, ChromakeySettings settings) {
        Intent intent = baseIntent(context, MODE_BATCH, source, banner, length, aspectMode, settings);
        intent.putExtra(EXTRA_TREE, tree.toString());
        long[] starts = new long[highlights.size()];
        int[] scores = new int[highlights.size()];
        for (int i = 0; i < highlights.size(); i++) {
            starts[i] = highlights.get(i).startMs;
            scores[i] = highlights.get(i).score;
        }
        intent.putExtra(EXTRA_STARTS, starts);
        intent.putExtra(EXTRA_SCORES, scores);
        return intent;
    }

    private static Intent baseIntent(Context context, String mode, Uri source, Uri banner,
                                     int length, int aspectMode, ChromakeySettings settings) {
        Intent intent = new Intent(context, VideoRenderService.class);
        intent.putExtra(EXTRA_MODE, mode);
        intent.putExtra(EXTRA_SOURCE, source.toString());
        if (banner != null) intent.putExtra(EXTRA_BANNER, banner.toString());
        intent.putExtra(EXTRA_LENGTH, length);
        intent.putExtra(EXTRA_ASPECT, aspectMode);
        intent.putExtra(EXTRA_KEY_COLOR, settings.keyColor);
        intent.putExtra(EXTRA_SIMILARITY, settings.similarity);
        intent.putExtra(EXTRA_SOFTNESS, settings.softness);
        intent.putExtra(EXTRA_SCALE, settings.overlayScale);
        intent.putExtra(EXTRA_X, settings.overlayX);
        intent.putExtra(EXTRA_Y, settings.overlayY);
        intent.putExtra(EXTRA_VOLUME, settings.bannerVolume);
        return intent;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        executor = Executors.newSingleThreadExecutor();
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelfResult(startId);
            return START_NOT_STICKY;
        }
        if (running) return START_NOT_STICKY;
        startForeground(NOTIFICATION_ID, notification(0, "Подготовка экспорта…", true));
        running = true;
        acquireWakeLock();
        persistState(true, 0, "Подготовка экспорта…");
        final Intent job = intent;
        executor.execute(() -> process(job, startId));
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        releaseWakeLock();
        if (executor != null) executor.shutdownNow();
        super.onDestroy();
    }

    private void process(Intent intent, int startId) {
        boolean success = false;
        String finalMessage = "Экспорт завершён";
        try {
            Uri sourceUri = Uri.parse(intent.getStringExtra(EXTRA_SOURCE));
            String bannerValue = intent.getStringExtra(EXTRA_BANNER);
            Uri bannerUri = bannerValue == null ? null : Uri.parse(bannerValue);
            int length = intent.getIntExtra(EXTRA_LENGTH, 30);
            ChromakeySettings settings = settingsFromIntent(intent);
            long[] starts = intent.getLongArrayExtra(EXTRA_STARTS);
            long[] ends = intent.getLongArrayExtra(EXTRA_ENDS);
            int[] scores = intent.getIntArrayExtra(EXTRA_SCORES);
            int aspectMode = intent.getIntExtra(EXTRA_ASPECT, VideoExporter.ASPECT_SOURCE);
            if (starts == null || starts.length == 0) throw new IllegalArgumentException("Нет фрагментов для экспорта.");
            File bundledBanner = ensureBundledBanner();

            if (MODE_SINGLE.equals(intent.getStringExtra(EXTRA_MODE))) {
                if (ends == null || ends.length != starts.length) throw new IllegalArgumentException("В монтаже нет границ фрагментов.");
                List<EditSegment> edits = new ArrayList<>();
                for (int i = 0; i < starts.length; i++) edits.add(new EditSegment(starts[i], ends[i]));
                Uri outputUri = Uri.parse(intent.getStringExtra(EXTRA_OUTPUT));
                VideoExporter.export(this, sourceUri, bannerUri, bundledBanner, outputUri, edits, aspectMode, settings,
                        (progress, message) -> publish(progress, message, true));
                success = true;
                finalMessage = "Клип готов · видео сохранено";
            } else if (MODE_BATCH.equals(intent.getStringExtra(EXTRA_MODE))) {
                Uri treeUri = Uri.parse(intent.getStringExtra(EXTRA_TREE));
                Uri directory = DocumentsContract.buildDocumentUriUsingTree(treeUri,
                        DocumentsContract.getTreeDocumentId(treeUri));
                int completed = 0;
                List<String> failures = new ArrayList<>();
                for (int i = 0; i < starts.length; i++) {
                    String name = String.format(Locale.US, "narezka_%ds_%02d.mp4", length, i + 1);
                    try {
                        Uri output = DocumentsContract.createDocument(getContentResolver(), directory, "video/mp4", name);
                        if (output == null) throw new IllegalStateException("Не удалось создать " + name);
                        Highlight highlight = new Highlight(starts[i], starts[i] + length * 1000L,
                                scores == null || i >= scores.length ? 50 : scores[i]);
                        final int clipIndex = i;
                        List<EditSegment> oneSegment = new ArrayList<>();
                        oneSegment.add(new EditSegment(highlight.startMs, highlight.endMs));
                        VideoExporter.export(this, sourceUri, bannerUri, bundledBanner, output,
                                oneSegment, aspectMode, settings,
                                (progress, message) -> publish((clipIndex * 100 + progress) / starts.length,
                                        "Клип " + (clipIndex + 1) + " / " + starts.length + " · " + message, true));
                        completed++;
                    } catch (Exception exception) {
                        failures.add(name);
                    }
                }
                success = completed > 0;
                finalMessage = failures.isEmpty()
                        ? "Пакетный экспорт завершён · клипов: " + completed
                        : "Сохранено " + completed + " из " + starts.length + " клипов";
                publish(100, finalMessage, true);
            } else {
                throw new IllegalArgumentException("Неизвестный режим экспорта.");
            }
        } catch (Exception exception) {
            finalMessage = exception.getMessage() == null ? "Не удалось завершить экспорт" : exception.getMessage();
        } finally {
            running = false;
            persistState(false, success ? 100 : 0, finalMessage);
            broadcast(100, finalMessage, false, success);
            updateNotification(100, success ? finalMessage : "Ошибка: " + finalMessage, false);
            releaseWakeLock();
            stopForeground(false);
            stopSelfResult(startId);
        }
    }

    private void publish(int progress, String message, boolean active) {
        int safeProgress = Math.max(0, Math.min(100, progress));
        persistState(active, safeProgress, message);
        broadcast(safeProgress, message, active, false);
        updateNotification(safeProgress, message, active);
    }

    private void broadcast(int progress, String message, boolean active, boolean success) {
        Intent update = new Intent(ACTION_PROGRESS);
        update.setPackage(getPackageName());
        update.putExtra("progress", progress);
        update.putExtra("message", message);
        update.putExtra("running", active);
        update.putExtra("success", success);
        sendBroadcast(update);
    }

    private void persistState(boolean active, int progress, String message) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putBoolean("render_running", active)
                .putInt("render_progress", progress)
                .putString("render_message", message)
                .apply();
    }

    private void updateNotification(int progress, String message, boolean active) {
        long now = System.currentTimeMillis();
        if (active && now - lastNotificationAt < 700L && progress < 100) return;
        lastNotificationAt = now;
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) manager.notify(NOTIFICATION_ID, notification(progress, message, active));
    }

    private Notification notification(int progress, String message, boolean active) {
        Intent open = new Intent(this, MainActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pendingIntent = PendingIntent.getActivity(this, 4201, open, flags);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        builder.setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentTitle(active ? "Нарезка Bot · экспорт" : "Нарезка Bot")
                .setContentText(message)
                .setContentIntent(pendingIntent)
                .setOnlyAlertOnce(true)
                .setOngoing(active)
                .setAutoCancel(!active);
        if (active) builder.setProgress(100, progress, false);
        return builder.build();
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (manager != null) manager.createNotificationChannel(new NotificationChannel(
                    CHANNEL_ID, "Экспорт видео", NotificationManager.IMPORTANCE_LOW));
        }
    }

    private void acquireWakeLock() {
        try {
            PowerManager manager = (PowerManager) getSystemService(POWER_SERVICE);
            if (manager != null) {
                wakeLock = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NarezkaBot:Render");
                wakeLock.acquire(3 * 60 * 60 * 1000L);
            }
        } catch (Exception ignored) { }
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) {
            try { wakeLock.release(); } catch (Exception ignored) { }
        }
        wakeLock = null;
    }

    private File ensureBundledBanner() throws Exception {
        File destination = new File(getFilesDir(), "ruster-banner.mp4");
        if (destination.exists() && destination.length() > 1024 * 1024) return destination;
        try (InputStream input = getAssets().open("ruster-banner.mp4");
             FileOutputStream output = new FileOutputStream(destination)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
            output.flush();
        }
        return destination;
    }

    private static ChromakeySettings settingsFromIntent(Intent intent) {
        ChromakeySettings settings = new ChromakeySettings();
        settings.keyColor = intent.getIntExtra(EXTRA_KEY_COLOR, ChromakeySettings.DEFAULT_COLOR);
        settings.similarity = intent.getFloatExtra(EXTRA_SIMILARITY, ChromakeySettings.DEFAULT_SIMILARITY);
        settings.softness = intent.getFloatExtra(EXTRA_SOFTNESS, ChromakeySettings.DEFAULT_SOFTNESS);
        settings.overlayScale = intent.getFloatExtra(EXTRA_SCALE, ChromakeySettings.DEFAULT_OVERLAY_SCALE);
        settings.overlayX = intent.getFloatExtra(EXTRA_X, 0.5f);
        settings.overlayY = intent.getFloatExtra(EXTRA_Y, 0.5f);
        settings.bannerVolume = intent.getFloatExtra(EXTRA_VOLUME, ChromakeySettings.DEFAULT_BANNER_VOLUME);
        return settings;
    }
}
