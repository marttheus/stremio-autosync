package com.brouken.player.autosync;

import java.io.File;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.BufferedWriter;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Minimal SubRip reader / writer that keeps cue text untouched. Pure Java, no Android. */
public final class SrtFile {

    private static final Pattern TIMING = Pattern.compile(
            "(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{1,3})\\s*-->\\s*(\\d{1,2}):(\\d{2}):(\\d{2})[,.](\\d{1,3})(.*)");

    public static final class Cue {
        public long startMs;
        public long endMs;
        public String text;
        String extra; // anything after the end time (positioning)
    }

    public final List<Cue> cues = new ArrayList<>();

    public static SrtFile read(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int r;
            while ((r = in.read(buf)) != -1) out.write(buf, 0, r);
            return parse(new String(out.toByteArray(), StandardCharsets.UTF_8));
        }
    }

    public static SrtFile parse(String content) {
        SrtFile srt = new SrtFile();
        if (!content.isEmpty() && content.charAt(0) == 0xFEFF) content = content.substring(1); // BOM
        String[] lines = content.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        Cue current = null;
        StringBuilder text = new StringBuilder();
        for (String line : lines) {
            Matcher m = TIMING.matcher(line.trim());
            if (m.matches()) {
                if (current != null) finish(srt, current, text);
                current = new Cue();
                current.startMs = toMs(m.group(1), m.group(2), m.group(3), m.group(4));
                current.endMs = toMs(m.group(5), m.group(6), m.group(7), m.group(8));
                current.extra = m.group(9);
                text.setLength(0);
            } else if (current != null) {
                text.append(line).append('\n');
            }
        }
        if (current != null) finish(srt, current, text);
        java.util.Collections.sort(srt.cues, (a, b) -> Long.compare(a.startMs, b.startMs));
        return srt;
    }

    private static void finish(SrtFile srt, Cue cue, StringBuilder text) {
        String t = text.toString();
        // drop the trailing blank line and the next cue's index number, if captured
        t = t.replaceFirst("\\n\\s*\\d+\\s*\\n*$", "\n").replaceAll("\\s+$", "");
        cue.text = t;
        if (cue.endMs > cue.startMs && !t.isEmpty()) srt.cues.add(cue);
    }

    private static long toMs(String h, String m, String s, String ms) {
        String msPadded = (ms + "00").substring(0, 3);
        return ((Long.parseLong(h) * 60 + Long.parseLong(m)) * 60 + Long.parseLong(s)) * 1000 + Long.parseLong(msPadded);
    }

    public SubtitleAligner.Cues toCues() {
        long[] s = new long[cues.size()], e = new long[cues.size()];
        for (int i = 0; i < cues.size(); i++) {
            s[i] = cues.get(i).startMs;
            e[i] = cues.get(i).endMs;
        }
        return new SubtitleAligner.Cues(s, e);
    }

    /** Writes the cues with media time = scale * t + offset (cues ending before 0 are dropped). */
    public void writeTransformed(File file, double scale, long offsetMs) throws IOException {
        try (Writer w = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8))) {
            int index = 1;
            for (Cue cue : cues) {
                long start = Math.round(scale * cue.startMs) + offsetMs;
                long end = Math.round(scale * cue.endMs) + offsetMs;
                if (end <= 0) continue;
                start = Math.max(0, start);
                w.write(index++ + "\n" + format(start) + " --> " + format(end)
                        + (cue.extra == null ? "" : cue.extra) + "\n" + cue.text + "\n\n");
            }
        }
    }

    static String format(long ms) {
        return String.format(Locale.ROOT, "%02d:%02d:%02d,%03d",
                ms / 3_600_000, (ms / 60_000) % 60, (ms / 1000) % 60, ms % 1000);
    }
}
