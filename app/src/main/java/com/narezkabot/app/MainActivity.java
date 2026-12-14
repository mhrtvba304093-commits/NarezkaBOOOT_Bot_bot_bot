package com.narezkabot.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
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

    private SharedPreferences preferences;
    private ChromakeySettings chromaSettings;
    private Uri videoUri;
    private Uri customBannerUri;
    private File bundledBanner;
    private Bitmap thumbnail;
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
    private TextView jobStatusView;
    private ProgressBar jobProgressBar;
    private ImageView chromaPreviewView;
    private TextView colorValueView;
    private TextView similarityValueView;
    private TextView softnessValueView;
    private TextView scaleValueView;
    private SeekBar similaritySeekBar;
    private SeekBar softnessSeekBar;
    private SeekBar scaleSeekBar;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        preferences = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        chromaSettings = ChromakeySettings.load(preferences);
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

        renderPage();
        startBundledBannerLoad();
        if (videoUri != null) loadVideoInfo(videoUri, false);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        worker.shutdownNow();
        if (thumbnail != null && !thumbnail.isRecycled()) thumbnail.recycle();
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
        colorValueView = null;
        similarityValueView = null;
        softnessValueView = null;
        scaleValueView = null;
        similaritySeekBar = null;
        softnessSeekBar = null;
        scaleSeekBar = null;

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
        details.addView(text(formatTime(highlight.startMs) + " — " + formatTime(highlight.endMs), 14, PRIMARY, true));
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
        GradientDrawable previewBg = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xFF1C2732, 0xFF0C121A, 0xFF19232D});
        previewBg.setCornerRadius(dp(17));
        previewBg.setStroke(dp(1), OUTLINE);
        previewFrame.setBackground(previewBg);
        previewFrame.setClipToOutline(true);
        chromaPreviewView = new ImageView(this);
        chromaPreviewView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        previewFrame.addView(chromaPreviewView, new FrameLayout.LayoutParams(-1, -1));
        TextView previewTag = text("ФОН УДАЛЁН", 9, ACCENT, true);
        previewTag.setLetterSpacing(0.08f);
        previewTag.setPadding(dp(9), dp(6), dp(9), dp(6));
        previewTag.setBackground(shape(0xCC0A1017, 10, 0xCC0A1017, 0));
        FrameLayout.LayoutParams tagParams = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.RIGHT);
        tagParams.setMargins(0, 0, dp(10), dp(10));
        previewFrame.addView(previewTag, tagParams);
        previewCard.addView(previewFrame, new LinearLayout.LayoutParams(-1, dp(260)));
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
        TextView help = text("Поднимайте порог, если по краям остался синий ореол. Мягкость сглаживает границу вокруг логотипа.", 11, SECONDARY, false);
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
        TextView scheduleHint = text("Встроенный ролик RUSTER.gg около 5 секунд. Исходный звук клипа сохраняется; звук рекламного ролика не добавляется.", 10, SECONDARY, false);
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
        } else {
            scaleSeekBar = seekBar;
            scaleValueView = value;
        }
        updateSliderLabel(controlIndex, value);
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int p, boolean fromUser) {
                if (!fromUser) return;
                if (controlIndex == 0) chromaSettings.similarity = 0.05f + p / 100f * 0.45f;
                else if (controlIndex == 1) chromaSettings.softness = 0.01f + p / 100f * 0.22f;
                else chromaSettings.overlayScale = 0.55f + p / 100f * 0.45f;
                chromaSettings.save(preferences);
                updateSliderLabel(controlIndex, value);
                schedulePreviewRefresh();
            }
            @Override public void onStartTrackingTouch(SeekBar bar) { }
            @Override public void onStopTrackingTouch(SeekBar bar) { refreshChromaPreview(); }
        });
    }

    private int similarityProgress() { return Math.round((chromaSettings.similarity - 0.05f) / 0.45f * 100f); }
    private int softnessProgress() { return Math.round((chromaSettings.softness - 0.01f) / 0.22f * 100f); }
    private int scaleProgress() { return Math.round((chromaSettings.overlayScale - 0.55f) / 0.45f * 100f); }

    private void updateSliderLabel(int index, TextView view) {
        if (view == null) return;
        if (index == 0) view.setText(Math.round(chromaSettings.similarity * 100) + "%");
        else if (index == 1) view.setText(Math.round(chromaSettings.softness * 100) + "%");
        else view.setText(Math.round(chromaSettings.overlayScale * 100) + "%");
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

    private void refreshChromaPreview() {
        if (chromaPreviewView == null || rawBannerPreview == null || rawBannerPreview.isRecycled()) return;
        Bitmap processed = applyChromaPreview(rawBannerPreview, chromaSettings);
        if (processedBannerPreview != null && !processedBannerPreview.isRecycled()) processedBannerPreview.recycle();
        processedBannerPreview = processed;
        chromaPreviewView.setImageBitmap(processedBannerPreview);
        if (colorValueView != null) colorValueView.setText(chromaSettings.colorHex());
        updateSliderLabel(0, similarityValueView);
        updateSliderLabel(1, softnessValueView);
        updateSliderLabel(2, scaleValueView);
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
        if (videoUri == null || highlights.isEmpty()) return;
        final Uri source = videoUri;
        final Uri banner = customBannerUri;
        final int length = pendingExportLength;
        final ChromakeySettings settings = pendingExportSettings == null ? copySettings(chromaSettings) : pendingExportSettings;
        final List<Highlight> batch = new ArrayList<>(highlights);
        exporting = true;
        jobProgress = 0;
        jobMessage = "Подготовка пакетного экспорта…";
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        renderPage();
        worker.execute(() -> {
            int completed = 0;
            List<String> errors = new ArrayList<>();
            try {
                File defaultBanner = ensureBundledBanner();
                for (int i = 0; i < batch.size(); i++) {
                    Highlight highlight = batch.get(i);
                    String name = String.format(Locale.US, "narezka_%ds_%02d.mp4", length, i + 1);
                    try {
                        Uri directory = DocumentsContract.buildDocumentUriUsingTree(
                                treeUri, DocumentsContract.getTreeDocumentId(treeUri));
                        Uri output = DocumentsContract.createDocument(getContentResolver(), directory, "video/mp4", name);
                        if (output == null) throw new IOException("Не удалось создать файл " + name);
                        final int clipIndex = i;
                        VideoExporter.export(this, source, banner, defaultBanner, output, highlight, length, settings,
                                (progress, message) -> updateJobProgress(
                                        (clipIndex * 100 + progress) / batch.size(),
                                        "Клип " + (clipIndex + 1) + " / " + batch.size() + " · " + message));
                        completed++;
                    } catch (Exception exception) {
                        errors.add(name);
                    }
                }
            } catch (Exception exception) {
                errors.add("папка экспорта");
            }
            final int done = completed;
            final List<String> failed = errors;
            mainHandler.post(() -> {
                exporting = false;
                jobProgress = 100;
                jobMessage = "Пакетный экспорт: " + done + " / " + batch.size();
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                renderPage();
                if (failed.isEmpty()) toast("Сохранено клипов: " + done + ".");
                else toast("Сохранено " + done + " из " + batch.size() + ". Не удалось: " + failed.size() + ".");
            });
        });
    }

    private void beginExport(Uri outputUri) {
        if (videoUri == null || pendingExportHighlight == null) return;
        exporting = true;
        jobProgress = 0;
        jobMessage = "Подготовка видеокодера…";
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        renderPage();
        final Uri source = videoUri;
        final Uri banner = customBannerUri;
        final Highlight highlight = pendingExportHighlight;
        final int length = pendingExportLength;
        final ChromakeySettings settings = pendingExportSettings == null ? copySettings(chromaSettings) : pendingExportSettings;
        worker.execute(() -> {
            try {
                File defaultBanner = ensureBundledBanner();
                VideoExporter.export(this, source, banner, defaultBanner, outputUri, highlight, length, settings,
                        (progress, message) -> updateJobProgress(progress, message));
                mainHandler.post(() -> {
                    exporting = false;
                    jobProgress = 100;
                    jobMessage = "Экспорт завершён · MP4 сохранён";
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    renderPage();
                    toast("Готово! Клип сохранён.");
                });
            } catch (Exception exception) {
                mainHandler.post(() -> {
                    exporting = false;
                    jobMessage = "Не удалось экспортировать видео";
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    renderPage();
                    toast(exception.getMessage() == null ? "Ошибка экспорта. Попробуйте другой исходный файл." : exception.getMessage());
                });
            }
        });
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
                if (thumbnail != null && !thumbnail.isRecycled()) thumbnail.recycle();
                thumbnail = null;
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
        loadingVideo = false;
        highlights.clear();
        preferences.edit().remove("video_uri").apply();
        if (thumbnail != null && !thumbnail.isRecycled()) thumbnail.recycle();
        thumbnail = null;
        renderPage();
    }

    private void loadVideoInfo(Uri uri, boolean showToast) {
        loadingVideo = true;
        worker.execute(() -> {
            MediaMetadataRetriever retriever = new MediaMetadataRetriever();
            Bitmap frame = null;
            long duration = 0;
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
                dimensions = width > 0 && height > 0 ? width + " × " + height : "Видеофайл";
                frame = retriever.getScaledFrameAtTime(Math.min(1_000_000L, duration * 500L),
                        MediaMetadataRetriever.OPTION_CLOSEST, 640, 360);
                if (frame == null) frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST);
            } catch (Exception exception) {
                error = exception.getMessage() == null ? "Не удалось открыть этот видеофайл." : exception.getMessage();
            } finally {
                try { retriever.release(); } catch (Exception ignored) { }
            }
            Bitmap resultFrame = frame;
            long resultDuration = duration;
            String resultDimensions = dimensions;
            String resultError = error;
            mainHandler.post(() -> {
                if (videoUri == null || !videoUri.equals(uri)) {
                    if (resultFrame != null && !resultFrame.isRecycled()) resultFrame.recycle();
                    return;
                }
                loadingVideo = false;
                if (resultError != null || resultDuration <= 0) {
                    renderPage();
                    if (showToast) toast(resultError == null ? "Не удалось определить длительность видео." : resultError);
                    return;
                }
                videoDurationMs = resultDuration;
                videoDimensions = resultDimensions;
                if (thumbnail != null && !thumbnail.isRecycled()) thumbnail.recycle();
                thumbnail = resultFrame;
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
        return copy;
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
