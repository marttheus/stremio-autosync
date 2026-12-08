package com.brouken.player.autosync;

import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.SystemClock;
import android.util.Log;

import java.nio.ByteBuffer;
import java.util.HashMap;

/**
 * Syncs a subtitle before playback starts: reads the audio of the next minutes straight from the stream
 * (MediaExtractor + MediaCodec, as fast as the data arrives), builds the speech envelope and aligns.
 *
 * The data read here is the same part of the file the player is about to play, so on a torrent stream
 * it is downloaded once and served from the streaming server's cache afterwards.
 */
public final class AudioPreSync {

    private static final String TAG = AutoSyncController.TAG;

    public interface Cancel {
        boolean isCancelled();

        /** Seconds of audio analysed so far. */
        default void progress(int audioSeconds) {
        }

        /** The subtitle to align against, or null while it is not known yet. */
        default SubtitleAligner.Cues cues() {
            return null;
        }
    }

    private AudioPreSync() {
    }

    /**
     * @param url          video URL (http)
     * @param startMs      where playback will start
     * @param durationMs   how much audio to analyse
     * @param timeoutMs    give up after this long
     * @return alignment result, or null if the audio could not be read or decoded
     */
    public static SubtitleAligner.Result run(String url, long startMs, long durationMs, long timeoutMs,
                                             SubtitleAligner.Cues cues, Cancel cancel) {
        final long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        HttpMediaDataSource source = new HttpMediaDataSource(url, cancel);
        final long t0 = SystemClock.elapsedRealtime();
        try {
            extractor.setDataSource(source);
            Log.i(TAG, "presync: opened in " + (SystemClock.elapsedRealtime() - t0) + " ms, "
                    + source.requests + " requests, " + source.bytesFetched / 1024 + " KB");
            int track = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    track = i;
                    format = f;
                    break;
                }
            }
            if (track < 0) {
                Log.i(TAG, "presync: no audio track");
                return null;
            }
            String mime = format.getString(MediaFormat.KEY_MIME);
            extractor.selectTrack(track);
            final long startUs = startMs * 1000;
            final long endUs = (startMs + durationMs) * 1000;
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            Log.i(TAG, "presync: seek to " + startMs / 1000 + "s landed at " + extractor.getSampleTime() / 1_000_000
                    + "s (" + (SystemClock.elapsedRealtime() - t0) + " ms, " + source.bytesFetched / 1024 + " KB)");

            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();
            Log.i(TAG, "presync: decoding " + mime + " with " + codec.getName() + " from " + startMs / 1000 + "s");

            SpeechTracker tracker = new SpeechTracker();
            boolean configured = false;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false, outputDone = false;
            long lastPts = 0;
            long nextCheckUs = startUs + FIRST_CHECK_US;
            SubtitleAligner.Result previous = null;
            long nextProgressLog = SystemClock.elapsedRealtime() + 5000;
            while (!outputDone) {
                if (cancel.isCancelled()) return null;
                if (SystemClock.elapsedRealtime() > deadline) {
                    Log.i(TAG, "presync: timeout, decoded up to " + lastPts / 1_000_000 + "s, read up to "
                            + extractor.getSampleTime() / 1_000_000 + "s, " + source.bytesFetched / 1024 / 1024 + " MB");
                    break;
                }
                if (SystemClock.elapsedRealtime() >= nextProgressLog) {
                    nextProgressLog += 5000;
                    Log.i(TAG, "presync: reading at " + extractor.getSampleTime() / 1_000_000 + "s, "
                            + source.bytesFetched / 1024 / 1024 + " MB in " + source.requests + " requests");
                }
                if (!inputDone) {
                    int in = codec.dequeueInputBuffer(10_000);
                    if (in >= 0) {
                        ByteBuffer buffer = codec.getInputBuffer(in);
                        int size = buffer == null ? -1 : extractor.readSampleData(buffer, 0);
                        long time = extractor.getSampleTime();
                        if (size < 0 || time > endUs) {
                            codec.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(in, 0, size, time, 0);
                            extractor.advance();
                        }
                    }
                }
                int out = codec.dequeueOutputBuffer(info, 10_000);
                if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = codec.getOutputFormat();
                    configure(tracker, of);
                    configured = true;
                } else if (out >= 0) {
                    if (!configured) {
                        configure(tracker, codec.getOutputFormat());
                        configured = true;
                    }
                    ByteBuffer buffer = codec.getOutputBuffer(out);
                    if (buffer != null && info.size > 0 && info.presentationTimeUs >= startUs) {
                        buffer.position(info.offset);
                        buffer.limit(info.offset + info.size);
                        tracker.onBuffer(buffer, info.presentationTimeUs);
                        if (info.presentationTimeUs / 1_000_000 != lastPts / 1_000_000) {
                            cancel.progress((int) ((info.presentationTimeUs - startUs) / 1_000_000));
                        }
                        lastPts = info.presentationTimeUs;
                    }
                    codec.releaseOutputBuffer(out, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true;

                    // Stop as soon as the match is good enough: playback can start, and the live
                    // sync keeps refining it.
                    SubtitleAligner.Cues current = cues != null ? cues : cancel.cues();
                    if (lastPts >= nextCheckUs && tracker.isEnabled() && current != null) {
                        nextCheckUs = Math.max(nextCheckUs + CHECK_EVERY_US, lastPts + CHECK_EVERY_US / 2);
                        SubtitleAligner.Result r = alignSnapshot(tracker, current);
                        Log.i(TAG, "presync check at " + (lastPts - startUs) / 1_000_000 + "s of audio: " + r);
                        if (r != null && r.confidence >= MIN_CONFIDENCE) {
                            boolean agrees = previous != null && previous.confidence >= MIN_CONFIDENCE - 0.5
                                    && AutoSyncController.maxDifferenceMs(previous, r, startMs) <= 300;
                            if (r.confidence >= GOOD_CONFIDENCE || agrees) return r;
                        }
                        previous = r;
                    }
                }
            }

            if (!tracker.isEnabled()) {
                Log.i(TAG, "presync: decoder output is not PCM 16/float");
                return null;
            }
            SubtitleAligner.Cues current = cues != null ? cues : cancel.cues();
            if (current == null) {
                Log.i(TAG, "presync: subtitle never arrived");
                return null;
            }
            SubtitleAligner.Result r = alignSnapshot(tracker, current);
            Log.i(TAG, "presync final: " + r);
            return r;
        } catch (Exception e) {
            Log.w(TAG, cancel.isCancelled() ? "presync cancelled" : "presync failed: " + e);
            return null;
        } finally {
            if (codec != null) {
                try {
                    codec.stop();
                } catch (Exception ignored) {
                }
                codec.release();
            }
            extractor.release();
            source.close();
        }
    }

    /** First check after this much audio, then every CHECK_EVERY_US. */
    private static final long FIRST_CHECK_US = 30_000_000;
    private static final long CHECK_EVERY_US = 10_000_000;
    /** Minimum to start playback when two checks agree; GOOD starts it on a single check. */
    public static final double MIN_CONFIDENCE = 4.5;
    private static final double GOOD_CONFIDENCE = 6.0;

    private static SubtitleAligner.Result alignSnapshot(SpeechTracker tracker, SubtitleAligner.Cues cues) {
        SpeechTracker.Snapshot s = tracker.snapshot();
        long[] frameMs = new long[s.size];
        for (int i = 0; i < s.size; i++) frameMs[i] = s.timesUs[i] / 1000;
        return SubtitleAligner.align(frameMs, s.values, s.size, cues, AutoSyncController.MAX_OFFSET_MS);
    }

    private static void configure(SpeechTracker tracker, MediaFormat f) {
        int rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE);
        int channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
        int encoding = f.containsKey(MediaFormat.KEY_PCM_ENCODING)
                ? f.getInteger(MediaFormat.KEY_PCM_ENCODING) : AudioFormat.ENCODING_PCM_16BIT;
        // AudioFormat.ENCODING_PCM_16BIT == 2 and ENCODING_PCM_FLOAT == 4, same values SpeechTracker uses
        tracker.configure(rate, channels, encoding, true);
    }
}
