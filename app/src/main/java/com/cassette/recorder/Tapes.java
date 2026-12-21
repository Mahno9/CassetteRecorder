package com.cassette.recorder;

import android.content.Context;
import android.media.MediaMetadataRetriever;

import java.io.File;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Хранилище записей: Android/data/com.cassette.recorder/files/Tapes/*.m4a */
final class Tapes {

    private static final String PREFIX = "Tape_";
    private static final String EXT = ".m4a";
    private static final String STAMP = "yyyy-MM-dd_HH-mm-ss";
    private static final Map<String, Long> durations = new HashMap<>();

    private Tapes() {
    }

    static File dir(Context c) {
        File base = c.getExternalFilesDir(null);
        if (base == null) base = c.getFilesDir();
        File d = new File(base, "Tapes");
        if (!d.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
        }
        return d;
    }

    static String fileNameFor(Date d) {
        return PREFIX + new SimpleDateFormat(STAMP, Locale.US).format(d) + EXT;
    }

    static String labelFor(Date d) {
        return new SimpleDateFormat("d MMMM, HH:mm", Locale.getDefault()).format(d);
    }

    static List<File> list(Context c, File exclude) {
        File[] fs = dir(c).listFiles();
        List<File> out = new ArrayList<>();
        if (fs != null) {
            for (File f : fs) {
                if (f.isFile() && f.getName().endsWith(EXT) && f.length() > 0 && !f.equals(exclude)) {
                    out.add(f);
                }
            }
        }
        Collections.sort(out, (a, b) -> Long.compare(dateOf(b).getTime(), dateOf(a).getTime()));
        return out;
    }

    static Date dateOf(File f) {
        String n = f.getName();
        if (n.startsWith(PREFIX) && n.endsWith(EXT)) {
            try {
                Date d = new SimpleDateFormat(STAMP, Locale.US)
                        .parse(n.substring(PREFIX.length(), n.length() - EXT.length()));
                if (d != null) return d;
            } catch (ParseException ignored) {
            }
        }
        return new Date(f.lastModified());
    }

    static String title(File f) {
        return new SimpleDateFormat("d MMM yyyy, HH:mm", Locale.getDefault()).format(dateOf(f));
    }

    static long durationMs(File f) {
        String key = f.getAbsolutePath() + "@" + f.lastModified();
        Long cached = durations.get(key);
        if (cached != null) return cached;
        long ms = 0;
        MediaMetadataRetriever m = new MediaMetadataRetriever();
        try {
            m.setDataSource(f.getAbsolutePath());
            String s = m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (s != null) ms = Long.parseLong(s);
        } catch (Exception ignored) {
        } finally {
            try {
                m.release();
            } catch (Exception ignored) {
            }
        }
        durations.put(key, ms);
        return ms;
    }

    static String formatMs(long ms) {
        long s = Math.max(0, ms) / 1000;
        long h = s / 3600, m = (s / 60) % 60, sec = s % 60;
        return h > 0
                ? String.format(Locale.US, "%d:%02d:%02d", h, m, sec)
                : String.format(Locale.US, "%02d:%02d", m, sec);
    }
}
