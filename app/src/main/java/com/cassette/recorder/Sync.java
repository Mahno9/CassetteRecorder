package com.cassette.recorder;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Очередь отправки в облако. Хранится в files/sync.json, поэтому переживает перезапуск.
 *
 * - pending: имена файлов, которые надо загрузить (по порядку).
 * - done: что уже загружено — имя → {облако, id}.
 * - renames: переименования уже загруженных файлов, которые надо повторить в облаке.
 * - errors: файлы, которые облако отвергло, с причиной.
 *
 * Выполняет очередь {@link SyncJob} — задача JobScheduler, которая ждёт сети
 * (или Wi-Fi, если так настроено) и повторяет попытки с нарастающей паузой.
 */
final class Sync {

    static final int STATUS_NONE = 0;
    static final int STATUS_PENDING = 1;
    static final int STATUS_DONE = 2;
    static final int STATUS_ERROR = 3;

    private static final int JOB_ID = 1001;
    private static final Object LOCK = new Object();

    private static boolean loaded;
    private static final List<String> pending = new ArrayList<>();
    private static final Map<String, String[]> done = new LinkedHashMap<>(); // name → {backend, id}
    private static final List<String[]> renames = new ArrayList<>();         // {backend, id, newName}
    private static final Map<String, String> errors = new LinkedHashMap<>();
    private static String lastError;      // общая ошибка (вход, место) — показывается в настройках
    private static String inflight;       // файл, который грузится прямо сейчас
    private static String inflightRenamed; // …и новое имя, если его переименовали во время загрузки
    private static boolean running;

    private Sync() {
    }

    // ------------------------------------------------------------------ хранение

    private static File store(Context c) {
        return new File(c.getFilesDir(), "sync.json");
    }

    private static void load(Context c) {
        if (loaded) return;
        loaded = true;
        File f = store(c);
        if (!f.isFile()) return;
        try {
            JSONObject o = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            JSONArray p = o.optJSONArray("pending");
            if (p != null) for (int i = 0; i < p.length(); i++) pending.add(p.getString(i));
            JSONObject d = o.optJSONObject("done");
            if (d != null) {
                for (Iterator<String> it = d.keys(); it.hasNext(); ) {
                    String k = it.next();
                    JSONArray v = d.getJSONArray(k);
                    done.put(k, new String[]{v.getString(0), v.getString(1)});
                }
            }
            JSONArray r = o.optJSONArray("renames");
            if (r != null) {
                for (int i = 0; i < r.length(); i++) {
                    JSONArray v = r.getJSONArray(i);
                    renames.add(new String[]{v.getString(0), v.getString(1), v.getString(2)});
                }
            }
            JSONObject e = o.optJSONObject("errors");
            if (e != null) {
                for (Iterator<String> it = e.keys(); it.hasNext(); ) {
                    String k = it.next();
                    errors.put(k, e.getString(k));
                }
            }
            lastError = o.optString("lastError", null);
        } catch (IOException | JSONException ignored) {
            // испорченный файл — начинаем с чистой очереди, записи на месте
        }
    }

    private static void save(Context c) {
        try {
            JSONObject o = new JSONObject();
            o.put("pending", new JSONArray(pending));
            JSONObject d = new JSONObject();
            for (Map.Entry<String, String[]> e : done.entrySet()) {
                d.put(e.getKey(), new JSONArray().put(e.getValue()[0]).put(e.getValue()[1]));
            }
            o.put("done", d);
            JSONArray r = new JSONArray();
            for (String[] v : renames) r.put(new JSONArray().put(v[0]).put(v[1]).put(v[2]));
            o.put("renames", r);
            o.put("errors", new JSONObject(errors));
            if (lastError != null) o.put("lastError", lastError);
            File tmp = new File(c.getFilesDir(), "sync.json.tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(o.toString().getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.renameTo(store(c));
        } catch (IOException | JSONException ignored) {
        }
    }

    // ------------------------------------------------------------------ API для UI

    /** Новая запись: поставить в очередь и запустить отправку. */
    static void enqueue(Context c, String name) {
        if (!Prefs.cloudOn(c)) return;
        synchronized (LOCK) {
            load(c);
            if (!pending.contains(name) && status(c, name) != STATUS_DONE) pending.add(name);
            errors.remove(name);
            save(c);
        }
        kick(c);
    }

    /** Поставить в очередь все записи, которых ещё нет в текущем облаке. @return сколько добавлено. */
    static int enqueueAll(Context c) {
        if (!Prefs.cloudOn(c)) return 0;
        int added = 0;
        File current = RecorderService.getCurrentFile();
        synchronized (LOCK) {
            load(c);
            List<File> all = Tapes.list(c, current);
            for (int i = all.size() - 1; i >= 0; i--) { // от старых к новым
                String n = all.get(i).getName();
                if (!pending.contains(n) && status(c, n) != STATUS_DONE) {
                    pending.add(n);
                    added++;
                }
                errors.remove(n);
            }
            save(c);
        }
        kick(c);
        return added;
    }

    static void onRenamed(Context c, String from, String to) {
        synchronized (LOCK) {
            load(c);
            int i = pending.indexOf(from);
            if (i >= 0) pending.set(i, to);
            String err = errors.remove(from);
            if (err != null) errors.put(to, err);
            String[] d = done.remove(from);
            if (d != null) {
                done.put(to, d);
                renames.add(new String[]{d[0], d[1], to});
            }
            if (from.equals(inflight) || from.equals(inflightRenamed)) inflightRenamed = to;
            save(c);
        }
        kick(c);
    }

    /** Локальный файл удалён. Копия в облаке остаётся — это и есть резервная копия. */
    static void onDeleted(Context c, String name) {
        synchronized (LOCK) {
            load(c);
            pending.remove(name);
            errors.remove(name);
            done.remove(name);
            save(c);
        }
    }

    static int status(Context c, String name) {
        synchronized (LOCK) {
            load(c);
            if (name.equals(inflight) || name.equals(inflightRenamed) || pending.contains(name)) {
                return STATUS_PENDING;
            }
            if (errors.containsKey(name)) return STATUS_ERROR;
            String[] d = done.get(name);
            if (d != null) {
                String cur = backendKey(c);
                if (cur != null && cur.equals(d[0])) return STATUS_DONE;
            }
            return STATUS_NONE;
        }
    }

    static int pendingCount(Context c) {
        synchronized (LOCK) {
            load(c);
            return pending.size() + (inflight != null && !pending.contains(inflight) ? 1 : 0);
        }
    }

    static int errorCount(Context c) {
        synchronized (LOCK) {
            load(c);
            return errors.size();
        }
    }

    static String lastError(Context c) {
        synchronized (LOCK) {
            load(c);
            return lastError;
        }
    }

    /** Настройки облака поменялись: сбросить общую ошибку и попробовать снова. */
    static void retry(Context c) {
        synchronized (LOCK) {
            load(c);
            lastError = null;
            for (String n : errors.keySet()) if (!pending.contains(n)) pending.add(n);
            errors.clear();
            save(c);
        }
        kick(c);
    }

    private static String backendKey(Context c) {
        Cloud cl = Cloud.create(c);
        return cl != null ? cl.key() : null;
    }

    /** Запланировать отправку, если есть что отправлять. Сеть ждёт JobScheduler. */
    static void kick(Context c) {
        boolean work;
        synchronized (LOCK) {
            load(c);
            work = (!pending.isEmpty() || !renames.isEmpty()) && lastError == null && !running;
        }
        if (!work || !Prefs.cloudOn(c)) return;
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js == null) return;
        JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(c, SyncJob.class))
                .setRequiredNetworkType(Prefs.wifiOnly(c)
                        ? JobInfo.NETWORK_TYPE_UNMETERED : JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build();
        js.schedule(job);
    }

    // ------------------------------------------------------------------ выполнение (поток SyncJob)

    interface StopSignal {
        boolean stopped();
    }

    /** @return true — повторить позже (сеть пропала, сервер занят). */
    static boolean run(Context c, StopSignal stop) {
        Cloud cloud = Cloud.create(c);
        if (cloud == null) return false;
        synchronized (LOCK) {
            load(c);
            if (running) return false;
            running = true;
        }
        try {
            while (!stop.stopped()) {
                String name = null;
                String[] ren = null;
                synchronized (LOCK) {
                    if (!pending.isEmpty()) {
                        name = pending.get(0);
                        inflight = name;
                        inflightRenamed = null;
                    } else if (!renames.isEmpty()) {
                        ren = renames.get(0);
                    } else {
                        running = false; // проверка и сброс под одним замком — enqueue не потеряется
                        return false;
                    }
                }
                try {
                    if (name != null) upload(c, cloud, name);
                    else rename(c, cloud, ren);
                } catch (Cloud.Failure f) {
                    synchronized (LOCK) {
                        inflight = null;
                        if (f.kind == Cloud.Failure.FILE) {
                            if (name != null) {
                                String cur = inflightRenamed != null ? inflightRenamed : name;
                                pending.remove(name);
                                pending.remove(cur);
                                errors.put(cur, f.getMessage());
                            } else {
                                renames.remove(ren);
                            }
                            inflightRenamed = null;
                            save(c);
                            continue;
                        }
                        inflightRenamed = null;
                        if (f.kind == Cloud.Failure.TRANSIENT) return true;
                        lastError = f.getMessage(); // AUTH / FATAL — ждём пользователя
                        save(c);
                        return false;
                    }
                } catch (IOException e) {
                    synchronized (LOCK) {
                        inflight = null;
                        inflightRenamed = null;
                    }
                    return true; // нет сети, обрыв — повторим
                }
            }
            return true;
        } finally {
            synchronized (LOCK) {
                running = false;
                inflight = null;
            }
        }
    }

    private static void upload(Context c, Cloud cloud, String name) throws IOException {
        File f = Tapes.file(c, name);
        if (!f.isFile()) {
            synchronized (LOCK) {
                pending.remove(name);
                inflight = null;
                save(c);
            }
            return;
        }
        String id = cloud.upload(f, name);
        synchronized (LOCK) {
            pending.remove(name);
            String finalName = inflightRenamed != null ? inflightRenamed : name;
            pending.remove(finalName);
            done.put(finalName, new String[]{cloud.key(), id});
            if (!finalName.equals(name)) renames.add(new String[]{cloud.key(), id, finalName});
            errors.remove(finalName);
            inflight = null;
            inflightRenamed = null;
            save(c);
        }
    }

    private static void rename(Context c, Cloud cloud, String[] ren) throws IOException {
        if (!cloud.key().equals(ren[0])) { // запись из другого облака — не наше дело
            synchronized (LOCK) {
                renames.remove(ren);
                save(c);
            }
            return;
        }
        String newId = cloud.rename(ren[1], ren[2]);
        synchronized (LOCK) {
            renames.remove(ren);
            // Если файл успели переименовать ещё раз — обновим id в последующих записях.
            for (String[] r : renames) if (r[0].equals(ren[0]) && r[1].equals(ren[1])) r[1] = newId;
            for (String[] d : done.values()) if (d[0].equals(ren[0]) && d[1].equals(ren[1])) d[1] = newId;
            save(c);
        }
    }
}
