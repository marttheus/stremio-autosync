package com.brouken.player.autosync;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Turns decoded PCM into a speech-band energy envelope: one value per 50 ms, stamped with the
 * audio renderer's presentation time. Called on the playback thread; read via {@link #snapshot}.
 * Pure Java, no Android.
 */
public final class SpeechTracker {

    public static final int ENCODING_PCM_16BIT = 2;   // == C.ENCODING_PCM_16BIT
    public static final int ENCODING_PCM_FLOAT = 4;   // == C.ENCODING_PCM_FLOAT

    /** Keep roughly the last 20 minutes of envelope. */
    private static final int CAPACITY = 20 * 60 * 1000 / SubtitleAligner.FRAME_MS;

    private final long[] times = new long[CAPACITY];   // renderer time, µs, of frame start
    private final float[] values = new float[CAPACITY];
    private int head;    // next write index
    private int size;

    private int sampleRate;
    private int channels;
    private int encoding;
    private boolean enabled;

    // speech band filter: high-pass 300 Hz then low-pass 3000 Hz (RBJ biquads)
    private final Biquad highPass = new Biquad();
    private final Biquad lowPass = new Biquad();

    // current 50 ms frame accumulator
    private long frameStartUs = Long.MIN_VALUE;
    private long expectedNextUs = Long.MIN_VALUE;
    private int frameSamples;
    private int samplesPerFrame;
    private double frameEnergy;

    public synchronized void configure(int sampleRate, int channels, int encoding, boolean isPcm) {
        this.enabled = isPcm && sampleRate > 0 && channels > 0
                && (encoding == ENCODING_PCM_16BIT || encoding == ENCODING_PCM_FLOAT);
        this.sampleRate = sampleRate;
        this.channels = channels;
        this.encoding = encoding;
        if (enabled) {
            highPass.setHighPass(sampleRate, 300);
            lowPass.setLowPass(sampleRate, 3000);
            samplesPerFrame = sampleRate * SubtitleAligner.FRAME_MS / 1000;
        }
        resetFrame();
    }

    public synchronized boolean isEnabled() {
        return enabled;
    }

    /** After a seek / flush: the next buffer is not contiguous with the previous one. */
    public synchronized void discontinuity() {
        resetFrame();
    }

    public synchronized void clear() {
        head = 0;
        size = 0;
        resetFrame();
    }

    private void resetFrame() {
        frameStartUs = Long.MIN_VALUE;
        expectedNextUs = Long.MIN_VALUE;
        frameSamples = 0;
        frameEnergy = 0;
        highPass.reset();
        lowPass.reset();
    }

    /** Reads PCM from position to limit of the buffer without consuming it. */
    public synchronized void onBuffer(ByteBuffer buffer, long presentationTimeUs) {
        if (!enabled) return;
        ByteBuffer b = buffer.duplicate().order(ByteOrder.nativeOrder());
        int bytesPerSample = encoding == ENCODING_PCM_FLOAT ? 4 : 2;
        int frames = b.remaining() / (bytesPerSample * channels);
        if (frames <= 0) return;

        if (expectedNextUs == Long.MIN_VALUE || Math.abs(presentationTimeUs - expectedNextUs) > 100_000) {
            // discontinuity (start, seek): start a fresh frame at this buffer
            frameStartUs = presentationTimeUs;
            frameSamples = 0;
            frameEnergy = 0;
            highPass.reset();
            lowPass.reset();
        }
        for (int i = 0; i < frames; i++) {
            double mono = 0;
            for (int c = 0; c < channels; c++) {
                mono += encoding == ENCODING_PCM_FLOAT ? b.getFloat() : b.getShort() / 32768.0;
            }
            mono /= channels;
            double y = lowPass.process(highPass.process(mono));
            frameEnergy += y * y;
            frameSamples++;
            if (frameSamples >= samplesPerFrame) {
                double ms = frameEnergy / frameSamples;
                push(frameStartUs, (float) (10 * Math.log10(ms + 1e-10)));
                frameStartUs += (long) frameSamples * 1_000_000L / sampleRate;
                frameSamples = 0;
                frameEnergy = 0;
            }
        }
        expectedNextUs = presentationTimeUs + (long) frames * 1_000_000L / sampleRate;
    }

    private void push(long timeUs, float value) {
        times[head] = timeUs;
        values[head] = value;
        head = (head + 1) % CAPACITY;
        if (size < CAPACITY) size++;
    }

    public static final class Snapshot {
        public long[] timesUs;
        public float[] values;
        public int size;
    }

    /** Copies the envelope (oldest first). */
    public synchronized Snapshot snapshot() {
        Snapshot s = new Snapshot();
        s.size = size;
        s.timesUs = new long[size];
        s.values = new float[size];
        int start = (head - size + CAPACITY) % CAPACITY;
        for (int i = 0; i < size; i++) {
            int idx = (start + i) % CAPACITY;
            s.timesUs[i] = times[idx];
            s.values[i] = values[idx];
        }
        return s;
    }

    /** Second-order IIR section (Audio EQ Cookbook). */
    static final class Biquad {
        double b0, b1, b2, a1, a2, z1, z2;

        void setHighPass(int fs, double f0) {
            double w = 2 * Math.PI * f0 / fs, cos = Math.cos(w), alpha = Math.sin(w) / (2 * Math.sqrt(0.5));
            double a0 = 1 + alpha;
            b0 = (1 + cos) / 2 / a0;
            b1 = -(1 + cos) / a0;
            b2 = (1 + cos) / 2 / a0;
            a1 = -2 * cos / a0;
            a2 = (1 - alpha) / a0;
        }

        void setLowPass(int fs, double f0) {
            double w = 2 * Math.PI * f0 / fs, cos = Math.cos(w), alpha = Math.sin(w) / (2 * Math.sqrt(0.5));
            double a0 = 1 + alpha;
            b0 = (1 - cos) / 2 / a0;
            b1 = (1 - cos) / a0;
            b2 = (1 - cos) / 2 / a0;
            a1 = -2 * cos / a0;
            a2 = (1 - alpha) / a0;
        }

        void reset() {
            z1 = z2 = 0;
        }

        double process(double x) {
            double y = b0 * x + z1;
            z1 = b1 * x - a1 * y + z2;
            z2 = b2 * x - a2 * y;
            return y;
        }
    }
}
