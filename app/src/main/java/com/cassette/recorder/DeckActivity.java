package com.cassette.recorder;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.app.role.RoleManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.format.Formatter;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

public class DeckActivity extends Activity implements DeckView.ScrubListener, SensorEventListener {

    public static final String EXTRA_AUTOSTART = "com.cassette.recorder.AUTOSTART";
    private static final int REQ_PERMS = 7;

    private DeckView deck;
    private KeyView keyRec, keyPause, keyStop, keyPlay;
    private TextView setupBtn, emptyView, lockedView;
    private View settingsBtn;
    private ListView list;
    private TapeAdapter adapter;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Random rnd = new Random();
    private KeyguardManager keyguard;

    private MediaPlayer player;
    private File playingFile;
    private boolean playerPaused;
    private boolean pendingStart;
    private boolean locked;
    private float fakeLevel;
    private int tick;
    private RecorderService.State lastState = RecorderService.State.IDLE;

    // перемотка
    private final Scrubber scrubber = new Scrubber();
    private SensorManager sensors;
    private Sensor gyro;
    private File cuedFile;          // последняя кассета, которую слушали или мотали
    private boolean scrubbing, resumeAfterScrub;
    private double scrubPos;
    private long seekShownPos = -1; // что показывать, пока плеер не закончил seek
    private int scrubDir;
    private long scrubDirAt;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            updateUi();
            handler.postDelayed(this, 33);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
        setContentView(R.layout.activity_deck);
        keyguard = getSystemService(KeyguardManager.class);

        deck = findViewById(R.id.deck);
        keyRec = findViewById(R.id.key_rec);
        keyPause = findViewById(R.id.key_pause);
        keyStop = findViewById(R.id.key_stop);
        keyPlay = findViewById(R.id.key_play);
        setupBtn = findViewById(R.id.setup);
        settingsBtn = findViewById(R.id.settings);
        list = findViewById(R.id.list);
        emptyView = findViewById(R.id.empty);
        lockedView = findViewById(R.id.locked);

        setKey(keyRec, R.drawable.ic_rec, R.string.key_rec, 0xFFD8352A);
        setKey(keyPause, R.drawable.ic_pause, R.string.key_pause, 0);
        setKey(keyStop, R.drawable.ic_stop, R.string.key_stop, 0);
        setKey(keyPlay, R.drawable.ic_play, R.string.key_play, 0);

        keyRec.setOnClickListener(v -> startOrResume());
        keyPause.setOnClickListener(v -> onPauseKey());
        keyStop.setOnClickListener(v -> onStopKey());
        keyPlay.setOnClickListener(v -> onPlayKey());
        setupBtn.setOnClickListener(v -> showSetup());
        settingsBtn.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));

        deck.setScrubListener(this);
        sensors = getSystemService(SensorManager.class);
        gyro = sensors != null ? sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE) : null;

        adapter = new TapeAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, pos, id) -> togglePlay(adapter.getItem(pos)));
        list.setOnItemLongClickListener((parent, view, pos, id) -> {
            showRename(adapter.getItem(pos));
            return true;
        });

        if (savedInstanceState == null) handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    /** Запуск из ассистента (кнопка питания) — сразу пишем. Из иконки — просто открываем деку. */
    private void handleIntent(Intent i) {
        if (i == null) return;
        boolean auto = Intent.ACTION_ASSIST.equals(i.getAction())
                || i.getBooleanExtra(EXTRA_AUTOSTART, false);
        if (auto) {
            i.removeExtra(EXTRA_AUTOSTART);
            i.setAction(Intent.ACTION_MAIN);
            startOrResume();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshLibrary();
        updateSetupButton();
        handler.removeCallbacks(ticker);
        handler.post(ticker);
        if (gyro != null && Prefs.gyro(this)) {
            sensors.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME);
        }
        Sync.kick(this); // вдруг в очереди что-то осталось
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(ticker);
        if (sensors != null) sensors.unregisterListener(this);
        deck.setScrubEnabled(false);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        stopPlayback();
        scrubber.release();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ перемотка

    @Override
    public void onSensorChanged(SensorEvent e) {
        deck.feedGyro(e.values[2]);
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    /** Кассета «в деке»: подготовленный плеер на паузе. Если ничего не играло — берём последнюю. */
    private boolean ensureCued() {
        if (player != null) return true;
        if (RecorderService.getState() != RecorderService.State.IDLE || locked) return false;
        File f = cuedFile != null && cuedFile.isFile() ? cuedFile
                : adapter.getCount() > 0 ? adapter.getItem(0) : null;
        return f != null && play(f, false);
    }

    @Override
    public void onScrubStart() {
        if (!ensureCued()) return;
        resumeAfterScrub = !playerPaused;
        if (!playerPaused) {
            try {
                player.pause();
            } catch (IllegalStateException ignored) {
            }
            playerPaused = true;
        }
        scrubbing = true;
        scrubPos = playerPosition();
        scrubDir = 0;
        scrubber.begin(playingFile, scrubPos);
    }

    /**
     * Поворот катушки → сдвиг ленты. Медленно — около 7 с записи на оборот (слышно каждое слово),
     * чем быстрее крутить, тем больше перемотка: при резком броске — минуты за оборот.
     */
    @Override
    public void onScrub(float forwardRad, float omega) {
        if (!scrubbing || player == null) return;
        float w = Math.abs(omega) / 7f;
        double accel = 1 + Math.min(30f, w * w);
        double dur = playerDuration();
        double next = scrubPos + forwardRad * 1100.0 * accel;
        if (next <= 0 || next >= dur) deck.haltReel();
        scrubPos = Math.max(0, Math.min(dur, next));
        scrubber.setTarget(scrubPos);
        int dir = forwardRad > 0 ? 1 : -1;
        long now = android.os.SystemClock.uptimeMillis();
        if (dir != scrubDir && (now - scrubDirAt > 150 || scrubDir == 0)) { // без дребезга надписи
            scrubDir = dir;
            scrubDirAt = now;
            deck.setCueDirection(dir);
        }
    }

    @Override
    public void onScrubEnd() {
        if (!scrubbing) return;
        scrubbing = false;
        scrubber.end();
        if (player == null) return;
        try {
            seekShownPos = (long) scrubPos;
            player.seekTo((long) scrubPos, MediaPlayer.SEEK_CLOSEST);
            if (resumeAfterScrub) {
                player.start();
                playerPaused = false;
            }
        } catch (IllegalStateException ignored) {
        }
    }

    private long playerDuration() {
        try {
            return Math.max(0, player.getDuration());
        } catch (IllegalStateException e) {
            return 0;
        }
    }

    // ------------------------------------------------------------------ клавиши

    // Векторные иконки одного размера вместо глифов: те в разных шрифтах разной величины.
    private void setKey(TextView v, int icon, int text, int iconColor) {
        v.setText(text);
        v.setCompoundDrawablesRelativeWithIntrinsicBounds(0, icon, 0, 0);
        v.setCompoundDrawablePadding(Math.round(4 * getResources().getDisplayMetrics().density));
        v.setCompoundDrawableTintList(iconColor != 0 ? ColorStateList.valueOf(iconColor) : v.getTextColors());
    }

    private void startOrResume() {
        if (!hasMic()) {
            pendingStart = true;
            requestPerms();
            return;
        }
        stopPlayback();
        send(RecorderService.ACTION_RECORD, true);
    }

    private void onPauseKey() {
        RecorderService.State st = RecorderService.getState();
        if (st == RecorderService.State.RECORDING) {
            send(RecorderService.ACTION_PAUSE, false);
        } else if (st == RecorderService.State.PAUSED) {
            send(RecorderService.ACTION_RESUME, false);
        } else if (player != null) {
            try {
                if (playerPaused) player.start(); else player.pause();
                playerPaused = !playerPaused;
                adapter.notifyDataSetChanged();
            } catch (IllegalStateException ignored) {
            }
        }
    }

    private void onStopKey() {
        if (RecorderService.getState() != RecorderService.State.IDLE) {
            send(RecorderService.ACTION_STOP, false);
        } else {
            stopPlayback();
        }
    }

    private void onPlayKey() {
        if (RecorderService.getState() != RecorderService.State.IDLE) {
            toast(R.string.stop_rec_first);
            return;
        }
        if (locked) {
            toast(R.string.locked);
            return;
        }
        if (player != null) {
            if (playerPaused) onPauseKey(); else stopPlayback();
            return;
        }
        if (adapter.getCount() == 0) {
            toast(R.string.empty_short);
            return;
        }
        play(cuedFile != null && cuedFile.isFile() ? cuedFile : adapter.getItem(0));
    }

    private void send(String action, boolean foreground) {
        Intent i = new Intent(this, RecorderService.class).setAction(action);
        if (foreground) startForegroundService(i); else startService(i);
    }

    // ------------------------------------------------------------------ разрешения

    private boolean hasMic() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestPerms() {
        List<String> req = new ArrayList<>();
        req.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            req.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        requestPermissions(req.toArray(new String[0]), REQ_PERMS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERMS) return;
        if (hasMic()) {
            if (pendingStart) {
                pendingStart = false;
                handler.post(this::startOrResume);
            }
        } else {
            pendingStart = false;
            Toast.makeText(this, R.string.need_mic, Toast.LENGTH_LONG).show();
        }
    }

    // ------------------------------------------------------------------ цикл UI

    private void updateUi() {
        RecorderService.State st = RecorderService.getState();
        int mode;
        long el;
        float amp;
        if (st == RecorderService.State.RECORDING) {
            mode = DeckView.MODE_REC;
            el = RecorderService.getElapsedMs();
            amp = RecorderService.pollAmplitude();
        } else if (st == RecorderService.State.PAUSED) {
            mode = DeckView.MODE_PAUSE;
            el = RecorderService.getElapsedMs();
            amp = 0f;
        } else if (player != null && scrubbing) {
            mode = DeckView.MODE_CUE;
            el = (long) scrubPos;
            amp = fakeLevel() * 0.6f;
        } else if (player != null) {
            mode = playerPaused ? DeckView.MODE_PAUSE : DeckView.MODE_PLAY;
            el = seekShownPos >= 0 ? seekShownPos : playerPosition();
            amp = playerPaused ? 0f : fakeLevel();
        } else {
            mode = DeckView.MODE_IDLE;
            el = 0;
            amp = 0f;
        }
        float prog = -1f;
        if (player != null) {
            long dur = playerDuration();
            prog = dur > 0 ? el / (float) dur : 0f;
        }
        deck.setState(mode, el, amp, prog);
        deck.setScrubEnabled(st == RecorderService.State.IDLE && !locked
                && (player != null || adapter.getCount() > 0));
        if (st != RecorderService.State.IDLE) deck.setLcdSub(RecorderService.getFormatTag());
        else if (player != null) deck.setLcdSub("/ " + Tapes.formatMs(playerDuration()));
        else deck.setLcdSub("");

        if (st != RecorderService.State.IDLE) deck.setLabel(RecorderService.getLabel());
        else if (playingFile != null) deck.setLabel(Tapes.title(playingFile));
        else deck.setLabel(getString(R.string.default_label));

        keyRec.setActivated(st != RecorderService.State.IDLE);
        keyPause.setActivated(st == RecorderService.State.PAUSED || (player != null && playerPaused && !scrubbing));
        keyPlay.setActivated(player != null && !playerPaused);
        keyPlay.setEnabled(st == RecorderService.State.IDLE);

        if (lastState != RecorderService.State.IDLE && st == RecorderService.State.IDLE) refreshLibrary();
        else if (lastState == RecorderService.State.IDLE && st != RecorderService.State.IDLE) refreshLibrary();
        lastState = st;

        if (++tick % 15 == 0) updateLockState();
        if (tick % 60 == 0 && !locked && Prefs.cloudOn(this)) adapter.notifyDataSetChanged(); // значки облака
    }

    private float fakeLevel() {
        // Во время воспроизведения стрелка «живёт» по псевдо-сигналу
        fakeLevel += (rnd.nextFloat() * 0.6f - fakeLevel) * 0.35f;
        return 0.04f + fakeLevel * 0.5f;
    }

    private long playerPosition() {
        try {
            return player.getCurrentPosition();
        } catch (IllegalStateException e) {
            return 0;
        }
    }

    // ------------------------------------------------------------------ библиотека

    private void refreshLibrary() {
        adapter.setItems(Tapes.list(this, RecorderService.getCurrentFile()));
        updateLockState();
    }

    private void updateLockState() {
        locked = keyguard != null && keyguard.isKeyguardLocked();
        if (locked) {
            list.setVisibility(View.GONE);
            emptyView.setVisibility(View.GONE);
            lockedView.setVisibility(View.VISIBLE);
            if (player != null) stopPlayback();
        } else {
            lockedView.setVisibility(View.GONE);
            boolean empty = adapter.getCount() == 0;
            list.setVisibility(empty ? View.GONE : View.VISIBLE);
            emptyView.setVisibility(empty ? View.VISIBLE : View.GONE);
        }
    }

    private void togglePlay(File f) {
        if (f.equals(playingFile) && !playerPaused) {
            stopPlayback();
        } else if (f.equals(playingFile)) {
            onPauseKey(); // кассета уже в деке на паузе — продолжаем с того же места
        } else if (RecorderService.getState() == RecorderService.State.IDLE) {
            play(f, true);
        } else {
            toast(R.string.stop_rec_first);
        }
    }

    private void play(File f) {
        play(f, true);
    }

    /** Загрузить кассету в деку; start=false — только подготовить (для перемотки). */
    private boolean play(File f, boolean start) {
        stopPlayback();
        try {
            player = new MediaPlayer();
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            player.setDataSource(f.getAbsolutePath());
            player.prepare();
            player.setOnCompletionListener(mp -> {
                if (!scrubbing) stopPlayback();
            });
            player.setOnSeekCompleteListener(mp -> seekShownPos = -1);
            if (start) player.start();
            playingFile = f;
            cuedFile = f;
            playerPaused = !start;
            scrubber.prepare(f);
            adapter.notifyDataSetChanged();
            return true;
        } catch (Exception e) {
            stopPlayback();
            toast(R.string.err_play);
            return false;
        }
    }

    private void stopPlayback() {
        if (player != null) {
            try {
                player.stop();
            } catch (IllegalStateException ignored) {
            }
            player.release();
            player = null;
        }
        playingFile = null;
        playerPaused = false;
        seekShownPos = -1;
        if (scrubbing) {
            scrubbing = false;
            scrubber.end();
        }
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    /** Долгий тап: сразу поле для нового названия. Остальное — под «Ещё…». */
    private void showRename(File f) {
        if (locked) return;
        EditText input = new EditText(this);
        String cur = Tapes.customTitle(f);
        input.setText(cur != null ? cur : "");
        input.setHint(Tapes.dateText(f));
        input.setSingleLine(true);
        input.setImeOptions(EditorInfo.IME_ACTION_DONE);
        input.setSelectAllOnFocus(true);
        FrameLayout box = new FrameLayout(this);
        int pad = (int) (22 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(input);

        AlertDialog d = new AlertDialog.Builder(this, R.style.DeckDialog)
                .setTitle(R.string.rename_title)
                .setView(box)
                .setPositiveButton(R.string.save, (dlg, w) -> rename(f, input.getText().toString()))
                .setNegativeButton(R.string.cancel, null)
                .setNeutralButton(R.string.more, (dlg, w) -> showTapeMenu(f))
                .create();
        input.setOnEditorActionListener((v, actionId, ev) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                rename(f, input.getText().toString());
                d.dismiss();
                return true;
            }
            return false;
        });
        d.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        d.show();
        input.requestFocus();
    }

    private void rename(File f, String title) {
        File to = Tapes.rename(this, f, title);
        if (to == null) {
            toast(R.string.err_rename);
            return;
        }
        if (to.equals(f)) return;
        Sync.onRenamed(this, f.getName(), to.getName());
        if (f.equals(playingFile)) playingFile = to; // плеер держит открытый файл — играет дальше
        if (f.equals(cuedFile)) cuedFile = to;
        refreshLibrary();
    }

    private void showTapeMenu(File f) {
        if (locked) return;
        boolean cloud = Prefs.cloudOn(this);
        String[] items = cloud
                ? new String[]{getString(R.string.share), getString(R.string.upload_now), getString(R.string.delete)}
                : new String[]{getString(R.string.share), getString(R.string.delete)};
        new AlertDialog.Builder(this, R.style.DeckDialog)
                .setTitle(Tapes.title(f))
                .setItems(items, (d, which) -> {
                    if (which == 0) share(f);
                    else if (cloud && which == 1) {
                        Sync.enqueue(this, f.getName());
                        adapter.notifyDataSetChanged();
                    } else confirmDelete(f);
                })
                .show();
    }

    private void share(File f) {
        Uri uri = TapeProvider.uriFor(f);
        Intent s = new Intent(Intent.ACTION_SEND)
                .setType(Tapes.mime(f.getName()))
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        s.setClipData(ClipData.newRawUri("", uri));
        try {
            startActivity(Intent.createChooser(s, getString(R.string.share)));
        } catch (ActivityNotFoundException e) {
            toast(R.string.err_share);
        }
    }

    private void confirmDelete(File f) {
        new AlertDialog.Builder(this, R.style.DeckDialog)
                .setTitle(R.string.delete_confirm)
                .setMessage(Tapes.title(f))
                .setPositiveButton(R.string.delete, (d, w) -> {
                    if (f.equals(playingFile)) stopPlayback();
                    if (f.equals(cuedFile)) cuedFile = null;
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                    Sync.onDeleted(this, f.getName());
                    refreshLibrary();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    // ------------------------------------------------------------------ настройка ассистента

    static boolean isAssistant(Activity a) {
        if (Build.VERSION.SDK_INT >= 29) {
            RoleManager rm = a.getSystemService(RoleManager.class);
            return rm != null && rm.isRoleAvailable(RoleManager.ROLE_ASSISTANT)
                    && rm.isRoleHeld(RoleManager.ROLE_ASSISTANT);
        }
        return false;
    }

    /** Пока приложение не назначено ассистентом — подсказка в шапке; потом остаётся только шестерёнка. */
    private void updateSetupButton() {
        setupBtn.setVisibility(isAssistant(this) ? View.GONE : View.VISIBLE);
    }

    private void showSetup() {
        showSetup(this);
    }

    static void showSetup(Activity a) {
        new AlertDialog.Builder(a, R.style.DeckDialog)
                .setTitle(R.string.setup_title)
                .setMessage(R.string.setup_steps)
                .setPositiveButton(R.string.setup_open, (d, w) -> {
                    try {
                        a.startActivity(new Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS));
                    } catch (ActivityNotFoundException e) {
                        a.startActivity(new Intent(Settings.ACTION_SETTINGS));
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void toast(int res) {
        Toast.makeText(this, res, Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------------------------ адаптер

    private class TapeAdapter extends BaseAdapter {
        private List<File> items = new ArrayList<>();

        private boolean cloudOn;

        void setItems(List<File> l) {
            items = l;
            notifyDataSetChanged();
        }

        @Override
        public void notifyDataSetChanged() {
            cloudOn = Prefs.cloudOn(DeckActivity.this);
            super.notifyDataSetChanged();
        }

        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public File getItem(int position) {
            return items.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            View v = convertView != null ? convertView
                    : getLayoutInflater().inflate(R.layout.item_tape, parent, false);
            File f = items.get(position);
            TextView title = v.findViewById(R.id.title);
            TextView meta = v.findViewById(R.id.meta);
            TextView state = v.findViewById(R.id.state);
            String custom = Tapes.customTitle(f);
            title.setText(custom != null ? custom : Tapes.dateText(f));
            StringBuilder m = new StringBuilder();
            if (custom != null) m.append(Tapes.dateText(f)).append(" · ");
            m.append(Tapes.formatMs(Tapes.durationMs(f))).append(" · ")
                    .append(Formatter.formatShortFileSize(DeckActivity.this, f.length()));
            meta.setText(m);
            ImageView cloud = v.findViewById(R.id.cloud);
            int st = cloudOn ? Sync.status(DeckActivity.this, f.getName()) : Sync.STATUS_NONE;
            cloud.setVisibility(st == Sync.STATUS_NONE ? View.GONE : View.VISIBLE);
            cloud.setImageTintList(ColorStateList.valueOf(
                    st == Sync.STATUS_PENDING ? 0xFFFFB04A : st == Sync.STATUS_ERROR ? 0xFFE0503C : 0xFF6F685E));
            boolean inDeck = f.equals(playingFile);
            v.setActivated(inDeck);
            state.setText(inDeck ? (playerPaused ? "❚❚" : "▶︎") : "");
            return v;
        }
    }
}
