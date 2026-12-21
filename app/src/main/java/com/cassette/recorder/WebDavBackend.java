package com.cassette.recorder;

import android.util.Base64;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * WebDAV: Яндекс Диск (https://webdav.yandex.ru), Nextcloud, ownCloud, Облако Mail.ru, NAS.
 *
 * PUT идёт через HttpURLConnection. MKCOL и MOVE Android'овский HttpURLConnection
 * отправлять не разрешает, поэтому для них — крошечный HTTP/1.1-запрос по сокету
 * (без тела, с проверкой сертификата и имени хоста).
 */
final class WebDavBackend implements Cloud {

    private static final int TIMEOUT = 30_000;

    private final String base;     // без завершающего «/»
    private final String auth;
    private final List<String> folder = new ArrayList<>();
    private boolean folderReady;

    WebDavBackend(String baseUrl, String user, String pass, String folderPath) {
        String b = baseUrl.trim();
        if (!b.contains("://")) b = "https://" + b;
        while (b.endsWith("/")) b = b.substring(0, b.length() - 1);
        base = b;
        auth = "Basic " + Base64.encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8),
                Base64.NO_WRAP);
        for (String seg : folderPath.split("/")) {
            if (!seg.trim().isEmpty()) folder.add(seg.trim());
        }
    }

    @Override
    public String key() {
        return "webdav:" + base;
    }

    /** Неверный адрес — это не сбой сети: повторять бессмысленно, нужен пользователь. */
    private URL url(String s) throws Cloud.Failure {
        try {
            URL u = new URL(s);
            if (u.getHost() == null || u.getHost().isEmpty()) throw new java.net.MalformedURLException();
            return u;
        } catch (java.net.MalformedURLException | RuntimeException e) {
            throw new Cloud.Failure(Cloud.Failure.FATAL, "Неверный адрес сервера");
        }
    }

    private static String enc(String seg) {
        try {
            return URLEncoder.encode(seg, "UTF-8").replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new AssertionError(e);
        }
    }

    /** id файла — путь относительно base, уже закодированный: «/Кассета/имя.ogg» → «/%D0…/…». */
    private String pathFor(String name) {
        StringBuilder b = new StringBuilder();
        for (String seg : folder) b.append('/').append(enc(seg));
        return b.append('/').append(enc(name)).toString();
    }

    @Override
    public void check() throws IOException {
        ensureFolder();
    }

    private void ensureFolder() throws IOException {
        if (folderReady) return;
        StringBuilder path = new StringBuilder();
        for (String seg : folder) {
            path.append('/').append(enc(seg));
            int code = raw("MKCOL", url(base + path + "/"), null);
            // 201 — создана, 405 — уже есть. Некоторые серверы отвечают 301/409 на существующую.
            if (code != 201 && code != 405 && code != 301 && code != 200) {
                if (code == 409) throw new Cloud.Failure(Cloud.Failure.FATAL, "Папка: HTTP 409");
                throw Cloud.Failure.http(code, "Папка");
            }
        }
        folderReady = true;
    }

    @Override
    public String upload(File f, String name) throws IOException {
        ensureFolder();
        String id = pathFor(name);
        HttpURLConnection c = (HttpURLConnection) url(base + id).openConnection();
        try {
            c.setConnectTimeout(TIMEOUT);
            c.setReadTimeout(TIMEOUT * 4);
            c.setRequestMethod("PUT");
            c.setDoOutput(true);
            c.setRequestProperty("Authorization", auth);
            c.setRequestProperty("Content-Type", Tapes.mime(name));
            c.setFixedLengthStreamingMode(f.length());
            try (InputStream in = new FileInputStream(f); OutputStream out = c.getOutputStream()) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            int code = c.getResponseCode();
            if (code / 100 != 2) throw Cloud.Failure.http(code, "Загрузка");
            return id;
        } finally {
            c.disconnect();
        }
    }

    @Override
    public String rename(String id, String newName) throws IOException {
        String to = pathFor(newName);
        if (to.equals(id)) return id;
        int code = raw("MOVE", url(base + id), "Destination: " + base + to + "\r\nOverwrite: F\r\n");
        if (code == 404) throw new Cloud.Failure(Cloud.Failure.FILE, "Файла уже нет в облаке");
        if (code / 100 != 2) throw Cloud.Failure.http(code, "Переименование");
        return to;
    }

    /** Запрос без тела. Возвращает код ответа. */
    private int raw(String method, URL u, String extraHeaders) throws IOException {
        boolean tls = "https".equalsIgnoreCase(u.getProtocol());
        String host = u.getHost();
        int port = u.getPort() > 0 ? u.getPort() : u.getDefaultPort();
        Socket plain = new Socket();
        plain.connect(new InetSocketAddress(host, port), TIMEOUT);
        Socket s = plain;
        try {
            if (tls) {
                SSLSocket ssl = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                        .createSocket(plain, host, port, true);
                ssl.startHandshake();
                if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.getSession())) {
                    throw new SSLPeerUnverifiedException("Сертификат не для " + host);
                }
                s = ssl;
            }
            s.setSoTimeout(TIMEOUT);
            String hostHeader = u.getPort() > 0 ? host + ":" + u.getPort() : host;
            String req = method + " " + u.getFile() + " HTTP/1.1\r\n"
                    + "Host: " + hostHeader + "\r\n"
                    + "Authorization: " + auth + "\r\n"
                    + "User-Agent: CassetteRecorder\r\n"
                    + "Content-Length: 0\r\n"
                    + "Connection: close\r\n"
                    + (extraHeaders != null ? extraHeaders : "")
                    + "\r\n";
            OutputStream out = s.getOutputStream();
            out.write(req.getBytes(StandardCharsets.UTF_8));
            out.flush();
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(),
                    StandardCharsets.ISO_8859_1));
            String status = in.readLine();
            if (status == null) throw new IOException(method + ": пустой ответ");
            String[] parts = status.split(" ");
            if (parts.length < 2) throw new IOException(method + ": " + status);
            try {
                return Integer.parseInt(parts[1]);
            } catch (NumberFormatException e) {
                throw new IOException(method + ": " + status);
            }
        } finally {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }
}
