package com.narezkabot.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

/** Compact CapCut-style strip for moving the selected clip window on the source timeline. */
final class TimelineStripView extends View {
    interface OnStartChangedListener {
        void onStartChanged(long startMs);
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Rect sourceRect = new Rect();
    private final RectF targetRect = new RectF();
    private Bitmap[] frames = new Bitmap[0];
    private long durationMs;
    private long clipLengthMs = 30_000L;
    private long startMs;
    private OnStartChangedListener listener;
    private float touchStartX;
    private long touchStartMs;

    TimelineStripView(Context context) {
        super(context);
        setFocusable(true);
        setClickable(true);
    }

    void setTimeline(Bitmap[] frames, long durationMs, long clipLengthMs, long startMs,
                     OnStartChangedListener listener) {
        this.frames = frames == null ? new Bitmap[0] : frames;
        this.durationMs = Math.max(1L, durationMs);
        this.clipLengthMs = Math.max(1L, clipLengthMs);
        this.startMs = clampStart(startMs);
        this.listener = listener;
        invalidate();
    }

    void setStartMs(long startMs) {
        this.startMs = clampStart(startMs);
        invalidate();
    }

    private long clampStart(long value) {
        return Math.max(0L, Math.min(Math.max(0L, durationMs - clipLengthMs), value));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float width = getWidth();
        float height = getHeight();
        if (width <= 0 || height <= 0) return;
        float radius = Math.min(height * 0.18f, 9f * getResources().getDisplayMetrics().density);
        RectF full = new RectF(0, 0, width, height);
        paint.setColor(0xFF111923);
        paint.setStyle(Paint.Style.FILL);
        canvas.drawRoundRect(full, radius, radius, paint);

        if (frames.length > 0) {
            float tileWidth = width / frames.length;
            for (int i = 0; i < frames.length; i++) {
                Bitmap frame = frames[i];
                if (frame == null || frame.isRecycled()) continue;
                float left = i * tileWidth;
                sourceRect.set(0, 0, frame.getWidth(), frame.getHeight());
                targetRect.set(left, 0, i == frames.length - 1 ? width : left + tileWidth + 1f, height);
                drawCenterCrop(canvas, frame, sourceRect, targetRect);
            }
        } else {
            paint.setColor(0xFF263240);
            paint.setStrokeWidth(1f);
            paint.setStyle(Paint.Style.STROKE);
            for (int i = 1; i < 8; i++) {
                float x = width * i / 8f;
                canvas.drawLine(x, 5f, x, height - 5f, paint);
            }
            paint.setStyle(Paint.Style.FILL);
        }

        float left = position(startMs, width);
        float right = position(Math.min(durationMs, startMs + clipLengthMs), width);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0x99070B10);
        canvas.drawRect(0, 0, left, height, paint);
        canvas.drawRect(right, 0, width, height, paint);
        paint.setColor(0x1FD5FA5C);
        canvas.drawRect(left, 0, right, height, paint);

        // One red marker per 30-second block, centered within that block.
        long blockStart = 0L;
        while (blockStart < clipLengthMs) {
            long blockLength = Math.min(30_000L, clipLengthMs - blockStart);
            long markerMs = startMs + blockStart + blockLength / 2L;
            float x = position(markerMs, width);
            paint.setColor(0xFFFF775E);
            paint.setStrokeWidth(2f * getResources().getDisplayMetrics().density);
            canvas.drawLine(x, 0, x, height, paint);
            paint.setStyle(Paint.Style.FILL);
            canvas.drawCircle(x, height * 0.24f, 3.2f * getResources().getDisplayMetrics().density, paint);
            blockStart += 30_000L;
        }

        paint.setColor(0xFFD5FA5C);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(2f * getResources().getDisplayMetrics().density);
        canvas.drawRoundRect(new RectF(left, 1f, Math.max(left + 1f, right), height - 1f), radius, radius, paint);
        paint.setStyle(Paint.Style.FILL);
        float handleWidth = 5f * getResources().getDisplayMetrics().density;
        float handleHeight = height * 0.72f;
        canvas.drawRoundRect(new RectF(left - handleWidth / 2f, (height - handleHeight) / 2f,
                left + handleWidth / 2f, (height + handleHeight) / 2f), handleWidth, handleWidth, paint);
        canvas.drawRoundRect(new RectF(right - handleWidth / 2f, (height - handleHeight) / 2f,
                right + handleWidth / 2f, (height + handleHeight) / 2f), handleWidth, handleWidth, paint);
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
        paint.setAlpha(230);
        canvas.drawBitmap(bitmap, source, target, paint);
        paint.setAlpha(255);
    }

    private float position(long timeMs, float width) {
        return Math.max(0f, Math.min(width, width * timeMs / Math.max(1f, durationMs)));
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                touchStartX = event.getX();
                touchStartMs = startMs;
                getParent().requestDisallowInterceptTouchEvent(true);
                return true;
            case MotionEvent.ACTION_MOVE:
                if (getWidth() > 0 && listener != null) {
                    long deltaMs = Math.round((event.getX() - touchStartX) / getWidth() * durationMs);
                    long newStart = clampStart(touchStartMs + deltaMs);
                    if (newStart != startMs) {
                        startMs = newStart;
                        listener.onStartChanged(startMs);
                        invalidate();
                    }
                }
                return true;
            case MotionEvent.ACTION_UP:
                performClick();
                getParent().requestDisallowInterceptTouchEvent(false);
                return true;
            case MotionEvent.ACTION_CANCEL:
                getParent().requestDisallowInterceptTouchEvent(false);
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }

    @Override
    public boolean performClick() {
        super.performClick();
        return true;
    }
}
