package com.cassette.recorder;

import android.content.Context;

import java.io.File;
import java.io.IOException;

/**
 * Облачное хранилище, куда уходят записи. Реализации: {@link DriveBackend} и {@link WebDavBackend}.
 * Методы блокирующие — вызываются только из фоновой задачи {@link SyncJob}.
 */
interface Cloud {

    /** Короткий ключ бэкенда; хранится рядом с id загруженных файлов. */
    String key();

    /** Проверяет доступ и готовит папку. */
    void check() throws IOException;

    /** Загружает файл под именем name, возвращает id файла в облаке. */
    String upload(File f, String name) throws IOException;

    /** Переименовывает загруженный файл, возвращает новый id (может совпадать со старым). */
    String rename(String id, String newName) throws IOException;

    /** Текущий бэкенд по настройкам или null, если облако выключено / не настроено. */
    static Cloud create(Context c) {
        switch (Prefs.cloud(c)) {
            case Prefs.CLOUD_DRIVE:
                return Prefs.of(c).getBoolean(Prefs.K_DRIVE_OK, false) ? new DriveBackend(c) : null;
            case Prefs.CLOUD_WEBDAV:
                String user = Prefs.str(c, Prefs.K_DAV_USER, "");
                return user.isEmpty() ? null : new WebDavBackend(
                        Prefs.str(c, Prefs.K_DAV_URL, Prefs.DEFAULT_DAV_URL), user,
                        Prefs.of(c).getString(Prefs.K_DAV_PASS, ""),
                        Prefs.str(c, Prefs.K_DAV_FOLDER, Prefs.DEFAULT_FOLDER));
            default:
                return null;
        }
    }

    /** Ошибка с пометкой, что с ней делать очереди. */
    final class Failure extends IOException {
        /** Сеть, 5xx, лимиты — повторить позже. */
        static final int TRANSIENT = 0;
        /** Неверный логин/пароль, отозван доступ — ждать, пока пользователь поправит настройки. */
        static final int AUTH = 1;
        /** Проблема с конкретным файлом — пропустить его. */
        static final int FILE = 2;
        /** Нет места и т. п. — остановить очередь до вмешательства. */
        static final int FATAL = 3;

        final int kind;

        Failure(int kind, String message) {
            super(message);
            this.kind = kind;
        }

        static Failure http(int code, String what) {
            String msg = what + ": HTTP " + code;
            if (code == 401 || code == 403) return new Failure(AUTH, "Неверный логин или пароль (HTTP " + code + ")");
            if (code == 507) return new Failure(FATAL, "В облаке нет места (HTTP 507)");
            if (code == 408 || code == 429 || code >= 500) return new Failure(TRANSIENT, msg);
            return new Failure(FILE, msg);
        }
    }
}
