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

/**
 * Хранилище записей: Android/data/com.cassette.recorder/files/Tapes/.
 *
 * Имя файла — единственный источник правды: {@code 2026-12-21_10-30-00[ Название].ogg}.
 * Метка времени в начале задаёт дату и порядок, остаток — название, которое дал пользователь.
 * Старые записи вида {@code Tape_2026-12-21_10-30-00.m4a} тоже понимаются.
 */
final class Tapes {

    static final String EXT_OGG = ".ogg";
    static final String EXT_M4A = ".m4a";

    private static final String LEGACY_PREFIX = "Tape_";
    private static final String STAMP = "yyyy-MM-dd_HH-mm-ss";
    private static final int STAMP_LEN = STAMP.length();
    private static final int MAX_TITLE = 80;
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

    static File file(Context c, String name) {
        return new File(dir(c), name);
    }

    static String fileNameFor(Date d, String ext) {
        return new SimpleDateFormat(STAMP, Locale.US).format(d) + ext;
    }

    static String labelFor(Date d) {
        return new SimpleDateFormat("d MMMM, HH:mm", Locale.getDefault()).format(d);
    }

    static boolean isTape(String name) {
        return name.endsWith(EXT_OGG) || name.endsWith(EXT_M4A);
    }

    static String ext(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot);
    }

    static String mime(String name) {
        return name.endsWith(EXT_OGG) ? "audio/ogg" : "audio/mp4";
    }

    static List<File> list(Context c, File exclude) {
        File[] fs = dir(c).listFiles();
        List<File> out = new ArrayList<>();
        if (fs != null) {
            for (File f : fs) {
                if (f.isFile() && isTape(f.getName()) && f.length() > 0 && !f.equals(exclude)) {
                    out.add(f);
                }
            }
        }
        Collections.sort(out, (a, b) -> Long.compare(dateOf(b).getTime(), dateOf(a).getTime()));
        return out;
    }

    /** Часть имени без расширения и без устаревшего префикса. */
    private static String stem(String name) {
        String s = name.substring(0, name.length() - ext(name).length());
        return s.startsWith(LEGACY_PREFIX) ? s.substring(LEGACY_PREFIX.length()) : s;
    }

    private static Date parseStamp(String stem) {
        if (stem.length() < STAMP_LEN) return null;
        try {
            return new SimpleDateFormat(STAMP, Locale.US).parse(stem.substring(0, STAMP_LEN));
        } catch (ParseException e) {
            return null;
        }
    }

    static Date dateOf(File f) {
        Date d = parseStamp(stem(f.getName()));
        return d != null ? d : new Date(f.lastModified());
    }

    /** Название, которое дал пользователь, или null. */
    static String customTitle(File f) {
        String s = stem(f.getName());
        if (parseStamp(s) == null) return s; // чужое имя файла — показываем как есть
        String rest = s.substring(STAMP_LEN).trim();
        return rest.isEmpty() ? null : rest;
    }

    static String dateText(File f) {
        return new SimpleDateFormat("d MMM yyyy, HH:mm", Locale.getDefault()).format(dateOf(f));
    }

    static String title(File f) {
        String t = customTitle(f);
        return t != null ? t : dateText(f);
    }

    /** Убирает из названия то, что нельзя в имени файла (и в облаке). */
    static String sanitize(String title) {
        if (title == null) return "";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < title.length(); i++) {
            char ch = title.charAt(i);
            if (ch < 0x20 || "/\\:*?\"<>|".indexOf(ch) >= 0) b.append(' ');
            else b.append(ch);
        }
        String s = b.toString().replaceAll("\\s+", " ").trim();
        while (s.startsWith(".")) s = s.substring(1).trim();
        if (s.length() > MAX_TITLE) s = s.substring(0, MAX_TITLE).trim();
        return s;
    }

    /**
     * Переименовывает запись. Пустое название возвращает исходное имя по дате.
     * @return новый файл, тот же файл, если менять нечего, или null при ошибке.
     */
    static File rename(Context c, File f, String newTitle) {
        String title = sanitize(newTitle);
        String stamp = new SimpleDateFormat(STAMP, Locale.US).format(dateOf(f));
        String name = stamp + (title.isEmpty() ? "" : " " + title) + ext(f.getName());
        if (name.equals(f.getName())) return f;
        File to = new File(f.getParentFile(), name);
        if (to.exists()) return null;
        return f.renameTo(to) ? to : null;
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
