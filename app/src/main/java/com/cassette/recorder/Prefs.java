package com.cassette.recorder;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

/** Настройки приложения. Хранятся в приватных SharedPreferences (бэкап выключен). */
final class Prefs {

    static final int QUALITY_ECO = 0;
    static final int QUALITY_VOICE = 1;
    static final int QUALITY_MUSIC = 2;

    static final String CLOUD_OFF = "off";
    static final String CLOUD_DRIVE = "drive";
    static final String CLOUD_WEBDAV = "webdav";

    static final String DEFAULT_FOLDER = "Кассета";
    static final String DEFAULT_DAV_URL = "https://webdav.yandex.ru";

    static final String K_QUALITY = "quality";
    static final String K_GYRO = "gyro";
    static final String K_DROP_SILENT = "drop_silent";
    static final String K_CLOUD = "cloud";
    static final String K_WIFI_ONLY = "wifi_only";
    static final String K_DRIVE_FOLDER = "drive_folder";
    static final String K_DRIVE_OK = "drive_ok";
    static final String K_DRIVE_ACCOUNT = "drive_account";
    static final String K_DRIVE_FOLDER_ID = "drive_folder_id";
    static final String K_DRIVE_FOLDER_FOR = "drive_folder_for";
    static final String K_DAV_URL = "dav_url";
    static final String K_DAV_USER = "dav_user";
    static final String K_DAV_PASS = "dav_pass";
    static final String K_DAV_FOLDER = "dav_folder";

    private Prefs() {
    }

    static SharedPreferences of(Context c) {
        return c.getApplicationContext().getSharedPreferences("settings", Context.MODE_PRIVATE);
    }

    static int quality(Context c) {
        return of(c).getInt(K_QUALITY, QUALITY_VOICE);
    }

    static boolean gyro(Context c) {
        return of(c).getBoolean(K_GYRO, true);
    }

    /** Удалять короткие записи, в которых только тишина. */
    static boolean dropSilent(Context c) {
        return of(c).getBoolean(K_DROP_SILENT, true);
    }

    static String cloud(Context c) {
        return of(c).getString(K_CLOUD, CLOUD_OFF);
    }

    static boolean cloudOn(Context c) {
        return !CLOUD_OFF.equals(cloud(c));
    }

    static boolean wifiOnly(Context c) {
        return of(c).getBoolean(K_WIFI_ONLY, false);
    }

    static String str(Context c, String key, String def) {
        String s = of(c).getString(key, def);
        return s == null || s.trim().isEmpty() ? def : s.trim();
    }

    /** Opus в Ogg MediaRecorder умеет с Android 10. */
    static boolean opusSupported() {
        return Build.VERSION.SDK_INT >= 29;
    }
}
