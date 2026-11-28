package dev.dworks.apps.anexplorer.misc;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.Normalizer;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dev.dworks.apps.anexplorer.BuildConfig;

/**
 * Looks up the poster of a movie or show on TMDB from its file name, so videos show a cover
 * instead of a frame. Posters are kept in the cache folder, misses too, so each title is asked
 * for once. With no key in the build, or no network, it returns nothing and the frame is used.
 */
public final class TmdbPosters {

    private static final String IMAGES = "https://image.tmdb.org/t/p/w342";
    private static final int TIMEOUT = 8000;
    private static final int MAX_POSTER = 2 * 1024 * 1024;
    private static final String FOLDER = "tmdb";
    private static final String MISS = ".miss";
    private static final String URL_EXT = ".url";
    private static final String CACHE_VERSION = ".posters-v3";
    /** Votes a film needs to be trusted from a bare name with no year, like Up.mp4 */
    private static final int MIN_VOTES_WITHOUT_YEAR = 100;

    private static final Pattern YEAR = Pattern.compile("[ ._\\-\\[(]+((?:19|20)\\d{2})(?![0-9])");
    private static final Pattern TAGS = Pattern.compile(
            "[ ._\\-\\[(]+(?:2160p|1080[pi]|720p|480p|4k|uhd|bluray|blu-ray|brrip|bdrip|web-?dl|webrip|"
                    + "hdtv|dvdrip|hdrip|x26[45]|h\\.?26[45]|hevc|xvid|aac|ac3|dts|remux|proper|repack|"
                    + "extended|unrated|multi|dual)(?![0-9a-z]).*$",
            Pattern.CASE_INSENSITIVE);

    private static boolean sCacheChecked;

    private TmdbPosters() {
    }

    /**
     * The poster cache. Posters fetched before results had to match the title are dropped once,
     * as some were of whatever film TMDB's loose search put first.
     */
    private static synchronized File folder(Context context) {
        final File folder = new File(context.getCacheDir(), FOLDER);
        if (!sCacheChecked) {
            sCacheChecked = true;
            final File marker = new File(folder, CACHE_VERSION);
            if (!marker.isFile()) {
                final File[] old = folder.listFiles((dir, name) -> name.endsWith(".jpg") || name.endsWith(URL_EXT));
                for (int i = 0; old != null && i < old.length; i++) {
                    old[i].delete();
                }
                try {
                    if (folder.isDirectory() || folder.mkdirs()) {
                        marker.createNewFile();
                    }
                } catch (IOException ignored) {
                }
            }
        }
        return folder;
    }

    public static boolean isEnabled() {
        return !TextUtils.isEmpty(BuildConfig.TMDB_API_KEY);
    }

    /** What the cache knows about a video: asked and found, asked and not found, or not asked yet */
    public static final int UNKNOWN = 0;
    public static final int RECOGNIZED = 1;
    public static final int UNRECOGNIZED = 2;

    /** The title, year and cache key that a file name stands for */
    private static final class Query {
        boolean show;
        String title;
        String year;
        String key;
    }

    private static Query parse(String fileName) {
        if (fileName == null || fileName.isEmpty()) {
            return null;
        }
        final String base = fileName.contains(".") ? fileName.substring(0, fileName.lastIndexOf('.')) : fileName;
        final EpisodeName episode = EpisodeName.parse(base);
        final Query q = new Query();
        q.show = episode != null;
        String title;
        if (q.show) {
            title = episode.show;
        } else {
            title = base;
            final Matcher y = YEAR.matcher(title);
            if (y.find() && y.start() > 0) {
                q.year = y.group(1);
                title = title.substring(0, y.start());
            }
        }
        title = TAGS.matcher(title).replaceFirst("").replace('.', ' ').replace('_', ' ').trim();
        if (title.length() < 2) {
            return null;
        }
        q.title = title;
        q.key = key(q.show, title, q.year);
        return q;
    }

    /** The clean title a file name stands for, like Sintel for Sintel.2010.1080p.mkv, or the name itself when unclear */
    public static String title(String fileName) {
        final Query q = parse(fileName);
        return q == null ? fileName : q.title;
    }

    /** The year in a movie file name, or null when it isn't clear */
    public static String year(String fileName) {
        final Query q = parse(fileName);
        return q == null ? null : q.year;
    }

    /** The cache key for a title, also used for the metadata cache */
    static String key(boolean show, String title, String year) {
        return (show ? "tv-" : "movie-")
                + title.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-")
                + (year == null ? "" : "-" + year);
    }

    /** Reads the cache only, so it is safe to call while listing */
    public static int status(Context context, String fileName) {
        final Query q = isEnabled() ? parse(fileName) : null;
        if (q == null) {
            return UNRECOGNIZED;
        }
        final File folder = folder(context);
        if (new File(folder, q.key + ".jpg").isFile()) {
            return RECOGNIZED;
        }
        return new File(folder, q.key + MISS).isFile() ? UNRECOGNIZED : UNKNOWN;
    }

    /** Asks TMDB if the cache doesn't know yet. Blocks on the network, so call it off the main thread. */
    public static int resolve(Context context, String fileName) {
        load(context, fileName);
        return status(context, fileName);
    }

    /** @return the poster for the video's file name, or null when there is none or it can't be fetched */
    public static Bitmap load(Context context, String fileName) {
        final Query q = isEnabled() ? parse(fileName) : null;
        if (q == null) {
            return null;
        }
        final File folder = folder(context);
        final File file = new File(folder, q.key + ".jpg");
        final File miss = new File(folder, q.key + MISS);
        if (file.isFile()) {
            return BitmapFactory.decodeFile(file.getPath());
        }
        if (miss.isFile() || !(folder.isDirectory() || folder.mkdirs())) {
            return null;
        }
        try {
            final String path = findPosterPath(q.show, q.title, q.year);
            final byte[] bytes = path == null ? null : download(IMAGES + path);
            if (bytes == null) {
                miss.createNewFile();
                return null;
            }
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(bytes);
            }
            try (FileOutputStream out = new FileOutputStream(new File(folder, q.key + URL_EXT))) {
                out.write((IMAGES + path).getBytes("UTF-8"));
            }
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        } catch (Exception e) {
            // A network error is not remembered, the next listing tries again
            return null;
        }
    }

    /**
     * The TMDB address of the poster, for the launcher, which can't read this app's cache.
     * Blocks on the network when only the image was cached, so call it off the main thread.
     * @return null when there is no poster
     */
    public static String posterUrl(Context context, String fileName) {
        final Query q = isEnabled() ? parse(fileName) : null;
        if (q == null) {
            return null;
        }
        final File folder = folder(context);
        final File sidecar = new File(folder, q.key + URL_EXT);
        try {
            if (!sidecar.isFile()) {
                if (new File(folder, q.key + MISS).isFile()) {
                    return null;
                }
                final String path = findPosterPath(q.show, q.title, q.year);
                if (path == null || !(folder.isDirectory() || folder.mkdirs())) {
                    return null;
                }
                try (FileOutputStream out = new FileOutputStream(sidecar)) {
                    out.write((IMAGES + path).getBytes("UTF-8"));
                }
            }
            final byte[] bytes = new byte[(int) sidecar.length()];
            try (java.io.FileInputStream in = new java.io.FileInputStream(sidecar)) {
                return in.read(bytes) == bytes.length ? new String(bytes, "UTF-8") : null;
            }
        } catch (Exception e) {
            return null;
        }
    }

    private static String findPosterPath(boolean show, String title, String year) throws Exception {
        final Map<String, String> params = new LinkedHashMap<>();
        params.put("query", title);
        params.put("include_adult", "false");
        if (year != null) {
            params.put(show ? "first_air_date_year" : "year", year);
        }
        final JSONObject answer = TmdbApi.get("/search/" + (show ? "tv" : "movie"), params);
        final JSONArray results = answer == null ? null : answer.optJSONArray("results");
        for (int i = 0; results != null && i < results.length(); i++) {
            final JSONObject result = results.getJSONObject(i);
            final String poster = result.optString("poster_path", "");
            if (poster.startsWith("/") && matches(result, show, title, year)) {
                return poster;
            }
        }
        return null;
    }

    /**
     * Whether a search result is the title the file name gives. TMDB's search answers almost any
     * query, so without this a recording named r2.mp4 gets the poster of R2-D2. A bare name with
     * no year, like r12.mp4 or Holiday.mp4, often is also the exact title of some little-known
     * film, so then only a well-known one counts.
     */
    static boolean matches(JSONObject result, boolean show, String title, String year) {
        final String wanted = normalize(title);
        final boolean sameTitle = !wanted.isEmpty()
                && (wanted.equals(normalize(result.optString(show ? "name" : "title")))
                || wanted.equals(normalize(result.optString(show ? "original_name" : "original_title"))));
        return sameTitle && (show || year != null || result.optInt("vote_count") >= MIN_VOTES_WITHOUT_YEAR);
    }

    /** Lord.of.the.Rings and The Lord of the Rings: compared without case, accents, punctuation or a leading The */
    private static String normalize(String title) {
        final String lower = Normalizer.normalize(title.toLowerCase(Locale.ROOT), Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "").replace("&", " and ").trim();
        return lower.replaceFirst("^the\\s+", "").replaceAll("[^\\p{L}\\p{N}]+", "");
    }

    private static byte[] download(String url) throws IOException {
        final HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(TIMEOUT);
        conn.setReadTimeout(TIMEOUT);
        try {
            if (conn.getResponseCode() != 200) {
                throw new IOException("TMDB image answered " + conn.getResponseCode());
            }
            return read(conn.getInputStream(), MAX_POSTER);
        } finally {
            conn.disconnect();
        }
    }

    private static byte[] read(InputStream in, int max) throws IOException {
        try (InputStream stream = in) {
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            final byte[] buffer = new byte[8192];
            int n;
            while ((n = stream.read(buffer)) > 0) {
                out.write(buffer, 0, n);
                if (out.size() > max) {
                    throw new IOException("Response too large");
                }
            }
            return out.toByteArray();
        }
    }
}
