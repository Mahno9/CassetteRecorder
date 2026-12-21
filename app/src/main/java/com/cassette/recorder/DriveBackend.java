package com.cassette.recorder;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import com.google.android.gms.auth.api.identity.AuthorizationRequest;
import com.google.android.gms.auth.api.identity.AuthorizationResult;
import com.google.android.gms.auth.api.identity.ClearTokenRequest;
import com.google.android.gms.auth.api.identity.Identity;
import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.common.api.Scope;
import com.google.android.gms.tasks.Tasks;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Google Drive через REST API v3. Токен выдаёт Google Play services (Authorization API),
 * область — drive.file: приложение видит только то, что создало само, — свою папку и записи.
 */
final class DriveBackend implements Cloud {

    static final String SCOPE = "https://www.googleapis.com/auth/drive.file";
    private static final String API = "https://www.googleapis.com/drive/v3/files";
    private static final String UPLOAD = "https://www.googleapis.com/upload/drive/v3/files";
    private static final String FOLDER_MIME = "application/vnd.google-apps.folder";
    private static final int TIMEOUT = 30_000;

    private final Context ctx;
    private final String folderPath;
    private String token;
    private String folderId;

    DriveBackend(Context c) {
        ctx = c.getApplicationContext();
        folderPath = Prefs.str(c, Prefs.K_DRIVE_FOLDER, Prefs.DEFAULT_FOLDER);
    }

    static AuthorizationRequest request() {
        return AuthorizationRequest.builder()
                .setRequestedScopes(Collections.singletonList(new Scope(SCOPE)))
                .build();
    }

    @Override
    public String key() {
        return "drive";
    }

    // ------------------------------------------------------------------ токен

    private String token() throws IOException {
        if (token != null) return token;
        try {
            AuthorizationResult r = Tasks.await(
                    Identity.getAuthorizationClient(ctx).authorize(request()), 30, TimeUnit.SECONDS);
            if (r.hasResolution() || r.getAccessToken() == null) {
                throw new Cloud.Failure(Cloud.Failure.AUTH, "Нужно заново войти в Google");
            }
            token = r.getAccessToken();
            return token;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof ApiException) {
                throw new Cloud.Failure(Cloud.Failure.AUTH,
                        "Google: код " + ((ApiException) cause).getStatusCode());
            }
            throw new IOException(cause);
        } catch (InterruptedException | TimeoutException e) {
            throw new IOException(e);
        }
    }

    private void dropToken() {
        if (token == null) return;
        try {
            Tasks.await(Identity.getAuthorizationClient(ctx)
                    .clearToken(ClearTokenRequest.builder().setToken(token).build()), 10, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
        token = null;
    }

    // ------------------------------------------------------------------ HTTP

    private static final class Resp {
        final int code;
        final String body;
        final String location;

        Resp(int code, String body, String location) {
            this.code = code;
            this.body = body;
            this.location = location;
        }

        JSONObject json() throws IOException {
            try {
                return new JSONObject(body);
            } catch (JSONException e) {
                throw new IOException("Drive: неожиданный ответ");
            }
        }
    }

    /** JSON-запрос. При 401 один раз обновляет токен и повторяет. */
    private Resp call(String method, String url, JSONObject body, File file, String what) throws IOException {
        for (int attempt = 0; ; attempt++) {
            Resp r = send(method, url, body, file);
            if (r.code == 401 && attempt == 0) {
                dropToken();
                continue;
            }
            if (r.code / 100 == 2) return r;
            if (r.code == 403 && r.body.contains("storageQuotaExceeded")) {
                throw new Cloud.Failure(Cloud.Failure.FATAL, "На Google Диске нет места");
            }
            if (r.code == 403 && (r.body.contains("rateLimitExceeded") || r.body.contains("userRateLimitExceeded"))) {
                throw new Cloud.Failure(Cloud.Failure.TRANSIENT, what + ": лимит запросов");
            }
            throw Cloud.Failure.http(r.code, what);
        }
    }

    private Resp send(String method, String url, JSONObject body, File file) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(TIMEOUT);
            c.setReadTimeout(TIMEOUT * 4);
            if ("PATCH".equals(method)) {
                c.setRequestMethod("POST");
                c.setRequestProperty("X-HTTP-Method-Override", "PATCH");
            } else {
                c.setRequestMethod(method);
            }
            c.setRequestProperty("Authorization", "Bearer " + token());
            if (body != null) {
                byte[] b = body.toString().getBytes(StandardCharsets.UTF_8);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                c.setFixedLengthStreamingMode(b.length);
                try (OutputStream out = c.getOutputStream()) {
                    out.write(b);
                }
            } else if (file != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", Tapes.mime(file.getName()));
                c.setFixedLengthStreamingMode(file.length());
                try (InputStream in = new FileInputStream(file); OutputStream out = c.getOutputStream()) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
            }
            int code = c.getResponseCode();
            InputStream in = code / 100 == 2 ? c.getInputStream() : c.getErrorStream();
            String text = "";
            if (in != null) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                in.close();
                text = bo.toString("UTF-8");
            }
            return new Resp(code, text, c.getHeaderField("Location"));
        } finally {
            c.disconnect();
        }
    }

    // ------------------------------------------------------------------ папка

    @Override
    public void check() throws IOException {
        folder();
    }

    private static String q(String s) {
        return s.replace("\\", "\\\\").replace("'", "\\'");
    }

    /** id папки назначения; путь «А/Б» создаётся по уровням. Кешируется в настройках. */
    private String folder() throws IOException {
        if (folderId != null) return folderId;
        SharedPreferences sp = Prefs.of(ctx);
        String cached = sp.getString(Prefs.K_DRIVE_FOLDER_ID, null);
        if (cached != null && folderPath.equals(sp.getString(Prefs.K_DRIVE_FOLDER_FOR, null))) {
            Resp r = send("GET", API + "/" + Uri.encode(cached) + "?fields=id,trashed", null, null);
            if (r.code == 401) {
                dropToken();
                r = send("GET", API + "/" + Uri.encode(cached) + "?fields=id,trashed", null, null);
            }
            try {
                if (r.code == 200 && !r.json().optBoolean("trashed")) return folderId = cached;
            } catch (IOException ignored) {
            }
            if (r.code != 404 && r.code / 100 != 2) throw Cloud.Failure.http(r.code, "Папка");
        }
        String parent = "root";
        for (String seg : folderPath.split("/")) {
            String name = seg.trim();
            if (name.isEmpty()) continue;
            String query = "name = '" + q(name) + "' and mimeType = '" + FOLDER_MIME + "' and '"
                    + parent + "' in parents and trashed = false";
            Resp r = call("GET", API + "?q=" + Uri.encode(query) + "&fields=files(id)&pageSize=1",
                    null, null, "Папка");
            JSONArray files = r.json().optJSONArray("files");
            if (files != null && files.length() > 0) {
                parent = files.optJSONObject(0).optString("id");
            } else {
                try {
                    JSONObject meta = new JSONObject()
                            .put("name", name)
                            .put("mimeType", FOLDER_MIME)
                            .put("parents", new JSONArray().put(parent));
                    parent = call("POST", API + "?fields=id", meta, null, "Папка").json().getString("id");
                } catch (JSONException e) {
                    throw new IOException(e);
                }
            }
        }
        sp.edit().putString(Prefs.K_DRIVE_FOLDER_ID, parent)
                .putString(Prefs.K_DRIVE_FOLDER_FOR, folderPath).apply();
        return folderId = parent;
    }

    // ------------------------------------------------------------------ файлы

    @Override
    public String upload(File f, String name) throws IOException {
        String parent = folder();
        JSONObject meta;
        try {
            meta = new JSONObject().put("name", name).put("parents", new JSONArray().put(parent));
        } catch (JSONException e) {
            throw new IOException(e);
        }
        // Возобновляемая загрузка: сначала метаданные, потом один PUT с содержимым.
        Resp session = call("POST", UPLOAD + "?uploadType=resumable", meta, null, "Загрузка");
        if (session.location == null) throw new IOException("Drive: нет адреса загрузки");
        Resp r = call("PUT", session.location, null, f, "Загрузка");
        try {
            return r.json().getString("id");
        } catch (JSONException e) {
            throw new IOException("Drive: нет id файла");
        }
    }

    @Override
    public String rename(String id, String newName) throws IOException {
        try {
            call("PATCH", API + "/" + Uri.encode(id) + "?fields=id",
                    new JSONObject().put("name", newName), null, "Переименование");
        } catch (Cloud.Failure e) {
            if (e.getMessage() != null && e.getMessage().endsWith("HTTP 404")) {
                throw new Cloud.Failure(Cloud.Failure.FILE, "Файла уже нет на Диске");
            }
            throw e;
        } catch (JSONException e) {
            throw new IOException(e);
        }
        return id;
    }
}
