package com.brouken.player.autosync;

import java.util.Arrays;

/**
 * Finds the timing transform that best lines subtitle cues up with speech in the audio.
 *
 * Model: a cue at subtitle time t is spoken at media time m = scale * t + offset.
 * The scale covers frame-rate conversions (23.976 / 24 / 25 fps); the offset covers delays and cut intros.
 *
 * Input is a speech-energy envelope (one value per {@link #FRAME_MS} of media time, with gaps where no audio
 * was observed). The envelope is detrended so that only short-term rises (speech) count, then correlated
 * with a 0/1 "subtitle on screen" signal for every candidate scale and offset. Pure Java, no Android.
 */
public final class SubtitleAligner {

    /** Envelope resolution, as produced by {@link SpeechTracker}. */
    public static final int FRAME_MS = 50;
    /** Coarse search resolution. */
    private static final int COARSE_MS = 200;
    /** Window for removing the slowly varying background (music, ambience). */
    private static final int DETREND_MS = 5000;
    /** How much better (in score standard deviations) a non-1 scale must be than scale 1. */
    private static final double SCALE_PRIOR_STD = 2.0;

    public static final double[] SCALES = {
            1.0,
            25.0 / 23.976, 23.976 / 25.0,
            24.0 / 23.976, 23.976 / 24.0,
            25.0 / 24.0, 24.0 / 25.0,
    };

    public static final class Result {
        public double scale;
        public long offsetMs;
        /** How far the best match stands out from all other candidates, in standard deviations. */
        public double confidence;
        /** Seconds of media with audio that were analysed. */
        public double coveredSeconds;
        /** Fraction of analysed media time with a cue on screen. */
        public double cueCoverage;

        public long map(long subtitleTimeMs) {
            return Math.round(scale * subtitleTimeMs) + offsetMs;
        }

        @Override
        public String toString() {
            return String.format(java.util.Locale.ROOT, "scale=%.5f offset=%+dms confidence=%.1f covered=%.0fs cues=%.0f%%",
                    scale, offsetMs, confidence, coveredSeconds, cueCoverage * 100);
        }
    }

    private SubtitleAligner() {
    }

    /**
     * @param frameStartMs media time of each envelope frame (ascending, multiples of FRAME_MS not required)
     * @param energyDb     speech-band energy of each frame
     * @param n            number of frames used from the arrays
     * @param cues         subtitle cues (original timing), sorted by start
     * @param maxOffsetMs  largest offset to consider, either direction
     * @return best transform, or null if there is not enough data
     */
    public static Result align(long[] frameStartMs, float[] energyDb, int n, Cues cues, long maxOffsetMs) {
        if (n < 20 || cues.size() == 0) return null;

        // --- Dense fine grid (FRAME_MS) over the observed media range -------------------------------
        final long t0 = floorTo(frameStartMs[0], FRAME_MS);
        long tEnd = t0;
        for (int i = 0; i < n; i++) tEnd = Math.max(tEnd, frameStartMs[i]);
        final int fineLen = (int) ((tEnd - t0) / FRAME_MS) + 1;
        if (fineLen > 6 * 60 * 60 * 1000 / FRAME_MS) return null; // > 6 h: something is off
        double[] fine = new double[fineLen];
        int[] fineCount = new int[fineLen];
        for (int i = 0; i < n; i++) {
            int k = (int) ((frameStartMs[i] - t0) / FRAME_MS);
            fine[k] += energyDb[i];
            fineCount[k]++;
        }
        boolean[] fineValid = new boolean[fineLen];
        int valid = 0;
        for (int k = 0; k < fineLen; k++) {
            if (fineCount[k] > 0) {
                fine[k] /= fineCount[k];
                fineValid[k] = true;
                valid++;
            }
        }
        if (valid < 20) return null;
        double[] x = detrendAndNormalize(fine, fineValid, DETREND_MS / FRAME_MS);

        // --- Coarse grid -----------------------------------------------------------------------------
        final int ratio = COARSE_MS / FRAME_MS;
        final int coarseLen = (fineLen + ratio - 1) / ratio;
        double[] xc = new double[coarseLen];
        for (int k = 0; k < fineLen; k++) {
            if (fineValid[k]) xc[k / ratio] += x[k];
        }
        final int maxShift = (int) (maxOffsetMs / COARSE_MS);

        double[] scaleBest = new double[SCALES.length];
        int[] scaleShift = new int[SCALES.length];
        Arrays.fill(scaleBest, Double.NEGATIVE_INFINITY);
        double sum = 0, sumSq = 0;
        int count = 0;
        // Indicator over an extended grid so every shift stays in range.
        final int extLen = coarseLen + 2 * maxShift;
        byte[] ind = new byte[extLen];
        for (int si = 0; si < SCALES.length; si++) {
            final double scale = SCALES[si];
            for (int e = 0; e < extLen; e++) {
                long m = t0 + (long) (e - maxShift) * COARSE_MS + COARSE_MS / 2;
                ind[e] = (byte) (cues.coversAt(m / scale) ? 1 : 0);
            }
            for (int shift = -maxShift; shift <= maxShift; shift++) {
                // subtitle shown at media bin k comes from indicator at k - shift
                double score = 0;
                int base = maxShift - shift;
                for (int k = 0; k < coarseLen; k++) {
                    if (ind[base + k] != 0) score += xc[k];
                }
                sum += score;
                sumSq += score * score;
                count++;
                if (score > scaleBest[si]) {
                    scaleBest[si] = score;
                    scaleShift[si] = shift;
                }
            }
        }
        double mean = sum / count;
        double std = Math.sqrt(Math.max(1e-12, sumSq / count - mean * mean));

        // Over a short window a small speed change looks like a plain delay, so a scale other than 1
        // must clearly beat scale 1 to be chosen. SCALES[0] is 1.
        int bestIndex = 0;
        for (int si = 1; si < SCALES.length; si++) {
            if (scaleBest[si] > scaleBest[bestIndex]) bestIndex = si;
        }
        if (bestIndex != 0 && scaleBest[bestIndex] - scaleBest[0] < SCALE_PRIOR_STD * std) bestIndex = 0;
        final double bestScale = SCALES[bestIndex];
        final double bestScore = scaleBest[bestIndex];
        final int bestShift = scaleShift[bestIndex];

        // --- Fine refinement around the best coarse candidate ----------------------------------------
        final long coarseOffset = (long) bestShift * COARSE_MS;
        final int fineSteps = 4 * COARSE_MS / FRAME_MS + 1;
        double[] fineScores = new double[fineSteps];
        double bestFine = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < fineSteps; i++) {
            long off = coarseOffset - 2 * COARSE_MS + (long) i * FRAME_MS;
            double score = 0;
            for (int k = 0; k < fineLen; k++) {
                if (!fineValid[k]) continue;
                long m = t0 + (long) k * FRAME_MS + FRAME_MS / 2;
                if (cues.coversAt((m - off) / bestScale)) score += x[k];
            }
            fineScores[i] = score;
            bestFine = Math.max(bestFine, score);
        }
        // Speech usually fills only part of a cue, so the score has a plateau: take its middle.
        final double plateau = bestFine - 0.02 * Math.abs(bestFine);
        int first = -1, last = -1;
        for (int i = 0; i < fineSteps; i++) {
            if (fineScores[i] == bestFine) {
                // grow the plateau around the maximum
                first = i;
                while (first > 0 && fineScores[first - 1] >= plateau) first--;
                last = i;
                while (last < fineSteps - 1 && fineScores[last + 1] >= plateau) last++;
                break;
            }
        }
        final long bestOffset = coarseOffset - 2 * COARSE_MS + (long) ((first + last) / 2.0 * FRAME_MS);

        int covered = 0;
        for (int k = 0; k < fineLen; k++) {
            if (!fineValid[k]) continue;
            long m = t0 + (long) k * FRAME_MS + FRAME_MS / 2;
            if (cues.coversAt((m - bestOffset) / bestScale)) covered++;
        }

        Result r = new Result();
        r.scale = bestScale;
        r.offsetMs = bestOffset;
        r.confidence = (bestScore - mean) / std;
        r.coveredSeconds = valid * FRAME_MS / 1000.0;
        r.cueCoverage = covered / (double) valid;
        return r;
    }

    /** Removes the local mean (moving window) and scales to unit variance; invalid frames become 0. */
    static double[] detrendAndNormalize(double[] v, boolean[] valid, int window) {
        int len = v.length;
        double[] prefix = new double[len + 1];
        int[] prefixCount = new int[len + 1];
        for (int i = 0; i < len; i++) {
            prefix[i + 1] = prefix[i] + (valid[i] ? v[i] : 0);
            prefixCount[i + 1] = prefixCount[i] + (valid[i] ? 1 : 0);
        }
        double[] out = new double[len];
        int half = window / 2;
        double s = 0, ss = 0;
        int c = 0;
        for (int i = 0; i < len; i++) {
            if (!valid[i]) continue;
            int a = Math.max(0, i - half), b = Math.min(len, i + half + 1);
            int cnt = prefixCount[b] - prefixCount[a];
            double localMean = (prefix[b] - prefix[a]) / cnt;
            out[i] = v[i] - localMean;
            s += out[i];
            ss += out[i] * out[i];
            c++;
        }
        if (c == 0) return out;
        double mean = s / c;
        double std = Math.sqrt(Math.max(1e-12, ss / c - mean * mean));
        for (int i = 0; i < len; i++) {
            if (valid[i]) {
                // Clip so a few very loud frames (explosions, music hits) cannot dominate.
                out[i] = Math.max(-3, Math.min(3, (out[i] - mean) / std));
            }
        }
        return out;
    }

    private static long floorTo(long v, long step) {
        return Math.floorDiv(v, step) * step;
    }

    /** Subtitle cue intervals with fast "is a cue on screen at time t" lookups. */
    public static final class Cues {
        private final long[] start;
        private final long[] end;
        /** Running maximum of end times, so overlapping cues are handled. */
        private final long[] maxEnd;

        public Cues(long[] startMs, long[] endMs) {
            Integer[] order = new Integer[startMs.length];
            for (int i = 0; i < order.length; i++) order[i] = i;
            Arrays.sort(order, (a, b) -> Long.compare(startMs[a], startMs[b]));
            start = new long[order.length];
            end = new long[order.length];
            maxEnd = new long[order.length];
            long running = Long.MIN_VALUE;
            for (int i = 0; i < order.length; i++) {
                start[i] = startMs[order[i]];
                end[i] = endMs[order[i]];
                running = Math.max(running, end[i]);
                maxEnd[i] = running;
            }
        }

        public int size() {
            return start.length;
        }

        public boolean coversAt(double t) {
            // last cue starting at or before t
            int lo = 0, hi = start.length - 1, idx = -1;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                if (start[mid] <= t) {
                    idx = mid;
                    lo = mid + 1;
                } else {
                    hi = mid - 1;
                }
            }
            if (idx < 0) return false;
            if (maxEnd[idx] <= t) return false;
            // some cue up to idx ends after t; check backwards (cues rarely overlap much)
            for (int i = idx; i >= 0 && maxEnd[i] > t; i--) {
                if (end[i] > t) return true;
            }
            return false;
        }
    }
}
