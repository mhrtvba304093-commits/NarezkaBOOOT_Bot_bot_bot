package com.narezkabot.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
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

/**
 * Local MP4 exporter. Frames are sampled from the source, the bundled/custom banner is
 * chroma-keyed with OpenGL, and compatible AAC samples are copied from the source audio.
 */
final class VideoExporter {
    interface ProgressListener {
        void onProgress(int progress, String message);
    }

    private static final int OUTPUT_FPS = 20;
    private static final int MAX_OUTPUT_EDGE = 1280;
    private static final int MAX_BANNER_EDGE = 960;

    private static final class AudioSample {
        final byte[] data;
        final long presentationTimeUs;

        AudioSample(byte[] data, long presentationTimeUs) {
            this.data = data;
            this.presentationTimeUs = presentationTimeUs;
        }
    }

    private static final class AudioData {
        final MediaFormat format;
        final List<AudioSample> samples;

        AudioData(MediaFormat format, List<AudioSample> samples) {
            this.format = format;
            this.samples = samples;
        }
    }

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
                       Highlight highlight,
                       int clipLengthSeconds,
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
            source.setDataSource(context, sourceUri);
            long sourceDurationUs = parseLong(source.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION), 0L) * 1000L;
            long clipStartUs = Math.max(0L, highlight.startMs * 1000L);
            long clipDurationUs = clipLengthSeconds * 1_000_000L;
            if (clipStartUs + clipDurationUs > sourceDurationUs + 100_000L) {
                throw new IllegalArgumentException("Выбранный фрагмент выходит за конец исходного видео.");
            }

            int metadataWidth = (int) parseLong(source.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH), 1280);
            int metadataHeight = (int) parseLong(source.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT), 720);
            int rotation = (int) parseLong(source.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION), 0L);
            if (rotation != 90 && rotation != 180 && rotation != 270) rotation = 0;

            probe = source.getFrameAtTime(clipStartUs, MediaMetadataRetriever.OPTION_CLOSEST);
            if (probe == null) probe = source.getFrameAtTime(clipStartUs + 500_000L, MediaMetadataRetriever.OPTION_CLOSEST);
            if (probe == null) throw new IllegalStateException("Не удалось декодировать исходное видео.");

            boolean rotateSourceFrames = false;
            if (rotation == 90 || rotation == 270) {
                boolean metadataExpectsPortrait = metadataWidth > metadataHeight;
                boolean probeIsPortrait = probe.getHeight() > probe.getWidth();
                rotateSourceFrames = metadataExpectsPortrait != probeIsPortrait;
            }
            int displayWidth = rotateSourceFrames ? probe.getHeight() : probe.getWidth();
            int displayHeight = rotateSourceFrames ? probe.getWidth() : probe.getHeight();
            probe.recycle();
            probe = null;

            float downscale = Math.min(1f, MAX_OUTPUT_EDGE / (float) Math.max(displayWidth, displayHeight));
            int outputWidth = even(Math.max(16, Math.round(displayWidth * downscale)));
            int outputHeight = even(Math.max(16, Math.round(displayHeight * downscale)));
            int requestWidth = rotateSourceFrames ? outputHeight : outputWidth;
            int requestHeight = rotateSourceFrames ? outputWidth : outputHeight;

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
            float bannerScale = Math.min(1f, MAX_BANNER_EDGE / (float) Math.max(rawBannerWidth, rawBannerHeight));
            bannerWidth = even(Math.max(16, Math.round(rawBannerWidth * bannerScale)));
            bannerHeight = even(Math.max(16, Math.round(rawBannerHeight * bannerScale)));
            if (bannerDurationUs <= 0) bannerDurationUs = 5_000_000L;

            AudioData audioData = readAacAudio(context, sourceUri, clipStartUs, clipStartUs + clipDurationUs);
            outputPfd = context.getContentResolver().openFileDescriptor(outputUri, "rw");
            if (outputPfd == null) throw new IOException("Не удалось открыть выбранный файл для записи.");
            muxer = new MediaMuxer(outputPfd.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int audioTrackIndex = audioData == null ? -1 : muxer.addTrack(audioData.format);
            muxState = new MuxState(muxer, audioTrackIndex);

            MediaFormat videoFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outputWidth, outputHeight);
            videoFormat.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            videoFormat.setInteger(MediaFormat.KEY_BIT_RATE, Math.max(1_800_000, Math.min(8_000_000, outputWidth * outputHeight * 4)));
            videoFormat.setInteger(MediaFormat.KEY_FRAME_RATE, OUTPUT_FPS);
            videoFormat.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            encoder.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoderSurface = encoder.createInputSurface();
            encoder.start();
            renderer = new GlFrameRenderer(encoderSurface, outputWidth, outputHeight, bannerWidth, bannerHeight);

            final long adDurationUs = Math.min(6_000_000L, Math.max(250_000L, bannerDurationUs));
            final long[] adStartsUs = createAdWindows(clipLengthSeconds, adDurationUs);
            final int frameCount = clipLengthSeconds * OUTPUT_FPS;
            MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();

            for (int frameIndex = 0; frameIndex < frameCount; frameIndex++) {
                long relativeTimeUs = frameIndex * 1_000_000L / OUTPUT_FPS;
                long sourceTimeUs = Math.min(clipStartUs + relativeTimeUs, Math.max(0L, sourceDurationUs - 1L));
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
                    long bannerTimeUs = Math.min(Math.max(0L, localBannerTimeUs), Math.max(0L, bannerDurationUs - 1L));
                    bannerFrame = banner.getScaledFrameAtTime(bannerTimeUs,
                            MediaMetadataRetriever.OPTION_CLOSEST, bannerWidth, bannerHeight);
                }

                try {
                    renderer.render(sourceFrame, bannerFrame, relativeTimeUs * 1000L, settings);
                } finally {
                    sourceFrame.recycle();
                    if (bannerFrame != null) bannerFrame.recycle();
                }
                drainEncoder(encoder, muxState, bufferInfo, false);
                muxerStarted = muxState.started;

                if (listener != null && (frameIndex % Math.max(1, OUTPUT_FPS / 2) == 0 || frameIndex == frameCount - 1)) {
                    int progress = 6 + (int) (86f * (frameIndex + 1) / frameCount);
                    listener.onProgress(progress, "Рендерим кадры " + (frameIndex + 1) + " / " + frameCount);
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
                for (AudioSample sample : audioData.samples) {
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
            if (!waitForOutput) return;
        }
    }

    private static long[] createAdWindows(int clipLengthSeconds, long adDurationUs) {
        int blocks = (clipLengthSeconds + 29) / 30;
        long[] starts = new long[blocks];
        for (int block = 0; block < blocks; block++) {
            long blockStart = block * 30_000_000L;
            long blockEnd = Math.min(clipLengthSeconds * 1_000_000L, blockStart + 30_000_000L);
            long duration = Math.min(adDurationUs, blockEnd - blockStart);
            starts[block] = blockStart + (blockEnd - blockStart - duration) / 2L;
        }
        return starts;
    }

    private static AudioData readAacAudio(Context context, Uri sourceUri, long startUs, long endUs) {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(context, sourceUri, null);
            int audioTrack = -1;
            MediaFormat audioFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.equalsIgnoreCase("audio/mp4a-latm")) {
                    audioTrack = i;
                    audioFormat = format;
                    break;
                }
            }
            if (audioTrack < 0 || audioFormat == null) return null;
            extractor.selectTrack(audioTrack);
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            int bufferCapacity = 512 * 1024;
            if (audioFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                try { bufferCapacity = Math.max(bufferCapacity, audioFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)); }
                catch (Exception ignored) { }
            }
            bufferCapacity = Math.min(bufferCapacity, 4 * 1024 * 1024);
            ByteBuffer sampleBuffer = ByteBuffer.allocate(bufferCapacity);
            List<AudioSample> samples = new ArrayList<>();
            while (true) {
                sampleBuffer.clear();
                int size = extractor.readSampleData(sampleBuffer, 0);
                if (size < 0) break;
                long pts = extractor.getSampleTime();
                if (pts < 0 || pts > endUs) break;
                if (pts >= startUs && pts < endUs) {
                    if (size > sampleBuffer.capacity()) throw new IOException("Слишком большой аудиосэмпл.");
                    byte[] bytes = new byte[size];
                    sampleBuffer.position(0);
                    sampleBuffer.limit(size);
                    sampleBuffer.get(bytes);
                    samples.add(new AudioSample(bytes, Math.max(0L, pts - startUs)));
                }
                if (!extractor.advance()) break;
            }
            return samples.isEmpty() ? null : new AudioData(audioFormat, samples);
        } catch (Exception ignored) {
            // Unsupported or damaged audio should not prevent a silent video export.
            return null;
        } finally {
            try { extractor.release(); } catch (Exception ignored) { }
        }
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
