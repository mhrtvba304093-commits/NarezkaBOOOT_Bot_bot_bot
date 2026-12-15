package com.narezkabot.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/** Thumbnail editor timeline with a movable playhead, split boundaries, and trim handles. */
final class TimelineStripView extends View {
    interface Listener {
        void onPlayheadChanged(long timeMs);
        void onSegmentSelected(int index);
        void onTrimChanged(int index, long startMs, long endMs);
    }

    private static final int MODE_NONE = 0;
    private static final int MODE_SCRUB = 1;
    private static final int MODE_TRIM_START = 2;
    private static final int MODE_TRIM_END = 3;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Rect sourceRect = new Rect();
    private final RectF targetRect = new RectF();
    private final RectF boundsRect = new RectF();
    private final RectF handleRect = new RectF();
    private final List<EditSegment> segments = new ArrayList<>();
    private Bitmap[] frames = new Bitmap[0];
    private long durationMs;
    private long playheadMs;
    private int selectedIndex;
    private Listener listener;
    private int touchMode = MODE_NONE;
    private int activeIndex = -1;
    private float downX;
    private long downStartMs;
    private long downEndMs;

    TimelineStripView(Context context) {
        super(context);
        setFocusable(true);
        setClickable(true);
        setContentDescription("Видеотаймлайн. Перетаскивайте красный указатель для выбора кадра, края фрагментов — для обрезки.");
    }

    void setTimeline(Bitmap[] frames, long durationMs, List<EditSegment> segments,
                     int selectedIndex, long playheadMs, Listener listener) {
        this.frames = frames == null ? new Bitmap[0] : frames;
        this.durationMs = Math.max(1L, durationMs);
        this.segments.clear();
        if (segments != null) {
            for (EditSegment segment : segments) this.segments.add(segment.copy());
        }
        this.selectedIndex = Math.max(0, Math.min(selectedIndex, this.segments.size() - 1));
        this.playheadMs = clampTime(playheadMs);
        this.listener = listener;
        invalidate();
    }

    void setPlayheadMs(long timeMs) {
        playheadMs = clampTime(timeMs);
        invalidate();
    }

    void updateSegments(List<EditSegment> updated, int selectedIndex) {
        segments.clear();
        if (updated != null) {
            for (EditSegment segment : updated) segments.add(segment.copy());
        }
        this.selectedIndex = Math.max(0, Math.min(selectedIndex, segments.size() - 1));
        invalidate();
    }

    private long clampTime(long timeMs) {
        return Math.max(0L, Math.min(durationMs, timeMs));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float width = getWidth();
        float height = getHeight();
        if (width <= 0f || height <= 0f) return;
        float density = getResources().getDisplayMetrics().density;
        float radius = Math.min(height * 0.18f, 8f * density);
        boundsRect.set(0f, 0f, width, height);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xFF111923);
        canvas.drawRoundRect(boundsRect, radius, radius, paint);

        if (frames.length > 0) {
            float tileWidth = width / frames.length;
            for (int i = 0; i < frames.length; i++) {
                Bitmap frame = frames[i];
                if (frame == null || frame.isRecycled()) continue;
                float left = i * tileWidth;
                sourceRect.set(0, 0, frame.getWidth(), frame.getHeight());
                targetRect.set(left, 0f, i == frames.length - 1 ? width : left + tileWidth + 1f, height);
                drawCenterCrop(canvas, frame, sourceRect, targetRect);
            }
        }

        for (int i = 0; i < segments.size(); i++) {
            EditSegment segment = segments.get(i);
            float left = xAt(segment.startMs, width);
            float right = xAt(segment.endMs, width);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(i == selectedIndex ? 0x552EFF88 : 0x4438BDF8);
            canvas.drawRect(left, 0f, right, height, paint);
            paint.setColor(i == selectedIndex ? 0xFFBDF56A : 0xFF61B7F5);
            paint.setStrokeWidth((i == selectedIndex ? 2.4f : 1.4f) * density);
            paint.setStyle(Paint.Style.STROKE);
            canvas.drawRect(left + 1f, 1f, Math.max(left + 2f, right - 1f), height - 1f, paint);
            paint.setStyle(Paint.Style.FILL);
            if (i == selectedIndex) {
                float handleW = 5f * density;
                float handleH = height * 0.78f;
                paint.setColor(0xFFD5FA5C);
                handleRect.set(left - handleW / 2f, (height - handleH) / 2f,
                        left + handleW / 2f, (height + handleH) / 2f);
                canvas.drawRoundRect(handleRect, handleW, handleW, paint);
                handleRect.set(right - handleW / 2f, (height - handleH) / 2f,
                        right + handleW / 2f, (height + handleH) / 2f);
                canvas.drawRoundRect(handleRect, handleW, handleW, paint);
            }
        }

        // Show edit cuts as small separators between adjacent source ranges.
        paint.setColor(0xFFE7EDF2);
        paint.setStrokeWidth(1f * density);
        for (EditSegment segment : segments) {
            float x = xAt(segment.startMs, width);
            canvas.drawLine(x, 0f, x, height, paint);
        }

        float playX = xAt(playheadMs, width);
        paint.setColor(0xFFFF5D68);
        paint.setStrokeWidth(2f * density);
        canvas.drawLine(playX, 0f, playX, height, paint);
        float headRadius = 5f * density;
        canvas.drawRoundRect(new RectF(playX - headRadius, 0f, playX + headRadius, headRadius * 1.8f),
                headRadius, headRadius, paint);
    }

    private void drawCenterCrop(Canvas canvas, Bitmap bitmap, Rect source, RectF target) {
        float sourceAspect = bitmap.getWidth() / (float) bitmap.getHeight();
        float targetAspect = target.width() / Math.max(1f, target.height());
        if (sourceAspect > targetAspect) {
            int cropWidth = Math.max(1, Math.round(bitmap.getHeight() * targetAspect));
            int start = (bitmap.getWidth() - cropWidth) / 2;
            source.set(start, 0, start + cropWidth, bitmap.getHeight());
        } else {
            int cropHeight = Math.max(1, Math.round(bitmap.getWidth() / targetAspect));
            int start = (bitmap.getHeight() - cropHeight) / 2;
            source.set(0, start, bitmap.getWidth(), start + cropHeight);
        }
        paint.setAlpha(232);
        canvas.drawBitmap(bitmap, source, target, paint);
        paint.setAlpha(255);
    }

    private float xAt(long timeMs, float width) {
        return Math.max(0f, Math.min(width, width * timeMs / Math.max(1f, durationMs)));
    }

    private long timeAt(float x) {
        return clampTime(Math.round(Math.max(0f, Math.min(getWidth(), x)) * durationMs / Math.max(1f, getWidth())));
    }

    private int segmentAt(long timeMs) {
        for (int i = 0; i < segments.size(); i++) {
            EditSegment segment = segments.get(i);
            if (timeMs >= segment.startMs && timeMs <= segment.endMs) return i;
        }
        return -1;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = event.getX();
                long downTime = timeAt(downX);
                activeIndex = selectedIndex;
                touchMode = MODE_SCRUB;
                if (activeIndex >= 0 && activeIndex < segments.size()) {
                    EditSegment selected = segments.get(activeIndex);
                    float startX = xAt(selected.startMs, getWidth());
                    float endX = xAt(selected.endMs, getWidth());
                    float radius = Math.max(20f * getResources().getDisplayMetrics().density, getHeight() * 0.45f);
                    if (Math.abs(downX - startX) <= radius) touchMode = MODE_TRIM_START;
                    else if (Math.abs(downX - endX) <= radius) touchMode = MODE_TRIM_END;
                }
                if (touchMode == MODE_SCRUB) {
                    int hit = segmentAt(downTime);
                    if (hit >= 0 && hit != selectedIndex) selectSegment(hit);
                    scrub(downTime);
                } else if (activeIndex >= 0 && activeIndex < segments.size()) {
                    EditSegment selected = segments.get(activeIndex);
                    downStartMs = selected.startMs;
                    downEndMs = selected.endMs;
                }
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                return true;
            case MotionEvent.ACTION_MOVE:
                if (getWidth() <= 0) return true;
                long movedTime = timeAt(event.getX());
                if (touchMode == MODE_TRIM_START && activeIndex >= 0 && activeIndex < segments.size()) {
                    EditSegment segment = segments.get(activeIndex);
                    long newStart = Math.max(0L, Math.min(downEndMs - 250L, downStartMs + movedTime - timeAt(downX)));
                    segment.startMs = newStart;
                    notifyTrim(segment);
                } else if (touchMode == MODE_TRIM_END && activeIndex >= 0 && activeIndex < segments.size()) {
                    EditSegment segment = segments.get(activeIndex);
                    long newEnd = Math.min(durationMs, Math.max(downStartMs + 250L, downEndMs + movedTime - timeAt(downX)));
                    segment.endMs = newEnd;
                    notifyTrim(segment);
                } else if (touchMode == MODE_SCRUB) {
                    int hit = segmentAt(movedTime);
                    if (hit >= 0 && hit != selectedIndex) selectSegment(hit);
                    scrub(movedTime);
                }
                return true;
            case MotionEvent.ACTION_UP:
                performClick();
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                touchMode = MODE_NONE;
                activeIndex = -1;
                return true;
            case MotionEvent.ACTION_CANCEL:
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                touchMode = MODE_NONE;
                activeIndex = -1;
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }

    private void scrub(long timeMs) {
        playheadMs = timeMs;
        if (listener != null) listener.onPlayheadChanged(playheadMs);
        invalidate();
    }

    private void selectSegment(int index) {
        selectedIndex = index;
        activeIndex = index;
        if (listener != null) listener.onSegmentSelected(index);
        invalidate();
    }

    private void notifyTrim(EditSegment segment) {
        if (listener != null) listener.onTrimChanged(activeIndex, segment.startMs, segment.endMs);
        invalidate();
    }

    @Override
    public boolean performClick() {
        super.performClick();
        return true;
    }
}
