package com.narezkabot.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.view.Surface;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/** Renders an ordered edit to 720p-class AVC at 30 fps, keeping the source aspect when requested. */
final class VideoExporter {
    interface ProgressListener {
        void onProgress(int progress, String message);
    }

    static final int ASPECT_SOURCE = 0;
    static final int ASPECT_9_16 = 1;
    static final int ASPECT_16_9 = 2;
    private static final int OUTPUT_FPS = 30;
    private static final int MAX_LONG_EDGE = 1280;

    private static final class MuxState {
        final MediaMuxer muxer;
        final int audioTrack;
        int videoTrack = -1;
        boolean started;
        boolean videoEnded;

        MuxState(MediaMuxer muxer, int audioTrack) {
            this.muxer = muxer;
            this.audioTrack = audioTrack;
        }
    }

    private VideoExporter() { }

    static void export(Context context,
                       Uri sourceUri,
                       Uri customBannerUri,
                       File bundledBanner,
                       Uri outputUri,
                       List<EditSegment> segments,
                       int aspectMode,
                       ChromakeySettings settings,
                       ProgressListener listener) throws Exception {
        MediaMetadataRetriever source = new MediaMetadataRetriever();
        MediaMetadataRetriever banner = new MediaMetadataRetriever();
        MediaCodec encoder = null;
        Surface encoderSurface = null;
        GlFrameRenderer renderer = null;
        MediaMuxer muxer = null;
        ParcelFileDescriptor outputPfd = null;
        boolean muxerStarted = false;
        MuxState muxState = null;
        Bitmap probe = null;

        try {
            if (segments == null || segments.isEmpty()) throw new IllegalArgumentException("Добавьте фрагмент на таймлайн.");
            source.setDataSource(context, sourceUri);
            long sourceDurationUs = parseLong(source.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION), 0L) * 1000L;
            long totalDurationUs = validateAndMeasure(segments, sourceDurationUs);
            EditSegment firstSegment = segments.get(0);
            long firstSourceTimeUs = firstSegment.startMs * 1000L;

            int metadataWidth = (int) parseLong(source.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH), 1280);
            int metadataHeight = (int) parseLong(source.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT), 720);
            int rotation = (int) parseLong(source.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION), 0L);
            if (rotation != 90 && rotation != 180 && rotation != 270) rotation = 0;

            probe = source.getScaledFrameAtTime(firstSourceTimeUs, MediaMetadataRetriever.OPTION_CLOSEST, 640, 640);
            if (probe == null) probe = source.getScaledFrameAtTime(firstSourceTimeUs + 500_000L,
                    MediaMetadataRetriever.OPTION_CLOSEST, 640, 640);
            if (probe == null) throw new IllegalStateException("Не удалось декодировать исходное видео.");

            boolean rotateSourceFrames = false;
            if (rotation == 90 || rotation == 270) {
                boolean metadataExpectsPortrait = metadataWidth > metadataHeight;
                boolean probeIsPortrait = probe.getHeight() > probe.getWidth();
                rotateSourceFrames = metadataExpectsPortrait != probeIsPortrait;
            }
            boolean displayedPortrait = rotateSourceFrames
                    ? probe.getWidth() > probe.getHeight()
                    : probe.getHeight() > probe.getWidth();
            int sourceLongEdge = Math.max(metadataWidth, metadataHeight);
            int sourceShortEdge = Math.max(16, Math.min(metadataWidth, metadataHeight));
            int displayWidth = displayedPortrait ? sourceShortEdge : sourceLongEdge;
            int displayHeight = displayedPortrait ? sourceLongEdge : sourceShortEdge;
            probe.recycle();
            probe = null;

            // Fixed portrait/landscape modes use an exact 720p canvas. Decode enough of the
            // source crop to fill that canvas without discarding detail before the GL crop.
            float targetAspect = targetAspect(aspectMode, displayWidth, displayHeight);
            int[] outputSize = outputSize(displayWidth, displayHeight, aspectMode);
            int outputWidth = outputSize[0];
            int outputHeight = outputSize[1];
            float outputAspect = outputWidth / (float) outputHeight;

            float decodeScale;
            if (aspectMode == ASPECT_SOURCE) {
                decodeScale = Math.min(1f, MAX_LONG_EDGE / (float) Math.max(displayWidth, displayHeight));
            } else {
                int cropWidth = displayWidth;
                int cropHeight = displayHeight;
                float sourceAspect = displayWidth / (float) Math.max(1, displayHeight);
                if (sourceAspect > targetAspect) cropWidth = Math.max(1, Math.round(displayHeight * targetAspect));
                else cropHeight = Math.max(1, Math.round(displayWidth / targetAspect));
                float requiredWidthScale = outputWidth / (float) cropWidth;
                float requiredHeightScale = outputHeight / (float) cropHeight;
                decodeScale = Math.min(1f, Math.max(requiredWidthScale, requiredHeightScale));
            }
            int decodeWidth = even(Math.max(16, Math.round(displayWidth * decodeScale)));
            int decodeHeight = even(Math.max(16, Math.round(displayHeight * decodeScale)));
            int requestWidth = rotateSourceFrames ? decodeHeight : decodeWidth;
            int requestHeight = rotateSourceFrames ? decodeWidth : decodeHeight;

            long bannerDurationUs;
            int bannerWidth;
            int bannerHeight;
            if (customBannerUri != null) {
                banner.setDataSource(context, customBannerUri);
            } else {
                if (bundledBanner == null || !bundledBanner.exists()) throw new IOException("Встроенный баннер RUSTER.gg не найден.");
                banner.setDataSource(bundledBanner.getAbsolutePath());
            }
            bannerDurationUs = parseLong(banner.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION), 5_000L) * 1000L;
            int rawBannerWidth = (int) parseLong(banner.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH), 1080);
            int rawBannerHeight = (int) parseLong(banner.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT), 1920);
            float bannerScale = Math.min(1f, 960f / (float) Math.max(rawBannerWidth, rawBannerHeight));
            bannerWidth = even(Math.max(16, Math.round(rawBannerWidth * bannerScale)));
            bannerHeight = even(Math.max(16, Math.round(rawBannerHeight * bannerScale)));
            if (bannerDurationUs <= 0) bannerDurationUs = 5_000_000L;

            long adDurationUs = Math.min(6_000_000L, Math.max(250_000L, bannerDurationUs));
            long[] adStartsUs = createAdWindows(totalDurationUs, adDurationUs);
            if (listener != null) listener.onProgress(2, "Подготовка звука…");
            AudioMixer.Result audioData = AudioMixer.mixAndEncode(context, sourceUri, customBannerUri, bundledBanner,
                    segments, adDurationUs, adStartsUs, settings.bannerVolume);

            outputPfd = context.getContentResolver().openFileDescriptor(outputUri, "rw");
            if (outputPfd == null) throw new IOException("Не удалось открыть выбранный файл для записи.");
            muxer = new MediaMuxer(outputPfd.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int audioTrackIndex = audioData == null ? -1 : muxer.addTrack(audioData.format);
            muxState = new MuxState(muxer, audioTrackIndex);

            MediaFormat videoFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outputWidth, outputHeight);
            videoFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            int bitrate = Math.max(2_400_000, Math.min(10_000_000, outputWidth * outputHeight * 8));
            videoFormat.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            videoFormat.setInteger(MediaFormat.KEY_FRAME_RATE, OUTPUT_FPS);
            videoFormat.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            encoder.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoderSurface = encoder.createInputSurface();
            encoder.start();
            renderer = new GlFrameRenderer(encoderSurface, outputWidth, outputHeight, bannerWidth, bannerHeight);

            int frameCount = (int) Math.max(1L, (totalDurationUs * OUTPUT_FPS + 999_999L) / 1_000_000L);
            long[] segmentOutputStarts = new long[segments.size()];
            long cumulativeUs = 0L;
            for (int i = 0; i < segments.size(); i++) {
                segmentOutputStarts[i] = cumulativeUs;
                cumulativeUs += segments.get(i).durationMs() * 1000L;
            }
            MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
            int currentSegmentIndex = 0;

            for (int frameIndex = 0; frameIndex < frameCount; frameIndex++) {
                long relativeTimeUs = frameIndex * 1_000_000L / OUTPUT_FPS;
                if (relativeTimeUs >= totalDurationUs) break;
                while (currentSegmentIndex < segments.size() - 1
                        && relativeTimeUs >= segmentOutputStarts[currentSegmentIndex] + segments.get(currentSegmentIndex).durationMs() * 1000L) {
                    currentSegmentIndex++;
                }
                EditSegment edit = segments.get(currentSegmentIndex);
                long localTimeUs = relativeTimeUs - segmentOutputStarts[currentSegmentIndex];
                long sourceTimeUs = Math.min(edit.startMs * 1000L + localTimeUs,
                        Math.max(edit.startMs * 1000L, edit.endMs * 1000L - 1L));
                Bitmap sourceFrame = source.getScaledFrameAtTime(sourceTimeUs,
                        MediaMetadataRetriever.OPTION_CLOSEST, requestWidth, requestHeight);
                if (sourceFrame == null) sourceFrame = source.getFrameAtTime(sourceTimeUs, MediaMetadataRetriever.OPTION_CLOSEST);
                if (sourceFrame == null) throw new IllegalStateException("Не удалось прочитать кадр на отметке " + (relativeTimeUs / 1_000_000f) + " с.");

                if (rotateSourceFrames) sourceFrame = rotate(sourceFrame, rotation);
                Bitmap bannerFrame = null;
                long localBannerTimeUs = -1L;
                for (long adStartUs : adStartsUs) {
                    if (relativeTimeUs >= adStartUs && relativeTimeUs < adStartUs + adDurationUs) {
                        localBannerTimeUs = relativeTimeUs - adStartUs;
                        break;
                    }
                }
                if (localBannerTimeUs >= 0L) {
                    long bannerTimeUs = Math.min(localBannerTimeUs, Math.max(0L, bannerDurationUs - 1L));
                    bannerFrame = banner.getScaledFrameAtTime(bannerTimeUs,
                            MediaMetadataRetriever.OPTION_CLOSEST, bannerWidth, bannerHeight);
                }

                try {
                    renderer.render(sourceFrame, bannerFrame, relativeTimeUs * 1000L, settings, outputAspect);
                } finally {
                    sourceFrame.recycle();
                    if (bannerFrame != null) bannerFrame.recycle();
                }
                drainEncoder(encoder, muxState, bufferInfo, false);
                muxerStarted = muxState.started;

                if (listener != null && (frameIndex % 15 == 0 || frameIndex == frameCount - 1)) {
                    int progress = 5 + (int) (88f * (frameIndex + 1) / frameCount);
                    listener.onProgress(progress, "Кадр " + (frameIndex + 1) + " / " + frameCount);
                }
            }

            encoder.signalEndOfInputStream();
            long drainDeadline = System.currentTimeMillis() + 60_000L;
            while (!muxState.videoEnded && System.currentTimeMillis() < drainDeadline) {
                drainEncoder(encoder, muxState, bufferInfo, true);
                muxerStarted = muxState.started;
            }
            if (!muxState.videoEnded) throw new IllegalStateException("Кодер не завершил видео вовремя.");
            if (!muxState.started) throw new IllegalStateException("Кодер не вернул формат видео.");

            if (audioData != null && muxState.audioTrack >= 0) {
                for (AudioMixer.EncodedSample sample : audioData.samples) {
                    ByteBuffer audioBuffer = ByteBuffer.wrap(sample.data);
                    MediaCodec.BufferInfo audioInfo = new MediaCodec.BufferInfo();
                    audioInfo.set(0, sample.data.length, sample.presentationTimeUs, 0);
                    muxer.writeSampleData(muxState.audioTrack, audioBuffer, audioInfo);
                }
            }

            muxer.stop();
            muxerStarted = false;
            if (listener != null) listener.onProgress(100, "Экспорт завершён");
        } finally {
            if (probe != null) probe.recycle();
            if (renderer != null) renderer.release();
            if (encoder != null) {
                try { encoder.stop(); } catch (Exception ignored) { }
                try { encoder.release(); } catch (Exception ignored) { }
            }
            if (encoderSurface != null) encoderSurface.release();
            if (muxer != null) {
                if (muxerStarted) {
                    try { muxer.stop(); } catch (Exception ignored) { }
                }
                try { muxer.release(); } catch (Exception ignored) { }
            }
            if (outputPfd != null) {
                try { outputPfd.close(); } catch (IOException ignored) { }
            }
            try { source.release(); } catch (Exception ignored) { }
            try { banner.release(); } catch (Exception ignored) { }
        }
    }

    private static long validateAndMeasure(List<EditSegment> segments, long sourceDurationUs) {
        long totalUs = 0L;
        for (EditSegment segment : segments) {
            if (segment.startMs < 0L || segment.endMs <= segment.startMs) {
                throw new IllegalArgumentException("У одного из фрагментов неверные границы.");
            }
            long startUs = segment.startMs * 1000L;
            long endUs = segment.endMs * 1000L;
            if (endUs > sourceDurationUs + 100_000L) {
                throw new IllegalArgumentException("Фрагмент выходит за конец исходного видео.");
            }
            totalUs += endUs - startUs;
        }
        if (totalUs <= 0L || totalUs > 60_000_000L) {
            throw new IllegalArgumentException("Общая длительность монтажа должна быть от 1 мс до 60 секунд.");
        }
        return totalUs;
    }

    private static float targetAspect(int aspectMode, int sourceWidth, int sourceHeight) {
        if (aspectMode == ASPECT_9_16) return 9f / 16f;
        if (aspectMode == ASPECT_16_9) return 16f / 9f;
        return sourceWidth / (float) Math.max(1, sourceHeight);
    }

    private static int[] outputSize(int sourceWidth, int sourceHeight, int aspectMode) {
        if (aspectMode == ASPECT_9_16) return new int[]{720, 1280};
        if (aspectMode == ASPECT_16_9) return new int[]{1280, 720};
        float scale = Math.min(1f, MAX_LONG_EDGE / (float) Math.max(sourceWidth, sourceHeight));
        return new int[]{even(Math.max(16, Math.round(sourceWidth * scale))),
                even(Math.max(16, Math.round(sourceHeight * scale)))};
    }

    private static void drainEncoder(MediaCodec encoder, MuxState state, MediaCodec.BufferInfo info, boolean waitForOutput) throws Exception {
        while (!state.videoEnded) {
            int status = encoder.dequeueOutputBuffer(info, waitForOutput ? 10_000L : 0L);
            if (status == MediaCodec.INFO_TRY_AGAIN_LATER) return;
            if (status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (state.videoTrack >= 0) throw new IllegalStateException("Формат видеопотока сменился повторно.");
                state.videoTrack = state.muxer.addTrack(encoder.getOutputFormat());
                state.muxer.start();
                state.started = true;
                continue;
            }
            if (status == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) continue;
            if (status < 0) continue;

            ByteBuffer encoded = encoder.getOutputBuffer(status);
            if (encoded != null && info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                if (!state.started || state.videoTrack < 0) throw new IllegalStateException("Поток видео пришёл раньше формата кодера.");
                encoded.position(info.offset);
                encoded.limit(info.offset + info.size);
                state.muxer.writeSampleData(state.videoTrack, encoded, info);
            }
            boolean endOfStream = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            encoder.releaseOutputBuffer(status, false);
            if (endOfStream) {
                state.videoEnded = true;
                return;
            }
            if (waitForOutput) continue;
        }
    }

    private static long[] createAdWindows(long totalDurationUs, long adDurationUs) {
        int blocks = (int) ((totalDurationUs + 30_000_000L - 1L) / 30_000_000L);
        long[] starts = new long[blocks];
        for (int block = 0; block < blocks; block++) {
            long blockStart = block * 30_000_000L;
            long blockEnd = Math.min(totalDurationUs, blockStart + 30_000_000L);
            long duration = Math.min(adDurationUs, blockEnd - blockStart);
            starts[block] = blockStart + (blockEnd - blockStart - duration) / 2L;
        }
        return starts;
    }

    private static Bitmap rotate(Bitmap bitmap, int degrees) {
        Matrix matrix = new Matrix();
        matrix.postRotate(degrees);
        Bitmap rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.getWidth(), bitmap.getHeight(), matrix, true);
        if (rotated != bitmap) bitmap.recycle();
        return rotated;
    }

    private static int even(int value) {
        return value % 2 == 0 ? value : value - 1;
    }

    private static long parseLong(String value, long fallback) {
        try { return value == null ? fallback : Long.parseLong(value); }
        catch (NumberFormatException ignored) { return fallback; }
    }
}
