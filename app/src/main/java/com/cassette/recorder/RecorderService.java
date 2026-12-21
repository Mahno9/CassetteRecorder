package com.cassette.recorder;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;
import android.widget.Toast;

import java.io.File;
import java.util.Date;

/**
 * Сервис переднего плана, который держит MediaRecorder.
 * Запись продолжается, даже если свернуть приложение или выключить экран.
 */
public class RecorderService extends Service {

    public static final String ACTION_RECORD = "com.cassette.recorder.RECORD";
    public static final String ACTION_PAUSE = "com.cassette.recorder.PAUSE";
    public static final String ACTION_RESUME = "com.cassette.recorder.RESUME";
    public static final String ACTION_TOGGLE = "com.cassette.recorder.TOGGLE";
    public static final String ACTION_STOP = "com.cassette.recorder.STOP";

    public enum State { IDLE, RECORDING, PAUSED }

    private static final String CHANNEL = "deck";
    private static final int NOTIF_ID = 42;

    // Состояние живёт на уровне процесса — его читает экран деки.
    private static volatile State state = State.IDLE;
    private static long accumulatedMs;
    private static long segmentStart;
    private static File currentFile;
    private static String label = "";
    private static RecorderService instance;

    private MediaRecorder recorder;

    public static State getState() {
        return state;
    }

    public static long getElapsedMs() {
        long e = accumulatedMs;
        if (state == State.RECORDING) e += SystemClock.elapsedRealtime() - segmentStart;
        return e;
    }

    public static File getCurrentFile() {
        return state == State.IDLE ? null : currentFile;
    }

    public static String getLabel() {
        return label;
    }

    /** Пиковая громкость с прошлого вызова, 0..1. */
    public static float pollAmplitude() {
        RecorderService s = instance;
        if (s == null || s.recorder == null || state != State.RECORDING) return 0f;
        try {
            return s.recorder.getMaxAmplitude() / 32767f;
        } catch (RuntimeException e) {
            return 0f;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        NotificationChannel ch = new NotificationChannel(CHANNEL,
                getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW);
        ch.setShowBadge(false);
        getSystemService(NotificationManager.class).createNotificationChannel(ch);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent != null ? intent.getAction() : null;
        if (ACTION_RECORD.equals(a)) {
            if (state == State.IDLE) startRecording();
            else if (state == State.PAUSED) resumeRecording();
            else promote();
        } else if (ACTION_PAUSE.equals(a)) {
            pauseRecording();
        } else if (ACTION_RESUME.equals(a)) {
            resumeRecording();
        } else if (ACTION_TOGGLE.equals(a)) {
            if (state == State.RECORDING) pauseRecording();
            else if (state == State.PAUSED) resumeRecording();
        } else if (ACTION_STOP.equals(a)) {
            stopRecording();
        }
        if (state == State.IDLE) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void startRecording() {
        Date now = new Date();
        currentFile = new File(Tapes.dir(this), Tapes.fileNameFor(now));
        label = Tapes.labelFor(now);
        accumulatedMs = 0;
        segmentStart = SystemClock.elapsedRealtime();
        state = State.RECORDING;

        // Сначала выходим на передний план — иначе Android не даст микрофон.
        if (!promote()) {
            failStart();
            return;
        }

        MediaRecorder r = Build.VERSION.SDK_INT >= 31 ? new MediaRecorder(this) : new MediaRecorder();
        try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC);
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            r.setAudioChannels(1);
            r.setAudioSamplingRate(44100);
            r.setAudioEncodingBitRate(128000);
            r.setOutputFile(currentFile.getAbsolutePath());
            r.prepare();
            r.start();
            recorder = r;
            segmentStart = SystemClock.elapsedRealtime();
            updateNotification();
        } catch (Exception e) {
            r.release();
            failStart();
        }
    }

    private void failStart() {
        recorder = null;
        state = State.IDLE;
        if (currentFile != null) {
            //noinspection ResultOfMethodCallIgnored
            currentFile.delete();
            currentFile = null;
        }
        Toast.makeText(this, R.string.err_record, Toast.LENGTH_LONG).show();
    }

    private void pauseRecording() {
        if (state != State.RECORDING || recorder == null) return;
        try {
            recorder.pause();
        } catch (IllegalStateException e) {
            return;
        }
        accumulatedMs += SystemClock.elapsedRealtime() - segmentStart;
        state = State.PAUSED;
        updateNotification();
    }

    private void resumeRecording() {
        if (state != State.PAUSED || recorder == null) return;
        try {
            recorder.resume();
        } catch (IllegalStateException e) {
            return;
        }
        segmentStart = SystemClock.elapsedRealtime();
        state = State.RECORDING;
        updateNotification();
    }

    private void stopRecording() {
        if (state == State.IDLE) return;
        if (state == State.RECORDING) accumulatedMs += SystemClock.elapsedRealtime() - segmentStart;
        MediaRecorder r = recorder;
        recorder = null;
        boolean ok = r != null;
        if (r != null) {
            try {
                r.stop();
            } catch (RuntimeException e) {
                ok = false; // слишком короткая запись — данных нет
            }
            r.release();
        }
        File f = currentFile;
        state = State.IDLE;
        currentFile = null;
        if (f != null) {
            if (ok && f.length() > 0) {
                Toast.makeText(this, getString(R.string.saved, Tapes.formatMs(accumulatedMs)),
                        Toast.LENGTH_SHORT).show();
            } else {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    private boolean promote() {
        try {
            Notification n = buildNotification();
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIF_ID, n);
            }
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void updateNotification() {
        getSystemService(NotificationManager.class).notify(NOTIF_ID, buildNotification());
    }

    private Notification buildNotification() {
        int pf = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        Intent open = new Intent(this, DeckActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, open, pf);
        PendingIntent togglePi = PendingIntent.getService(this, 1,
                new Intent(this, RecorderService.class).setAction(ACTION_TOGGLE), pf);
        PendingIntent stopPi = PendingIntent.getService(this, 2,
                new Intent(this, RecorderService.class).setAction(ACTION_STOP), pf);

        boolean rec = state == State.RECORDING;
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_tape)
                .setContentTitle(getString(rec ? R.string.notif_recording : R.string.notif_paused))
                .setContentIntent(openPi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setShowWhen(true)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, rec ? R.drawable.ic_pause : R.drawable.ic_rec),
                        getString(rec ? R.string.action_pause : R.string.action_resume), togglePi).build())
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_stop),
                        getString(R.string.action_stop), stopPi).build());
        if (rec) {
            b.setUsesChronometer(true)
                    .setWhen(System.currentTimeMillis() - getElapsedMs())
                    .setContentText(label);
        } else {
            b.setUsesChronometer(false)
                    .setContentText(label + " · " + Tapes.formatMs(getElapsedMs()));
        }
        if (Build.VERSION.SDK_INT >= 31) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return b.build();
    }

    @Override
    public void onDestroy() {
        if (state != State.IDLE) stopRecording(); // сохраняем, что успели записать
        instance = null;
        super.onDestroy();
    }
}
