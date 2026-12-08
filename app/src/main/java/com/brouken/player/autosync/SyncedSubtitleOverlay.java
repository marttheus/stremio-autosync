package com.brouken.player.autosync;

import android.os.Handler;
import android.os.Looper;
import android.text.Html;
import android.text.Spanned;

import androidx.media3.common.text.Cue;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.ui.SubtitleView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Draws a downloaded subtitle itself, on its own {@link SubtitleView}, so its timing can be changed at
 * any moment without reloading the media (which would make playback stutter).
 *
 * Media time m shows the cues active at subtitle time t = (m - offset) / scale.
 */
@UnstableApi
public final class SyncedSubtitleOverlay {

    private static final long TICK_MS = 40;

    /** Current playback position, or a negative value if there is no player. */
    public interface Clock {
        long positionMs();
    }

    private final SubtitleView view;
    private final Clock player;
    private final List<SrtFile.Cue> cues;
    private final List<CharSequence> texts = new ArrayList<>();
    private final Handler handler = new Handler(Looper.getMainLooper());

    private volatile double scale = 1;
    private volatile long offsetMs;
    private boolean active;
    /** Nothing is drawn until a timing has been found: no subtitle is better than an unsynced one. */
    private volatile boolean synced;
    private int shownFrom = -1, shownTo = -1;

    public SyncedSubtitleOverlay(SubtitleView view, Clock player, SrtFile srt) {
        this.view = view;
        this.player = player;
        this.cues = srt.cues;
        for (SrtFile.Cue cue : cues) texts.add(toStyledText(cue.text));
    }

    public SubtitleView getView() {
        return view;
    }

    public void setTiming(double scale, long offsetMs) {
        this.scale = scale;
        this.offsetMs = offsetMs;
        this.synced = true;
        shownFrom = shownTo = -2; // force a redraw
    }

    public double getScale() {
        return scale;
    }

    public long getOffsetMs() {
        return offsetMs;
    }

    public void setActive(boolean active) {
        if (this.active == active) return;
        this.active = active;
        handler.removeCallbacks(tick);
        if (active) {
            shownFrom = shownTo = -2;
            handler.post(tick);
        } else {
            view.setCues(Collections.emptyList());
        }
    }

    public boolean isActive() {
        return active;
    }

    public void release() {
        setActive(false);
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!active) return;
            long position = player.positionMs();
            if (position >= 0) update(position);
            handler.postDelayed(this, TICK_MS);
        }
    };

    public void setUnsynced() {
        synced = false;
        shownFrom = shownTo = -2;
    }

    public boolean isSynced() {
        return synced;
    }

    private void update(long positionMs) {
        if (!synced) {
            if (shownFrom != -1 || shownTo != -1) {
                shownFrom = shownTo = -1;
                view.setCues(Collections.emptyList());
            }
            return;
        }
        double t = (positionMs - offsetMs) / scale;
        // cues on screen at subtitle time t (usually 0 or 1, sometimes 2)
        int from = -1, to = -1;
        int i = lastStartingAtOrBefore(t);
        for (int k = Math.max(0, i - 3); k <= i && k < cues.size(); k++) {
            SrtFile.Cue c = cues.get(k);
            if (c.startMs <= t && t < c.endMs) {
                if (from < 0) from = k;
                to = k;
            }
        }
        if (from == shownFrom && to == shownTo) return;
        shownFrom = from;
        shownTo = to;
        if (from < 0) {
            view.setCues(Collections.emptyList());
            return;
        }
        List<Cue> list = new ArrayList<>();
        for (int k = from; k <= to; k++) {
            SrtFile.Cue c = cues.get(k);
            if (c.startMs <= t && t < c.endMs) list.add(new Cue.Builder().setText(texts.get(k)).build());
        }
        view.setCues(list);
    }

    private int lastStartingAtOrBefore(double t) {
        int lo = 0, hi = cues.size() - 1, idx = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (cues.get(mid).startMs <= t) {
                idx = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return idx;
    }

    /** SRT text with basic tags (&lt;i&gt;, &lt;b&gt;, &lt;u&gt;, &lt;font&gt;) to styled text. */
    @SuppressWarnings("deprecation")
    static CharSequence toStyledText(String text) {
        String t = text.replaceAll("\\{\\\\[^}]*\\}", ""); // ASS override tags sometimes found in SRT
        if (!t.contains("<")) return t;
        String html = t.replace("\n", "<br>");
        Spanned spanned = android.os.Build.VERSION.SDK_INT >= 24
                ? Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY)
                : Html.fromHtml(html);
        return spanned;
    }
}
