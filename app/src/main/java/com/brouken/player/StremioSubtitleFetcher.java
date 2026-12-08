package com.brouken.player;

import android.net.Uri;
import android.util.Log;
import android.widget.Toast;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Finds subtitles for a video opened from Stremio, which passes no subtitles to external players.
 *
 * Stremio hands over only a URL on its local streaming server, e.g.
 * http://127.0.0.1:11470/&lt;infoHash&gt;/Show%20S02E09%201080p.mkv. From that we:
 *  1. parse title / year / season / episode from the file name,
 *  2. resolve the IMDb id with Cinemeta (Stremio's public metadata addon),
 *  3. ask the streaming server for the OpenSubtitles hash of the file,
 *  4. query the public OpenSubtitles v3 Stremio addon (same source as the user's addon, no API key),
 *  5. download the preferred-language subtitles and attach them to the playing media item.
 */
class StremioSubtitleFetcher {

    static final String TAG = "StremioSubs";

    private static final String CINEMETA = "https://v3-cinemeta.strem.io";
    private static final String OPENSUBTITLES = "https://opensubtitles-v3.strem.io";

    /** Text languages the track selector should prefer for videos from Stremio. */
    static final String[] PREFERRED_TEXT_LANGUAGES = {"pt"};

    /** Which OpenSubtitles languages to load, in order. */
    private static final LanguageGroup[] LANGUAGE_GROUPS = {
            // Brazilian and European Portuguese ranked together: matching the release matters more than the variant.
            // Only the best match is offered: others are timed for other releases and would be out of sync.
            new LanguageGroup(Arrays.asList("pob", "por"), 1, "pt", "PT", true),
    };

    static class LanguageGroup {
        final List<String> codes;
        final int max;
        final String mediaLanguage;
        final String shortName;
        final boolean preferred;

        LanguageGroup(List<String> codes, int max, String mediaLanguage, String shortName, boolean preferred) {
            this.codes = codes;
            this.max = max;
            this.mediaLanguage = mediaLanguage;
            this.shortName = shortName;
            this.preferred = preferred;
        }
    }

    /** Release tokens that say which encode a subtitle was timed for. */
    private static final Set<String> SOURCE_TOKENS = new HashSet<>(Arrays.asList(
            "web", "webdl", "webrip", "amzn", "nf", "dsnp", "hmax", "atvp", "bluray", "bdrip", "brrip", "remux",
            "hdtv", "pdtv", "dvdrip", "dvd", "xvid", "2160p", "1080p", "720p", "480p", "x264", "x265", "hevc", "h264"));

    private final PlayerActivity activity;
    private final Uri videoUri;
    private final OkHttpClient client;
    private volatile boolean delivered;

    private boolean isCurrent() {
        return !activity.isFinishing() && videoUri.equals(activity.mPrefs.mediaUri);
    }

    StremioSubtitleFetcher(PlayerActivity activity, Uri videoUri) {
        this.activity = activity;
        this.videoUri = videoUri;
        this.client = new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(45, TimeUnit.SECONDS)
                .build();
    }

    /** True for URLs served by a Stremio streaming server (local or remote). */
    static boolean isStremioStream(Uri uri) {
        if (uri == null || uri.getScheme() == null || !uri.getScheme().startsWith("http")) return false;
        if (uri.getPort() != 11470 && uri.getPort() != 12470) return false;
        List<String> segments = uri.getPathSegments();
        return segments.size() >= 2 && segments.get(0).matches("(?i)[0-9a-f]{40}");
    }

    void start() {
        new Thread(() -> {
            try {
                run();
            } catch (Exception e) {
                Log.e(TAG, "subtitle search failed", e);
            }
            if (!delivered) {
                // Playback is held while subtitles are looked for: release it.
                activity.runOnUiThread(() -> {
                    if (isCurrent()) activity.onStremioSubtitlesFailed();
                });
            }
        }, "StremioSubtitleFetcher").start();
    }

    private void run() throws Exception {
        final String fileName = videoUri.getLastPathSegment();
        final List<ParsedName> candidates = ParsedName.candidates(fileName);
        Log.i(TAG, "file=" + fileName + " -> " + candidates);
        if (candidates.isEmpty()) return;

        ParsedName parsed = null;
        String imdbId = null;
        for (ParsedName candidate : candidates) {
            imdbId = findImdbId(candidate);
            if (imdbId != null) {
                parsed = candidate;
                break;
            }
        }
        Log.i(TAG, "imdb=" + imdbId + " for " + parsed);
        if (imdbId == null) {
            toast("Legendas: título não encontrado (" + candidates.get(0).title + ")");
            return;
        }

        String hash = null;
        long size = -1;
        try {
            JSONObject hashJson = getJson(serverBase() + "/opensubHash?videoUrl=" + Uri.encode(videoUri.toString()));
            JSONObject result = hashJson.optJSONObject("result");
            if (result != null) {
                hash = result.optString("hash", null);
                size = result.optLong("size", -1);
            }
        } catch (Exception e) {
            Log.w(TAG, "opensubHash failed: " + e);
        }
        Log.i(TAG, "hash=" + hash + " size=" + size);

        final String type = parsed.isSeries() ? "series" : "movie";
        final String id = parsed.isSeries() ? imdbId + ":" + parsed.season + ":" + parsed.episode : imdbId;
        StringBuilder extra = new StringBuilder();
        if (hash != null) extra.append("videoHash=").append(Uri.encode(hash)).append('&');
        if (size > 0) extra.append("videoSize=").append(size).append('&');
        extra.append("filename=").append(Uri.encode(fileName));
        final String url = OPENSUBTITLES + "/subtitles/" + type + "/" + Uri.encode(id, ":") + "/" + extra + ".json";

        JSONArray subtitles = getJson(url).optJSONArray("subtitles");
        if (subtitles == null || subtitles.length() == 0) {
            toast("Legendas: nenhuma encontrada");
            return;
        }

        final List<MediaItem.SubtitleConfiguration> configs = new ArrayList<>();
        int preferredCount = 0;
        File dir = new File(activity.getCacheDir(), "stremio-subs");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        clearDir(dir);

        final Set<String> fileTokens = tokens(fileName);
        for (LanguageGroup group : LANGUAGE_GROUPS) {
            // Candidates of this group, best match for the playing release first.
            List<JSONObject> matches = new ArrayList<>();
            for (int i = 0; i < subtitles.length(); i++) {
                JSONObject sub = subtitles.getJSONObject(i);
                if (group.codes.contains(sub.optString("lang"))) {
                    sub.put("_order", i);
                    sub.put("_score", releaseScore(sub, fileTokens, group));
                    matches.add(sub);
                }
            }
            Collections.sort(matches, (a, b) -> {
                int c = Double.compare(b.optDouble("_score"), a.optDouble("_score"));
                return c != 0 ? c : Integer.compare(a.optInt("_order"), b.optInt("_order"));
            });

            int n = 0;
            for (JSONObject sub : matches) {
                if (n >= group.max) break;
                String lang = sub.optString("lang");
                String subId = sub.optString("id", String.valueOf(sub.optInt("_order")));
                File file = new File(dir, lang + "-" + subId + ".srt");
                try {
                    download(sub.getString("url"), file);
                } catch (Exception e) {
                    Log.w(TAG, "download failed " + sub.optString("url") + ": " + e);
                    continue;
                }
                n++;
                applyTestShift(file);
                String release = releaseName(sub);
                // The player already shows the language; mark only the Brazilian variant.
                String label = ("pob".equals(lang) ? "BR · " : "") + (release.isEmpty() ? group.shortName : release);
                boolean isDefault = n == 1 && group.preferred;
                if (group.preferred) preferredCount++;
                Log.i(TAG, "sub " + lang + " score=" + sub.optDouble("_score") + " " + release);
                configs.add(new MediaItem.SubtitleConfiguration.Builder(Uri.fromFile(file))
                        .setMimeType(MimeTypes.APPLICATION_SUBRIP)
                        .setLanguage(group.mediaLanguage)
                        .setLabel(label)
                        .setRoleFlags(C.ROLE_FLAG_SUBTITLE)
                        .setSelectionFlags(isDefault ? C.SELECTION_FLAG_DEFAULT : 0)
                        .build());
            }
        }
        Log.i(TAG, "loaded " + configs.size() + " subtitles (" + preferredCount + " preferred)");
        if (configs.isEmpty()) {
            toast("Legendas: nenhuma em português");
            return;
        }

        final int found = preferredCount;
        delivered = true;
        activity.runOnUiThread(() -> {
            if (!isCurrent()) return; // another video was opened meanwhile
            activity.onStremioSubtitles(configs);
            Toast.makeText(activity, found > 0
                    ? "Legendas: " + found + " em português"
                    : "Legendas: só em inglês", Toast.LENGTH_SHORT).show();
        });
    }

    private String findImdbId(ParsedName parsed) throws Exception {
        final String type = parsed.isSeries() ? "series" : "movie";
        JSONArray metas;
        try {
            metas = getJson(CINEMETA + "/catalog/" + type + "/top/search=" + Uri.encode(parsed.title) + ".json")
                    .optJSONArray("metas");
        } catch (Exception e) {
            Log.w(TAG, "cinemeta search failed: " + e);
            return null;
        }
        if (metas == null || metas.length() == 0) return null;
        final String wanted = normalize(parsed.title);
        String best = null;
        // A guessed interpretation (strict) needs at least a partial name match.
        int bestScore = parsed.strict ? 0 : -1;
        for (int i = 0; i < metas.length(); i++) {
            JSONObject meta = metas.getJSONObject(i);
            String id = meta.optString("imdb_id", meta.optString("id"));
            if (!id.startsWith("tt")) continue;
            int score = 0;
            // Names differ between releases and Cinemeta ("Tengen Toppa Gurren Lagann" vs "Gurren Lagann",
            // "Frieren" vs "Frieren: Beyond Journey's End"), so containment also counts.
            String name = normalize(meta.optString("name"));
            if (name.equals(wanted)) score += 3;
            else if (!name.isEmpty() && (name.contains(wanted) || wanted.contains(name))) score += 2;
            if (parsed.year != null && meta.optString("releaseInfo").startsWith(parsed.year)) score += 1;
            if (score > bestScore) {
                bestScore = score;
                best = id;
            }
        }
        return best;
    }

    private String serverBase() {
        return videoUri.getScheme() + "://" + videoUri.getEncodedAuthority();
    }

    private JSONObject getJson(String url) throws Exception {
        Log.d(TAG, "GET " + url);
        Request request = new Request.Builder().url(url).build();
        try (Response response = client.newCall(request).execute()) {
            ResponseBody body = response.body();
            if (!response.isSuccessful() || body == null) throw new IOException("HTTP " + response.code() + " " + url);
            return new JSONObject(body.string());
        }
    }

    private void download(String url, File file) throws IOException {
        Request request = new Request.Builder().url(url).build();
        try (Response response = client.newCall(request).execute()) {
            ResponseBody body = response.body();
            if (!response.isSuccessful() || body == null) throw new IOException("HTTP " + response.code());
            byte[] bytes = body.bytes();
            if (bytes.length == 0 || bytes.length > 2_000_000) throw new IOException("bad size " + bytes.length);
            try (FileOutputStream os = new FileOutputStream(file)) {
                os.write(bytes);
            }
        }
    }

    /**
     * Testing aid: `adb shell setprop debug.autosync.shift 5000` makes every downloaded subtitle 5 s late
     * (and `debug.autosync.scale 1.0427` stretches it), to check that auto-sync corrects it.
     */
    private static void applyTestShift(File file) {
        try {
            Class<?> props = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = props.getMethod("get", String.class, String.class);
            long shift = Long.parseLong((String) get.invoke(null, "debug.autosync.shift", "0"));
            double scale = Double.parseDouble((String) get.invoke(null, "debug.autosync.scale", "1"));
            if (shift == 0 && scale == 1) return;
            com.brouken.player.autosync.SrtFile srt = com.brouken.player.autosync.SrtFile.read(file);
            srt.writeTransformed(file, scale, shift);
            Log.i(TAG, "test shift applied: " + shift + " ms, scale " + scale);
        } catch (Exception e) {
            Log.w(TAG, "test shift: " + e);
        }
    }

    private void toast(String text) {
        Log.i(TAG, text);
        activity.runOnUiThread(() -> Toast.makeText(activity, text, Toast.LENGTH_SHORT).show());
    }

    private static void clearDir(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    static Set<String> tokens(String s) {
        Set<String> set = new HashSet<>();
        if (s == null) return set;
        String t = s.toLowerCase(Locale.ROOT)
                .replaceAll("web[\\s._-]?dl", "webdl")
                .replaceAll("web[\\s._-]?rip", "webrip")
                .replaceAll("blu[\\s._-]?ray", "bluray")
                .replaceAll("h[\\s._-]?26([45])", "h26$1");
        for (String part : t.split("[^\\p{L}\\p{N}]+")) {
            if (!part.isEmpty()) set.add(part);
        }
        return set;
    }

    /** How well a subtitle's release matches the playing file: same encode means same timing. */
    static double releaseScore(JSONObject sub, Set<String> fileTokens, LanguageGroup group) {
        Set<String> subTokens = tokens(sub.optString("movieReleaseName") + " " + sub.optString("subtitleFileName")
                + " " + sub.optString("releaseGroup"));
        double score = 0;
        boolean fileHasSource = false, sharedSource = false;
        for (String t : fileTokens) {
            boolean source = SOURCE_TOKENS.contains(t);
            if (source) fileHasSource = true;
            if (subTokens.contains(t)) {
                score += source ? 2 : 1;
                if (source) sharedSource = true;
            }
        }
        if (fileHasSource && !sharedSource) {
            for (String t : subTokens) {
                if (SOURCE_TOKENS.contains(t)) {
                    score -= 1; // timed for a different source
                    break;
                }
            }
        }
        if ("h".equals(sub.optString("m"))) score += 10; // matched by file hash
        if (group.codes.indexOf(sub.optString("lang")) == 0) score += 0.1; // tie-break: first code of the group
        return score;
    }

    static String releaseName(JSONObject sub) {
        String name = sub.optString("subtitleFileName", "");
        if (name.isEmpty()) name = sub.optString("movieReleaseName", "");
        name = name.replaceFirst("(?i)\\.(srt|sub|ass|ssa|vtt)$", "");
        return name.length() > 60 ? name.substring(0, 57) + "..." : name;
    }

    static String normalize(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", "");
    }

    /** Title / year / season / episode parsed from a release file name. */
    static class ParsedName {
        private static final Pattern SERIES = Pattern.compile(
                "^(.*?)[\\s._\\-\\[(]+(?:S(\\d{1,2})[\\s._-]?E(\\d{1,3})|(\\d{1,2})x(\\d{2,3}))(?!\\d)",
                Pattern.CASE_INSENSITIVE);
        private static final Pattern MOVIE_YEAR = Pattern.compile(
                "^(.*)[\\s._\\-\\[(]+((?:19|20)\\d{2})(?:[\\s._\\-\\])]|$)");
        private static final Pattern TRAILING_YEAR = Pattern.compile("^(.*?)[\\s(]+((?:19|20)\\d{2})\\)?$");
        private static final Pattern QUALITY = Pattern.compile(
                "(?i)[\\s._\\-\\[(]+(2160p|1080p|720p|480p|4k|uhd|web[\\s._-]?(dl|rip)?|bluray|blu-ray|brrip|bdrip|dvdrip|hdtv|x26[45]|h\\.?26[45]|hevc)\\b.*$");

        /** Anime style: "Title - 27", "Title 27v2", "Title EP27" (absolute episode number at the end). */
        private static final Pattern ABSOLUTE_EPISODE = Pattern.compile(
                "^(.*?)[\\s._]+(?:-[\\s._]*)?(?:E|EP|Ep\\.?|Episode[\\s._]*)?(\\d{1,4})(?:v\\d)?$",
                Pattern.CASE_INSENSITIVE);

        String title;
        String year;
        int season = -1;
        int episode = -1;
        /** A guess: only accept a Cinemeta result whose name matches at least partly. */
        boolean strict;

        boolean isSeries() {
            return season >= 0 && episode >= 0;
        }

        /** Interpretations of a file name, most likely first. */
        static List<ParsedName> candidates(String fileName) {
            List<ParsedName> list = new ArrayList<>();
            if (fileName == null) return list;
            ParsedName p = parse(fileName);
            if (p == null) return list;
            if (!p.isSeries() && p.year == null) {
                Matcher m = ABSOLUTE_EPISODE.matcher(p.title);
                if (m.find() && !m.group(1).trim().isEmpty()) {
                    ParsedName anime = new ParsedName();
                    anime.title = m.group(1).replaceAll("[\\s\\-]+$", "").trim();
                    anime.season = 1;
                    anime.episode = Integer.parseInt(m.group(2));
                    anime.strict = true;
                    list.add(anime);
                }
            }
            list.add(p);
            return list;
        }

        static ParsedName parse(String fileName) {
            if (fileName == null) return null;
            String name = fileName.replaceFirst("\\.[A-Za-z0-9]{2,4}$", "");
            // Release-group / checksum tags: "[Anipakku] Title 27 [1080p][ABCD1234]"
            name = name.replaceAll("\\[[^\\]]*\\]", " ")
                    .replaceAll("\\((?!(?:19|20)\\d{2}\\))[^)]*\\)", " ")
                    .replaceAll("\\s+", " ").trim();
            ParsedName p = new ParsedName();
            Matcher m = SERIES.matcher(name);
            String titlePart;
            if (m.find()) {
                titlePart = m.group(1);
                p.season = Integer.parseInt(m.group(2) != null ? m.group(2) : m.group(4));
                p.episode = Integer.parseInt(m.group(3) != null ? m.group(3) : m.group(5));
            } else {
                Matcher y = MOVIE_YEAR.matcher(name);
                if (y.find() && !y.group(1).trim().isEmpty()) {
                    titlePart = y.group(1);
                    p.year = y.group(2);
                } else {
                    titlePart = QUALITY.matcher(name).replaceFirst("");
                }
            }
            titlePart = titlePart.replaceAll("[._]+", " ").replaceAll("\\s+", " ").trim();
            Matcher ty = TRAILING_YEAR.matcher(titlePart);
            if (ty.find() && !ty.group(1).trim().isEmpty()) {
                titlePart = ty.group(1).trim();
                if (p.year == null) p.year = ty.group(2);
            }
            titlePart = titlePart.replaceAll("[\\s\\-(\\[]+$", "").trim();
            if (titlePart.isEmpty()) return null;
            p.title = titlePart;
            return p;
        }

        @Override
        public String toString() {
            return "title=" + title + " year=" + year + " s=" + season + " e=" + episode;
        }
    }
}
