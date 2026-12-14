package com.narezkabot.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.ViewParent;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Main activity for the offline video cutter and chroma-key editor. */
public final class MainActivity extends Activity {
    private static final int REQUEST_PICK_VIDEO = 10;
    private static final int REQUEST_PICK_BANNER = 11;
    private static final int REQUEST_EXPORT_VIDEO = 12;
    private static final int REQUEST_EXPORT_CHROMA = 13;
    private static final int REQUEST_EXPORT_BATCH = 14;
    private static final int REQUEST_NOTIFICATION_PERMISSION = 15;
    private static final String PREFS_NAME = "narezka-settings";

    private static final int BG = Color.rgb(9, 13, 19);
    private static final int PANEL = Color.rgb(18, 25, 34);
    private static final int PANEL_ALT = Color.rgb(14, 20, 28);
    private static final int OUTLINE = Color.rgb(38, 49, 63);
    private static final int PRIMARY = Color.rgb(244, 247, 250);
    private static final int SECONDARY = Color.rgb(151, 165, 182);
    private static final int ACCENT = Color.rgb(213, 250, 92);
    private static final int BLUE = Color.rgb(81, 171, 255);

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final BroadcastReceiver renderReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            exporting = intent.getBooleanExtra("running", false);
            jobProgress = intent.getIntExtra("progress", 0);
            jobMessage = intent.getStringExtra("message");
            if (jobMessage == null) jobMessage = "";
            if (jobStatusView != null) jobStatusView.setText(jobMessage);
            if (jobProgressBar != null) jobProgressBar.setProgress(jobProgress);
            if (!exporting) {
                renderPage();
                if (intent.getBooleanExtra("success", false)) toast(jobMessage);
                else if (!jobMessage.isEmpty()) toast("Экспорт не завершён: " + jobMessage);
            }
        }
    };

    private SharedPreferences preferences;
    private ChromakeySettings chromaSettings;
    private Uri videoUri;
    private Uri customBannerUri;
    private File bundledBanner;
    private Bitmap thumbnail;
    private Bitmap[] timelineFrames = new Bitmap[0];
    private long timelineStartMs;
    private int videoDisplayWidth;
    private int videoDisplayHeight;
    private Bitmap rawBannerPreview;
    private Bitmap processedBannerPreview;
    private long videoDurationMs;
    private String videoName = "";
    private int clipLengthSeconds = 30;
    private int currentTab = 0;
    private boolean loadingVideo;
    private boolean analyzing;
    private boolean exporting;
    private int jobProgress;
    private String jobMessage = "";
    private List<Highlight> highlights = new ArrayList<>();
    private int selectedHighlight;
    private Highlight pendingExportHighlight;
    private int pendingExportLength;
    private ChromakeySettings pendingExportSettings;

    private LinearLayout content;
    private LinearLayout timelinePanel;
    private TimelineStripView timelineStripView;
    private SeekBar timelineSeekBar;
    private TextView timelineTimeView;
    private TextView selectedHighlightTimeView;
    private FrameLayout chromaPreviewFrame;
    private float dragStartRawX;
    private float dragStartRawY;
    private float dragStartPositionX;
    private float dragStartPositionY;
    private boolean renderReceiverRegistered;
    private TextView jobStatusView;
    private ProgressBar jobProgressBar;
    private ImageView chromaPreviewView;
    private TextView colorValueView;
    private TextView similarityValueView;
    private TextView softnessValueView;
    private TextView scaleValueView;
    private TextView volumeValueView;
    private SeekBar similaritySeekBar;
    private SeekBar softnessSeekBar;
    private SeekBar scaleSeekBar;
    private SeekBar volumeSeekBar;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        preferences = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        chromaSettings = ChromakeySettings.load(preferences);
        exporting = preferences.getBoolean("render_running", false);
        if (exporting) {
            jobProgress = preferences.getInt("render_progress", 0);
            jobMessage = preferences.getString("render_message", "Рендер выполняется в фоне…");
        }
        clipLengthSeconds = preferences.getInt("clip_length", 30);
        if (clipLengthSeconds != 30 && clipLengthSeconds != 60) clipLengthSeconds = 30;
        String savedVideo = preferences.getString("video_uri", null);
        String savedBanner = preferences.getString("banner_uri", null);
        if (savedVideo != null) videoUri = Uri.parse(savedVideo);
        if (savedBanner != null) customBannerUri = Uri.parse(savedBanner);

        Window window = getWindow();
        window.setStatusBarColor(BG);
        window.setNavigationBarColor(BG);
        window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS);
        window.getDecorView().setSystemUiVisibility(0);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setPadding(dp(20), dp(8), dp(20), dp(0));
        setContentView(root);

        root.addView(buildHeader(), new LinearLayout.LayoutParams(-1, dp(72)));
        root.addView(buildTabs(), new LinearLayout.LayoutParams(-1, dp(54)));
        ScrollView scrollView = new ScrollView(this);
        scrollView.setFillViewport(true);
        scrollView.setClipToPadding(false);
        scrollView.setPadding(0, dp(12), 0, dp(16));
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        scrollView.addView(content, new ScrollView.LayoutParams(-1, -2));
        root.addView(scrollView, new LinearLayout.LayoutParams(-1, 0, 1f));
        timelinePanel = vertical();
        timelinePanel.setVisibility(View.GONE);
        root.addView(timelinePanel, new LinearLayout.LayoutParams(-1, -2));

        renderPage();
        startBundledBannerLoad();
        if (videoUri != null) loadVideoInfo(videoUri, false);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQUEST_NOTIFICATION_PERMISSION);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter filter = new IntentFilter(VideoRenderService.ACTION_PROGRESS);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(renderReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(renderReceiver, filter);
        renderReceiverRegistered = true;
        boolean running = preferences.getBoolean("render_running", false);
        String message = preferences.getString("render_message", "");
        int progress = preferences.getInt("render_progress", 0);
        if (running != exporting || !message.equals(jobMessage)) {
            exporting = running;
            jobMessage = message;
            jobProgress = progress;
            renderPage();
        }
    }

    @Override
    protected void onPause() {
        if (renderReceiverRegistered) {
            try { unregisterReceiver(renderReceiver); } catch (Exception ignored) { }
            renderReceiverRegistered = false;
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        worker.shutdownNow();
        if (thumbnail != null && !thumbnail.isRecycled()) thumbnail.recycle();
        recycleTimelineFrames(timelineFrames);
        if (rawBannerPreview != null && !rawBannerPreview.isRecycled()) rawBannerPreview.recycle();
        if (processedBannerPreview != null && !processedBannerPreview.isRecycled()) processedBannerPreview.recycle();
    }

    private View buildHeader() {
        LinearLayout row = horizontal();
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView mark = text("N", 19, BG, true);
        mark.setGravity(Gravity.CENTER);
        mark.setBackground(shape(ACCENT, 13, ACCENT, 1));
        row.addView(mark, new LinearLayout.LayoutParams(dp(42), dp(42)));

        LinearLayout titles = vertical();
        titles.setPadding(dp(12), 0, 0, 0);
        TextView name = text("NAREZKA BOT", 12, ACCENT, true);
        name.setLetterSpacing(0.11f);
        TextView subtitle = text(currentTab == 0 ? "АВТОМОНТАЖ ВИДЕО" : "НАСТРОЙКИ ХРОМАКЕЯ", 10, SECONDARY, true);
        subtitle.setLetterSpacing(0.08f);
        titles.addView(name);
        addSpace(titles, 4);
        titles.addView(subtitle);
        row.addView(titles, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView offline = text("ОФЛАЙН  ·  12+", 9, SECONDARY, true);
        offline.setLetterSpacing(0.03f);
        offline.setPadding(dp(10), dp(8), dp(10), dp(8));
        offline.setBackground(shape(PANEL, 20, OUTLINE, 1));
        row.addView(offline);
        return row;
    }

    private View buildTabs() {
        LinearLayout tabs = horizontal();
        tabs.setPadding(dp(4), dp(4), dp(4), dp(4));
        tabs.setBackground(shape(PANEL_ALT, 18, OUTLINE, 1));
        TextView cut = tab("НАРЕЗКА", currentTab == 0);
        TextView chroma = tab("ХРОМАКЕЙ", currentTab == 1);
        cut.setOnClickListener(v -> selectTab(0));
        chroma.setOnClickListener(v -> selectTab(1));
        tabs.addView(cut, new LinearLayout.LayoutParams(0, -1, 1f));
        tabs.addView(chroma, new LinearLayout.LayoutParams(0, -1, 1f));
        return tabs;
    }

    private TextView tab(String value, boolean selected) {
        TextView view = text(value, 11, selected ? BG : SECONDARY, true);
        view.setGravity(Gravity.CENTER);
        view.setLetterSpacing(0.08f);
        view.setBackground(shape(selected ? ACCENT : Color.TRANSPARENT, 14,
                selected ? ACCENT : Color.TRANSPARENT, 0));
        return view;
    }

    private void selectTab(int tab) {
        if (currentTab == tab) return;
        currentTab = tab;
        renderPage();
    }

    private void renderPage() {
        if (content == null) return;
        content.removeAllViews();
        jobStatusView = null;
        jobProgressBar = null;
        chromaPreviewView = null;
        chromaPreviewFrame = null;
        selectedHighlightTimeView = null;
        colorValueView = null;
        similarityValueView = null;
        softnessValueView = null;
        scaleValueView = null;
        volumeValueView = null;
        similaritySeekBar = null;
        softnessSeekBar = null;
        scaleSeekBar = null;
        volumeSeekBar = null;
        timelineStripView = null;
        timelineSeekBar = null;
        timelineTimeView = null;

        if (currentTab == 0) renderHome(); else renderChroma();
        // Refresh only the short tab title; the tab row remains fixed.
        View root = (View) content.getParent();
        if (root instanceof ScrollView) {
            ViewParent parent = root.getParent();
            if (parent instanceof LinearLayout) {
                LinearLayout layout = (LinearLayout) parent;
                if (layout.getChildCount() > 1) {
                    View tabs = layout.getChildAt(1);
                    if (tabs instanceof LinearLayout) {
                        LinearLayout tabRow = (LinearLayout) tabs;
                        if (tabRow.getChildCount() == 2) {
                            tabRow.removeAllViews();
                            TextView cut = tab("НАРЕЗКА", currentTab == 0);
                            TextView chroma = tab("ХРОМАКЕЙ", currentTab == 1);
                            cut.setOnClickListener(v -> selectTab(0));
                            chroma.setOnClickListener(v -> selectTab(1));
                            tabRow.addView(cut, new LinearLayout.LayoutParams(0, -1, 1f));
                            tabRow.addView(chroma, new LinearLayout.LayoutParams(0, -1, 1f));
                        }
                    }
                    View header = layout.getChildAt(0);
                    if (header instanceof LinearLayout && ((LinearLayout) header).getChildCount() > 1) {
                        LinearLayout headerRow = (LinearLayout) header;
                        View titleBlock = headerRow.getChildAt(1);
                        if (titleBlock instanceof LinearLayout && ((LinearLayout) titleBlock).getChildCount() > 1) {
                            TextView subtitle = (TextView) ((LinearLayout) titleBlock).getChildAt(2);
                            subtitle.setText(currentTab == 0 ? "АВТОМОНТАЖ ВИДЕО" : "НАСТРОЙКИ ХРОМАКЕЯ");
                        }
                    }
                }
            }
        }
        renderTimelinePanel();
    }

    private void renderTimelinePanel() {
        if (timelinePanel == null) return;
        timelinePanel.removeAllViews();
        boolean visible = currentTab == 0 && videoUri != null && videoDurationMs > 0;
        timelinePanel.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (!visible) return;

        timelinePanel.setPadding(dp(12), dp(10), dp(12), dp(7));
        timelinePanel.setBackground(shape(PANEL, 18, OUTLINE, 1));
        long clipMs = clipLengthSeconds * 1000L;
        long maxStart = Math.max(0L, videoDurationMs - clipMs);
        if (!highlights.isEmpty() && selectedHighlight < highlights.size()) {
            timelineStartMs = highlights.get(selectedHighlight).startMs;
        }
        timelineStartMs = Math.max(0L, Math.min(maxStart, timelineStartMs));

        LinearLayout header = horizontal();
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView label = text("ТАЙМЛАЙН  ·  ПЕРЕТАЩИТЕ ВЫДЕЛЕНИЕ", 9, SECONDARY, true);
        label.setLetterSpacing(0.05f);
        header.addView(label, new LinearLayout.LayoutParams(0, -2, 1f));
        timelineTimeView = text(formatTime(timelineStartMs) + " — " + formatTime(Math.min(videoDurationMs, timelineStartMs + clipMs)), 10, ACCENT, true);
        header.addView(timelineTimeView);
        timelinePanel.addView(header, margin(0, 0, 0, 7));

        timelineStripView = new TimelineStripView(this);
        timelineStripView.setTimeline(timelineFrames, videoDurationMs, clipMs, timelineStartMs, this::updateTimelineStart);
        timelinePanel.addView(timelineStripView, new LinearLayout.LayoutParams(-1, dp(42)));

        timelineSeekBar = new SeekBar(this);
        timelineSeekBar.setMax(1000);
        timelineSeekBar.setProgress(maxStart <= 0 ? 0 : (int) (timelineStartMs * 1000L / maxStart));
        timelineSeekBar.setEnabled(maxStart > 0 && !exporting && !analyzing);
        try {
            timelineSeekBar.getProgressDrawable().setTint(ACCENT);
            timelineSeekBar.getThumb().setTint(ACCENT);
        } catch (Exception ignored) { }
        timelineSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser && maxStart > 0) updateTimelineStart(maxStart * progress / 1000L);
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) { }
            @Override public void onStopTrackingTouch(SeekBar seekBar) { }
        });
        timelinePanel.addView(timelineSeekBar, margin(-7, 0, -7, 0));
    }

    private void updateTimelineStart(long requestedStartMs) {
        long clipMs = clipLengthSeconds * 1000L;
        long maxStart = Math.max(0L, videoDurationMs - clipMs);
        timelineStartMs = Math.max(0L, Math.min(maxStart, requestedStartMs));
        if (!highlights.isEmpty() && selectedHighlight < highlights.size()) {
            Highlight old = highlights.get(selectedHighlight);
            highlights.set(selectedHighlight, new Highlight(timelineStartMs, timelineStartMs + clipMs, old.score));
            if (selectedHighlightTimeView != null) {
                selectedHighlightTimeView.setText(formatTime(timelineStartMs) + " — " + formatTime(timelineStartMs + clipMs));
            }
        }
        if (timelineTimeView != null) {
            timelineTimeView.setText(formatTime(timelineStartMs) + " — " + formatTime(Math.min(videoDurationMs, timelineStartMs + clipMs)));
        }
        if (timelineStripView != null) timelineStripView.setStartMs(timelineStartMs);
        if (timelineSeekBar != null && maxStart > 0 && !timelineSeekBar.isPressed()) {
            timelineSeekBar.setProgress((int) (timelineStartMs * 1000L / maxStart));
        }
    }

    private void renderHome() {
        TextView pageTitle = text("Нарезка видео", 27, PRIMARY, true);
        content.addView(pageTitle, margin(0, 0, 0, 5));
        TextView pageSub = text("Лучшие моменты — в готовые клипы", 13, SECONDARY, false);
        content.addView(pageSub, margin(0, 0, 0, 18));

        LinearLayout videoCard = card(PANEL, OUTLINE, 1, 22);
        content.addView(videoCard, margin(0, 0, 0, 14));
        addTopLabel(videoCard, "01", "ИСХОДНОЕ ВИДЕО", loadingVideo ? "ЗАГРУЗКА" : videoUri == null ? "НЕ ВЫБРАНО" : "ГОТОВО");
        if (videoUri != null && thumbnail != null) {
            FrameLayout previewFrame = new FrameLayout(this);
            previewFrame.setBackground(shape(PANEL_ALT, 16, OUTLINE, 1));
            previewFrame.setClipToOutline(true);
            ImageView image = new ImageView(this);
            image.setImageBitmap(thumbnail);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            previewFrame.addView(image, new FrameLayout.LayoutParams(-1, -1));
            TextView durationBadge = text(formatDuration(videoDurationMs), 11, PRIMARY, true);
            durationBadge.setPadding(dp(10), dp(6), dp(10), dp(6));
            durationBadge.setBackground(shape(0xCC090D13, 10, 0xCC090D13, 0));
            FrameLayout.LayoutParams badgeParams = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.RIGHT);
            badgeParams.setMargins(0, 0, dp(10), dp(10));
            previewFrame.addView(durationBadge, badgeParams);
            videoCard.addView(previewFrame, new LinearLayout.LayoutParams(-1, dp(176)));
            addSpace(videoCard, 13);
            TextView fileName = text(videoName.isEmpty() ? "Выбранное видео" : videoName, 15, PRIMARY, true);
            videoCard.addView(fileName);
            TextView fileInfo = text(videoDimensionsInfo() + "  ·  анализ на телефоне", 11, SECONDARY, false);
            LinearLayout.LayoutParams infoParams = margin(0, 5, 0, 0);
            videoCard.addView(fileInfo, infoParams);
        } else {
            LinearLayout empty = vertical();
            empty.setGravity(Gravity.CENTER);
            empty.setBackground(shape(PANEL_ALT, 16, OUTLINE, 1));
            TextView icon = text("＋", 27, ACCENT, true);
            icon.setGravity(Gravity.CENTER);
            empty.addView(icon, new LinearLayout.LayoutParams(dp(48), dp(48)));
            TextView emptyTitle = text(loadingVideo ? "Читаем видео…" : "Добавьте исходное видео", 16, PRIMARY, true);
            emptyTitle.setGravity(Gravity.CENTER);
            empty.addView(emptyTitle, margin(0, 5, 0, 0));
            TextView emptySub = text("Файл останется на устройстве — загрузки в облако нет", 11, SECONDARY, false);
            emptySub.setGravity(Gravity.CENTER);
            emptySub.setPadding(dp(16), dp(7), dp(16), 0);
            empty.addView(emptySub);
            videoCard.addView(empty, new LinearLayout.LayoutParams(-1, dp(148)));
        }
        LinearLayout videoActions = horizontal();
        videoCard.addView(videoActions, margin(0, 14, 0, 0));
        TextView chooseVideo = button(videoUri == null ? "Выбрать видео" : "Заменить", true);
        chooseVideo.setOnClickListener(v -> openVideoPicker(REQUEST_PICK_VIDEO));
        videoActions.addView(chooseVideo, new LinearLayout.LayoutParams(0, dp(46), 1f));
        if (videoUri != null) {
            addSpaceHorizontal(videoActions, 9);
            TextView removeVideo = button("Сбросить", false);
            removeVideo.setOnClickListener(v -> clearVideo());
            videoActions.addView(removeVideo, new LinearLayout.LayoutParams(dp(104), dp(46)));
        }

        LinearLayout lengthCard = card(PANEL, OUTLINE, 1, 22);
        content.addView(lengthCard, margin(0, 0, 0, 14));
        addTopLabel(lengthCard, "02", "ДЛИНА КЛИПА", "30 ИЛИ 60 СЕК");
        LinearLayout lengthOptions = horizontal();
        lengthCard.addView(lengthOptions);
        lengthOptions.addView(lengthOption(30), new LinearLayout.LayoutParams(0, dp(90), 1f));
        addSpaceHorizontal(lengthOptions, 10);
        lengthOptions.addView(lengthOption(60), new LinearLayout.LayoutParams(0, dp(90), 1f));
        addSpace(lengthCard, 12);
        LinearLayout adRow = horizontal();
        adRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView dot = text("●", 11, ACCENT, true);
        adRow.addView(dot);
        addSpaceHorizontal(adRow, 8);
        TextView adSummary = text(clipLengthSeconds == 60 ? "2 рекламные вставки · по одной на каждые 30 сек" : "1 рекламная вставка · в середине 30-секундного клипа", 11, SECONDARY, false);
        adSummary.setLineSpacing(dp(2), 1f);
        adRow.addView(adSummary, new LinearLayout.LayoutParams(0, -2, 1f));
        lengthCard.addView(adRow);

        LinearLayout bannerCard = card(PANEL, OUTLINE, 1, 22);
        content.addView(bannerCard, margin(0, 0, 0, 14));
        addTopLabel(bannerCard, "03", "БАННЕР ВСТАВКИ", customBannerUri == null ? "ПО УМОЛЧАНИЮ" : "СВОЙ ФАЙЛ");
        LinearLayout bannerRow = horizontal();
        bannerRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView logo = text("R", 17, PRIMARY, true);
        logo.setGravity(Gravity.CENTER);
        logo.setBackground(shape(0xFF22252B, 14, 0xFFEC543B, 2));
        bannerRow.addView(logo, new LinearLayout.LayoutParams(dp(48), dp(48)));
        LinearLayout bannerLabels = vertical();
        bannerLabels.setPadding(dp(12), 0, 0, 0);
        TextView bannerName = text(customBannerUri == null ? "RUSTER.gg" : "Пользовательский баннер", 15, PRIMARY, true);
        TextView bannerMeta = text(customBannerUri == null ? "Встроенный ролик · около 5 сек" : "Ваш файл · хромакей настраивается отдельно", 11, SECONDARY, false);
        bannerLabels.addView(bannerName);
        addSpace(bannerLabels, 4);
        bannerLabels.addView(bannerMeta);
        bannerRow.addView(bannerLabels, new LinearLayout.LayoutParams(0, -2, 1f));
        bannerCard.addView(bannerRow);
        TextView customize = button(customBannerUri == null ? "Заменить баннер" : "Выбрать другой баннер", false);
        customize.setOnClickListener(v -> openVideoPicker(REQUEST_PICK_BANNER));
        bannerCard.addView(customize, margin(0, 12, 0, 0));
        if (customBannerUri != null) {
            TextView restoreDefault = text("Вернуть встроенный RUSTER.gg", 10, ACCENT, true);
            restoreDefault.setGravity(Gravity.CENTER);
            restoreDefault.setPadding(0, dp(12), 0, 0);
            restoreDefault.setOnClickListener(v -> {
                customBannerUri = null;
                preferences.edit().remove("banner_uri").apply();
                renderPage();
                loadCurrentBannerPreview();
            });
            bannerCard.addView(restoreDefault);
        }

        LinearLayout analysisCard = card(PANEL, OUTLINE, 1, 22);
        content.addView(analysisCard, margin(0, 0, 0, 14));
        TextView analysisTitle = text("Автоматический поиск", 16, PRIMARY, true);
        analysisCard.addView(analysisTitle);
        TextView analysisHint = text("Оценим движение, смены сцен и визуальную динамику. Выберите лучший фрагмент и экспортируйте его.", 12, SECONDARY, false);
        analysisHint.setLineSpacing(dp(3), 1f);
        analysisCard.addView(analysisHint, margin(0, 6, 0, 14));
        TextView analyzeButton = button(analyzing ? "Идёт анализ…" : "Найти лучшие моменты", true);
        analyzeButton.setEnabled(videoUri != null && !analyzing && !exporting && !loadingVideo);
        analyzeButton.setAlpha(analyzeButton.isEnabled() ? 1f : 0.48f);
        analyzeButton.setOnClickListener(v -> beginAnalysis());
        analysisCard.addView(analyzeButton, new LinearLayout.LayoutParams(-1, dp(50)));
        if (analyzing || exporting || !jobMessage.isEmpty()) {
            jobStatusView = text(jobMessage.isEmpty() ? (analyzing ? "Подготовка анализа…" : "Подготовка экспорта…") : jobMessage, 11, SECONDARY, false);
            jobStatusView.setMaxLines(2);
            analysisCard.addView(jobStatusView, margin(0, 12, 0, 7));
            jobProgressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            jobProgressBar.setMax(100);
            jobProgressBar.setProgress(jobProgress);
            jobProgressBar.setProgressTintList(android.content.res.ColorStateList.valueOf(ACCENT));
            jobProgressBar.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(OUTLINE));
            analysisCard.addView(jobProgressBar, new LinearLayout.LayoutParams(-1, dp(4)));
        }

        if (!highlights.isEmpty()) {
            LinearLayout resultHeader = horizontal();
            resultHeader.setGravity(Gravity.CENTER_VERTICAL);
            TextView resultsTitle = text("Найденные фрагменты", 18, PRIMARY, true);
            resultHeader.addView(resultsTitle, new LinearLayout.LayoutParams(0, -2, 1f));
            TextView count = text(String.format(Locale.US, "%02d", highlights.size()), 11, BG, true);
            count.setGravity(Gravity.CENTER);
            count.setBackground(shape(ACCENT, 11, ACCENT, 0));
            resultHeader.addView(count, new LinearLayout.LayoutParams(dp(34), dp(27)));
            content.addView(resultHeader, margin(0, 5, 0, 10));
            for (int i = 0; i < highlights.size(); i++) content.addView(highlightCard(i), margin(0, 0, 0, 9));
            TextView exportButton = button(exporting ? "Экспортируем клип…" : "Экспортировать выбранный клип", true);
            exportButton.setEnabled(!exporting && !analyzing);
            exportButton.setAlpha(exportButton.isEnabled() ? 1f : 0.48f);
            exportButton.setOnClickListener(v -> requestVideoExport());
            content.addView(exportButton, margin(0, 5, 0, 9));
            TextView exportAllButton = button("Экспортировать все " + highlights.size() + " в папку", false);
            exportAllButton.setEnabled(!exporting && !analyzing);
            exportAllButton.setAlpha(exportAllButton.isEnabled() ? 1f : 0.48f);
            exportAllButton.setOnClickListener(v -> requestBatchExport());
            content.addView(exportAllButton, margin(0, 0, 0, 10));
        }

        LinearLayout footer = horizontal();
        footer.setGravity(Gravity.CENTER_VERTICAL);
        TextView shield = text("●", 10, ACCENT, true);
        footer.addView(shield);
        addSpaceHorizontal(footer, 8);
        TextView footerText = text("Обработка локально · без сервера и аккаунта", 10, SECONDARY, false);
        footer.addView(footerText);
        content.addView(footer, margin(2, 6, 0, 16));
    }

    private View lengthOption(int seconds) {
        boolean selected = clipLengthSeconds == seconds;
        LinearLayout option = vertical();
        option.setGravity(Gravity.CENTER_VERTICAL);
        option.setPadding(dp(14), dp(11), dp(14), dp(10));
        option.setBackground(shape(selected ? 0xFF202B23 : PANEL_ALT, 16, selected ? ACCENT : OUTLINE, selected ? 2 : 1));
        TextView duration = text(seconds + " сек", 20, selected ? ACCENT : PRIMARY, true);
        option.addView(duration);
        TextView ads = text(seconds == 60 ? "2 баннера" : "1 баннер", 10, SECONDARY, false);
        option.addView(ads, margin(0, 4, 0, 0));
        option.setOnClickListener(v -> {
            if (analyzing || exporting) return;
            clipLengthSeconds = seconds;
            preferences.edit().putInt("clip_length", seconds).apply();
            highlights.clear();
            selectedHighlight = 0;
            renderPage();
        });
        return option;
    }

    private View highlightCard(int index) {
        Highlight highlight = highlights.get(index);
        boolean selected = selectedHighlight == index;
        LinearLayout row = horizontal();
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(15), dp(13), dp(14), dp(13));
        row.setBackground(shape(selected ? 0xFF1B261F : PANEL, 18, selected ? ACCENT : OUTLINE, selected ? 2 : 1));
        TextView number = text(String.format(Locale.US, "%02d", index + 1), 12, selected ? BG : ACCENT, true);
        number.setGravity(Gravity.CENTER);
        number.setBackground(shape(selected ? ACCENT : PANEL_ALT, 12, selected ? ACCENT : OUTLINE, 1));
        row.addView(number, new LinearLayout.LayoutParams(dp(38), dp(38)));
        LinearLayout details = vertical();
        details.setPadding(dp(12), 0, dp(8), 0);
        TextView range = text(formatTime(highlight.startMs) + " — " + formatTime(highlight.endMs), 14, PRIMARY, true);
        details.addView(range);
        if (selected) selectedHighlightTimeView = range;
        details.addView(text("Лучший визуальный фрагмент", 10, SECONDARY, false), margin(0, 4, 0, 0));
        row.addView(details, new LinearLayout.LayoutParams(0, -2, 1f));
        LinearLayout scoreBox = vertical();
        scoreBox.setGravity(Gravity.CENTER);
        scoreBox.addView(text(highlight.score + "", 16, selected ? ACCENT : PRIMARY, true));
        scoreBox.addView(text("БАЛЛ", 8, SECONDARY, true));
        row.addView(scoreBox, new LinearLayout.LayoutParams(dp(48), -2));
        row.setOnClickListener(v -> {
            selectedHighlight = index;
            renderPage();
        });
        return row;
    }

    private void renderChroma() {
        TextView pageTitle = text("Хромакей", 27, PRIMARY, true);
        content.addView(pageTitle, margin(0, 0, 0, 5));
        TextView pageSub = text("Вырезайте синий фон баннера перед наложением", 13, SECONDARY, false);
        content.addView(pageSub, margin(0, 0, 0, 18));

        LinearLayout previewCard = card(PANEL, OUTLINE, 1, 22);
        content.addView(previewCard, margin(0, 0, 0, 14));
        addTopLabel(previewCard, "ПРЕДПРОСМОТР", "RUSTER.gg", "LIVE KEY");
        FrameLayout previewFrame = new FrameLayout(this);
        chromaPreviewFrame = previewFrame;
        GradientDrawable previewBg = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xFF1C2732, 0xFF0C121A, 0xFF19232D});
        previewBg.setCornerRadius(dp(17));
        previewBg.setStroke(dp(1), OUTLINE);
        previewFrame.setBackground(previewBg);
        previewFrame.setClipToOutline(true);
        if (thumbnail != null && !thumbnail.isRecycled()) {
            ImageView videoBackground = new ImageView(this);
            videoBackground.setImageBitmap(thumbnail);
            videoBackground.setScaleType(ImageView.ScaleType.CENTER_CROP);
            previewFrame.addView(videoBackground, new FrameLayout.LayoutParams(-1, -1));
        } else {
            TextView emptyPreview = text("Выберите видео для предпросмотра", 11, SECONDARY, true);
            emptyPreview.setGravity(Gravity.CENTER);
            previewFrame.addView(emptyPreview, new FrameLayout.LayoutParams(-1, -1));
        }
        chromaPreviewView = new ImageView(this);
        chromaPreviewView.setScaleType(ImageView.ScaleType.FIT_XY);
        FrameLayout.LayoutParams overlayParams = new FrameLayout.LayoutParams(dp(170), dp(300), Gravity.CENTER);
        previewFrame.addView(chromaPreviewView, overlayParams);
        chromaPreviewView.setOnTouchListener((view, event) -> moveBannerInPreview(view, event));
        TextView previewTag = text("ХРОМАКЕЙ · DRAG", 9, ACCENT, true);
        previewTag.setLetterSpacing(0.06f);
        previewTag.setPadding(dp(9), dp(6), dp(9), dp(6));
        previewTag.setBackground(shape(0xCC0A1017, 10, 0xCC0A1017, 0));
        FrameLayout.LayoutParams tagParams = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.RIGHT);
        tagParams.setMargins(0, 0, dp(10), dp(10));
        previewFrame.addView(previewTag, tagParams);
        previewCard.addView(previewFrame, new LinearLayout.LayoutParams(-1, dp(250)));
        LinearLayout previewActions = horizontal();
        previewActions.setGravity(Gravity.CENTER_VERTICAL);
        TextView dragHint = text("Зажмите баннер и переместите его", 10, SECONDARY, false);
        previewActions.addView(dragHint, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView centerBanner = button("В центр", false);
        centerBanner.setOnClickListener(v -> {
            chromaSettings.overlayX = 0.5f;
            chromaSettings.overlayY = 0.5f;
            chromaSettings.save(preferences);
            updatePreviewOverlayPosition();
        });
        previewActions.addView(centerBanner, new LinearLayout.LayoutParams(dp(94), dp(38)));
        previewCard.addView(previewActions, margin(0, 9, 0, 0));
        refreshChromaPreview();

        LinearLayout colorCard = card(PANEL, OUTLINE, 1, 22);
        content.addView(colorCard, margin(0, 0, 0, 14));
        addTopLabel(colorCard, "01", "ЦВЕТ ДЛЯ УДАЛЕНИЯ", "СИНИЙ ФОН");
        LinearLayout colorRow = horizontal();
        colorRow.setGravity(Gravity.CENTER_VERTICAL);
        View swatch = new View(this);
        swatch.setBackground(shape(chromaSettings.keyColor, 10, 0xFF536170, 1));
        colorRow.addView(swatch, new LinearLayout.LayoutParams(dp(42), dp(42)));
        colorValueView = text(chromaSettings.colorHex(), 14, PRIMARY, true);
        colorValueView.setPadding(dp(12), 0, 0, 0);
        colorRow.addView(colorValueView, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView editColor = button("Изменить", false);
        editColor.setOnClickListener(v -> showColorDialog());
        colorRow.addView(editColor, new LinearLayout.LayoutParams(dp(118), dp(42)));
        colorCard.addView(colorRow);
        TextView colorNote = text("Цвет по умолчанию взят из видео RUSTER.gg: #00B0FE", 10, SECONDARY, false);
        colorCard.addView(colorNote, margin(0, 9, 0, 0));

        LinearLayout controls = card(PANEL, OUTLINE, 1, 22);
        content.addView(controls, margin(0, 0, 0, 14));
        addTopLabel(controls, "02", "ТОЧНОСТЬ МАСКИ", "КРАЯ И ПОЛУТОНА");
        addSlider(controls, "Порог удаления", similarityProgress(), 0, 100, 34,
                " similarity", 0);
        addSpace(controls, 14);
        addSlider(controls, "Мягкость края", softnessProgress(), 0, 100, 32,
                " softness", 1);
        addSpace(controls, 14);
        addSlider(controls, "Размер баннера", scaleProgress(), 0, 100, 67,
                " scale", 2);
        addSpace(controls, 14);
        addSlider(controls, "Громкость выбранного баннера", volumeProgress(), 0, 300, 100,
                " volume", 3);
        TextView help = text("Перетащите баннер в окне предпросмотра. Громкость 0× отключает рекламу, до 3× усиливает её звук. Исходный звук видео сохраняется.", 11, SECONDARY, false);
        help.setLineSpacing(dp(3), 1f);
        controls.addView(help, margin(0, 14, 0, 0));

        LinearLayout schedule = card(PANEL, OUTLINE, 1, 22);
        content.addView(schedule, margin(0, 0, 0, 14));
        addTopLabel(schedule, "03", "РАСПИСАНИЕ ВСТАВОК", "АВТОМАТИЧЕСКИ");
        TextView scheduleText = text(clipLengthSeconds == 60
                ? "60 секунд → 2 баннера: в середине каждого 30-секундного блока (примерно 00:15 и 00:45)."
                : "30 секунд → 1 баннер в середине клипа (примерно 00:15).", 12, PRIMARY, false);
        scheduleText.setLineSpacing(dp(4), 1f);
        schedule.addView(scheduleText);
        TextView scheduleHint = text("Встроенный ролик RUSTER.gg около 5 секунд. Его звук микшируется с оригиналом; для 60 секунд вставляются два ролика.", 10, SECONDARY, false);
        scheduleHint.setLineSpacing(dp(3), 1f);
        schedule.addView(scheduleHint, margin(0, 8, 0, 0));

        LinearLayout actions = horizontal();
        content.addView(actions, margin(0, 0, 0, 14));
        TextView exportSettings = button("Экспортировать JSON", true);
        exportSettings.setOnClickListener(v -> requestChromaExport());
        actions.addView(exportSettings, new LinearLayout.LayoutParams(0, dp(48), 1f));
        addSpaceHorizontal(actions, 9);
        TextView reset = button("Сброс", false);
        reset.setOnClickListener(v -> resetChromaSettings());
        actions.addView(reset, new LinearLayout.LayoutParams(dp(92), dp(48)));

        TextView note = text("JSON-профиль можно сохранить отдельно и перенести на другой телефон. Эти же значения применяются к видео при экспорте.", 10, SECONDARY, false);
        note.setLineSpacing(dp(3), 1f);
        content.addView(note, margin(2, 0, 0, 18));
    }

    private void addSlider(LinearLayout parent, String title, int progress, int min, int max,
                           int initial, String kind, int controlIndex) {
        LinearLayout head = horizontal();
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView titleView = text(title, 13, PRIMARY, true);
        head.addView(titleView, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView value = text("", 11, ACCENT, true);
        head.addView(value);
        parent.addView(head);

        SeekBar seekBar = new SeekBar(this);
        seekBar.setMax(max - min);
        seekBar.setProgress(Math.max(0, Math.min(max - min, progress - min)));
        try {
            seekBar.getProgressDrawable().setTint(ACCENT);
            seekBar.getThumb().setTint(ACCENT);
        } catch (Exception ignored) { }
        parent.addView(seekBar, margin(-7, 2, -7, 0));
        if (controlIndex == 0) {
            similaritySeekBar = seekBar;
            similarityValueView = value;
        } else if (controlIndex == 1) {
            softnessSeekBar = seekBar;
            softnessValueView = value;
        } else if (controlIndex == 2) {
            scaleSeekBar = seekBar;
            scaleValueView = value;
        } else {
            volumeSeekBar = seekBar;
            volumeValueView = value;
        }
        updateSliderLabel(controlIndex, value);
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int p, boolean fromUser) {
                if (!fromUser) return;
                if (controlIndex == 0) chromaSettings.similarity = 0.05f + p / 100f * 0.45f;
                else if (controlIndex == 1) chromaSettings.softness = 0.01f + p / 100f * 0.22f;
                else if (controlIndex == 2) chromaSettings.overlayScale = 0.55f + p / 100f * 0.45f;
                else chromaSettings.bannerVolume = p / 100f;
                chromaSettings.save(preferences);
                updateSliderLabel(controlIndex, value);
                if (controlIndex == 2) updatePreviewOverlayPosition();
                if (controlIndex < 3) schedulePreviewRefresh();
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { }
            @Override public void onStopTrackingTouch(SeekBar bar) { refreshChromaPreview(); }
        });
    }

    private int similarityProgress() { return Math.round((chromaSettings.similarity - 0.05f) / 0.45f * 100f); }
    private int softnessProgress() { return Math.round((chromaSettings.softness - 0.01f) / 0.22f * 100f); }
    private int scaleProgress() { return Math.round((chromaSettings.overlayScale - 0.55f) / 0.45f * 100f); }
    private int volumeProgress() { return Math.round(chromaSettings.bannerVolume * 100f); }

    private void updateSliderLabel(int index, TextView view) {
        if (view == null) return;
        if (index == 0) view.setText(Math.round(chromaSettings.similarity * 100) + "%");
        else if (index == 1) view.setText(Math.round(chromaSettings.softness * 100) + "%");
        else if (index == 2) view.setText(Math.round(chromaSettings.overlayScale * 100) + "%");
        else view.setText(String.format(Locale.US, "%.1f×", chromaSettings.bannerVolume));
    }

    private void schedulePreviewRefresh() {
        mainHandler.removeCallbacks(previewRefreshRunnable);
        mainHandler.postDelayed(previewRefreshRunnable, 120L);
    }

    private final Runnable previewRefreshRunnable = this::refreshChromaPreview;

    private void showColorDialog() {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setTextColor(PRIMARY);
        input.setHintTextColor(SECONDARY);
        input.setHint("#RRGGBB");
        input.setText(chromaSettings.colorHex());
        input.setPadding(dp(14), dp(12), dp(14), dp(12));
        input.setBackground(shape(PANEL_ALT, 12, OUTLINE, 1));
        new AlertDialog.Builder(this)
                .setTitle("Цвет хромакея")
                .setMessage("Введите HEX-цвет, который нужно убрать")
                .setView(input)
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Применить", (dialog, which) -> {
                    try {
                        chromaSettings.keyColor = ChromakeySettings.parseColor(input.getText().toString());
                        chromaSettings.save(preferences);
                        renderPage();
                    } catch (IllegalArgumentException exception) {
                        toast(exception.getMessage());
                    }
                }).show();
    }

    private void resetChromaSettings() {
        chromaSettings = new ChromakeySettings();
        chromaSettings.save(preferences);
        renderPage();
    }

    private boolean moveBannerInPreview(View view, android.view.MotionEvent event) {
        switch (event.getActionMasked()) {
            case android.view.MotionEvent.ACTION_DOWN:
                dragStartRawX = event.getRawX();
                dragStartRawY = event.getRawY();
                dragStartPositionX = chromaSettings.overlayX;
                dragStartPositionY = chromaSettings.overlayY;
                if (view.getParent() != null) view.getParent().requestDisallowInterceptTouchEvent(true);
                return true;
            case android.view.MotionEvent.ACTION_MOVE:
                if (chromaPreviewFrame != null && chromaPreviewFrame.getWidth() > 0 && chromaPreviewFrame.getHeight() > 0) {
                    chromaSettings.overlayX = ChromakeySettings.clamp(dragStartPositionX
                            + (event.getRawX() - dragStartRawX) / chromaPreviewFrame.getWidth(), 0f, 1f);
                    chromaSettings.overlayY = ChromakeySettings.clamp(dragStartPositionY
                            + (event.getRawY() - dragStartRawY) / chromaPreviewFrame.getHeight(), 0f, 1f);
                    updatePreviewOverlayPosition();
                }
                return true;
            case android.view.MotionEvent.ACTION_UP:
            case android.view.MotionEvent.ACTION_CANCEL:
                chromaSettings.save(preferences);
                if (view.getParent() != null) view.getParent().requestDisallowInterceptTouchEvent(false);
                if (event.getActionMasked() == android.view.MotionEvent.ACTION_UP) view.performClick();
                return true;
            default:
                return true;
        }
    }

    private void updatePreviewOverlayPosition() {
        if (chromaPreviewView == null || chromaPreviewFrame == null) return;
        android.view.ViewGroup.LayoutParams rawParams = chromaPreviewView.getLayoutParams();
        if (!(rawParams instanceof FrameLayout.LayoutParams)) return;
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) rawParams;
        float scale = chromaSettings.overlayScale / ChromakeySettings.DEFAULT_OVERLAY_SCALE;
        params.width = dp(Math.max(90, Math.round(170 * scale)));
        params.height = dp(Math.max(160, Math.round(300 * scale)));
        params.gravity = Gravity.TOP | Gravity.LEFT;
        int frameWidth = chromaPreviewFrame.getWidth();
        int frameHeight = chromaPreviewFrame.getHeight();
        if (frameWidth <= 0 || frameHeight <= 0) {
            chromaPreviewFrame.post(this::updatePreviewOverlayPosition);
            return;
        }
        params.leftMargin = Math.round(chromaSettings.overlayX * frameWidth - params.width / 2f);
        params.topMargin = Math.round(chromaSettings.overlayY * frameHeight - params.height / 2f);
        chromaPreviewView.setLayoutParams(params);
    }

    private void refreshChromaPreview() {
        if (chromaPreviewView == null) return;
        if (rawBannerPreview == null || rawBannerPreview.isRecycled()) {
            updatePreviewOverlayPosition();
            updateSliderLabel(0, similarityValueView);
            updateSliderLabel(1, softnessValueView);
            updateSliderLabel(2, scaleValueView);
            updateSliderLabel(3, volumeValueView);
            return;
        }
        Bitmap processed = applyChromaPreview(rawBannerPreview, chromaSettings);
        if (processedBannerPreview != null && !processedBannerPreview.isRecycled()) processedBannerPreview.recycle();
        processedBannerPreview = processed;
        chromaPreviewView.setImageBitmap(processedBannerPreview);
        updatePreviewOverlayPosition();
        if (colorValueView != null) colorValueView.setText(chromaSettings.colorHex());
        updateSliderLabel(0, similarityValueView);
        updateSliderLabel(1, softnessValueView);
        updateSliderLabel(2, scaleValueView);
        updateSliderLabel(3, volumeValueView);
        if (similaritySeekBar != null && !similaritySeekBar.isPressed()) similaritySeekBar.setProgress(similarityProgress());
        if (softnessSeekBar != null && !softnessSeekBar.isPressed()) softnessSeekBar.setProgress(softnessProgress());
        if (scaleSeekBar != null && !scaleSeekBar.isPressed()) scaleSeekBar.setProgress(scaleProgress());
    }

    private static Bitmap applyChromaPreview(Bitmap source, ChromakeySettings settings) {
        int width = source.getWidth();
        int height = source.getHeight();
        int[] pixels = new int[width * height];
        source.getPixels(pixels, 0, width, 0, 0, width, height);
        float kr = ((settings.keyColor >> 16) & 0xff) / 255f;
        float kg = ((settings.keyColor >> 8) & 0xff) / 255f;
        float kb = (settings.keyColor & 0xff) / 255f;
        float edge = Math.max(0.001f, settings.softness);
        for (int i = 0; i < pixels.length; i++) {
            int color = pixels[i];
            float r = ((color >> 16) & 0xff) / 255f;
            float g = ((color >> 8) & 0xff) / 255f;
            float b = (color & 0xff) / 255f;
            float dr = r - kr, dg = g - kg, db = b - kb;
            float distance = (float) Math.sqrt(dr * dr + dg * dg + db * db);
            float alpha = smoothstep(settings.similarity, settings.similarity + edge, distance);
            pixels[i] = (Math.round(alpha * 255f) << 24) | (color & 0x00ffffff);
        }
        Bitmap result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        result.setPixels(pixels, 0, width, 0, 0, width, height);
        return result;
    }

    private static float smoothstep(float edge0, float edge1, float x) {
        float t = Math.max(0f, Math.min(1f, (x - edge0) / Math.max(0.0001f, edge1 - edge0)));
        return t * t * (3f - 2f * t);
    }

    private void addTopLabel(LinearLayout parent, String number, String title, String trailing) {
        LinearLayout row = horizontal();
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView first = text(number, 10, ACCENT, true);
        first.setLetterSpacing(0.04f);
        row.addView(first);
        addSpaceHorizontal(row, 8);
        TextView label = text(title, 10, SECONDARY, true);
        label.setLetterSpacing(0.08f);
        row.addView(label, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView right = text(trailing, 8, SECONDARY, true);
        right.setLetterSpacing(0.08f);
        row.addView(right);
        parent.addView(row, margin(0, 0, 0, 13));
    }

    private void beginAnalysis() {
        if (videoUri == null || analyzing || exporting) return;
        if (videoDurationMs > 0 && videoDurationMs < clipLengthSeconds * 1000L) {
            toast("Исходное видео короче " + clipLengthSeconds + " секунд. Выберите 30 секунд или другое видео.");
            return;
        }
        analyzing = true;
        jobProgress = 0;
        jobMessage = "Подготовка анализа…";
        highlights.clear();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        renderPage();
        final Uri source = videoUri;
        final int length = clipLengthSeconds;
        worker.execute(() -> {
            try {
                HighlightAnalyzer.Result result = HighlightAnalyzer.analyze(this, source, length,
                        (progress, message) -> updateJobProgress(progress, message));
                mainHandler.post(() -> {
                    if (videoUri == null || !videoUri.equals(source)) {
                        analyzing = false;
                        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                        renderPage();
                        return;
                    }
                    analyzing = false;
                    jobProgress = 100;
                    jobMessage = "Найдено фрагментов: " + result.highlights.size();
                    highlights = result.highlights;
                    selectedHighlight = 0;
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    renderPage();
                });
            } catch (Exception exception) {
                mainHandler.post(() -> {
                    if (videoUri == null || !videoUri.equals(source)) {
                        analyzing = false;
                        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                        renderPage();
                        return;
                    }
                    analyzing = false;
                    jobMessage = "Анализ не выполнен";
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    renderPage();
                    toast(exception.getMessage() == null ? "Не удалось прочитать видео." : exception.getMessage());
                });
            }
        });
    }

    private void requestVideoExport() {
        if (highlights.isEmpty() || exporting || selectedHighlight >= highlights.size()) return;
        pendingExportHighlight = highlights.get(selectedHighlight);
        pendingExportLength = clipLengthSeconds;
        pendingExportSettings = copySettings(chromaSettings);
        String name = String.format(Locale.US, "narezka_%ds_%02d.mp4", pendingExportLength, selectedHighlight + 1);
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("video/mp4");
        intent.putExtra(Intent.EXTRA_TITLE, name);
        try { startActivityForResult(intent, REQUEST_EXPORT_VIDEO); }
        catch (Exception exception) { toast("Не удалось открыть выбор места сохранения."); }
    }

    private void requestBatchExport() {
        if (highlights.isEmpty() || exporting || analyzing) return;
        pendingExportLength = clipLengthSeconds;
        pendingExportSettings = copySettings(chromaSettings);
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try { startActivityForResult(intent, REQUEST_EXPORT_BATCH); }
        catch (Exception exception) { toast("Не удалось открыть выбор папки для экспорта."); }
    }

    private void beginBatchExport(Uri treeUri) {
        if (videoUri == null || highlights.isEmpty() || exporting || analyzing) return;
        Uri source = videoUri;
        Uri banner = customBannerUri;
        int length = pendingExportLength;
        ChromakeySettings settings = pendingExportSettings == null ? copySettings(chromaSettings) : pendingExportSettings;
        List<Highlight> batch = new ArrayList<>(highlights);
        startRenderService(VideoRenderService.batchIntent(this, source, banner, treeUri, batch, length, settings),
                "Пакетный экспорт запускается…");
    }

    private void beginExport(Uri outputUri) {
        if (videoUri == null || pendingExportHighlight == null || exporting || analyzing) return;
        Uri source = videoUri;
        Uri banner = customBannerUri;
        Highlight highlight = pendingExportHighlight;
        int length = pendingExportLength;
        ChromakeySettings settings = pendingExportSettings == null ? copySettings(chromaSettings) : pendingExportSettings;
        startRenderService(VideoRenderService.singleIntent(this, source, banner, outputUri, highlight, length, settings),
                "Экспорт запускается…");
    }

    private void startRenderService(Intent renderIntent, String initialMessage) {
        exporting = true;
        jobProgress = 0;
        jobMessage = initialMessage;
        renderPage();
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(renderIntent);
            else startService(renderIntent);
        } catch (Exception exception) {
            exporting = false;
            jobProgress = 0;
            jobMessage = "Не удалось запустить фоновый экспорт";
            renderPage();
            toast(exception.getMessage() == null ? jobMessage : exception.getMessage());
        }
    }

    private void updateJobProgress(int progress, String message) {
        mainHandler.post(() -> {
            jobProgress = Math.max(0, Math.min(100, progress));
            jobMessage = message;
            if (jobStatusView != null) jobStatusView.setText(message);
            if (jobProgressBar != null) jobProgressBar.setProgress(jobProgress);
        });
    }

    private void requestChromaExport() {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/json");
        intent.putExtra(Intent.EXTRA_TITLE, "narezka-chromakey.json");
        try { startActivityForResult(intent, REQUEST_EXPORT_CHROMA); }
        catch (Exception exception) { toast("Не удалось открыть выбор места сохранения."); }
    }

    private void exportChromaSettings(Uri uri) {
        final String json = chromaSettings.toJson();
        worker.execute(() -> {
            try (OutputStream output = getContentResolver().openOutputStream(uri, "w")) {
                if (output == null) throw new IOException("Не удалось открыть файл для записи.");
                output.write(json.getBytes("UTF-8"));
                output.flush();
                mainHandler.post(() -> toast("Профиль хромакея сохранён в JSON."));
            } catch (Exception exception) {
                mainHandler.post(() -> toast("Не удалось сохранить настройки хромакея."));
            }
        });
    }

    private void openVideoPicker(int requestCode) {
        if (analyzing || exporting) {
            toast("Дождитесь завершения текущей обработки.");
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("video/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try { startActivityForResult(intent, requestCode); }
        catch (Exception exception) { toast("На устройстве не найден выбор видеофайла."); }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (requestCode == REQUEST_PICK_VIDEO || requestCode == REQUEST_PICK_BANNER) {
            try {
                int takeFlags = data.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION;
                getContentResolver().takePersistableUriPermission(uri, takeFlags);
            } catch (Exception ignored) { }
            if (requestCode == REQUEST_PICK_VIDEO) {
                videoUri = uri;
                preferences.edit().putString("video_uri", uri.toString()).apply();
                highlights.clear();
                selectedHighlight = 0;
                loadingVideo = true;
                videoDurationMs = 0;
                videoDimensions = "";
                videoDisplayWidth = 0;
                videoDisplayHeight = 0;
                timelineStartMs = 0;
                if (thumbnail != null && !thumbnail.isRecycled()) thumbnail.recycle();
                thumbnail = null;
                recycleTimelineFrames(timelineFrames);
                timelineFrames = new Bitmap[0];
                videoName = displayName(uri);
                renderPage();
                loadVideoInfo(uri, true);
            } else {
                customBannerUri = uri;
                preferences.edit().putString("banner_uri", uri.toString()).apply();
                renderPage();
                loadCurrentBannerPreview();
                toast("Баннер выбран. Параметры хромакея можно настроить во вкладке «Хромакей».");
            }
        } else if (requestCode == REQUEST_EXPORT_VIDEO) {
            try {
                int takeFlags = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                getContentResolver().takePersistableUriPermission(uri, takeFlags);
            } catch (Exception ignored) { }
            beginExport(uri);
        } else if (requestCode == REQUEST_EXPORT_BATCH) {
            try {
                int takeFlags = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                getContentResolver().takePersistableUriPermission(uri, takeFlags);
            } catch (Exception ignored) { }
            beginBatchExport(uri);
        } else if (requestCode == REQUEST_EXPORT_CHROMA) {
            exportChromaSettings(uri);
        }
    }

    private void clearVideo() {
        if (analyzing || exporting) return;
        videoUri = null;
        videoDurationMs = 0;
        videoName = "";
        videoDimensions = "";
        videoDisplayWidth = 0;
        videoDisplayHeight = 0;
        timelineStartMs = 0;
        loadingVideo = false;
        highlights.clear();
        preferences.edit().remove("video_uri").apply();
        if (thumbnail != null && !thumbnail.isRecycled()) thumbnail.recycle();
        thumbnail = null;
        recycleTimelineFrames(timelineFrames);
        timelineFrames = new Bitmap[0];
        renderPage();
    }

    private void loadVideoInfo(Uri uri, boolean showToast) {
        loadingVideo = true;
        worker.execute(() -> {
            MediaMetadataRetriever retriever = new MediaMetadataRetriever();
            Bitmap frame = null;
            List<Bitmap> strip = new ArrayList<>();
            long duration = 0;
            int displayWidth = 0;
            int displayHeight = 0;
            String dimensions = "";
            String error = null;
            try {
                retriever.setDataSource(this, uri);
                duration = parseLong(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION), 0);
                int width = (int) parseLong(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH), 0);
                int height = (int) parseLong(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT), 0);
                int rotation = (int) parseLong(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION), 0);
                if ((rotation == 90 || rotation == 270) && width > 0 && height > 0) {
                    int swap = width; width = height; height = swap;
                }
                displayWidth = width;
                displayHeight = height;
                dimensions = width > 0 && height > 0 ? width + " × " + height : "Видеофайл";
                float aspect = width > 0 && height > 0 ? width / (float) height : 16f / 9f;
                int thumbWidth = aspect >= 1f ? 640 : Math.max(1, Math.round(640 * aspect));
                int thumbHeight = aspect >= 1f ? Math.max(1, Math.round(640 / aspect)) : 640;
                long previewTimeUs = Math.min(1_000_000L, Math.max(0L, duration * 500L));
                frame = retriever.getScaledFrameAtTime(previewTimeUs,
                        MediaMetadataRetriever.OPTION_CLOSEST, thumbWidth, thumbHeight);
                if (frame == null) frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST);

                int stripWidth = aspect >= 1f ? 160 : Math.max(1, Math.round(160 * aspect));
                int stripHeight = aspect >= 1f ? Math.max(1, Math.round(160 / aspect)) : 160;
                int stripCount = 6;
                for (int i = 0; i < stripCount; i++) {
                    long timeUs = duration <= 0 ? 0 : (long) ((duration - 1) * (0.04 + 0.92 * i / (stripCount - 1)) * 1000L);
                    Bitmap tile = retriever.getScaledFrameAtTime(timeUs,
                            MediaMetadataRetriever.OPTION_CLOSEST, stripWidth, stripHeight);
                    if (tile != null) strip.add(tile);
                }
            } catch (Exception exception) {
                error = exception.getMessage() == null ? "Не удалось открыть этот видеофайл." : exception.getMessage();
            } finally {
                try { retriever.release(); } catch (Exception ignored) { }
            }
            Bitmap resultFrame = frame;
            Bitmap[] resultStrip = strip.toArray(new Bitmap[0]);
            long resultDuration = duration;
            int resultWidth = displayWidth;
            int resultHeight = displayHeight;
            String resultDimensions = dimensions;
            String resultError = error;
            mainHandler.post(() -> {
                if (videoUri == null || !videoUri.equals(uri)) {
                    if (resultFrame != null && !resultFrame.isRecycled()) resultFrame.recycle();
                    recycleTimelineFrames(resultStrip);
                    return;
                }
                loadingVideo = false;
                if (resultError != null || resultDuration <= 0) {
                    if (resultFrame != null && !resultFrame.isRecycled()) resultFrame.recycle();
                    recycleTimelineFrames(resultStrip);
                    renderPage();
                    if (showToast) toast(resultError == null ? "Не удалось определить длительность видео." : resultError);
                    return;
                }
                videoDurationMs = resultDuration;
                videoDimensions = resultDimensions;
                videoDisplayWidth = resultWidth;
                videoDisplayHeight = resultHeight;
                timelineStartMs = 0;
                if (thumbnail != null && !thumbnail.isRecycled()) thumbnail.recycle();
                thumbnail = resultFrame;
                recycleTimelineFrames(timelineFrames);
                timelineFrames = resultStrip;
                if (videoName.isEmpty()) videoName = displayName(uri);
                renderPage();
                if (showToast && resultDuration < clipLengthSeconds * 1000L) {
                    toast("Видео короче выбранных " + clipLengthSeconds + " секунд. Можно выбрать 30 секунд.");
                }
            });
        });
    }

    private String videoDimensions = "";

    private String videoDimensionsInfo() {
        return videoDimensions.isEmpty() ? formatDuration(videoDurationMs) : videoDimensions;
    }

    private void startBundledBannerLoad() {
        worker.execute(() -> {
            File file = null;
            try { file = ensureBundledBanner(); } catch (Exception ignored) { }
            File readyFile = file;
            mainHandler.post(() -> {
                bundledBanner = readyFile;
                loadCurrentBannerPreview();
            });
        });
    }

    private void loadCurrentBannerPreview() {
        final Uri selectedBanner = customBannerUri;
        worker.execute(() -> {
            Bitmap preview = null;
            File defaultFile = null;
            try {
                MediaMetadataRetriever retriever = new MediaMetadataRetriever();
                try {
                    if (selectedBanner != null) retriever.setDataSource(this, selectedBanner);
                    else {
                        defaultFile = ensureBundledBanner();
                        retriever.setDataSource(defaultFile.getAbsolutePath());
                    }
                    preview = retriever.getScaledFrameAtTime(2_000_000L,
                            MediaMetadataRetriever.OPTION_CLOSEST, 270, 480);
                    if (preview == null) preview = retriever.getScaledFrameAtTime(0,
                            MediaMetadataRetriever.OPTION_CLOSEST, 270, 480);
                } finally {
                    retriever.release();
                }
            } catch (Exception ignored) { }
            Bitmap readyPreview = preview;
            File readyDefaultFile = defaultFile;
            mainHandler.post(() -> {
                if (selectedBanner == null) bundledBanner = readyDefaultFile;
                if (selectedBanner == null ? customBannerUri != null : !selectedBanner.equals(customBannerUri)) {
                    if (readyPreview != null && !readyPreview.isRecycled()) readyPreview.recycle();
                    return;
                }
                if (rawBannerPreview != null && !rawBannerPreview.isRecycled()) rawBannerPreview.recycle();
                rawBannerPreview = readyPreview;
                if (currentTab == 1) refreshChromaPreview();
            });
        });
    }

    private File ensureBundledBanner() throws IOException {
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

    private String displayName(Uri uri) {
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(uri, null, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (column >= 0) return cursor.getString(column);
            }
        } catch (Exception ignored) {
        } finally {
            if (cursor != null) cursor.close();
        }
        return "Выбранное видео";
    }

    private static ChromakeySettings copySettings(ChromakeySettings source) {
        ChromakeySettings copy = new ChromakeySettings();
        copy.keyColor = source.keyColor;
        copy.similarity = source.similarity;
        copy.softness = source.softness;
        copy.overlayScale = source.overlayScale;
        copy.overlayX = source.overlayX;
        copy.overlayY = source.overlayY;
        copy.bannerVolume = source.bannerVolume;
        return copy;
    }

    private static void recycleTimelineFrames(Bitmap[] frames) {
        if (frames == null) return;
        for (Bitmap frame : frames) {
            if (frame != null && !frame.isRecycled()) frame.recycle();
        }
    }

    private void toast(String message) {
        if (message == null || message.trim().isEmpty()) message = "Готово";
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    private String formatDuration(long millis) {
        long seconds = Math.max(0L, millis / 1000L);
        return String.format(Locale.US, "%02d:%02d", seconds / 60L, seconds % 60L);
    }

    private String formatTime(long millis) {
        long seconds = Math.max(0L, millis / 1000L);
        if (seconds >= 3600) return String.format(Locale.US, "%02d:%02d:%02d", seconds / 3600, (seconds / 60) % 60, seconds % 60);
        return String.format(Locale.US, "%02d:%02d", seconds / 60, seconds % 60);
    }

    private static long parseLong(String value, long fallback) {
        try { return value == null ? fallback : Long.parseLong(value); }
        catch (NumberFormatException ignored) { return fallback; }
    }

    private LinearLayout card(int color, int border, int stroke, int radius) {
        LinearLayout layout = vertical();
        layout.setPadding(dp(16), dp(16), dp(16), dp(16));
        layout.setBackground(shape(color, radius, border, stroke));
        return layout;
    }

    private LinearLayout vertical() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout horizontal() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        return layout;
    }

    private TextView text(String value, int sp, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(sp);
        view.setTextColor(color);
        view.setTypeface(Typeface.create(bold ? "sans-serif" : "sans-serif", bold ? Typeface.BOLD : Typeface.NORMAL));
        view.setIncludeFontPadding(false);
        return view;
    }

    private TextView button(String value, boolean primary) {
        TextView view = text(value, 12, primary ? BG : PRIMARY, true);
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(12), dp(12), dp(12), dp(12));
        view.setBackground(shape(primary ? ACCENT : PANEL_ALT, 14, primary ? ACCENT : OUTLINE, 1));
        return view;
    }

    private GradientDrawable shape(int color, int radiusDp, int strokeColor, int strokeDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) drawable.setStroke(dp(strokeDp), strokeColor);
        return drawable;
    }

    private LinearLayout.LayoutParams margin(int left, int top, int right, int bottom) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.setMargins(dp(left), dp(top), dp(right), dp(bottom));
        return params;
    }

    private void addSpace(LinearLayout parent, int height) {
        View space = new View(this);
        parent.addView(space, new LinearLayout.LayoutParams(1, dp(height)));
    }

    private void addSpaceHorizontal(LinearLayout parent, int width) {
        View space = new View(this);
        parent.addView(space, new LinearLayout.LayoutParams(dp(width), 1));
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
