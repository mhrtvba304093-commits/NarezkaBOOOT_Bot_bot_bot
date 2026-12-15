package com.narezkabot.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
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
    private static final long PREVIEW_FRAME_STEP_MS = 33L;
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
    private final ExecutorService previewWorker = Executors.newSingleThreadExecutor();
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
    private Uri pendingRestoredVideoUri;
    private Uri customBannerUri;
    private File bundledBanner;
    private long bannerPreviewRequestId;
    private boolean bannerPreviewLoading;
    private Bitmap thumbnail;
    private Bitmap[] timelineFrames = new Bitmap[0];
    private List<EditSegment> editSegments = new ArrayList<>();
    private int selectedSegmentIndex;
    private long playheadMs;
    private long previewFrameStepMs = PREVIEW_FRAME_STEP_MS;
    private volatile long previewFrameRequestId;
    private long pendingPreviewTimeMs;
    private final Runnable previewFrameTask = this::decodePreviewFrameRequest;
    private int outputAspectMode;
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
    private List<EditSegment> pendingExportSegments = new ArrayList<>();
    private int pendingExportLength;
    private int pendingExportAspect;
    private ChromakeySettings pendingExportSettings;

    private LinearLayout content;
    private LinearLayout timelinePanel;
    private TimelineStripView timelineStripView;
    private TextView timelineTimeView;
    private ImageView editorPreviewView;
    private TextView editorTimeView;
    private TextView editorSegmentView;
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
        exporting = readBooleanPreference(preferences, "render_running", false);
        if (exporting) {
            jobProgress = readIntPreference(preferences, "render_progress", 0);
            jobMessage = readStringPreference(preferences, "render_message", "Рендер выполняется в фоне…");
            if (jobMessage == null) jobMessage = "Рендер выполняется в фоне…";
        }
        clipLengthSeconds = readIntPreference(preferences, "clip_length", 30);
        if (clipLengthSeconds != 30 && clipLengthSeconds != 60) clipLengthSeconds = 30;
        outputAspectMode = readIntPreference(preferences, "output_aspect", VideoExporter.ASPECT_SOURCE);
        if (outputAspectMode < VideoExporter.ASPECT_SOURCE || outputAspectMode > VideoExporter.ASPECT_16_9) {
            outputAspectMode = VideoExporter.ASPECT_SOURCE;
        }
        String savedVideo = readStringPreference(preferences, "video_uri", null);
        String savedBanner = readStringPreference(preferences, "banner_uri", null);
        try {
            if (savedVideo != null && !savedVideo.trim().isEmpty()) pendingRestoredVideoUri = Uri.parse(savedVideo);
            if (savedBanner != null && !savedBanner.trim().isEmpty()) customBannerUri = Uri.parse(savedBanner);
        } catch (RuntimeException invalidSavedUri) {
            preferences.edit().remove("video_uri").remove("banner_uri").apply();
            pendingRestoredVideoUri = null;
            customBannerUri = null;
        }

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
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!renderReceiverRegistered) {
            IntentFilter filter = new IntentFilter(VideoRenderService.ACTION_PROGRESS);
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(renderReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            else registerReceiver(renderReceiver, filter);
            renderReceiverRegistered = true;
        }
        boolean running = readBooleanPreference(preferences, "render_running", false);
        String message = readStringPreference(preferences, "render_message", "");
        if (message == null) message = "";
        String currentMessage = jobMessage == null ? "" : jobMessage;
        int progress = readIntPreference(preferences, "render_progress", 0);
        if (running != exporting || !message.equals(currentMessage)) {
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
        mainHandler.removeCallbacks(previewFrameTask);
        mainHandler.removeCallbacks(previewRefreshRunnable);
        previewFrameRequestId++;
        bannerPreviewRequestId++;
        bannerPreviewLoading = false;
        super.onDestroy();
        worker.shutdownNow();
        previewWorker.shutdownNow();
        if (thumbnail != null && !thumbnail.isRecycled()) thumbnail.recycle();
        recycleTimelineFrames(timelineFrames);
        if (rawBannerPreview != null && !rawBannerPreview.isRecycled()) rawBannerPreview.recycle();
        if (processedBannerPreview != null && !processedBannerPreview.isRecycled()) processedBannerPreview.recycle();
    }

    private View buildHeader() {
        LinearLayout row = horizontal();
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView mark = text("N", 18, BG, true);
        mark.setGravity(Gravity.CENTER);
        mark.setBackground(shape(ACCENT, 12, ACCENT, 1));
        row.addView(mark, new LinearLayout.LayoutParams(dp(38), dp(38)));
        TextView title = text("NAREZKA", 13, PRIMARY, true);
        title.setLetterSpacing(0.08f);
        title.setPadding(dp(10), 0, 0, 0);
        row.addView(title);
        return row;
    }

    private View buildTabs() {
        LinearLayout tabs = horizontal();
        tabs.setPadding(dp(4), dp(4), dp(4), dp(4));
        tabs.setBackground(shape(PANEL_ALT, 18, OUTLINE, 1));
        TextView cut = tab("Редактор", currentTab == 0);
        TextView chroma = tab("Оверлей", currentTab == 1);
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
        if (tab == 1 && !bannerPreviewLoading
                && (rawBannerPreview == null || rawBannerPreview.isRecycled())) {
            loadCurrentBannerPreview();
        }
    }

    private void renderPage() {
        if (content == null) return;
        content.removeAllViews();
        jobStatusView = null;
        jobProgressBar = null;
        chromaPreviewView = null;
        chromaPreviewFrame = null;
        editorPreviewView = null;
        editorTimeView = null;
        editorSegmentView = null;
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
        timelineTimeView = null;

        if (currentTab == 0) renderHome(); else renderChroma();
        View scroll = (View) content.getParent();
        ViewParent parent = scroll == null ? null : scroll.getParent();
        if (parent instanceof LinearLayout) {
            LinearLayout root = (LinearLayout) parent;
            if (root.getChildCount() > 1 && root.getChildAt(1) instanceof LinearLayout) {
                LinearLayout tabs = (LinearLayout) root.getChildAt(1);
                tabs.removeAllViews();
                TextView edit = tab("Редактор", currentTab == 0);
                TextView overlay = tab("Оверлей", currentTab == 1);
                edit.setOnClickListener(v -> selectTab(0));
                overlay.setOnClickListener(v -> selectTab(1));
                tabs.addView(edit, new LinearLayout.LayoutParams(0, -1, 1f));
                tabs.addView(overlay, new LinearLayout.LayoutParams(0, -1, 1f));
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

        timelinePanel.setPadding(dp(10), dp(8), dp(10), dp(5));
        timelinePanel.setBackground(shape(PANEL, 16, OUTLINE, 1));
        LinearLayout header = horizontal();
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView label = text("МОНТАЖ", 9, SECONDARY, true);
        header.addView(label, new LinearLayout.LayoutParams(0, -2, 1f));
        timelineTimeView = text(formatTime(playheadMs) + " / " + formatTime(videoDurationMs), 10, PRIMARY, true);
        header.addView(timelineTimeView);
        timelinePanel.addView(header, margin(0, 0, 0, 6));

        timelineStripView = new TimelineStripView(this);
        timelineStripView.setTimeline(timelineFrames, videoDurationMs, editSegments,
                selectedSegmentIndex, playheadMs, new TimelineStripView.Listener() {
                    @Override public void onPlayheadChanged(long timeMs) { updatePlayhead(timeMs, true); }
                    @Override public void onSegmentSelected(int index) { selectEditSegment(index); }
                    @Override public void onTrimChanged(int index, long startMs, long endMs) {
                        applyTimelineTrim(index, startMs, endMs);
                    }
                });
        timelinePanel.addView(timelineStripView, new LinearLayout.LayoutParams(-1, dp(58)));
    }

    private void stepPlayhead(int direction) {
        if (videoDurationMs <= 0 || direction == 0) return;
        updatePlayhead(playheadMs + direction * previewFrameStepMs, true);
    }

    private void updatePlayhead(long requestedTimeMs, boolean seekPreview) {
        playheadMs = Math.max(0L, Math.min(videoDurationMs, requestedTimeMs));
        if (timelineTimeView != null) timelineTimeView.setText(formatTime(playheadMs) + " / " + formatTime(videoDurationMs));
        if (editorTimeView != null) editorTimeView.setText(formatPreciseTime(playheadMs));
        if (timelineStripView != null) timelineStripView.setPlayheadMs(playheadMs);
        if (seekPreview) requestPreviewFrame(playheadMs);
    }

    private void selectEditSegment(int index) {
        if (index < 0 || index >= editSegments.size()) return;
        selectedSegmentIndex = index;
        EditSegment segment = editSegments.get(index);
        if (playheadMs < segment.startMs || playheadMs > segment.endMs) {
            playheadMs = segment.startMs;
            updatePlayhead(playheadMs, true);
        }
        updateEditorSegmentLabel();
        if (timelineStripView != null) timelineStripView.updateSegments(editSegments, selectedSegmentIndex);
    }

    private void applyTimelineTrim(int index, long startMs, long endMs) {
        if (index < 0 || index >= editSegments.size()) return;
        long otherDurationMs = editedDurationMs() - editSegments.get(index).durationMs();
        long maxSegmentMs = Math.max(250L, clipLengthSeconds * 1000L - otherDurationMs);
        long safeStart = Math.max(0L, Math.min(startMs, videoDurationMs - 250L));
        long safeEnd = Math.max(safeStart + 250L, Math.min(videoDurationMs, endMs));
        if (safeEnd - safeStart > maxSegmentMs) {
            if (startMs != editSegments.get(index).startMs) safeStart = safeEnd - maxSegmentMs;
            else safeEnd = safeStart + maxSegmentMs;
        }
        EditSegment segment = editSegments.get(index);
        segment.startMs = Math.max(0L, safeStart);
        segment.endMs = Math.min(videoDurationMs, Math.max(segment.startMs + 250L, safeEnd));
        selectedSegmentIndex = index;
        updateEditorSegmentLabel();
        if (playheadMs < segment.startMs || playheadMs > segment.endMs) updatePlayhead(segment.startMs, true);
        if (timelineStripView != null) timelineStripView.updateSegments(editSegments, selectedSegmentIndex);
    }

    private long editedDurationMs() {
        long total = 0L;
        for (EditSegment segment : editSegments) total += segment.durationMs();
        return total;
    }

    private void updateEditorSegmentLabel() {
        if (editorSegmentView == null) return;
        if (editSegments.isEmpty() || selectedSegmentIndex < 0 || selectedSegmentIndex >= editSegments.size()) {
            editorSegmentView.setText("Нет фрагмента");
            return;
        }
        EditSegment segment = editSegments.get(selectedSegmentIndex);
        editorSegmentView.setText("Фрагмент " + (selectedSegmentIndex + 1) + "/" + editSegments.size()
                + " · " + formatTime(segment.startMs) + "–" + formatTime(segment.endMs)
                + " · " + formatDuration(segment.durationMs()));
    }

    private void requestPreviewFrame(long timeMs) {
        long lastFrameTimeMs = Math.max(0L, videoDurationMs - 1L);
        pendingPreviewTimeMs = Math.max(0L, Math.min(lastFrameTimeMs, timeMs));
        previewFrameRequestId++;
        mainHandler.removeCallbacks(previewFrameTask);
        mainHandler.postDelayed(previewFrameTask, 100L);
    }

    private void decodePreviewFrameRequest() {
        final long requestId = previewFrameRequestId;
        final long sourceTimeMs = pendingPreviewTimeMs;
        final Uri sourceUri = videoUri;
        if (sourceUri == null) return;
        previewWorker.execute(() -> {
            if (requestId != previewFrameRequestId) return;
            Bitmap frame = null;
            MediaMetadataRetriever retriever = new MediaMetadataRetriever();
            try {
                retriever.setDataSource(this, sourceUri);
                frame = retriever.getScaledFrameAtTime(sourceTimeMs * 1000L,
                        MediaMetadataRetriever.OPTION_CLOSEST, 640, 640);
            } catch (Exception ignored) {
            } finally {
                try { retriever.release(); } catch (Exception ignored) { }
            }
            Bitmap result = frame;
            mainHandler.post(() -> {
                if (requestId != previewFrameRequestId || result == null || result.isRecycled()) {
                    if (result != null && !result.isRecycled()) result.recycle();
                    return;
                }
                if (thumbnail != null && !thumbnail.isRecycled()) thumbnail.recycle();
                thumbnail = result;
                if (editorPreviewView != null) editorPreviewView.setImageBitmap(thumbnail);
            });
        });
    }

    private void resumeLastVideo() {
        if (pendingRestoredVideoUri == null || loadingVideo) return;
        videoUri = pendingRestoredVideoUri;
        pendingRestoredVideoUri = null;
        videoName = "";
        videoDurationMs = 0L;
        videoDisplayWidth = 0;
        videoDisplayHeight = 0;
        loadingVideo = true;
        renderPage();
        loadVideoInfo(videoUri, true);
    }

    private void renderHome() {
        if (videoUri == null) {
            TextView title = text("Редактор", 25, PRIMARY, true);
            content.addView(title, margin(0, 0, 0, 14));
            if (pendingRestoredVideoUri != null) {
                TextView resume = button("Продолжить прошлую сессию", false);
                resume.setOnClickListener(v -> resumeLastVideo());
                content.addView(resume, margin(0, 0, 0, 8));
            }
            TextView choose = button(pendingRestoredVideoUri == null
                    ? "＋  Выбрать видео" : "＋  Выбрать другое видео", true);
            choose.setOnClickListener(v -> openVideoPicker(REQUEST_PICK_VIDEO));
            content.addView(choose, new LinearLayout.LayoutParams(-1, dp(54)));
            if (loadingVideo) {
                TextView loading = text("Открываем видео…", 11, SECONDARY, false);
                content.addView(loading, margin(0, 12, 0, 0));
            }
            return;
        }
        if (loadingVideo && videoDurationMs <= 0L) {
            TextView loading = text("Открываем видео…", 13, SECONDARY, false);
            content.addView(loading, margin(0, 10, 0, 0));
            return;
        }

        LinearLayout sourceRow = horizontal();
        sourceRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView file = text(videoName.isEmpty() ? "Видео" : videoName, 13, PRIMARY, true);
        file.setSingleLine(true);
        file.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        sourceRow.addView(file, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView replace = button("Заменить", false);
        replace.setOnClickListener(v -> openVideoPicker(REQUEST_PICK_VIDEO));
        sourceRow.addView(replace, new LinearLayout.LayoutParams(dp(92), dp(38)));
        content.addView(sourceRow, margin(0, 0, 0, 9));

        FrameLayout preview = new FrameLayout(this);
        preview.setBackground(shape(Color.BLACK, 16, OUTLINE, 1));
        preview.setClipToOutline(true);
        editorPreviewView = new ImageView(this);
        editorPreviewView.setImageBitmap(thumbnail);
        editorPreviewView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        float ratio = selectedAspectRatio();
        int availableWidth = Math.max(dp(160), getResources().getDisplayMetrics().widthPixels - dp(40));
        int previewHeight = Math.min(dp(360), Math.max(dp(140), Math.round(availableWidth / ratio)));
        int previewWidth = Math.min(availableWidth, Math.round(previewHeight * ratio));
        FrameLayout.LayoutParams imageParams = new FrameLayout.LayoutParams(previewWidth, previewHeight, Gravity.CENTER);
        preview.addView(editorPreviewView, imageParams);
        editorTimeView = text(formatPreciseTime(playheadMs), 10, PRIMARY, true);
        editorTimeView.setPadding(dp(8), dp(5), dp(8), dp(5));
        editorTimeView.setBackground(shape(0xCC080B10, 8, 0xCC080B10, 0));
        FrameLayout.LayoutParams frameTimeParams = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.LEFT);
        frameTimeParams.setMargins(dp(8), 0, 0, dp(8));
        preview.addView(editorTimeView, frameTimeParams);
        TextView previousFrame = toolButton("‹", () -> stepPlayhead(-1));
        previousFrame.setContentDescription("Предыдущий кадр");
        TextView nextFrame = toolButton("›", () -> stepPlayhead(1));
        nextFrame.setContentDescription("Следующий кадр");
        FrameLayout.LayoutParams previousFrameParams = new FrameLayout.LayoutParams(dp(34), dp(30), Gravity.BOTTOM | Gravity.RIGHT);
        previousFrameParams.setMargins(0, 0, dp(48), dp(8));
        FrameLayout.LayoutParams nextFrameParams = new FrameLayout.LayoutParams(dp(34), dp(30), Gravity.BOTTOM | Gravity.RIGHT);
        nextFrameParams.setMargins(0, 0, dp(8), dp(8));
        previousFrame.setAlpha(videoDurationMs > 0 ? 1f : 0.5f);
        nextFrame.setAlpha(videoDurationMs > 0 ? 1f : 0.5f);
        previousFrame.setEnabled(videoDurationMs > 0);
        nextFrame.setEnabled(videoDurationMs > 0);
        preview.addView(previousFrame, previousFrameParams);
        preview.addView(nextFrame, nextFrameParams);
        content.addView(preview, new LinearLayout.LayoutParams(-1, previewHeight));

        LinearLayout aspectRow = horizontal();
        aspectRow.setPadding(0, dp(9), 0, dp(9));
        aspectRow.addView(aspectOption(VideoExporter.ASPECT_9_16, "9:16"), new LinearLayout.LayoutParams(0, dp(38), 1f));
        addSpaceHorizontal(aspectRow, 6);
        aspectRow.addView(aspectOption(VideoExporter.ASPECT_16_9, "16:9"), new LinearLayout.LayoutParams(0, dp(38), 1f));
        addSpaceHorizontal(aspectRow, 6);
        aspectRow.addView(aspectOption(VideoExporter.ASPECT_SOURCE, "Исходный"), new LinearLayout.LayoutParams(0, dp(38), 1f));
        content.addView(aspectRow);

        LinearLayout presetRow = horizontal();
        presetRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView presetLabel = text("Длина", 11, SECONDARY, true);
        presetRow.addView(presetLabel, new LinearLayout.LayoutParams(0, -2, 1f));
        presetRow.addView(presetLengthButton(30), new LinearLayout.LayoutParams(dp(68), dp(34)));
        addSpaceHorizontal(presetRow, 6);
        presetRow.addView(presetLengthButton(60), new LinearLayout.LayoutParams(dp(68), dp(34)));
        content.addView(presetRow, margin(0, 0, 0, 7));

        LinearLayout segmentInfo = horizontal();
        segmentInfo.setGravity(Gravity.CENTER_VERTICAL);
        editorSegmentView = text("", 11, PRIMARY, true);
        segmentInfo.addView(editorSegmentView, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView totalDuration = text(formatDuration(editedDurationMs()), 10, ACCENT, true);
        segmentInfo.addView(totalDuration);
        addSpaceHorizontal(segmentInfo, 6);
        TextView moveEarlier = toolButton("←", () -> moveSelectedSegment(-1));
        moveEarlier.setContentDescription("Переместить фрагмент раньше");
        segmentInfo.addView(moveEarlier, new LinearLayout.LayoutParams(dp(32), dp(30)));
        addSpaceHorizontal(segmentInfo, 4);
        TextView moveLater = toolButton("→", () -> moveSelectedSegment(1));
        moveLater.setContentDescription("Переместить фрагмент позже");
        segmentInfo.addView(moveLater, new LinearLayout.LayoutParams(dp(32), dp(30)));
        content.addView(segmentInfo, margin(0, 2, 0, 8));
        updateEditorSegmentLabel();

        LinearLayout tools = horizontal();
        tools.addView(toolButton("Разрезать", this::splitSelectedSegment), new LinearLayout.LayoutParams(0, dp(40), 1.2f));
        addSpaceHorizontal(tools, 5);
        TextView trimStart = toolButton("Начало", () -> trimSelectedToPlayhead(true));
        trimStart.setContentDescription("Обрезать начало по указателю");
        tools.addView(trimStart, new LinearLayout.LayoutParams(0, dp(40), 1f));
        addSpaceHorizontal(tools, 5);
        TextView trimEnd = toolButton("Конец", () -> trimSelectedToPlayhead(false));
        trimEnd.setContentDescription("Обрезать конец по указателю");
        tools.addView(trimEnd, new LinearLayout.LayoutParams(0, dp(40), 1f));
        addSpaceHorizontal(tools, 5);
        tools.addView(toolButton("Удалить", this::deleteSelectedSegment), new LinearLayout.LayoutParams(0, dp(40), 1f));
        content.addView(tools, margin(0, 0, 0, 8));

        LinearLayout actions = horizontal();
        TextView autoPick = button(analyzing ? "Ищем…" : "Автоподбор", false);
        autoPick.setEnabled(!analyzing && !exporting && !loadingVideo);
        autoPick.setOnClickListener(v -> beginAnalysis());
        actions.addView(autoPick, new LinearLayout.LayoutParams(0, dp(42), 1f));
        addSpaceHorizontal(actions, 7);
        TextView chroma = button("Оверлей", false);
        chroma.setOnClickListener(v -> selectTab(1));
        actions.addView(chroma, new LinearLayout.LayoutParams(0, dp(42), 1f));
        content.addView(actions, margin(0, 0, 0, 8));

        TextView exportButton = button(exporting ? "Рендер…" : "Экспорт  ·  720p  ·  30 fps", true);
        exportButton.setEnabled(!exporting && !analyzing && !editSegments.isEmpty());
        exportButton.setAlpha(exportButton.isEnabled() ? 1f : 0.5f);
        exportButton.setOnClickListener(v -> requestVideoExport());
        content.addView(exportButton, new LinearLayout.LayoutParams(-1, dp(48)));

        if (analyzing || exporting || !jobMessage.isEmpty()) {
            jobStatusView = text(jobMessage.isEmpty() ? "Обработка…" : jobMessage, 10, SECONDARY, false);
            jobStatusView.setMaxLines(1);
            content.addView(jobStatusView, margin(0, 8, 0, 4));
            jobProgressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            jobProgressBar.setMax(100);
            jobProgressBar.setProgress(jobProgress);
            jobProgressBar.setProgressTintList(android.content.res.ColorStateList.valueOf(ACCENT));
            jobProgressBar.setProgressBackgroundTintList(android.content.res.ColorStateList.valueOf(OUTLINE));
            content.addView(jobProgressBar, new LinearLayout.LayoutParams(-1, dp(3)));
        }
    }

    private TextView aspectOption(int aspectMode, String label) {
        boolean active = outputAspectMode == aspectMode;
        TextView option = text(label, 11, active ? BG : SECONDARY, true);
        option.setGravity(Gravity.CENTER);
        option.setBackground(shape(active ? ACCENT : PANEL_ALT, 12, active ? ACCENT : OUTLINE, 1));
        option.setOnClickListener(v -> {
            outputAspectMode = aspectMode;
            preferences.edit().putInt("output_aspect", aspectMode).apply();
            renderPage();
        });
        return option;
    }

    private TextView presetLengthButton(int seconds) {
        boolean active = clipLengthSeconds == seconds;
        TextView option = text(seconds + "с", 11, active ? BG : PRIMARY, true);
        option.setGravity(Gravity.CENTER);
        option.setBackground(shape(active ? ACCENT : PANEL_ALT, 11, active ? ACCENT : OUTLINE, 1));
        option.setOnClickListener(v -> setPresetLength(seconds));
        return option;
    }

    private TextView toolButton(String label, Runnable action) {
        TextView button = text(label, 11, PRIMARY, true);
        button.setGravity(Gravity.CENTER);
        button.setBackground(shape(PANEL, 11, OUTLINE, 1));
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private float selectedAspectRatio() {
        if (outputAspectMode == VideoExporter.ASPECT_9_16) return 9f / 16f;
        if (outputAspectMode == VideoExporter.ASPECT_16_9) return 16f / 9f;
        if (videoDisplayWidth > 0 && videoDisplayHeight > 0) return videoDisplayWidth / (float) videoDisplayHeight;
        return 16f / 9f;
    }

    private void setPresetLength(int seconds) {
        if (exporting || analyzing || videoDurationMs <= 0) return;
        if (editSegments.size() > 1) {
            toast("Сначала завершите монтаж разрезанных фрагментов.");
            return;
        }
        clipLengthSeconds = seconds;
        preferences.edit().putInt("clip_length", seconds).apply();
        long requested = seconds * 1000L;
        long segmentStart = editSegments.isEmpty() ? Math.max(0L, playheadMs - requested / 2L) : editSegments.get(0).startMs;
        segmentStart = Math.max(0L, Math.min(Math.max(0L, videoDurationMs - requested), segmentStart));
        long segmentEnd = Math.min(videoDurationMs, segmentStart + requested);
        editSegments.clear();
        editSegments.add(new EditSegment(segmentStart, segmentEnd));
        selectedSegmentIndex = 0;
        updatePlayhead(segmentStart, true);
        renderPage();
    }

    private void trimSelectedToPlayhead(boolean trimStart) {
        if (exporting || analyzing || selectedSegmentIndex < 0 || selectedSegmentIndex >= editSegments.size()) return;
        EditSegment segment = editSegments.get(selectedSegmentIndex);
        if (trimStart) {
            if (playheadMs <= segment.startMs + 250L || playheadMs >= segment.endMs - 250L) {
                toast("Поставьте указатель внутри фрагмента.");
                return;
            }
            applyTimelineTrim(selectedSegmentIndex, playheadMs, segment.endMs);
        } else {
            if (playheadMs <= segment.startMs + 250L || playheadMs >= segment.endMs - 250L) {
                toast("Поставьте указатель внутри фрагмента.");
                return;
            }
            applyTimelineTrim(selectedSegmentIndex, segment.startMs, playheadMs);
        }
        renderPage();
    }

    private void splitSelectedSegment() {
        if (exporting || analyzing || selectedSegmentIndex < 0 || selectedSegmentIndex >= editSegments.size()) return;
        EditSegment segment = editSegments.get(selectedSegmentIndex);
        if (playheadMs <= segment.startMs + 250L || playheadMs >= segment.endMs - 250L) {
            toast("Поставьте красный указатель внутри фрагмента.");
            return;
        }
        EditSegment left = new EditSegment(segment.startMs, playheadMs);
        EditSegment right = new EditSegment(playheadMs, segment.endMs);
        editSegments.set(selectedSegmentIndex, left);
        editSegments.add(selectedSegmentIndex + 1, right);
        selectedSegmentIndex++;
        updateEditorSegmentLabel();
        if (timelineStripView != null) timelineStripView.updateSegments(editSegments, selectedSegmentIndex);
        renderPage();
    }

    private void deleteSelectedSegment() {
        if (exporting || analyzing) return;
        if (editSegments.size() <= 1) {
            toast("Нельзя удалить последний фрагмент.");
            return;
        }
        editSegments.remove(selectedSegmentIndex);
        selectedSegmentIndex = Math.max(0, Math.min(selectedSegmentIndex, editSegments.size() - 1));
        EditSegment selected = editSegments.get(selectedSegmentIndex);
        updatePlayhead(selected.startMs, true);
        updateEditorSegmentLabel();
        if (timelineStripView != null) timelineStripView.updateSegments(editSegments, selectedSegmentIndex);
        renderPage();
    }

    private void moveSelectedSegment(int direction) {
        int target = selectedSegmentIndex + direction;
        if (exporting || analyzing || target < 0 || target >= editSegments.size()) return;
        EditSegment selected = editSegments.remove(selectedSegmentIndex);
        editSegments.add(target, selected);
        selectedSegmentIndex = target;
        updateEditorSegmentLabel();
        if (timelineStripView != null) timelineStripView.updateSegments(editSegments, selectedSegmentIndex);
        renderPage();
    }

    private void showAutoPick(List<Highlight> suggestions) {
        if (suggestions == null || suggestions.isEmpty()) return;
        String[] labels = new String[suggestions.size()];
        for (int i = 0; i < suggestions.size(); i++) {
            Highlight highlight = suggestions.get(i);
            labels[i] = formatTime(highlight.startMs) + "–" + formatTime(highlight.endMs) + " · " + highlight.score + "%";
        }
        new AlertDialog.Builder(this).setTitle("Выбрать фрагмент")
                .setItems(labels, (dialog, which) -> {
                    Highlight chosen = suggestions.get(which);
                    editSegments.clear();
                    editSegments.add(new EditSegment(chosen.startMs, chosen.endMs));
                    selectedSegmentIndex = 0;
                    clipLengthSeconds = chosen.endMs - chosen.startMs > 30_000L ? 60 : 30;
                    preferences.edit().putInt("clip_length", clipLengthSeconds).apply();
                    playheadMs = chosen.startMs;
                    renderPage();
                    requestPreviewFrame(playheadMs);
                })
                .setPositiveButton("Все в папку", (dialog, which) -> requestBatchExport())
                .setNegativeButton("Отмена", null).show();
    }

    private void renderChroma() {
        LinearLayout previewCard = card(PANEL, OUTLINE, 1, 18);
        content.addView(previewCard, margin(0, 0, 0, 10));
        FrameLayout previewFrame = new FrameLayout(this);
        chromaPreviewFrame = previewFrame;
        previewFrame.setBackground(shape(PANEL_ALT, 14, OUTLINE, 1));
        previewFrame.setClipToOutline(true);
        if (thumbnail != null && !thumbnail.isRecycled()) {
            ImageView videoBackground = new ImageView(this);
            videoBackground.setImageBitmap(thumbnail);
            videoBackground.setScaleType(ImageView.ScaleType.CENTER_CROP);
            previewFrame.addView(videoBackground, new FrameLayout.LayoutParams(-1, -1));
        }
        chromaPreviewView = new ImageView(this);
        chromaPreviewView.setScaleType(ImageView.ScaleType.FIT_XY);
        chromaPreviewView.setClickable(true);
        FrameLayout.LayoutParams overlayParams = new FrameLayout.LayoutParams(dp(150), dp(265), Gravity.CENTER);
        previewFrame.addView(chromaPreviewView, overlayParams);
        chromaPreviewView.setOnTouchListener((view, event) -> moveBannerInPreview(view, event));
        int availablePreviewWidth = Math.max(dp(150), getResources().getDisplayMetrics().widthPixels - dp(72));
        float previewAspect = selectedAspectRatio();
        int previewHeight = Math.min(dp(300), Math.max(dp(140), Math.round(availablePreviewWidth / previewAspect)));
        int previewWidth = Math.min(availablePreviewWidth, Math.round(previewHeight * previewAspect));
        LinearLayout.LayoutParams previewFrameParams = new LinearLayout.LayoutParams(previewWidth, previewHeight);
        previewFrameParams.gravity = Gravity.CENTER_HORIZONTAL;
        previewCard.addView(previewFrame, previewFrameParams);
        LinearLayout previewActions = horizontal();
        previewActions.setGravity(Gravity.CENTER_VERTICAL);
        TextView dragHint = text("Перетащите баннер", 10, SECONDARY, false);
        previewActions.addView(dragHint, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView pickBanner = button(customBannerUri == null ? "Баннер" : "Заменить", false);
        pickBanner.setOnClickListener(v -> openVideoPicker(REQUEST_PICK_BANNER));
        previewActions.addView(pickBanner, new LinearLayout.LayoutParams(dp(82), dp(34)));
        addSpaceHorizontal(previewActions, 5);
        TextView centerBanner = button("Центр", false);
        centerBanner.setOnClickListener(v -> {
            chromaSettings.overlayX = 0.5f;
            chromaSettings.overlayY = 0.5f;
            chromaSettings.save(preferences);
            updatePreviewOverlayPosition();
        });
        previewActions.addView(centerBanner, new LinearLayout.LayoutParams(dp(74), dp(34)));
        previewCard.addView(previewActions, margin(0, 7, 0, 0));

        LinearLayout colorRow = horizontal();
        colorRow.setGravity(Gravity.CENTER_VERTICAL);
        View swatch = new View(this);
        swatch.setBackground(shape(chromaSettings.keyColor, 9, OUTLINE, 1));
        colorRow.addView(swatch, new LinearLayout.LayoutParams(dp(28), dp(28)));
        colorValueView = text(chromaSettings.colorHex(), 12, PRIMARY, true);
        colorValueView.setPadding(dp(9), 0, 0, 0);
        colorRow.addView(colorValueView, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView editColor = button("Цвет", false);
        editColor.setOnClickListener(v -> showColorDialog());
        colorRow.addView(editColor, new LinearLayout.LayoutParams(dp(72), dp(34)));
        content.addView(colorRow, margin(2, 0, 2, 8));

        LinearLayout controls = card(PANEL, OUTLINE, 1, 18);
        content.addView(controls, margin(0, 0, 0, 10));
        addSlider(controls, "Удаление фона", similarityProgress(), 0, 100, 0);
        addSpace(controls, 8);
        addSlider(controls, "Мягкость", softnessProgress(), 0, 100, 1);
        addSpace(controls, 8);
        addSlider(controls, "Размер", scaleProgress(), 0, 100, 2);
        addSpace(controls, 8);
        addSlider(controls, "Громкость", volumeProgress(), 0, 300, 3);

        LinearLayout actions = horizontal();
        TextView exportSettings = button("Сохранить профиль", false);
        exportSettings.setOnClickListener(v -> requestChromaExport());
        actions.addView(exportSettings, new LinearLayout.LayoutParams(0, dp(42), 1f));
        addSpaceHorizontal(actions, 7);
        TextView reset = button("Сброс", false);
        reset.setOnClickListener(v -> resetChromaSettings());
        actions.addView(reset, new LinearLayout.LayoutParams(dp(76), dp(42)));
        content.addView(actions, margin(0, 0, 0, 12));
        refreshChromaPreview();
    }

    private void addSlider(LinearLayout parent, String title, int progress, int min, int max,
                           int controlIndex) {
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
        int frameWidth = chromaPreviewFrame.getWidth();
        int frameHeight = chromaPreviewFrame.getHeight();
        if (frameWidth <= 0 || frameHeight <= 0) {
            chromaPreviewFrame.post(this::updatePreviewOverlayPosition);
            return;
        }
        float panelWidth = Math.min(frameWidth, frameHeight * 1.40f)
                * ChromakeySettings.clamp(chromaSettings.overlayScale, 0.45f, 1f);
        float bannerAspect = rawBannerPreview != null && !rawBannerPreview.isRecycled()
                ? rawBannerPreview.getWidth() / (float) Math.max(1, rawBannerPreview.getHeight())
                : 0.5625f;
        params.width = Math.max(1, Math.round(panelWidth / 0.88f));
        params.height = Math.max(1, Math.round(params.width / Math.max(0.1f, bannerAspect)));
        params.gravity = Gravity.TOP | Gravity.LEFT;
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
                    jobMessage = "Найдено: " + result.highlights.size();
                    highlights = result.highlights;
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    renderPage();
                    showAutoPick(new ArrayList<>(result.highlights));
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
        if (videoUri == null || editSegments.isEmpty() || exporting || analyzing) return;
        pendingExportSegments = new ArrayList<>();
        for (EditSegment segment : editSegments) pendingExportSegments.add(segment.copy());
        pendingExportAspect = outputAspectMode;
        pendingExportSettings = copySettings(chromaSettings);
        int seconds = Math.max(1, (int) Math.ceil(editedDurationMs() / 1000.0));
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("video/mp4");
        intent.putExtra(Intent.EXTRA_TITLE, String.format(Locale.US, "montage_%ds.mp4", seconds));
        try { startActivityForResult(intent, REQUEST_EXPORT_VIDEO); }
        catch (Exception exception) { toast("Не удалось открыть выбор места сохранения."); }
    }

    private void requestBatchExport() {
        if (highlights.isEmpty() || exporting || analyzing) return;
        pendingExportLength = clipLengthSeconds;
        pendingExportAspect = outputAspectMode;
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
        startRenderService(VideoRenderService.batchIntent(this, source, banner, treeUri, batch, length, pendingExportAspect, settings),
                "Пакетный экспорт запускается…");
    }

    private void beginExport(Uri outputUri) {
        if (videoUri == null || pendingExportSegments.isEmpty() || exporting || analyzing) return;
        Uri source = videoUri;
        Uri banner = customBannerUri;
        List<EditSegment> segments = new ArrayList<>();
        for (EditSegment segment : pendingExportSegments) segments.add(segment.copy());
        int aspect = pendingExportAspect;
        ChromakeySettings settings = pendingExportSettings == null ? copySettings(chromaSettings) : pendingExportSettings;
        startRenderService(VideoRenderService.singleIntent(this, source, banner, outputUri,
                segments, aspect, settings), "Экспорт запускается…");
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
                pendingRestoredVideoUri = null;
                preferences.edit().putString("video_uri", uri.toString()).apply();
                highlights.clear();
                loadingVideo = true;
                videoDurationMs = 0;
                videoDisplayWidth = 0;
                videoDisplayHeight = 0;
                editSegments.clear();
                selectedSegmentIndex = 0;
                playheadMs = 0;
                previewFrameStepMs = PREVIEW_FRAME_STEP_MS;
                previewFrameRequestId++;
                mainHandler.removeCallbacks(previewFrameTask);
                if (thumbnail != null && !thumbnail.isRecycled()) thumbnail.recycle();
                thumbnail = null;
                recycleTimelineFrames(timelineFrames);
                timelineFrames = new Bitmap[0];
                videoName = "";
                renderPage();
                loadVideoInfo(uri, true);
            } else {
                customBannerUri = uri;
                preferences.edit().putString("banner_uri", uri.toString()).apply();
                renderPage();
                loadCurrentBannerPreview();
                toast("Баннер выбран. Настройки доступны во вкладке «Оверлей».");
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

    private void loadVideoInfo(Uri uri, boolean showToast) {
        loadingVideo = true;
        final String knownName = videoName;
        worker.execute(() -> {
            MediaMetadataRetriever retriever = new MediaMetadataRetriever();
            Bitmap frame = null;
            List<Bitmap> strip = new ArrayList<>();
            long duration = 0;
            long frameStepMs = PREVIEW_FRAME_STEP_MS;
            int displayWidth = 0;
            int displayHeight = 0;
            String error = null;
            try {
                retriever.setDataSource(this, uri);
                duration = parseLong(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION), 0);
                float captureFrameRate = parseFloat(
                        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE), 0f);
                if (captureFrameRate >= 1f && captureFrameRate <= 240f) {
                    frameStepMs = Math.max(1L, Math.round(1000f / captureFrameRate));
                }
                int width = (int) parseLong(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH), 0);
                int height = (int) parseLong(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT), 0);
                int rotation = (int) parseLong(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION), 0);
                if ((rotation == 90 || rotation == 270) && width > 0 && height > 0) {
                    int swap = width; width = height; height = swap;
                }
                displayWidth = width;
                displayHeight = height;
                float aspect = width > 0 && height > 0 ? width / (float) height : 16f / 9f;
                int thumbWidth = aspect >= 1f ? 640 : Math.max(1, Math.round(640 * aspect));
                int thumbHeight = aspect >= 1f ? Math.max(1, Math.round(640 / aspect)) : 640;
                frame = retriever.getScaledFrameAtTime(0L,
                        MediaMetadataRetriever.OPTION_CLOSEST, thumbWidth, thumbHeight);
                if (frame == null) {
                    long retryTimeUs = duration > 1L ? Math.min(500L, duration - 1L) * 1000L : 0L;
                    float retryScale = Math.min(1f, 320f / Math.max(thumbWidth, thumbHeight));
                    int retryWidth = Math.max(1, Math.round(thumbWidth * retryScale));
                    int retryHeight = Math.max(1, Math.round(thumbHeight * retryScale));
                    frame = retriever.getScaledFrameAtTime(retryTimeUs,
                            MediaMetadataRetriever.OPTION_CLOSEST, retryWidth, retryHeight);
                }
                if (frame == null) throw new IOException("Не удалось создать миниатюру видео.");

                int stripWidth = aspect >= 1f ? 128 : Math.max(1, Math.round(128 * aspect));
                int stripHeight = aspect >= 1f ? Math.max(1, Math.round(128 / aspect)) : 128;
                int stripCount = 4;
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
            String resolvedName = knownName;
            if (error == null && (resolvedName == null || resolvedName.isEmpty())) resolvedName = displayName(uri);
            final String resultVideoName = resolvedName == null ? "Видео" : resolvedName;
            Bitmap resultFrame = frame;
            Bitmap[] resultStrip = strip.toArray(new Bitmap[0]);
            long resultDuration = duration;
            long resultFrameStepMs = frameStepMs;
            int resultWidth = displayWidth;
            int resultHeight = displayHeight;
            String resultError = error;
            mainHandler.post(() -> {
                if (isFinishing() || isDestroyed() || videoUri == null || !videoUri.equals(uri)) {
                    if (resultFrame != null && !resultFrame.isRecycled()) resultFrame.recycle();
                    recycleTimelineFrames(resultStrip);
                    return;
                }
                loadingVideo = false;
                if (resultError != null || resultDuration <= 0 || resultFrame == null) {
                    if (resultFrame != null && !resultFrame.isRecycled()) resultFrame.recycle();
                    recycleTimelineFrames(resultStrip);
                    videoUri = null;
                    pendingRestoredVideoUri = null;
                    videoName = "";
                    videoDurationMs = 0L;
                    videoDisplayWidth = 0;
                    videoDisplayHeight = 0;
                    editSegments.clear();
                    selectedSegmentIndex = 0;
                    preferences.edit().remove("video_uri").apply();
                    renderPage();
                    if (showToast) toast(resultError == null
                            ? "Не удалось открыть видеофайл." : resultError);
                    return;
                }
                videoDurationMs = resultDuration;
                previewFrameStepMs = resultFrameStepMs;
                videoDisplayWidth = resultWidth;
                videoDisplayHeight = resultHeight;
                playheadMs = 0L;
                editSegments.clear();
                editSegments.add(new EditSegment(0L, Math.min(resultDuration, clipLengthSeconds * 1000L)));
                selectedSegmentIndex = 0;
                if (thumbnail != null && !thumbnail.isRecycled()) thumbnail.recycle();
                thumbnail = resultFrame;
                recycleTimelineFrames(timelineFrames);
                timelineFrames = resultStrip;
                if (videoName.isEmpty()) videoName = resultVideoName;
                renderPage();
                if (showToast && resultDuration < clipLengthSeconds * 1000L) {
                    toast("Короткое видео: выбран весь ролик.");
                }
            });
        });
    }

    private void loadCurrentBannerPreview() {
        if (isFinishing() || isDestroyed()) return;
        final Uri selectedBanner = customBannerUri;
        final long requestId = ++bannerPreviewRequestId;
        bannerPreviewLoading = true;
        try {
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
                        if (preview == null) preview = retriever.getScaledFrameAtTime(0L,
                                MediaMetadataRetriever.OPTION_CLOSEST, 270, 480);
                    } finally {
                        retriever.release();
                    }
                } catch (Exception ignored) { }
                final Bitmap readyPreview = preview;
                final File readyDefaultFile = defaultFile;
                mainHandler.post(() -> {
                    if (requestId != bannerPreviewRequestId || isFinishing() || isDestroyed()
                            || (selectedBanner == null ? customBannerUri != null : !selectedBanner.equals(customBannerUri))) {
                        if (readyPreview != null && !readyPreview.isRecycled()) readyPreview.recycle();
                        return;
                    }
                    bannerPreviewLoading = false;
                    if (selectedBanner == null) bundledBanner = readyDefaultFile;
                    if (rawBannerPreview != null && !rawBannerPreview.isRecycled()) rawBannerPreview.recycle();
                    rawBannerPreview = readyPreview;
                    if (currentTab == 1) refreshChromaPreview();
                });
            });
        } catch (RuntimeException rejected) {
            if (requestId == bannerPreviewRequestId) bannerPreviewLoading = false;
        }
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
            if (cursor != null) {
                try { cursor.close(); } catch (Exception ignored) { }
            }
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

    private String formatPreciseTime(long millis) {
        long safeMillis = Math.max(0L, millis);
        return formatTime(safeMillis) + String.format(Locale.US, ".%03d", safeMillis % 1000L);
    }

    private static int readIntPreference(SharedPreferences preferences, String key, int fallback) {
        try { return preferences.getInt(key, fallback); }
        catch (ClassCastException ignored) { return fallback; }
    }

    private static boolean readBooleanPreference(SharedPreferences preferences, String key, boolean fallback) {
        try { return preferences.getBoolean(key, fallback); }
        catch (ClassCastException ignored) { return fallback; }
    }

    private static String readStringPreference(SharedPreferences preferences, String key, String fallback) {
        try { return preferences.getString(key, fallback); }
        catch (ClassCastException ignored) { return fallback; }
    }

    private static long parseLong(String value, long fallback) {
        try { return value == null ? fallback : Long.parseLong(value); }
        catch (NumberFormatException ignored) { return fallback; }
    }

    private static float parseFloat(String value, float fallback) {
        try { return value == null ? fallback : Float.parseFloat(value); }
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
