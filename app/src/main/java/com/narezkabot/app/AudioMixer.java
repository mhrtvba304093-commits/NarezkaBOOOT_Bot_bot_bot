package com.narezkabot.app;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/** Decodes source/banner audio, mixes at a controllable banner gain, and re-encodes AAC. */
final class AudioMixer {
    private static final int OUTPUT_SAMPLE_RATE = 48_000;
    private static final int OUTPUT_CHANNELS = 2;
    private static final long DECODE_TIMEOUT_MS = 5 * 60 * 1000L;

    static final class EncodedSample {
        final byte[] data;
        final long presentationTimeUs;

        EncodedSample(byte[] data, long presentationTimeUs) {
            this.data = data;
            this.presentationTimeUs = presentationTimeUs;
        }
    }

    static final class Result {
        final MediaFormat format;
        final List<EncodedSample> samples;

        Result(MediaFormat format, List<EncodedSample> samples) {
            this.format = format;
            this.samples = samples;
        }
    }

    private static final class DecodedPcm {
        final short[] samples;
        final boolean hasAudio;

        DecodedPcm(short[] samples, boolean hasAudio) {
            this.samples = samples;
            this.hasAudio = hasAudio;
        }
    }

    private static final class InputAudio {
        final MediaExtractor extractor;
        final int trackIndex;
        final MediaFormat format;
        final String mime;

        InputAudio(MediaExtractor extractor, int trackIndex, MediaFormat format, String mime) {
            this.extractor = extractor;
            this.trackIndex = trackIndex;
            this.format = format;
            this.mime = mime;
        }
    }

    private AudioMixer() { }

    static Result mixAndEncode(Context context,
                               Uri sourceUri,
                               Uri bannerUri,
                               File bundledBanner,
                               List<EditSegment> segments,
                               long bannerDurationUs,
                               long[] adStartsUs,
                               float bannerGain) throws Exception {
        long totalDurationUs = 0L;
        int outputFrames = 0;
        for (EditSegment segment : segments) {
            long durationUs = Math.max(0L, segment.endMs - segment.startMs) * 1000L;
            totalDurationUs += durationUs;
            outputFrames = Math.addExact(outputFrames, (int) (durationUs * OUTPUT_SAMPLE_RATE / 1_000_000L));
        }
        if (totalDurationUs <= 0L || totalDurationUs > 60_000_000L) {
            throw new IllegalArgumentException("Длительность монтажа должна быть не больше 60 секунд.");
        }
        short[] mixed = null;
        boolean sourceHasAudio = false;
        int destinationFrame = 0;
        for (EditSegment segment : segments) {
            long segmentStartUs = segment.startMs * 1000L;
            long segmentEndUs = segment.endMs * 1000L;
            long segmentDurationUs = segmentEndUs - segmentStartUs;
            DecodedPcm part = decode(context, sourceUri, null, segmentStartUs,
                    segmentEndUs, segmentStartUs, segmentDurationUs);
            sourceHasAudio |= part.hasAudio;
            if (part.hasAudio) {
                if (mixed == null) mixed = new short[outputFrames * OUTPUT_CHANNELS];
                int copyCount = Math.min(part.samples.length,
                        (outputFrames - destinationFrame) * OUTPUT_CHANNELS);
                System.arraycopy(part.samples, 0, mixed, destinationFrame * OUTPUT_CHANNELS, copyCount);
            }
            destinationFrame += (int) (segmentDurationUs * OUTPUT_SAMPLE_RATE / 1_000_000L);
        }

        boolean bannerHasAudio = false;
        if (bannerGain > 0f) {
            DecodedPcm banner = decode(context, bannerUri, bannerUri == null ? bundledBanner : null,
                    0L, bannerDurationUs, 0L, bannerDurationUs);
            bannerHasAudio = banner.hasAudio;
            if (bannerHasAudio) {
                if (mixed == null) mixed = new short[outputFrames * OUTPUT_CHANNELS];
                overlayBannerAudio(mixed, banner.samples, outputFrames, adStartsUs,
                        ChromakeySettings.clamp(bannerGain, 0f, 3f));
            }
        }
        if (!sourceHasAudio && !bannerHasAudio) return null;
        return encode(mixed, totalDurationUs);
    }

    private static DecodedPcm decode(Context context,
                                     Uri uri,
                                     File file,
                                     long seekStartUs,
                                     long inputEndUs,
                                     long timelineStartUs,
                                     long timelineDurationUs) throws Exception {
        InputAudio input = null;
        MediaCodec decoder = null;
        int targetFrames = (int) Math.max(1L, timelineDurationUs * OUTPUT_SAMPLE_RATE / 1_000_000L);
        short[] pcm = null;
        boolean hasAudio = false;
        try {
            input = openAudioInput(context, uri, file);
            if (input == null) return new DecodedPcm(new short[0], false);
            hasAudio = true;
            pcm = new short[targetFrames * OUTPUT_CHANNELS];
            input.extractor.selectTrack(input.trackIndex);
            if (seekStartUs > 0) input.extractor.seekTo(seekStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            decoder = MediaCodec.createDecoderByType(input.mime);
            decoder.configure(input.format, null, null, 0);
            decoder.start();

            MediaFormat outputFormat = input.format;
            boolean inputEnded = false;
            boolean outputEnded = false;
            long deadline = System.currentTimeMillis() + DECODE_TIMEOUT_MS;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int sampleRate = positiveInteger(outputFormat, MediaFormat.KEY_SAMPLE_RATE, OUTPUT_SAMPLE_RATE);
            int channels = positiveInteger(outputFormat, MediaFormat.KEY_CHANNEL_COUNT, 2);
            int pcmEncoding = pcmEncoding(outputFormat);
            int lastWrittenFrame = -1;
            short lastLeft = 0;
            short lastRight = 0;

            while (!outputEnded && System.currentTimeMillis() < deadline) {
                if (!inputEnded) {
                    int inputIndex = decoder.dequeueInputBuffer(10_000L);
                    if (inputIndex >= 0) {
                        ByteBuffer inputBuffer = decoder.getInputBuffer(inputIndex);
                        if (inputBuffer == null) throw new IOException("Аудиокодер не вернул входной буфер.");
                        inputBuffer.clear();
                        int sampleSize = input.extractor.readSampleData(inputBuffer, 0);
                        long presentationTimeUs = input.extractor.getSampleTime();
                        if (sampleSize < 0 || presentationTimeUs < 0 || presentationTimeUs >= inputEndUs) {
                            decoder.queueInputBuffer(inputIndex, 0, 0, inputEndUs,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputEnded = true;
                        } else {
                            decoder.queueInputBuffer(inputIndex, 0, sampleSize, presentationTimeUs,
                                    input.extractor.getSampleFlags());
                            input.extractor.advance();
                        }
                    }
                }

                int outputIndex = decoder.dequeueOutputBuffer(info, 10_000L);
                if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    outputFormat = decoder.getOutputFormat();
                    sampleRate = positiveInteger(outputFormat, MediaFormat.KEY_SAMPLE_RATE, sampleRate);
                    channels = positiveInteger(outputFormat, MediaFormat.KEY_CHANNEL_COUNT, channels);
                    pcmEncoding = pcmEncoding(outputFormat);
                } else if (outputIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED || outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    continue;
                } else if (outputIndex >= 0) {
                    ByteBuffer outputBuffer = decoder.getOutputBuffer(outputIndex);
                    if (outputBuffer != null && info.size > 0) {
                        outputBuffer.position(info.offset);
                        outputBuffer.limit(info.offset + info.size);
                        ByteBuffer pcmBytes = outputBuffer.slice().order(ByteOrder.nativeOrder());
                        int bytesPerSample = bytesPerSample(pcmEncoding);
                        int bytesPerFrame = Math.max(bytesPerSample, bytesPerSample * Math.max(1, channels));
                        int frameCount = pcmBytes.remaining() / bytesPerFrame;
                        for (int frame = 0; frame < frameCount; frame++) {
                            long inputTimeUs = info.presentationTimeUs + frame * 1_000_000L / Math.max(1, sampleRate);
                            if (inputTimeUs < timelineStartUs || inputTimeUs >= timelineStartUs + timelineDurationUs) continue;
                            int destinationFrame = (int) ((inputTimeUs - timelineStartUs) * OUTPUT_SAMPLE_RATE / 1_000_000L);
                            if (destinationFrame < 0 || destinationFrame >= targetFrames) continue;

                            int base = frame * bytesPerFrame;
                            float left = readPcm(pcmBytes, base, pcmEncoding);
                            float right = channels > 1
                                    ? readPcm(pcmBytes, base + bytesPerSample, pcmEncoding)
                                    : left;
                            short leftShort = floatToShort(left);
                            short rightShort = floatToShort(right);

                            if (lastWrittenFrame >= 0 && destinationFrame > lastWrittenFrame + 1) {
                                for (int fill = lastWrittenFrame + 1; fill < destinationFrame && fill < targetFrames; fill++) {
                                    pcm[fill * 2] = lastLeft;
                                    pcm[fill * 2 + 1] = lastRight;
                                }
                            }
                            pcm[destinationFrame * 2] = leftShort;
                            pcm[destinationFrame * 2 + 1] = rightShort;
                            if (destinationFrame >= lastWrittenFrame) {
                                lastWrittenFrame = destinationFrame;
                                lastLeft = leftShort;
                                lastRight = rightShort;
                            }
                        }
                    }
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    decoder.releaseOutputBuffer(outputIndex, false);
                    if (eos) outputEnded = true;
                }
            }
            if (!outputEnded) throw new IOException("Декодирование аудио превысило лимит времени.");
            return new DecodedPcm(pcm, hasAudio);
        } finally {
            if (decoder != null) {
                try { decoder.stop(); } catch (Exception ignored) { }
                try { decoder.release(); } catch (Exception ignored) { }
            }
            if (input != null) {
                try { input.extractor.release(); } catch (Exception ignored) { }
            }
        }
    }

    private static InputAudio openAudioInput(Context context, Uri uri, File file) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        boolean success = false;
        try {
            if (file != null) extractor.setDataSource(file.getAbsolutePath());
            else if (uri != null) extractor.setDataSource(context, uri, null);
            else return null;

            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    success = true;
                    return new InputAudio(extractor, i, format, mime);
                }
            }
            return null;
        } finally {
            if (!success) extractor.release();
        }
    }

    private static Result encode(short[] pcm, long durationUs) throws Exception {
        MediaFormat format = MediaFormat.createAudioFormat("audio/mp4a-latm", OUTPUT_SAMPLE_RATE, OUTPUT_CHANNELS);
        format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        format.setInteger(MediaFormat.KEY_BIT_RATE, 192_000);
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024);
        MediaCodec encoder = MediaCodec.createEncoderByType("audio/mp4a-latm");
        List<EncodedSample> samples = new ArrayList<>();
        MediaFormat outputFormat = null;
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();
            int totalFrames = pcm.length / OUTPUT_CHANNELS;
            int nextFrame = 0;
            boolean eosQueued = false;
            boolean outputEnded = false;
            long deadline = System.currentTimeMillis() + DECODE_TIMEOUT_MS;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

            while (!outputEnded && System.currentTimeMillis() < deadline) {
                if (!eosQueued) {
                    int inputIndex = encoder.dequeueInputBuffer(10_000L);
                    if (inputIndex >= 0) {
                        ByteBuffer inputBuffer = encoder.getInputBuffer(inputIndex);
                        if (inputBuffer == null) throw new IOException("AAC-кодер не вернул входной буфер.");
                        inputBuffer.clear();
                        int capacityFrames = inputBuffer.capacity() / (OUTPUT_CHANNELS * 2);
                        if (capacityFrames <= 0) throw new IOException("Входной буфер AAC слишком мал.");
                        if (nextFrame < totalFrames) {
                            int frames = Math.min(capacityFrames, totalFrames - nextFrame);
                            int sampleCount = frames * OUTPUT_CHANNELS;
                            inputBuffer.order(ByteOrder.nativeOrder()).asShortBuffer().put(pcm, nextFrame * OUTPUT_CHANNELS, sampleCount);
                            long ptsUs = nextFrame * 1_000_000L / OUTPUT_SAMPLE_RATE;
                            encoder.queueInputBuffer(inputIndex, 0, sampleCount * 2, ptsUs, 0);
                            nextFrame += frames;
                        } else {
                            encoder.queueInputBuffer(inputIndex, 0, 0, durationUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            eosQueued = true;
                        }
                    }
                }

                int outputIndex = encoder.dequeueOutputBuffer(info, 10_000L);
                if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    outputFormat = encoder.getOutputFormat();
                } else if (outputIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED || outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    continue;
                } else if (outputIndex >= 0) {
                    ByteBuffer outputBuffer = encoder.getOutputBuffer(outputIndex);
                    if (outputBuffer != null && info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        byte[] bytes = new byte[info.size];
                        outputBuffer.position(info.offset);
                        outputBuffer.limit(info.offset + info.size);
                        outputBuffer.get(bytes);
                        samples.add(new EncodedSample(bytes, Math.max(0L, info.presentationTimeUs)));
                    }
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    encoder.releaseOutputBuffer(outputIndex, false);
                    if (eos) outputEnded = true;
                }
            }
            if (!outputEnded) throw new IOException("Кодирование AAC превысило лимит времени.");
            if (outputFormat == null || samples.isEmpty()) throw new IOException("AAC-кодер не сформировал звуковую дорожку.");
            return new Result(outputFormat, samples);
        } finally {
            try { encoder.stop(); } catch (Exception ignored) { }
            try { encoder.release(); } catch (Exception ignored) { }
        }
    }

    private static void overlayBannerAudio(short[] target,
                                           short[] banner,
                                           int targetFrames,
                                           long[] adStartsUs,
                                           float gain) {
        int bannerFrames = banner.length / OUTPUT_CHANNELS;
        for (long adStartUs : adStartsUs) {
            int destinationStart = (int) (adStartUs * OUTPUT_SAMPLE_RATE / 1_000_000L);
            int count = Math.min(bannerFrames, targetFrames - destinationStart);
            if (destinationStart < 0 || count <= 0) continue;
            for (int frame = 0; frame < count; frame++) {
                int targetIndex = (destinationStart + frame) * OUTPUT_CHANNELS;
                int bannerIndex = frame * OUTPUT_CHANNELS;
                target[targetIndex] = saturate(target[targetIndex] + Math.round(banner[bannerIndex] * gain));
                target[targetIndex + 1] = saturate(target[targetIndex + 1] + Math.round(banner[bannerIndex + 1] * gain));
            }
        }
    }

    private static int pcmEncoding(MediaFormat format) {
        if (format != null && format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            try { return format.getInteger(MediaFormat.KEY_PCM_ENCODING); }
            catch (Exception ignored) { }
        }
        return AudioFormat.ENCODING_PCM_16BIT;
    }

    private static int bytesPerSample(int encoding) {
        if (encoding == AudioFormat.ENCODING_PCM_FLOAT || encoding == AudioFormat.ENCODING_PCM_32BIT) return 4;
        if (encoding == AudioFormat.ENCODING_PCM_24BIT_PACKED) return 3;
        if (encoding == AudioFormat.ENCODING_PCM_8BIT) return 1;
        return 2;
    }

    private static float readPcm(ByteBuffer buffer, int byteIndex, int encoding) {
        if (encoding == AudioFormat.ENCODING_PCM_FLOAT) return clamp(buffer.getFloat(byteIndex), -1f, 1f);
        if (encoding == AudioFormat.ENCODING_PCM_8BIT) return (((buffer.get(byteIndex) & 0xff) - 128) / 128f);
        if (encoding == AudioFormat.ENCODING_PCM_24BIT_PACKED) {
            int value = (buffer.get(byteIndex) & 0xff)
                    | ((buffer.get(byteIndex + 1) & 0xff) << 8)
                    | ((buffer.get(byteIndex + 2) & 0xff) << 16);
            if ((value & 0x800000) != 0) value |= 0xff000000;
            return value / 8_388_608f;
        }
        if (encoding == AudioFormat.ENCODING_PCM_32BIT) return buffer.getInt(byteIndex) / 2_147_483_648f;
        return buffer.getShort(byteIndex) / 32768f;
    }

    private static short floatToShort(float value) {
        return saturate(Math.round(clamp(value, -1f, 1f) * 32767f));
    }

    private static short saturate(int value) {
        return (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, value));
    }

    private static int positiveInteger(MediaFormat format, String key, int fallback) {
        try {
            int value = format.getInteger(key);
            return value > 0 ? value : fallback;
        } catch (Exception ignored) {
            return fallback;
        }
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }
}
