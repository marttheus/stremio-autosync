package com.brouken.player.autosync;

import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.ForwardingAudioSink;

import java.nio.ByteBuffer;

/**
 * Passes everything to the real sink, and also shows each decoded PCM buffer, with its presentation
 * time, to a {@link SpeechTracker}. Remembers the last playback position the sink reported, so the
 * renderer-time to media-time offset can be measured.
 */
@UnstableApi
public final class SpeechTapAudioSink extends ForwardingAudioSink {

    private final SpeechTracker tracker;
    private ByteBuffer lastBuffer;
    private long lastPresentationTimeUs = Long.MIN_VALUE;

    private volatile long lastPositionUs = Long.MIN_VALUE;
    private volatile long lastPositionRealtimeUs;

    public SpeechTapAudioSink(AudioSink sink, SpeechTracker tracker) {
        super(sink);
        this.tracker = tracker;
    }

    @Override
    public void configure(@NonNull AudioSinkConfig config) throws ConfigurationException {
        Format format = config.format;
        boolean pcm = MimeTypes.AUDIO_RAW.equals(format.sampleMimeType);
        tracker.configure(format.sampleRate, format.channelCount, format.pcmEncoding, pcm);
        super.configure(config);
    }

    @Override
    public boolean handleBuffer(@NonNull ByteBuffer buffer, long presentationTimeUs, int encodedAccessUnitCount)
            throws InitializationException, WriteException {
        // The renderer offers the same buffer again until the sink has taken all of it: look once.
        if (buffer != lastBuffer || presentationTimeUs != lastPresentationTimeUs) {
            lastBuffer = buffer;
            lastPresentationTimeUs = presentationTimeUs;
            try {
                tracker.onBuffer(buffer, presentationTimeUs);
            } catch (RuntimeException ignored) {
                // never disturb playback
            }
        }
        return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount);
    }

    @Override
    public long getCurrentPositionUs(boolean sourceEnded) {
        long position = super.getCurrentPositionUs(sourceEnded);
        if (position != CURRENT_POSITION_NOT_SET) {
            lastPositionUs = position;
            lastPositionRealtimeUs = SystemClock.elapsedRealtimeNanos() / 1000;
        }
        return position;
    }

    @Override
    public void flush() {
        lastBuffer = null;
        lastPresentationTimeUs = Long.MIN_VALUE;
        tracker.discontinuity();
        super.flush();
    }

    /** Last sink position (renderer time, µs) extrapolated to now, or Long.MIN_VALUE if unknown. */
    public long estimatePositionNowUs(float speed) {
        long p = lastPositionUs;
        if (p == Long.MIN_VALUE) return Long.MIN_VALUE;
        long elapsed = SystemClock.elapsedRealtimeNanos() / 1000 - lastPositionRealtimeUs;
        if (elapsed > 500_000) return Long.MIN_VALUE; // stale (paused / not rendering)
        return p + (long) (elapsed * speed);
    }
}
