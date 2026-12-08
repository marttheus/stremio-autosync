package com.brouken.player.autosync;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import androidx.media3.common.Player;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Keeps a downloaded subtitle in sync with the audio for the whole video.
 *
 * Every second it measures how the audio renderer's clock relates to the media position; periodically it
 * aligns the original subtitle against the speech envelope of the last minutes. Timing changes are
 * applied live by {@link SyncedSubtitleOverlay} (no reload), so small corrections are cheap: a change is
 * applied when confident, large ones only after a second analysis agrees. Once the timing is confirmed it
 * keeps checking, less often.
 */
public final class AutoSyncController {

    public interface Host {
        Player player();

        /** True while the downloaded subtitle (not an embedded one) is the one shown. */
        boolean downloadedSubtitleShown();

        /** Shows the subtitle with this timing. */
        void applyTiming(SubtitleAligner.Result timing);

        void notifyUser(String message);

        /** Stops showing the subtitle until a timing is applied again. */
        void hideSubtitle();
    }

    /** A stretch of the video where a timing was verified against the audio. */
    private static final class Region {
        final long fromMs, toMs;
        final SubtitleAligner.Result timing;

        Region(long fromMs, long toMs, SubtitleAligner.Result timing) {
            this.fromMs = fromMs;
            this.toMs = toMs;
            this.timing = timing;
        }
    }

    /** After a seek, a verified timing is reused this far outside the stretch it was verified on. */
    private static final long REGION_MARGIN_MS = 60_000;
    private final List<Region> regions = new ArrayList<>();

    public static final String TAG = "AutoSync";

    private static final long SAMPLE_INTERVAL_MS = 1000;
    private static final long FAST_INTERVAL_MS = 15_000;
    private static final long SLOW_INTERVAL_MS = 60_000;
    /** Speech envelope needed before an analysis. */
    private static final double MIN_AUDIO_SECONDS = 45;
    /** Only the most recent part of the envelope is analysed. */
    private static final long WINDOW_MS = 8 * 60 * 1000;
    static final long MAX_OFFSET_MS = 120_000;
    /** Below this a match is not trusted at all. */
    private static final double MIN_CONFIDENCE = 4.5;
    /** Above this a change is applied without waiting for a second analysis. */
    private static final double STRONG_CONFIDENCE = 6.5;
    /** Changes smaller than this are not applied. */
    private static final long MIN_CHANGE_MS = 80;
    /** Changes up to this are micro-adjustments: applied when confident, silently. */
    private static final long MICRO_CHANGE_MS = 600;

    private final Host host;
    private final SpeechTracker tracker;
    private final SpeechTapAudioSink sink;
    private final SubtitleAligner.Cues cues;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private final List<Long> offsetSamplesUs = new ArrayList<>();
    private SubtitleAligner.Result applied;   // null: original timing
    private SubtitleAligner.Result pending;   // confident but not yet confirmed
    private int confirmations;
    private boolean analysing;
    private boolean stopped;

    public AutoSyncController(Host host, SpeechTracker tracker, SpeechTapAudioSink sink, SrtFile original) {
        this.host = host;
        this.tracker = tracker;
        this.sink = sink;
        this.cues = original.toCues();
        Log.i(TAG, "live sync: " + original.cues.size() + " cues, audio tap=" + (sink != null));
    }

    /** Timing already applied (before playback). */
    public void seedApplied(SubtitleAligner.Result r, long fromMs) {
        applied = r;
        regions.add(new Region(fromMs, fromMs + Math.round(r.coveredSeconds * 1000), r));
    }

    public void start() {
        handler.postDelayed(sampler, SAMPLE_INTERVAL_MS);
        handler.postDelayed(analysis, FAST_INTERVAL_MS);
    }

    public void stop() {
        stopped = true;
        handler.removeCallbacksAndMessages(null);
    }

    private final Runnable sampler = new Runnable() {
        @Override
        public void run() {
            if (stopped) return;
            Player player = host.player();
            if (player != null && sink != null && player.isPlaying()) {
                long sinkNow = sink.estimatePositionNowUs(player.getPlaybackParameters().speed);
                if (sinkNow != Long.MIN_VALUE) {
                    offsetSamplesUs.add(sinkNow - player.getCurrentPosition() * 1000);
                    if (offsetSamplesUs.size() > 60) offsetSamplesUs.remove(0);
                }
            }
            handler.postDelayed(this, SAMPLE_INTERVAL_MS);
        }
    };

    private final Runnable analysis = new Runnable() {
        @Override
        public void run() {
            if (stopped) return;
            handler.postDelayed(this, confirmations >= 2 ? SLOW_INTERVAL_MS : FAST_INTERVAL_MS);
            Player player = host.player();
            if (player == null || analysing || !tracker.isEnabled() || offsetSamplesUs.size() < 5
                    || !host.downloadedSubtitleShown()) {
                return;
            }
            final long rendererOffsetUs = median(offsetSamplesUs);
            final long positionMs = player.getCurrentPosition();
            final SpeechTracker.Snapshot snapshot = tracker.snapshot();
            analysing = true;
            new Thread(() -> {
                SubtitleAligner.Result result = null;
                try {
                    result = analyse(snapshot, rendererOffsetUs, positionMs);
                } catch (Throwable t) {
                    Log.e(TAG, "analysis failed", t);
                }
                final SubtitleAligner.Result r = result;
                handler.post(() -> {
                    analysing = false;
                    if (!stopped) onResult(r, positionMs);
                });
            }, "AutoSync").start();
        }
    };

    private SubtitleAligner.Result analyse(SpeechTracker.Snapshot s, long rendererOffsetUs, long positionMs) {
        long[] frameMs = new long[s.size];
        float[] values = new float[s.size];
        int n = 0;
        for (int i = 0; i < s.size; i++) {
            long mediaMs = (s.timesUs[i] - rendererOffsetUs) / 1000;
            if (mediaMs < positionMs - WINDOW_MS || mediaMs > positionMs + 60_000) continue;
            frameMs[n] = mediaMs;
            values[n] = s.values[i];
            n++;
        }
        double seconds = n * SubtitleAligner.FRAME_MS / 1000.0;
        if (seconds < MIN_AUDIO_SECONDS) {
            Log.i(TAG, String.format(Locale.ROOT, "collecting audio: %.0fs", seconds));
            return null;
        }
        sortByTime(frameMs, values, n);
        long t = SystemClock.elapsedRealtime();
        SubtitleAligner.Result r = SubtitleAligner.align(frameMs, values, n, cues, MAX_OFFSET_MS);
        Log.i(TAG, "analysis (" + (SystemClock.elapsedRealtime() - t) + " ms): " + r);
        return r;
    }

    private void onResult(SubtitleAligner.Result r, long positionMs) {
        if (r == null || r.confidence < MIN_CONFIDENCE) {
            pending = null;
            return;
        }
        long change = maxDifferenceMs(applied, r, positionMs);
        if (change < MIN_CHANGE_MS) {
            pending = null;
            confirmations++;
            remember(r, positionMs);
            if (applied == null) {
                // the original timing was right: start showing it
                applied = r;
                host.applyTiming(r);
            }
            Log.i(TAG, "timing confirmed (" + confirmations + "), difference " + change + " ms");
            return;
        }
        boolean micro = change <= MICRO_CHANGE_MS;
        boolean agreed = pending != null && maxDifferenceMs(pending, r, positionMs) <= 300;
        if (!micro && r.confidence < STRONG_CONFIDENCE && !agreed) {
            pending = r;
            Log.i(TAG, "change of " + change + " ms waiting for confirmation");
            return;
        }
        pending = null;
        applied = r;
        confirmations = 0;
        Log.i(TAG, (micro ? "micro-adjust " : "correction ") + change + " ms: " + r);
        remember(r, positionMs);
        host.applyTiming(r);
        if (!micro) {
            host.notifyUser(String.format(new Locale("pt", "BR"), "Legenda ajustada (%+.1f s)", r.offsetMs / 1000.0));
        }
    }

    private void remember(SubtitleAligner.Result r, long positionMs) {
        regions.add(new Region(positionMs - Math.round(r.coveredSeconds * 1000), positionMs, r));
    }

    /**
     * The user jumped to another part of the video. The subtitle's timing can differ there (a subtitle
     * made for another cut of the video drifts in steps), so a timing is only kept if it was verified
     * near the new position; otherwise the subtitle is hidden until the audio there has been matched.
     */
    public void onSeek(long positionMs) {
        tracker.clear();
        offsetSamplesUs.clear();
        pending = null;
        confirmations = 0;
        Region known = null;
        for (int i = regions.size() - 1; i >= 0; i--) {
            Region g = regions.get(i);
            if (positionMs >= g.fromMs - REGION_MARGIN_MS && positionMs <= g.toMs + REGION_MARGIN_MS) {
                known = g;
                break;
            }
        }
        if (known != null) {
            Log.i(TAG, "seek to " + positionMs / 1000 + "s: timing verified here before: " + known.timing);
            applied = known.timing;
            host.applyTiming(known.timing);
        } else {
            Log.i(TAG, "seek to " + positionMs / 1000 + "s: timing unknown here, hiding the subtitle until synced");
            applied = null;
            host.hideSubtitle();
        }
    }

    /** Largest difference between two timings over the subtitle times around the current position. */
    static long maxDifferenceMs(SubtitleAligner.Result a, SubtitleAligner.Result b, long positionMs) {
        long max = 0;
        for (long m = Math.max(0, positionMs - 5 * 60_000); m <= positionMs + 30 * 60_000; m += 60_000) {
            long ta = a == null ? m : a.map(m);
            long tb = b == null ? m : b.map(m);
            max = Math.max(max, Math.abs(ta - tb));
        }
        return max;
    }

    private static long median(List<Long> values) {
        List<Long> copy = new ArrayList<>(values);
        Collections.sort(copy);
        return copy.get(copy.size() / 2);
    }

    private static void sortByTime(long[] t, float[] v, int n) {
        boolean sorted = true;
        for (int i = 1; i < n; i++) if (t[i] < t[i - 1]) { sorted = false; break; }
        if (sorted) return;
        Integer[] idx = new Integer[n];
        for (int i = 0; i < n; i++) idx[i] = i;
        java.util.Arrays.sort(idx, (a, b) -> Long.compare(t[a], t[b]));
        long[] t2 = new long[n];
        float[] v2 = new float[n];
        for (int i = 0; i < n; i++) {
            t2[i] = t[idx[i]];
            v2[i] = v[idx[i]];
        }
        System.arraycopy(t2, 0, t, 0, n);
        System.arraycopy(v2, 0, v, 0, n);
    }
}
